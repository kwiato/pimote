package main

import (
	"errors"
	"fmt"
	"log"
	"os"
	"regexp"
	"sync"
	"time"
)

// Schedule entries fire once at HH:MM local time on the listed weekdays
// (0 = Sunday … 6 = Saturday; empty = every day). Kept in schedule.json.
// A missed slot (Pi off or rebooting at that minute) is not replayed: waking
// a PC at 9:00 for a 2:00 job would be a surprise, not a catch-up.
type Entry struct {
	ID      string `json:"id"`
	Action  string `json:"action"` // wake | sleep | poweroff
	Time    string `json:"time"`   // HH:MM
	Days    []int  `json:"days"`
	Enabled bool   `json:"enabled"`
	Label   string `json:"label"`
}

var hhmm = regexp.MustCompile(`^([01]\d|2[0-3]):[0-5]\d$`)

func (e *Entry) validate() error {
	if !validAction(e.Action) {
		return fmt.Errorf("action: %q", e.Action)
	}
	if !hhmm.MatchString(e.Time) {
		return fmt.Errorf("time: %q (HH:MM)", e.Time)
	}
	for _, d := range e.Days {
		if d < 0 || d > 6 {
			return fmt.Errorf("days: %d", d)
		}
	}
	if len(e.Label) > 60 {
		return errors.New("label: too long")
	}
	if e.ID == "" {
		e.ID = randB64(6)
	}
	return nil
}

func (e Entry) due(t time.Time) bool {
	if !e.Enabled || t.Format("15:04") != e.Time {
		return false
	}
	if len(e.Days) == 0 {
		return true
	}
	for _, d := range e.Days {
		if int(t.Weekday()) == d {
			return true
		}
	}
	return false
}

type Scheduler struct {
	mu      sync.Mutex
	entries []Entry
	fired   map[string]string // id -> "2006-01-02 15:04" it last fired
	run     func(action, origin string) error
}

func newScheduler(run func(action, origin string) error) *Scheduler {
	s := &Scheduler{fired: map[string]string{}, run: run}
	if err := readState("schedule.json", &s.entries); err != nil && !errors.Is(err, os.ErrNotExist) {
		log.Printf("schedule.json: %v (starting empty)", err)
	}
	return s
}

func (s *Scheduler) List() []Entry {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]Entry{}, s.entries...)
}

func (s *Scheduler) Replace(es []Entry) error {
	if len(es) > 50 {
		return errors.New("too many entries")
	}
	seen := map[string]bool{}
	for i := range es {
		if err := es[i].validate(); err != nil {
			return fmt.Errorf("entry %d: %w", i+1, err)
		}
		if seen[es[i].ID] {
			return fmt.Errorf("entry %d: duplicate id", i+1)
		}
		seen[es[i].ID] = true
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := writeState("schedule.json", es); err != nil {
		return err
	}
	s.entries = es
	// Editing an entry for the current minute must not fire it a second time.
	now := time.Now().Format("2006-01-02 15:04")
	for _, e := range es {
		if e.due(time.Now()) {
			s.fired[e.ID] = now
		}
	}
	return nil
}

func (s *Scheduler) Loop() {
	tick := time.NewTicker(15 * time.Second)
	defer tick.Stop()
	for t := range tick.C {
		s.tick(t)
	}
}

func (s *Scheduler) tick(t time.Time) {
	stamp := t.Format("2006-01-02 15:04")
	var todo []Entry
	s.mu.Lock()
	for _, e := range s.entries {
		if e.due(t) && s.fired[e.ID] != stamp {
			s.fired[e.ID] = stamp
			todo = append(todo, e)
		}
	}
	s.mu.Unlock()
	for _, e := range todo {
		go func() {
			if errors.Is(s.run(e.Action, "schedule:"+e.ID), errBusy) {
				// Another command is in progress: try again on the next tick,
				// as long as it is still the same minute.
				s.mu.Lock()
				delete(s.fired, e.ID)
				s.mu.Unlock()
			}
		}()
	}
}
