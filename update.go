package main

import (
	"net/http"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"sync"
	"time"
)

// Updates from the app. The service runs unprivileged and cannot replace its
// own binary, so it only leaves a request file. pimote-update.path sees it and
// starts pimote-update.service, which runs a fixed script as root: always the
// latest release of this repo, nothing the client could choose.
var (
	latestURL     = "https://github.com/kwiato/pimote/releases/latest"
	updaterUnit   = "/etc/systemd/system/pimote-update.path"
	updateResult  = "/run/pimote-update/status.json" // written by the script
	updateRequest = "update.request"                 // in the state dir
)

const (
	latestTTL     = time.Minute
	pickupTimeout = 30 * time.Second // the path unit reacts at once, or never
	updateTimeout = 10 * time.Minute
)

type UpdateInfo struct {
	Version   string `json:"version"`
	Latest    string `json:"latest"`    // "" = could not check
	Available bool   `json:"available"` // latest is known and is another version
	Supported bool   `json:"supported"` // the updater is installed on this Pi
	State     string `json:"state"`     // idle | running | done | failed
	Error     string `json:"error"`
}

type latestCache struct {
	mu  sync.Mutex
	tag string
	at  time.Time
}

var releaseTag = regexp.MustCompile(`^v\d+\.\d+\.\d+$`)

// get asks GitHub where /releases/latest redirects to: no API, no rate limit.
func (c *latestCache) get() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.tag != "" && time.Since(c.at) < latestTTL {
		return c.tag
	}
	client := http.Client{
		Timeout:       5 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	resp, err := client.Head(latestURL)
	if err != nil {
		return ""
	}
	resp.Body.Close()
	tag := path.Base(resp.Header.Get("Location"))
	if !releaseTag.MatchString(tag) {
		return ""
	}
	c.tag, c.at = tag, time.Now()
	return tag
}

func (s *Server) updateInfo() UpdateInfo {
	u := UpdateInfo{Version: version, Supported: fileExists(updaterUnit)}
	u.State, u.Error = updateState()
	u.Latest = s.latest.get()
	u.Available = u.Latest != "" && u.Latest != version
	return u
}

func updateState() (state, errCode string) {
	if st, err := os.Stat(filepath.Join(stateDir(), updateRequest)); err == nil {
		if time.Since(st.ModTime()) > pickupTimeout {
			return "failed", "not_picked_up"
		}
		return "running", ""
	}
	st, err := os.Stat(updateResult)
	if err != nil {
		return "idle", ""
	}
	var r struct{ State, Error string }
	if err := readJSONFile(updateResult, &r); err != nil {
		return "idle", ""
	}
	if r.State == "running" && time.Since(st.ModTime()) > updateTimeout {
		return "failed", "timeout"
	}
	return r.State, r.Error
}

func (s *Server) getUpdate(w http.ResponseWriter, r *http.Request, _ Token) {
	writeJSON(w, http.StatusOK, s.updateInfo())
}

func (s *Server) postUpdate(w http.ResponseWriter, r *http.Request, t Token) {
	refuse := func(code string) {
		writeJSON(w, http.StatusConflict, map[string]any{"error": code})
	}
	if !fileExists(updaterUnit) {
		refuse("no_updater")
		return
	}
	// The restart would forget a command that is still waiting to be sent.
	if s.currentJob() != nil {
		refuse("busy")
		return
	}
	if st, _ := updateState(); st == "running" {
		refuse("update_running")
		return
	}
	if err := writeState(updateRequest, map[string]any{"by": t.Name, "time": time.Now()}); err != nil {
		s.record("update", t.Name, err)
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "update_failed"})
		return
	}
	s.record("update", t.Name, nil)
	writeJSON(w, http.StatusAccepted, map[string]any{"ok": true})
}
