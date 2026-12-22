package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// Config lives in <state dir>/config.json and is written by `pimote init`.
type Config struct {
	// PC network card MAC for Wake-on-LAN, AA:BB:CC:DD:EE:FF.
	PCMac string `json:"pc_mac"`
	// PC address (IP or hostname) for the "is it on?" ping. Optional.
	PCHost string `json:"pc_host"`
	// Where magic packets go. Default: the limited broadcast 255.255.255.255.
	Broadcast string `json:"broadcast"`
	// HTTP listen address, e.g. ":5000".
	Listen string `json:"listen"`
	// Client networks allowed to reach the panel at all (before the password).
	// Default: loopback + the Tailscale ranges.
	AllowCIDRs []string `json:"allow_cidrs"`
}

var defaultAllow = []string{"127.0.0.0/8", "::1/128", "100.64.0.0/10", "fd7a:115c:a1e0::/48"}

func defaultConfig() Config {
	return Config{Broadcast: "255.255.255.255", Listen: ":5000", AllowCIDRs: defaultAllow}
}

func stateDir() string {
	if d := os.Getenv("PIMOTE_DIR"); d != "" {
		return d
	}
	return "/var/lib/pimote"
}

func loadConfig() (Config, error) {
	c := defaultConfig()
	b, err := os.ReadFile(filepath.Join(stateDir(), "config.json"))
	if errors.Is(err, os.ErrNotExist) {
		return c, nil
	}
	if err != nil {
		return c, err
	}
	if err := json.Unmarshal(b, &c); err != nil {
		return c, fmt.Errorf("config.json: %w", err)
	}
	return c, c.validate()
}

func (c *Config) validate() error {
	if c.PCMac != "" {
		m, err := normMAC(c.PCMac)
		if err != nil {
			return err
		}
		c.PCMac = m
	}
	if c.Broadcast == "" {
		c.Broadcast = "255.255.255.255"
	}
	if net.ParseIP(c.Broadcast) == nil {
		return fmt.Errorf("broadcast: not an IP: %q", c.Broadcast)
	}
	if c.Listen == "" {
		c.Listen = ":5000"
	}
	if c.AllowCIDRs == nil {
		c.AllowCIDRs = defaultAllow
	}
	for _, s := range c.AllowCIDRs {
		if _, _, err := net.ParseCIDR(s); err != nil {
			return fmt.Errorf("allow_cidrs: %w", err)
		}
	}
	return nil
}

func normMAC(s string) (string, error) {
	hw, err := net.ParseMAC(strings.ReplaceAll(strings.TrimSpace(s), "-", ":"))
	if err != nil || len(hw) != 6 {
		return "", fmt.Errorf("not a MAC address: %q", s)
	}
	return strings.ToUpper(hw.String()), nil
}

// writeState writes a file in the state dir atomically with mode 0600. When
// run as root (sudo pimote …), the file is handed to the owner of the state
// dir so the service user can still read it.
func writeState(name string, v any) error {
	dir := stateDir()
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, "."+name+".*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(append(b, '\n')); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if os.Geteuid() == 0 {
		if st, err := os.Stat(dir); err == nil {
			if s, ok := st.Sys().(*syscall.Stat_t); ok {
				_ = tmp.Chown(int(s.Uid), int(s.Gid))
			}
		}
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), filepath.Join(dir, name))
}

func readState(name string, v any) error {
	return readJSONFile(filepath.Join(stateDir(), name), v)
}

func readJSONFile(path string, v any) error {
	b, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, v)
}
