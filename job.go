package main

import (
	"context"
	"errors"
	"log"
	"time"
)

// One command at a time. A wake or a sleep takes the PC seconds to a minute to
// carry out; commands sent in the meantime are refused (errBusy), never queued,
// so tapping a slow button five times cannot put the PC to sleep and wake it
// again and again.
//
// A job is "waiting" while its optional delay runs (cancelling it then means
// nothing is sent) and "sent" until the PC gets there (a wake: it answers ping;
// a sleep or power off: it no longer does), someone cancels the waiting or the
// time runs out. The time limit is there for the schedule: a wake that failed in
// the evening must not block the night's entries. It is reported as a failure.
const (
	phaseWaiting = "waiting"
	phaseSent    = "sent"
	maxDelay     = 60 * time.Second
	failureShown = 5 * time.Minute
)

var (
	errBusy      = errors.New("busy")
	errCancelled = errors.New("cancelled")
	errNoEffect  = errors.New("pc_did_not_react")

	// Variables so tests do not have to wait.
	settlePoll    = 2 * time.Second
	settleTimeout = map[string]time.Duration{
		"wake":     90 * time.Second, // a cold boot, up to the network
		"sleep":    30 * time.Second,
		// The PC answers ping until its apps are closed, and systemd gives a
		// user session that does not close two minutes before it kills it.
		"poweroff": 3 * time.Minute,
	}
)

type job struct {
	id, action, origin, phase string
	until                     time.Time // waiting: when it is sent; sent: when to stop waiting
	ctx                       context.Context
	stop                      context.CancelFunc
}

// JobInfo is a job as the API shows it.
type JobInfo struct {
	ID     string `json:"id"`
	Action string `json:"action"`
	Origin string `json:"origin"`
	Phase  string `json:"phase"`   // waiting | sent
	LeftMS int64  `json:"left_ms"` // until it is sent (waiting) or given up on (sent)
}

// JobFailure tells how a job ended when nobody was waiting for the answer.
type JobFailure struct {
	Action string `json:"action"`
	Error  string `json:"error"`
	at     time.Time
}

func (j *job) info() *JobInfo {
	left := time.Until(j.until).Milliseconds()
	return &JobInfo{ID: j.id, Action: j.action, Origin: j.origin, Phase: j.phase, LeftMS: max(left, 0)}
}

func (s *Server) currentJob() *JobInfo {
	s.jobMu.Lock()
	defer s.jobMu.Unlock()
	if s.job == nil {
		return nil
	}
	return s.job.info()
}

// startJob takes the only slot and runs the action, now or after delay. With
// errBusy it returns the job that holds the slot.
func (s *Server) startJob(action, origin string, delay time.Duration) (*JobInfo, error) {
	s.jobMu.Lock()
	if s.job != nil {
		cur := s.job.info()
		s.jobMu.Unlock()
		log.Printf("%s by %s: refused, %s by %s is in progress", action, origin, cur.Action, cur.Origin)
		return cur, errBusy
	}
	j := &job{id: randB64(6), action: action, origin: origin, phase: phaseSent, until: time.Now().Add(settleTimeout[action])}
	if delay > 0 {
		j.phase, j.until = phaseWaiting, time.Now().Add(delay)
	}
	j.ctx, j.stop = context.WithCancel(context.Background())
	s.job, s.failure = j, nil
	s.jobMu.Unlock()

	if delay > 0 {
		// Say now what is known to fail, not after the delay.
		if err := s.ready(action); err != nil {
			s.endJob(j)
			s.record(action, origin, err)
			return nil, err
		}
		go s.sendLater(j)
	} else {
		if err := s.doAction(action, origin); err != nil {
			s.endJob(j)
			return nil, err
		}
		go s.settle(j)
	}
	s.jobMu.Lock()
	defer s.jobMu.Unlock()
	return j.info(), nil
}

func (s *Server) sendLater(j *job) {
	select {
	case <-j.ctx.Done():
		return
	case <-time.After(time.Until(j.until)):
	}
	// Under the lock, so a cancel lands either before the send or after it.
	s.jobMu.Lock()
	if s.job != j {
		s.jobMu.Unlock()
		return
	}
	j.phase, j.until = phaseSent, time.Now().Add(settleTimeout[j.action])
	s.jobMu.Unlock()
	if err := s.doAction(j.action, j.origin); err != nil {
		s.fail(j, err)
		return
	}
	s.settle(j)
}

// fail ends a job in the background, for the next status to tell.
func (s *Server) fail(j *job, err error) {
	s.jobMu.Lock()
	if s.job == j {
		s.failure = &JobFailure{Action: j.action, Error: err.Error(), at: time.Now()}
	}
	s.jobMu.Unlock()
	s.endJob(j)
}

// lastFailure is the failed last job, while it still matters: not for long, and
// not once the PC is where the job was to take it.
func (s *Server) lastFailure(state string) *JobFailure {
	s.jobMu.Lock()
	defer s.jobMu.Unlock()
	if f := s.failure; f != nil && time.Since(f.at) < failureShown && !reached(f.Action, state) {
		return f
	}
	return nil
}

// settle keeps the slot until the PC did what it was told. The state has to
// hold for two polls: one lost ping is not a PC asleep, and a PC on its way
// down is not ready for the next command yet.
func (s *Server) settle(j *job) {
	defer s.endJob(j)
	tick := time.NewTicker(settlePoll)
	defer tick.Stop()
	timeout := time.After(settleTimeout[j.action])
	state := "unknown"
	for seen := 0; seen < 2; {
		select {
		case <-j.ctx.Done():
			return
		case <-timeout:
			if state == "unknown" { // no way to see the PC, so no failure either
				return
			}
			s.record(j.action, j.origin, errNoEffect)
			s.fail(j, errNoEffect)
			return
		case <-tick.C:
		}
		state = readStatus(s.cfg).State
		if reached(j.action, state) {
			seen++
		} else {
			seen = 0
		}
	}
}

func reached(action, state string) bool {
	if action == "wake" {
		return state == "on"
	}
	return state == "sleep" || state == "off"
}

// endJob frees the slot, unless another job already has it.
func (s *Server) endJob(j *job) {
	j.stop()
	s.jobMu.Lock()
	defer s.jobMu.Unlock()
	if s.job == j {
		s.job = nil
	}
}

// cancelJob frees the slot for the next command and returns the job it stopped
// (nil: there was none). A job still waiting is not sent. One already sent
// cannot be taken back; only the waiting ends.
func (s *Server) cancelJob(origin string) *JobInfo {
	s.jobMu.Lock()
	j := s.job
	if j == nil {
		s.jobMu.Unlock()
		return nil
	}
	s.job = nil
	info := j.info()
	s.jobMu.Unlock()
	j.stop()
	if info.Phase == phaseWaiting {
		s.record(j.action, origin, errCancelled)
	} else {
		log.Printf("%s by %s: %s stopped waiting for the PC", j.action, j.origin, origin)
	}
	return info
}
