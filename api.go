package main

import (
	"embed"
	"encoding/json"
	"errors"
	"io/fs"
	"log"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

//go:embed web
var webFS embed.FS

type Server struct {
	cfg   Config
	auth  *Auth
	lim   *Limiter
	sched *Scheduler
	allow []*net.IPNet
	logMu sync.Mutex
	log   []LogEntry
}

type LogEntry struct {
	Time   time.Time `json:"time"`
	Action string    `json:"action"`
	Origin string    `json:"origin"` // device name, "schedule:<id>", "cli"
	OK     bool      `json:"ok"`
	Detail string    `json:"detail,omitempty"`
}

func validAction(a string) bool { return a == "wake" || a == "sleep" || a == "poweroff" }

// doAction is the one place that wakes or sleeps the PC (API, schedule, CLI).
func (s *Server) doAction(action, origin string) error {
	var err error
	switch action {
	case "wake":
		err = sendWake(s.cfg)
	case "sleep":
		err = pressPower(bitSleep)
	case "poweroff":
		err = pressPower(bitPowerDown)
	default:
		err = errors.New("unknown_action")
	}
	e := LogEntry{Time: time.Now(), Action: action, Origin: origin, OK: err == nil}
	if err != nil {
		e.Detail = err.Error()
	}
	s.addLog(e)
	log.Printf("%s by %s: ok=%v %s", action, origin, err == nil, e.Detail)
	return err
}

func (s *Server) addLog(e LogEntry) {
	s.logMu.Lock()
	defer s.logMu.Unlock()
	s.log = append(s.log, e)
	if len(s.log) > 200 {
		s.log = s.log[len(s.log)-200:]
	}
}

func (s *Server) routes() http.Handler {
	mux := http.NewServeMux()
	sub, _ := fs.Sub(webFS, "web")
	mux.Handle("GET /", http.FileServerFS(sub))
	mux.HandleFunc("POST /api/login", s.login)
	mux.HandleFunc("GET /api/status", s.authed(s.status))
	mux.HandleFunc("POST /api/action/{action}", s.authed(s.action))
	mux.HandleFunc("GET /api/schedule", s.authed(s.getSchedule))
	mux.HandleFunc("PUT /api/schedule", s.authed(s.putSchedule))
	mux.HandleFunc("GET /api/devices", s.authed(s.devices))
	mux.HandleFunc("DELETE /api/devices/{id}", s.authed(s.revoke))
	mux.HandleFunc("POST /api/logout", s.authed(s.logout))
	mux.HandleFunc("GET /api/log", s.authed(s.getLog))
	return s.guard(mux)
}

// guard: network allowlist, body cap and security headers for every request.
func (s *Server) guard(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !s.allowed(clientIP(r)) {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		h := w.Header()
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("X-Frame-Options", "DENY")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
		if strings.HasPrefix(r.URL.Path, "/api/") {
			h.Set("Cache-Control", "no-store")
		}
		r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
		next.ServeHTTP(w, r)
	})
}

// clientIP is the TCP peer. X-Forwarded-For is ignored on purpose: nothing
// proxies this panel, and trusting the header would void the allowlist.
func clientIP(r *http.Request) net.IP {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return nil
	}
	return net.ParseIP(host)
}

func (s *Server) allowed(ip net.IP) bool {
	if ip == nil {
		return false
	}
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	}
	for _, n := range s.allow {
		if n.Contains(ip) {
			return true
		}
	}
	return false
}

func (s *Server) authed(h func(http.ResponseWriter, *http.Request, Token)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		raw, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		t, valid := s.auth.Check(strings.TrimSpace(raw))
		if !ok || !valid {
			writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
			return
		}
		h(w, r, t)
	}
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func readJSON(r *http.Request, v any) error {
	d := json.NewDecoder(r.Body)
	d.DisallowUnknownFields()
	return d.Decode(v)
}

func (s *Server) login(w http.ResponseWriter, r *http.Request) {
	ip := clientIP(r).String()
	if ok, wait := s.lim.Allow(ip); !ok {
		retry := int(wait.Seconds()) + 1
		w.Header().Set("Retry-After", strconv.Itoa(retry))
		writeJSON(w, http.StatusTooManyRequests, map[string]any{"error": "too_many_attempts", "retry_s": retry})
		return
	}
	var req struct {
		Password string `json:"password"`
		Device   string `json:"device"`
	}
	if err := readJSON(r, &req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "bad_request"})
		return
	}
	if !s.auth.Configured() {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"error": "no_password_set"})
		return
	}
	if !s.auth.CheckPassword(req.Password) {
		s.lim.Fail(ip)
		log.Printf("login failed from %s", ip)
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "wrong_password"})
		return
	}
	s.lim.Ok(ip)
	name := strings.TrimSpace(req.Device)
	if name == "" {
		name = "device"
	}
	if len(name) > 40 {
		name = name[:40]
	}
	raw, t, err := s.auth.Issue(name)
	if err != nil {
		writeJSON(w, http.StatusConflict, map[string]any{"error": err.Error()})
		return
	}
	log.Printf("login ok from %s, new device %q (%s)", ip, t.Name, t.ID)
	writeJSON(w, http.StatusOK, map[string]any{"token": raw, "id": t.ID})
}

func (s *Server) status(w http.ResponseWriter, r *http.Request, _ Token) {
	writeJSON(w, http.StatusOK, readStatus(s.cfg))
}

func (s *Server) action(w http.ResponseWriter, r *http.Request, t Token) {
	a := r.PathValue("action")
	if !validAction(a) {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": "unknown_action"})
		return
	}
	if err := s.doAction(a, t.Name); err != nil {
		code := http.StatusBadGateway
		if errors.Is(err, errNoMAC) || errors.Is(err, errNoHID) {
			code = http.StatusConflict
		}
		writeJSON(w, code, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) getSchedule(w http.ResponseWriter, r *http.Request, _ Token) {
	writeJSON(w, http.StatusOK, map[string]any{"entries": s.sched.List(), "tz": time.Now().Format("MST -07:00")})
}

func (s *Server) putSchedule(w http.ResponseWriter, r *http.Request, _ Token) {
	var req struct {
		Entries []Entry `json:"entries"`
	}
	if err := readJSON(r, &req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "bad_request"})
		return
	}
	if req.Entries == nil {
		req.Entries = []Entry{}
	}
	if err := s.sched.Replace(req.Entries); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"entries": s.sched.List()})
}

func (s *Server) devices(w http.ResponseWriter, r *http.Request, t Token) {
	writeJSON(w, http.StatusOK, map[string]any{"devices": s.auth.List(), "current": t.ID})
}

func (s *Server) revoke(w http.ResponseWriter, r *http.Request, _ Token) {
	if !s.auth.Revoke(r.PathValue("id")) {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": "not_found"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) logout(w http.ResponseWriter, r *http.Request, t Token) {
	s.auth.Revoke(t.ID)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) getLog(w http.ResponseWriter, r *http.Request, _ Token) {
	s.logMu.Lock()
	out := append([]LogEntry{}, s.log...)
	s.logMu.Unlock()
	writeJSON(w, http.StatusOK, map[string]any{"log": out})
}
