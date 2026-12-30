package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

// /dev/hidg1 is the System Control function built by hid-gadget.sh: one-byte
// reports, bit 0 = Power Down, bit 1 = Sleep, bit 2 = Wake Up. These are the
// codes the power/sleep keys of a real keyboard send; the PC's OS decides what
// they do (Linux: logind HandlePowerKey/HandleSuspendKey, Windows: Power Options).
const (
	bitPowerDown = 0x01
	bitSleep     = 0x02
	modShift     = 0x02 // left Shift, byte 0 of a keyboard report
	keyHold      = 100 * time.Millisecond
	writeTimeout = 500 * time.Millisecond
)

var (
	errNoMAC    = errors.New("no_mac")
	errNoHID    = errors.New("no_hid")
	errPCOff    = errors.New("pc_not_listening")
	errNotRead  = fmt.Errorf("%w", errPCOff) // same text, but the host is there and not reading
	hidMu       sync.Mutex
	hidPowerDev = envOr("PIMOTE_HID_POWER", "/dev/hidg1")
	hidKeysDev  = envOr("PIMOTE_HID_KEYBOARD", "/dev/hidg0")
	udcGlob     = envOr("PIMOTE_UDC_GLOB", "/sys/class/udc/*/state")

	// How long the PC gets to turn its screen on. A variable so tests do not have to wait.
	screenOn = 2 * time.Second
)

func envOr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

// udcState: "configured" = the PC enumerated the gadget and takes reports,
// "suspended" = the host put the bus to sleep (PC asleep, or off with USB
// standby power), "not attached" = no host. "" = no UDC (overlay inactive).
func udcState() string {
	files, _ := filepath.Glob(udcGlob)
	if len(files) == 0 {
		return ""
	}
	b, err := os.ReadFile(files[0])
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// wakeScreen taps Shift and gives the PC time to turn its screen on. With the
// screen off, KDE (KWin) takes the first key only as a sign to turn it on and
// drops the key itself, so a lone Sleep would light up the PC and leave it
// running. Shift does nothing else, whatever has the focus. The Wake Up key of
// hidg1 is no use here: KWin ignores it.
func wakeScreen() error {
	if err := pressKey(hidKeysDev, []byte{modShift, 0, 0, 0, 0, 0, 0, 0}); err != nil {
		return err
	}
	time.Sleep(screenOn)
	return nil
}

// pressPower presses and releases a system-control key.
func pressPower(bit byte) error { return pressKey(hidPowerDev, []byte{bit}) }

// pressKey sends a report and then an empty one of the same size, the release.
// When the host is not reading (asleep, off, unplugged) the write would block
// forever, so the file is opened non-blocking and bounded by a deadline.
func pressKey(dev string, report []byte) error {
	hidMu.Lock()
	defer hidMu.Unlock()
	f, err := os.OpenFile(dev, os.O_WRONLY|syscall.O_NONBLOCK, 0)
	if errors.Is(err, os.ErrNotExist) {
		return errNoHID
	}
	if err != nil {
		return mapHIDErr(err)
	}
	defer f.Close()
	if err := writeReport(f, report); err != nil {
		return err
	}
	time.Sleep(keyHold)
	// The driver takes one report without the host reading it, so a write that
	// succeeded proves nothing. The release fits in only after the PC read the
	// press: a timeout here means the PC never got the key. Other errors mean
	// it went away after reading it, which is harmless.
	if err := writeReport(f, make([]byte, len(report))); errors.Is(err, errNotRead) {
		return errPCOff
	}
	return nil
}

func writeReport(f *os.File, r []byte) error {
	if err := f.SetWriteDeadline(time.Now().Add(writeTimeout)); err != nil {
		// Not pollable (should not happen with hidg): plain write.
		_, err := f.Write(r)
		return mapHIDErr(err)
	}
	_, err := f.Write(r)
	return mapHIDErr(err)
}

func mapHIDErr(err error) error {
	switch {
	case err == nil:
		return nil
	case errors.Is(err, os.ErrDeadlineExceeded), errors.Is(err, syscall.EAGAIN):
		return errNotRead
	case errors.Is(err, syscall.ESHUTDOWN), errors.Is(err, syscall.EPIPE),
		errors.Is(err, syscall.ENXIO):
		return errPCOff
	}
	return err
}
