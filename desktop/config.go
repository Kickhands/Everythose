package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// Device is a phone that has paired with this PC. Only a hash of its token is stored.
type Device struct {
	ID        string    `json:"id"`
	Name      string    `json:"name"`
	TokenHash string    `json:"tokenHash"`
	Created   time.Time `json:"created"`
	LastSeen  time.Time `json:"lastSeen"`
}

// Config is persisted as JSON. All access goes through its methods, which hold mu.
type Config struct {
	mu   sync.Mutex
	path string

	ServerID string   `json:"serverId"`
	Name     string   `json:"name"`
	Folder   string   `json:"folder"`
	Port     int      `json:"port"`
	Paused   bool     `json:"paused"`
	Uploads  bool     `json:"uploads"` // phones may send files to the inbox; off until turned on
	LinkKey  string   `json:"linkKey"` // HMAC key for signed download links
	Devices  []Device `json:"devices"`
}

func randomHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b)
}

func LoadConfig(path string) (*Config, error) {
	c := &Config{path: path}
	data, err := os.ReadFile(path)
	switch {
	case errors.Is(err, fs.ErrNotExist):
		// First run.
	case err != nil:
		return nil, err
	default:
		if err := json.Unmarshal(data, c); err != nil {
			return nil, err
		}
	}
	if c.ServerID == "" {
		c.ServerID = randomHex(8)
	}
	if c.LinkKey == "" {
		c.LinkKey = randomHex(32)
	}
	if c.Name == "" {
		c.Name, _ = os.Hostname()
		if c.Name == "" {
			c.Name = "My PC"
		}
	}
	return c, nil
}

// Save writes atomically: a crash mid-write never leaves a half-written config.
func (c *Config) Save() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.saveLocked()
}

func (c *Config) saveLocked() error {
	data, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(c.path), 0o700); err != nil {
		return err
	}
	tmp := c.path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, c.path)
}

func (c *Config) IsPaused() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.Paused
}

func (c *Config) SetPaused(p bool) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.Paused = p
	return c.saveLocked()
}

func (c *Config) UploadsAllowed() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.Uploads
}

func (c *Config) SetUploads(on bool) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.Uploads = on
	return c.saveLocked()
}

func (c *Config) AddDevice(d Device) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.Devices = append(c.Devices, d)
	return c.saveLocked()
}

func (c *Config) RemoveDevice(id string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := c.Devices[:0]
	for _, d := range c.Devices {
		if d.ID != id {
			out = append(out, d)
		}
	}
	c.Devices = out
	return c.saveLocked()
}

// FindDevice returns the device whose token hashes to tokenHash, and marks it as seen.
// lastSeen is saved to disk at most once a minute per device.
func (c *Config) FindDevice(tokenHash string, eq func(a, b string) bool) (Device, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for i := range c.Devices {
		if eq(c.Devices[i].TokenHash, tokenHash) {
			now := time.Now()
			stale := now.Sub(c.Devices[i].LastSeen) > time.Minute
			c.Devices[i].LastSeen = now
			if stale {
				_ = c.saveLocked()
			}
			return c.Devices[i], true
		}
	}
	return Device{}, false
}

func (c *Config) Snapshot() (name, folder string, port int, paused bool, devices []Device) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.Name, c.Folder, c.Port, c.Paused, append([]Device(nil), c.Devices...)
}
