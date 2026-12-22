package main

import (
	"context"
	"os/exec"
	"time"
)

type Status struct {
	State   string      `json:"state"` // on | sleep | off | unknown
	Ping    *bool       `json:"ping"`  // null = no pc_host configured
	USB     string      `json:"usb"`   // raw UDC state, "" = no gadget
	HID     bool        `json:"hid"`   // power keys device present
	HasMAC  bool        `json:"has_mac"`
	Version string      `json:"version"`
	Job     *JobInfo    `json:"job"`     // command in progress, null = none
	Failure *JobFailure `json:"failure"` // the last command failed after it was accepted
}

// pingHost is a variable so tests can stub it.
var pingHost = func(host string) bool {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	// iputils ping works unprivileged through ICMP datagram sockets
	// (net.ipv4.ping_group_range, open by default on Debian/DietPi).
	return exec.CommandContext(ctx, "ping", "-n", "-q", "-c", "1", "-W", "1", host).Run() == nil
}

// readStatus combines the ping and the USB bus state. The ping is the main
// signal. The USB state only tells "asleep" from "off" once the ping is gone:
// the Pi's dwc2 controller keeps reporting "configured" (seldom "suspended")
// while the PC sleeps, and loses the host ("not attached") when it is off.
// Measured on a Zero 2 W against an MSI board, 2026-12-22.
func readStatus(c Config) Status {
	st := Status{USB: udcState(), HID: fileExists(hidPowerDev), HasMAC: c.PCMac != "", Version: version}
	if c.PCHost != "" {
		p := pingHost(c.PCHost)
		st.Ping = &p
	}
	st.State = stateFrom(st.Ping, st.USB)
	return st
}

func stateFrom(ping *bool, usb string) string {
	linked := usb == "configured" || usb == "suspended"
	switch {
	case ping != nil && *ping:
		return "on"
	case ping != nil && linked:
		return "sleep"
	case ping != nil:
		return "off"
	// no PC address configured: the USB state is all there is
	case usb == "configured":
		return "on"
	case usb == "suspended":
		return "sleep"
	case usb == "not attached":
		return "off"
	}
	return "unknown"
}
