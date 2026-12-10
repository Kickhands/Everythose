package main

import (
	"crypto/rand"
	"crypto/subtle"
	"fmt"
	"math/big"
	"sync"
	"time"
)

const (
	codeLifetime   = 10 * time.Minute
	maxCodeTries   = 5 // wrong guesses before the code is thrown away
	maxFailsPerMin = 20
)

// Pairing holds the current one-time pairing code. A code works once, expires after
// 10 minutes, and is replaced after 5 wrong guesses, so it cannot be brute-forced.
type Pairing struct {
	mu       sync.Mutex
	code     string
	expires  time.Time
	attempts int
	fails    []time.Time
}

func (p *Pairing) newLocked() {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		panic(err)
	}
	p.code = fmt.Sprintf("%06d", n.Int64())
	p.expires = time.Now().Add(codeLifetime)
	p.attempts = 0
}

// Current returns a valid code, making a new one if the last was used up or expired.
func (p *Pairing) Current() (string, time.Time) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.code == "" || time.Now().After(p.expires) {
		p.newLocked()
	}
	return p.code, p.expires
}

func (p *Pairing) Renew() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.newLocked()
}

// TooManyFailures limits wrong codes across all callers.
func (p *Pairing) TooManyFailures() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	cutoff := time.Now().Add(-time.Minute)
	keep := p.fails[:0]
	for _, t := range p.fails {
		if t.After(cutoff) {
			keep = append(keep, t)
		}
	}
	p.fails = keep
	return len(p.fails) >= maxFailsPerMin
}

// Try checks a code and consumes it on success.
func (p *Pairing) Try(code string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.code == "" || time.Now().After(p.expires) {
		p.fails = append(p.fails, time.Now())
		return false
	}
	if subtle.ConstantTimeCompare([]byte(code), []byte(p.code)) == 1 {
		p.code = "" // one use only
		return true
	}
	p.fails = append(p.fails, time.Now())
	p.attempts++
	if p.attempts >= maxCodeTries {
		p.code = ""
	}
	return false
}
