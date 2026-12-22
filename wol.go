package main

import (
	"net"
	"strings"
	"time"
)

// magicPacket = 6×0xFF + the MAC 16 times.
func magicPacket(mac string) ([]byte, error) {
	hw, err := net.ParseMAC(mac)
	if err != nil {
		return nil, err
	}
	p := make([]byte, 0, 102)
	p = append(p, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff)
	for range 16 {
		p = append(p, hw...)
	}
	return p, nil
}

// sendWake sends the magic packet three times to ports 9 and 7. UDP is lossy
// and a sleeping NIC is not in a hurry, so repetition is cheap insurance.
func sendWake(c Config) error {
	if c.PCMac == "" {
		return errNoMAC
	}
	p, err := magicPacket(c.PCMac)
	if err != nil {
		return err
	}
	conn, err := net.ListenUDP("udp4", nil)
	if err != nil {
		return err
	}
	defer conn.Close()
	// Go sets SO_BROADCAST on UDP sockets itself.
	var last error
	sent := 0
	for i := range 3 {
		for _, port := range []int{9, 7} {
			_, err := conn.WriteToUDP(p, &net.UDPAddr{IP: net.ParseIP(c.Broadcast), Port: port})
			if err != nil {
				last = err
				continue
			}
			sent++
		}
		if i < 2 {
			time.Sleep(100 * time.Millisecond)
		}
	}
	if sent == 0 {
		return last
	}
	return nil
}

func isNetUnreachable(err error) bool {
	return err != nil && strings.Contains(err.Error(), "network is unreachable")
}
