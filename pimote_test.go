package main

import (
	"bytes"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestMagicPacket(t *testing.T) {
	p, err := magicPacket("AA:BB:CC:DD:EE:FF")
	if err != nil || len(p) != 102 || !bytes.Equal(p[:6], bytes.Repeat([]byte{0xff}, 6)) ||
		!bytes.Equal(p[96:], []byte{0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff}) {
		t.Fatalf("bad packet %x %v", p, err)
	}
}

func TestNormMAC(t *testing.T) {
	m, err := normMAC("aa-bb-cc-dd-ee-0f")
	if err != nil || m != "AA:BB:CC:DD:EE:0F" {
		t.Fatal(m, err)
	}
	if _, err := normMAC("aa:bb"); err == nil {
		t.Fatal("short MAC accepted")
	}
}

func TestEntryDue(t *testing.T) {
	mon := time.Date(2026, 12, 21, 2, 0, 30, 0, time.Local) // a Monday
	e := Entry{Action: "wake", Time: "02:00", Enabled: true}
	if !e.due(mon) {
		t.Fatal("every-day entry not due")
	}
	e.Days = []int{0, 6}
	if e.due(mon) {
		t.Fatal("weekend entry due on Monday")
	}
	e.Days, e.Enabled = nil, false
	if e.due(mon) {
		t.Fatal("disabled entry due")
	}
	for _, bad := range []Entry{{Action: "reboot", Time: "02:00"}, {Action: "wake", Time: "24:00"}, {Action: "wake", Time: "2:00"}, {Action: "wake", Time: "02:00", Days: []int{7}}} {
		if bad.validate() == nil {
			t.Fatalf("accepted %+v", bad)
		}
	}
}

func TestSchedulerFiresOnce(t *testing.T) {
	t.Setenv("PIMOTE_DIR", t.TempDir())
	got := make(chan string, 10)
	s := newScheduler(func(a, o string) error { got <- a; return nil })
	if err := s.Replace([]Entry{{Action: "sleep", Time: "03:10", Enabled: true}}); err != nil {
		t.Fatal(err)
	}
	at := time.Date(2026, 1, 1, 3, 10, 0, 0, time.Local)
	s.tick(at)
	s.tick(at.Add(15 * time.Second))
	s.tick(at.Add(45 * time.Second))
	time.Sleep(50 * time.Millisecond)
	if len(got) != 1 {
		t.Fatalf("fired %d times", len(got))
	}
	// persisted and reloaded
	if s2 := newScheduler(nil); len(s2.List()) != 1 {
		t.Fatal("schedule not persisted")
	}
}

func TestAuth(t *testing.T) {
	t.Setenv("PIMOTE_DIR", t.TempDir())
	a, _ := loadAuth()
	if a.Configured() || a.CheckPassword("") {
		t.Fatal("empty auth accepts")
	}
	if a.SetPassword("short") == nil {
		t.Fatal("short password accepted")
	}
	if err := a.SetPassword("correct horse"); err != nil {
		t.Fatal(err)
	}
	if !a.CheckPassword("correct horse") || a.CheckPassword("wrong horse") {
		t.Fatal("password check")
	}
	raw, tok, err := a.Issue("phone")
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := a.Check(raw); !ok {
		t.Fatal("token rejected")
	}
	if _, ok := a.Check(raw + "x"); ok {
		t.Fatal("bad token accepted")
	}
	b, _ := os.ReadFile(filepath.Join(stateDir(), "auth.json"))
	if strings.Contains(string(b), raw) {
		t.Fatal("raw token stored")
	}
	if st, _ := os.Stat(filepath.Join(stateDir(), "auth.json")); st.Mode().Perm() != 0o600 {
		t.Fatalf("auth.json mode %v", st.Mode())
	}
	// another process (CLI) changing the password must revoke tokens here too
	time.Sleep(10 * time.Millisecond)
	other, _ := loadAuth()
	_ = other.SetPassword("battery staple")
	if _, ok := a.Check(raw); ok {
		t.Fatal("token survived password change")
	}
	_ = tok
}

func TestLimiter(t *testing.T) {
	l := newLimiter()
	for range 4 {
		l.Fail("1.2.3.4")
	}
	if ok, _ := l.Allow("1.2.3.4"); !ok {
		t.Fatal("locked too early")
	}
	l.Fail("1.2.3.4")
	if ok, wait := l.Allow("1.2.3.4"); ok || wait < 25*time.Second {
		t.Fatal("not locked after 5 failures")
	}
	if ok, _ := l.Allow("5.6.7.8"); !ok {
		t.Fatal("other client locked")
	}
}

func TestPressPowerFIFO(t *testing.T) {
	dir := t.TempDir()
	hidPowerDev = filepath.Join(dir, "hidg1")
	if err := pressPower(bitSleep); !errors.Is(err, errNoHID) {
		t.Fatalf("missing device: %v", err)
	}
	if err := syscall.Mkfifo(hidPowerDev, 0o600); err != nil {
		t.Fatal(err)
	}
	// no reader = host not listening
	if err := pressPower(bitSleep); !errors.Is(err, errPCOff) {
		t.Fatalf("no reader: %v", err)
	}
	r, err := os.OpenFile(hidPowerDev, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	if err := pressPower(bitSleep); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 8)
	n, _ := r.Read(buf)
	if !bytes.Equal(buf[:n], []byte{bitSleep, 0}) {
		t.Fatalf("reports %x", buf[:n])
	}
}

// A key the host never reads must be an error: the driver queues the press, so
// only the release that does not fit in tells.
func TestPressPowerNotRead(t *testing.T) {
	hidPowerDev = filepath.Join(t.TempDir(), "hidg1")
	if err := syscall.Mkfifo(hidPowerDev, 0o600); err != nil {
		t.Fatal(err)
	}
	r, err := os.OpenFile(hidPowerDev, os.O_RDWR|syscall.O_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	// Leave room for exactly one report, like the driver does.
	size, _, errno := syscall.Syscall(syscall.SYS_FCNTL, r.Fd(), 1032 /* F_GETPIPE_SZ */, 0)
	if errno != 0 {
		t.Skip("F_GETPIPE_SZ:", errno)
	}
	if n, err := r.Write(make([]byte, size-1)); n != int(size)-1 {
		t.Fatal(n, err)
	}
	if err := pressPower(bitSleep); err != errPCOff { // errNotRead: the press itself failed
		t.Fatalf("unread key: %v", err)
	}
	if n, _ := r.Read(make([]byte, 1<<20)); n != int(size) {
		t.Fatalf("the press was not queued: %d of %d", n, size)
	}
}

func testServer(t *testing.T, allow ...string) (*Server, http.Handler) {
	t.Setenv("PIMOTE_DIR", t.TempDir())
	a, _ := loadAuth()
	_ = a.SetPassword("correct horse")
	s := &Server{cfg: defaultConfig(), auth: a, lim: newLimiter()}
	for _, c := range allow {
		_, n, _ := net.ParseCIDR(c)
		s.allow = append(s.allow, n)
	}
	s.sched = newScheduler(func(action, origin string) error {
		_, err := s.startJob(action, origin, 0)
		return err
	})
	return s, s.routes()
}

func do(h http.Handler, method, path, remote, token, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.RemoteAddr = remote
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

func TestAPI(t *testing.T) {
	_, h := testServer(t, "100.64.0.0/10")
	ts := "100.100.1.2:5555"
	if w := do(h, "GET", "/api/status", "192.168.1.5:1", "", ""); w.Code != 403 {
		t.Fatalf("LAN client not blocked: %d", w.Code)
	}
	if w := do(h, "GET", "/api/status", ts, "", ""); w.Code != 401 {
		t.Fatalf("no token: %d", w.Code)
	}
	if w := do(h, "POST", "/api/login", ts, "", `{"password":"nope","device":"x"}`); w.Code != 401 {
		t.Fatalf("wrong pw: %d", w.Code)
	}
	if w := do(h, "POST", "/api/login", ts, "", `{"password":"correct horse","device":"x","extra":1}`); w.Code != 400 {
		t.Fatalf("unknown field: %d", w.Code)
	}
	w := do(h, "POST", "/api/login", ts, "", `{"password":"correct horse","device":"phone"}`)
	if w.Code != 200 {
		t.Fatalf("login: %d %s", w.Code, w.Body)
	}
	tok := strings.Split(strings.Split(w.Body.String(), `"token":"`)[1], `"`)[0]
	if w := do(h, "GET", "/api/status", ts, tok, ""); w.Code != 200 || w.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("status: %d", w.Code)
	}
	if w := do(h, "POST", "/api/action/wake", ts, tok, ""); w.Code != 409 || !strings.Contains(w.Body.String(), "no_mac") {
		t.Fatalf("wake without MAC: %d %s", w.Code, w.Body)
	}
	if w := do(h, "POST", "/api/action/reboot", ts, tok, ""); w.Code != 404 {
		t.Fatalf("unknown action: %d", w.Code)
	}
	if w := do(h, "PUT", "/api/schedule", ts, tok, `{"entries":[{"action":"wake","time":"02:00","days":[1,2],"enabled":true,"label":""}]}`); w.Code != 200 {
		t.Fatalf("schedule: %d %s", w.Code, w.Body)
	}
	if w := do(h, "PUT", "/api/schedule", ts, tok, `{"entries":[{"action":"wake","time":"25:00","days":[],"enabled":true,"label":""}]}`); w.Code != 400 {
		t.Fatalf("bad schedule accepted: %d", w.Code)
	}
	big := `{"entries":[{"label":"` + strings.Repeat("a", 70<<10) + `"}]}`
	if w := do(h, "PUT", "/api/schedule", ts, tok, big); w.Code != 400 {
		t.Fatalf("oversized body: %d", w.Code)
	}
	if w := do(h, "GET", "/", ts, "", ""); w.Code != 200 || w.Header().Get("X-Frame-Options") != "DENY" {
		t.Fatalf("index: %d", w.Code)
	}
	if w := do(h, "POST", "/api/logout", ts, tok, ""); w.Code != 200 {
		t.Fatal("logout")
	}
	if w := do(h, "GET", "/api/status", ts, tok, ""); w.Code != 401 {
		t.Fatal("token alive after logout")
	}
	_ = io.Discard
}

func TestStateFrom(t *testing.T) {
	yes, no := true, false
	cases := []struct {
		ping *bool
		usb  string
		want string
	}{
		{&yes, "configured", "on"},
		{&no, "configured", "sleep"}, // measured: dwc2 stays configured in S3
		{&no, "suspended", "sleep"},
		{&no, "not attached", "off"},
		{&no, "", "off"},
		{nil, "configured", "on"},
		{nil, "suspended", "sleep"},
		{nil, "not attached", "off"},
		{nil, "", "unknown"},
	}
	for _, c := range cases {
		if got := stateFrom(c.ping, c.usb); got != c.want {
			t.Errorf("ping=%v usb=%q: got %s, want %s", c.ping, c.usb, got, c.want)
		}
	}
}
