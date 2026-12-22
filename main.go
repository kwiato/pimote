// pimote: wake (Wake-on-LAN) and sleep/power off (USB HID power keys) a PC
// from a Raspberry Pi Zero plugged into it, with a small token-protected API.
package main

import (
	"bufio"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"strings"
	"time"
)

var version = "dev" // -ldflags "-X main.version=…"

const usage = `pimote %s

Usage:
  pimote serve                 run the panel/API (systemd does this)
  pimote init [flags]          write config.json (-mac, -host, -listen, -broadcast, -lan)
  pimote passwd                set the password (revokes every device)
  pimote wake|sleep|poweroff   act now, without the API
  pimote status                print the PC state
  pimote devices               list logged-in devices
  pimote revoke <id>           log a device out
  pimote version

State dir: %s (PIMOTE_DIR)
`

func main() {
	log.SetFlags(0)
	if len(os.Args) < 2 {
		fmt.Fprintf(os.Stderr, usage, version, stateDir())
		os.Exit(2)
	}
	var err error
	switch cmd, args := os.Args[1], os.Args[2:]; cmd {
	case "serve":
		err = serve()
	case "init":
		err = initCmd(args)
	case "passwd":
		err = passwdCmd()
	case "wake", "sleep", "poweroff":
		err = actCmd(cmd)
	case "status":
		err = statusCmd()
	case "devices":
		err = devicesCmd()
	case "revoke":
		if len(args) != 1 {
			err = errors.New("usage: pimote revoke <id>")
		} else {
			err = revokeCmd(args[0])
		}
	case "version", "-v", "--version":
		fmt.Println(version)
	case "help", "-h", "--help":
		fmt.Printf(usage, version, stateDir())
	default:
		err = fmt.Errorf("unknown command %q (pimote help)", cmd)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "pimote:", err)
		os.Exit(1)
	}
}

func fileExists(p string) bool { _, err := os.Stat(p); return err == nil }

func serve() error {
	cfg, err := loadConfig()
	if err != nil {
		return err
	}
	a, err := loadAuth()
	if err != nil {
		return err
	}
	s := &Server{cfg: cfg, auth: a, lim: newLimiter()}
	for _, c := range cfg.AllowCIDRs {
		_, n, _ := net.ParseCIDR(c)
		s.allow = append(s.allow, n)
	}
	s.sched = newScheduler(func(action, origin string) error {
		_, err := s.startJob(action, origin, 0)
		return err
	})
	go s.sched.Loop()
	if !a.Configured() {
		log.Printf("no password set yet: run `sudo pimote passwd`")
	}
	srv := &http.Server{
		Addr:              cfg.Listen,
		Handler:           s.routes(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 << 10,
	}
	log.Printf("pimote %s listening on %s (allow %s)", version, cfg.Listen, strings.Join(cfg.AllowCIDRs, " "))
	return srv.ListenAndServe()
}

func initCmd(args []string) error {
	cfg, err := loadConfig()
	if err != nil {
		cfg = defaultConfig()
	}
	fs := flag.NewFlagSet("init", flag.ContinueOnError)
	mac := fs.String("mac", cfg.PCMac, "PC MAC address for Wake-on-LAN")
	host := fs.String("host", cfg.PCHost, "PC IP or hostname for the status ping")
	listen := fs.String("listen", cfg.Listen, "listen address")
	bc := fs.String("broadcast", cfg.Broadcast, "Wake-on-LAN broadcast address")
	lan := fs.Bool("lan", false, "also allow private LAN ranges (10/8, 172.16/12, 192.168/16)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	cfg.PCMac, cfg.PCHost, cfg.Listen, cfg.Broadcast = *mac, *host, *listen, *bc
	cfg.AllowCIDRs = append([]string{}, defaultAllow...)
	if *lan {
		cfg.AllowCIDRs = append(cfg.AllowCIDRs, "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fe80::/10")
	}
	if err := cfg.validate(); err != nil {
		return err
	}
	if err := os.MkdirAll(stateDir(), 0o700); err != nil {
		return err
	}
	if err := writeState("config.json", cfg); err != nil {
		return err
	}
	fmt.Printf("config written: %s/config.json\n", stateDir())
	return nil
}

func readSecret(prompt string) (string, error) {
	if v := os.Getenv("PIMOTE_PASSWORD"); v != "" {
		return v, nil
	}
	tty, err := os.OpenFile("/dev/tty", os.O_RDWR, 0)
	if err != nil {
		return "", errors.New("no terminal: set PIMOTE_PASSWORD")
	}
	defer tty.Close()
	stty := func(arg string) {
		c := exec.Command("stty", arg)
		c.Stdin = tty
		_ = c.Run()
	}
	fmt.Fprint(tty, prompt)
	stty("-echo")
	line, err := bufio.NewReader(tty).ReadString('\n')
	stty("echo")
	fmt.Fprintln(tty)
	if err != nil {
		return "", err
	}
	return strings.TrimRight(line, "\r\n"), nil
}

func passwdCmd() error {
	if err := os.MkdirAll(stateDir(), 0o700); err != nil {
		return err
	}
	pw, err := readSecret("New pimote password: ")
	if err != nil {
		return err
	}
	if os.Getenv("PIMOTE_PASSWORD") == "" {
		again, err := readSecret("Repeat: ")
		if err != nil {
			return err
		}
		if again != pw {
			return errors.New("passwords don't match")
		}
	}
	a, err := loadAuth()
	if err != nil {
		return err
	}
	if err := a.SetPassword(pw); err != nil {
		return err
	}
	fmt.Println("password set; all devices logged out")
	return nil
}

func actCmd(action string) error {
	cfg, err := loadConfig()
	if err != nil {
		return err
	}
	s := &Server{cfg: cfg}
	if err := s.doAction(action, "cli"); err != nil {
		return err
	}
	fmt.Println("ok")
	return nil
}

func statusCmd() error {
	cfg, err := loadConfig()
	if err != nil {
		return err
	}
	st := readStatus(cfg)
	p := "-"
	if st.Ping != nil {
		p = fmt.Sprint(*st.Ping)
	}
	fmt.Printf("state=%s ping=%s usb=%q power_keys=%v mac=%v\n", st.State, p, st.USB, st.HID, st.HasMAC)
	return nil
}

func devicesCmd() error {
	a, err := loadAuth()
	if err != nil {
		return err
	}
	for _, t := range a.List() {
		fmt.Printf("%s  %-20s created %s  last used %s\n", t.ID, t.Name,
			t.Created.Local().Format("2006-01-02 15:04"), t.LastUsed.Local().Format("2006-01-02 15:04"))
	}
	return nil
}

func revokeCmd(id string) error {
	a, err := loadAuth()
	if err != nil {
		return err
	}
	if !a.Revoke(id) {
		return errors.New("no such device")
	}
	fmt.Println("revoked")
	return nil
}
