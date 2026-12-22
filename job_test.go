package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

// fakePC answers pings while on and collects the key reports sent to it.
type fakePC struct {
	on   atomic.Bool
	keys *os.File
}

func (p *fakePC) reports() []byte {
	b := make([]byte, 64)
	n, _ := syscall.Read(int(p.keys.Fd()), b)
	return b[:max(n, 0)]
}

func newFakePC(t *testing.T) *fakePC {
	t.Helper()
	hidPowerDev = filepath.Join(t.TempDir(), "hidg1")
	if err := syscall.Mkfifo(hidPowerDev, 0o600); err != nil {
		t.Fatal(err)
	}
	fd, err := syscall.Open(hidPowerDev, syscall.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	p := &fakePC{keys: os.NewFile(uintptr(fd), "hidg1")}
	p.on.Store(true)
	udc := filepath.Join(t.TempDir(), "state")
	_ = os.WriteFile(udc, []byte("configured\n"), 0o600) // as measured, also asleep
	oldPing, oldUDC, oldPoll := pingHost, udcGlob, settlePoll
	pingHost = func(string) bool { return p.on.Load() }
	udcGlob, settlePoll = udc, 10*time.Millisecond
	t.Cleanup(func() {
		pingHost, udcGlob, settlePoll = oldPing, oldUDC, oldPoll
		p.keys.Close()
	})
	return p
}

func jobServer(t *testing.T) (*fakePC, *Server, func(method, path string) (int, map[string]any)) {
	pc := newFakePC(t)
	s, h := testServer(t, "127.0.0.0/8")
	s.cfg.PCHost, s.cfg.PCMac, s.cfg.Broadcast = "pc", "AA:BB:CC:DD:EE:FF", "127.0.0.1"
	raw, _, err := s.auth.Issue("phone")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.cancelJob("test"); time.Sleep(30 * time.Millisecond) })
	return pc, s, func(method, path string) (int, map[string]any) {
		w := do(h, method, path, "127.0.0.1:1", raw, "")
		var m map[string]any
		_ = json.Unmarshal(w.Body.Bytes(), &m)
		return w.Code, m
	}
}

func waitIdle(t *testing.T, s *Server) {
	t.Helper()
	for range 200 {
		if s.currentJob() == nil {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("job never ended: %+v", s.currentJob())
}

// The reported bug: a few taps on the toggle made the PC sleep and wake in turns.
func TestOneCommandAtATime(t *testing.T) {
	pc, s, call := jobServer(t)
	if code, m := call("POST", "/api/action/sleep"); code != 200 || m["job"].(map[string]any)["phase"] != phaseSent {
		t.Fatalf("sleep: %d %v", code, m)
	}
	for _, a := range []string{"wake", "sleep", "wake", "poweroff"} {
		code, m := call("POST", "/api/action/"+a)
		if code != 409 || m["error"] != "busy" || m["job"].(map[string]any)["action"] != "sleep" {
			t.Fatalf("%s during sleep: %d %v", a, code, m)
		}
	}
	if _, m := call("GET", "/api/status"); m["job"] == nil || m["state"] != "on" {
		t.Fatalf("status during the job: %v", m)
	}
	pc.on.Store(false)
	waitIdle(t, s)
	if r := pc.reports(); string(r) != string([]byte{bitSleep, 0}) {
		t.Fatalf("keys sent: %x", r)
	}
	if _, m := call("GET", "/api/status"); m["job"] != nil || m["state"] != "sleep" {
		t.Fatalf("status after: %v", m)
	}
	if code, _ := call("POST", "/api/action/wake"); code != 200 {
		t.Fatalf("wake after sleep: %d", code)
	}
	pc.on.Store(true)
	waitIdle(t, s)
}

func TestDelayAndCancel(t *testing.T) {
	pc, s, call := jobServer(t)
	for _, bad := range []string{"-1", "61", "x"} {
		if code, _ := call("POST", "/api/action/sleep?delay="+bad); code != 400 {
			t.Fatalf("delay=%s: %d", bad, code)
		}
	}
	code, m := call("POST", "/api/action/sleep?delay=1")
	if code != 200 || m["job"].(map[string]any)["phase"] != phaseWaiting {
		t.Fatalf("delayed sleep: %d %v", code, m)
	}
	if code, m := call("POST", "/api/cancel"); code != 200 || m["sent"] != false || m["job"] == nil {
		t.Fatalf("cancel: %d %v", code, m)
	}
	time.Sleep(1300 * time.Millisecond)
	if r := pc.reports(); len(r) != 0 {
		t.Fatalf("cancelled command sent anyway: %x", r)
	}
	// not cancelled: sent after the delay, and a cancel then says so
	call("POST", "/api/action/sleep?delay=1")
	time.Sleep(1300 * time.Millisecond)
	if r := pc.reports(); string(r) != string([]byte{bitSleep, 0}) {
		t.Fatalf("keys after the delay: %x", r)
	}
	if _, m := call("POST", "/api/cancel"); m["sent"] != true {
		t.Fatalf("late cancel: %v", m)
	}
	if s.currentJob() != nil {
		t.Fatal("slot not freed")
	}
	if _, m := call("POST", "/api/cancel"); m["job"] != nil || m["sent"] != false {
		t.Fatalf("cancel with nothing to cancel: %v", m)
	}
}

// The gadget would keep the key and put the PC to sleep on its next wake-up.
func TestNoKeyToSleepingPC(t *testing.T) {
	pc, s, call := jobServer(t)
	pc.on.Store(false)
	for _, path := range []string{"/api/action/sleep", "/api/action/sleep?delay=5", "/api/action/poweroff"} {
		if code, m := call("POST", path); code != 502 || m["error"] != "pc_not_listening" {
			t.Fatalf("%s: %d %v", path, code, m)
		}
	}
	if s.currentJob() != nil {
		t.Fatal("slot held by a refused command")
	}
	if err := s.doAction("sleep", "cli"); !errors.Is(err, errPCOff) {
		t.Fatal(err)
	}
	if r := pc.reports(); len(r) != 0 {
		t.Fatalf("keys sent: %x", r)
	}
}

func TestSettleTimeout(t *testing.T) {
	pc, s, call := jobServer(t)
	old := settleTimeout["sleep"]
	settleTimeout["sleep"] = 50 * time.Millisecond
	t.Cleanup(func() { settleTimeout["sleep"] = old })
	call("POST", "/api/action/sleep") // the PC ignores the key and stays on
	waitIdle(t, s)
	if _, m := call("GET", "/api/status"); m["job"] != nil || m["failure"].(map[string]any)["error"] != "pc_did_not_react" {
		t.Fatalf("status after the timeout: %v", m)
	}
	// gone once the PC is asleep after all
	pc.on.Store(false)
	if _, m := call("GET", "/api/status"); m["failure"] != nil {
		t.Fatalf("stale failure: %v", m)
	}
	// and with the next command
	pc.on.Store(true)
	call("POST", "/api/action/sleep?delay=5")
	if _, m := call("GET", "/api/status"); m["failure"] != nil || m["job"] == nil {
		t.Fatalf("failure of an older command: %v", m)
	}
}

func TestScheduleRetriesWhenBusy(t *testing.T) {
	t.Setenv("PIMOTE_DIR", t.TempDir())
	var calls atomic.Int32
	s := newScheduler(func(a, o string) error {
		if calls.Add(1) == 1 {
			return errBusy
		}
		return nil
	})
	if err := s.Replace([]Entry{{Action: "wake", Time: "02:00", Enabled: true}}); err != nil {
		t.Fatal(err)
	}
	at := time.Date(2026, 1, 1, 2, 0, 0, 0, time.Local)
	for i := range 4 {
		s.tick(at.Add(time.Duration(i) * 15 * time.Second))
		time.Sleep(20 * time.Millisecond)
	}
	if n := calls.Load(); n != 2 {
		t.Fatalf("ran %d times, want refused once and then once", n)
	}
}
