package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestUpdate(t *testing.T) {
	gh := httptest.NewServer(http.RedirectHandler("/kwiato/pimote/releases/tag/v9.8.7", http.StatusFound))
	defer gh.Close()
	dir := t.TempDir()
	oldURL, oldUnit, oldResult := latestURL, updaterUnit, updateResult
	latestURL, updaterUnit, updateResult = gh.URL, filepath.Join(dir, "unit"), filepath.Join(dir, "status.json")
	t.Cleanup(func() { latestURL, updaterUnit, updateResult = oldURL, oldUnit, oldResult })
	_, s, call := jobServer(t)
	want := func(step string, kv map[string]any) {
		t.Helper()
		_, m := call("GET", "/api/update")
		for k, v := range kv {
			if m[k] != v {
				t.Fatalf("%s: %s = %v, want %v (%v)", step, k, m[k], v, m)
			}
		}
	}
	req := filepath.Join(stateDir(), updateRequest)

	want("no updater", map[string]any{"latest": "v9.8.7", "available": true, "supported": false, "state": "idle", "version": "dev"})
	if code, m := call("POST", "/api/update"); code != 409 || m["error"] != "no_updater" || fileExists(req) {
		t.Fatalf("no updater: %d %v", code, m)
	}
	_ = os.WriteFile(updaterUnit, nil, 0o600)

	call("POST", "/api/action/sleep?delay=30")
	if code, m := call("POST", "/api/update"); code != 409 || m["error"] != "busy" {
		t.Fatalf("during a command: %d %v", code, m)
	}
	s.cancelJob("test")

	if code, _ := call("POST", "/api/update"); code != 202 || !fileExists(req) {
		t.Fatalf("request: %d", code)
	}
	want("requested", map[string]any{"state": "running", "supported": true})
	if code, m := call("POST", "/api/update"); code != 409 || m["error"] != "update_running" {
		t.Fatalf("second request: %d %v", code, m)
	}
	late := time.Now().Add(-time.Minute)
	_ = os.Chtimes(req, late, late)
	want("path unit not running", map[string]any{"state": "failed", "error": "not_picked_up"})

	_ = os.Remove(req)
	_ = os.WriteFile(updateResult, []byte(`{"state":"failed","error":"rolled_back","from":"v1.0.0","to":"v9.8.7"}`), 0o600)
	want("result", map[string]any{"state": "failed", "error": "rolled_back"})
	if code, _ := call("POST", "/api/update"); code != 202 {
		t.Fatalf("retry after a failure: %d", code)
	}
}

func TestLatestRejectsOddTags(t *testing.T) {
	for _, loc := range []string{"/x/releases/tag/app-v0.1.2", "/x/releases/tag/v1.2.3;reboot", "/login"} {
		gh := httptest.NewServer(http.RedirectHandler(loc, http.StatusFound))
		old := latestURL
		latestURL = gh.URL
		var c latestCache
		if tag := c.get(); tag != "" {
			t.Errorf("%s: accepted %q", loc, tag)
		}
		latestURL = old
		gh.Close()
	}
	if strings.Contains(latestURL, "127.0.0.1") {
		t.Fatal("not restored")
	}
}
