package main

import (
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"os"
	"sync"
	"time"
)

// One password, many device tokens. Logging in with the password issues a
// long random token for that device (phone app, browser, Glance tile); the
// device sends it as "Authorization: Bearer …". Only SHA-256 hashes of tokens
// are stored, so a leaked auth.json does not hand out working tokens.
// No cookies anywhere, so there is nothing for a cross-site request to ride on.

const (
	pbkdfIter = 600_000 // OWASP 2023 figure for PBKDF2-HMAC-SHA256
	maxTokens = 32
)

type Token struct {
	ID       string    `json:"id"`
	Name     string    `json:"name"`
	Hash     string    `json:"hash"`
	Created  time.Time `json:"created"`
	LastUsed time.Time `json:"last_used"`
}

type AuthFile struct {
	Salt   string  `json:"salt"`
	Hash   string  `json:"hash"`
	Iter   int     `json:"iter"`
	Tokens []Token `json:"tokens"`
}

type Auth struct {
	mu  sync.Mutex
	f   AuthFile
	mod time.Time // auth.json mtime we loaded; `pimote passwd` changes it
}

func hashPassword(pw string, salt []byte, iter int) ([]byte, error) {
	return pbkdf2.Key(sha256.New, pw, salt, iter, 32)
}

func randB64(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func tokenHash(t string) string {
	h := sha256.Sum256([]byte(t))
	return hex.EncodeToString(h[:])
}

func authPath() string { return stateDir() + "/auth.json" }

func loadAuth() (*Auth, error) {
	a := &Auth{}
	return a, a.reload()
}

func (a *Auth) reload() error {
	st, err := os.Stat(authPath())
	if errors.Is(err, os.ErrNotExist) {
		a.f, a.mod = AuthFile{}, time.Time{}
		return nil
	}
	if err != nil {
		return err
	}
	var f AuthFile
	if err := readState("auth.json", &f); err != nil {
		return err
	}
	a.f, a.mod = f, st.ModTime()
	return nil
}

// fresh re-reads auth.json when someone else (the CLI) wrote it.
func (a *Auth) fresh() {
	if st, err := os.Stat(authPath()); err == nil && !st.ModTime().Equal(a.mod) {
		_ = a.reload()
	} else if errors.Is(err, os.ErrNotExist) && a.f.Hash != "" {
		_ = a.reload()
	}
}

func (a *Auth) save() error {
	if err := writeState("auth.json", a.f); err != nil {
		return err
	}
	if st, err := os.Stat(authPath()); err == nil {
		a.mod = st.ModTime()
	}
	return nil
}

func (a *Auth) Configured() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.fresh()
	return a.f.Hash != ""
}

// SetPassword replaces the password and revokes every token.
func (a *Auth) SetPassword(pw string) error {
	if len(pw) < 8 {
		return errors.New("password must have at least 8 characters")
	}
	salt := make([]byte, 16)
	rand.Read(salt)
	h, err := hashPassword(pw, salt, pbkdfIter)
	if err != nil {
		return err
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	a.f = AuthFile{Salt: hex.EncodeToString(salt), Hash: hex.EncodeToString(h), Iter: pbkdfIter}
	return a.save()
}

func (a *Auth) CheckPassword(pw string) bool {
	a.mu.Lock()
	a.fresh()
	f := a.f
	a.mu.Unlock()
	if f.Hash == "" {
		return false
	}
	salt, err1 := hex.DecodeString(f.Salt)
	want, err2 := hex.DecodeString(f.Hash)
	if err1 != nil || err2 != nil {
		return false
	}
	got, err := hashPassword(pw, salt, f.Iter)
	return err == nil && subtle.ConstantTimeCompare(got, want) == 1
}

// Issue creates a token for a device and returns it (shown once).
func (a *Auth) Issue(name string) (string, Token, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.fresh()
	if len(a.f.Tokens) >= maxTokens {
		return "", Token{}, errors.New("too_many_devices")
	}
	raw := "pm_" + randB64(32)
	t := Token{ID: randB64(6), Name: name, Hash: tokenHash(raw), Created: time.Now().UTC()}
	t.LastUsed = t.Created
	a.f.Tokens = append(a.f.Tokens, t)
	return raw, t, a.save()
}

// Check returns the token record for a raw bearer token.
func (a *Auth) Check(raw string) (Token, bool) {
	if raw == "" {
		return Token{}, false
	}
	h := tokenHash(raw)
	a.mu.Lock()
	defer a.mu.Unlock()
	a.fresh()
	for i := range a.f.Tokens {
		if subtle.ConstantTimeCompare([]byte(a.f.Tokens[i].Hash), []byte(h)) == 1 {
			// last_used to the hour is enough and keeps SD card writes rare
			if time.Since(a.f.Tokens[i].LastUsed) > time.Hour {
				a.f.Tokens[i].LastUsed = time.Now().UTC()
				_ = a.save()
			}
			return a.f.Tokens[i], true
		}
	}
	return Token{}, false
}

func (a *Auth) List() []Token {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.fresh()
	out := make([]Token, len(a.f.Tokens))
	copy(out, a.f.Tokens)
	for i := range out {
		out[i].Hash = ""
	}
	return out
}

func (a *Auth) Revoke(id string) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.fresh()
	for i, t := range a.f.Tokens {
		if t.ID == id {
			a.f.Tokens = append(a.f.Tokens[:i], a.f.Tokens[i+1:]...)
			_ = a.save()
			return true
		}
	}
	return false
}

// Limiter slows down password guessing: after 5 failures from one client the
// next try waits 30 s, doubling up to 1 h. PBKDF2 itself costs ~1 s on a Zero.
type Limiter struct {
	mu sync.Mutex
	m  map[string]*strike
}

type strike struct {
	fails int
	until time.Time
}

func newLimiter() *Limiter { return &Limiter{m: map[string]*strike{}} }

// Allow says whether the client may try now, and if not, for how long it waits.
func (l *Limiter) Allow(ip string) (bool, time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	s := l.m[ip]
	if s == nil || time.Now().After(s.until) {
		return true, 0
	}
	return false, time.Until(s.until)
}

func (l *Limiter) Fail(ip string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	s := l.m[ip]
	if s == nil {
		if len(l.m) > 1024 { // keep the map bounded
			l.m = map[string]*strike{}
		}
		s = &strike{}
		l.m[ip] = s
	}
	s.fails++
	if s.fails >= 5 {
		d := 30 * time.Second << min(s.fails-5, 7)
		s.until = time.Now().Add(min(d, time.Hour))
	}
}

func (l *Limiter) Ok(ip string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.m, ip)
}
