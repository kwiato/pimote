package main

import (
	"context"
	"os/exec"
	"time"
)

type Status struct {
	State   string `json:"state"` // on | sleep | off | unknown
	Ping    *bool  `json:"ping"`  // null = no pc_host configured
	USB     string `json:"usb"`   // raw UDC state, "" = no gadget
	HID     bool   `json:"hid"`   // power keys device present
	HasMAC  bool   `json:"has_mac"`
	Version string `json:"version"`
}

func ping(host string) bool {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	// iputils ping works unprivileged through ICMP datagram sockets
	// (net.ipv4.ping_group_range, open by default on Debian/DietPi).
	return exec.CommandContext(ctx, "ping", "-n", "-q", "-c", "1", "-W", "1", host).Run() == nil
}

// readStatus combines the ping and the USB bus state. The USB state alone
// tells "sleep" apart from "off": a sleeping host suspends the bus, a PC that
// is off usually cuts it ("not attached"). Boards that keep USB powered in S5
// report "suspended" when off too, so with a ping answer missing and a
// suspended bus the answer is "sleep" only as a best guess.
func readStatus(c Config) Status {
	st := Status{USB: udcState(), HID: fileExists(hidPowerDev), HasMAC: c.PCMac != "", Version: version}
	if c.PCHost != "" {
		p := ping(c.PCHost)
		st.Ping = &p
	}
	switch {
	case st.Ping != nil && *st.Ping:
		st.State = "on"
	case st.USB == "configured":
		st.State = "on"
	case st.USB == "suspended":
		st.State = "sleep"
	case st.USB == "not attached" || (st.Ping != nil && st.USB == ""):
		st.State = "off"
	default:
		st.State = "unknown"
	}
	return st
}
