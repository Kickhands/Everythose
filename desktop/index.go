package main

import (
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io/fs"
	"log"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/fsnotify/fsnotify"
)

// pendingAge: a file modified this recently may still be copying, so it is left out
// of the index until it has settled. Half-copied files never reach the phone.
const pendingAge = 1500 * time.Millisecond

// Index keeps a list of every file in the shared folder, rebuilt whenever the folder changes.
// The phone downloads the whole list and searches it locally, so search is instant on both sides.
type Index struct {
	folder string
	name   func() string

	mu    sync.RWMutex
	count int
	etag  string
	raw   []byte // JSON
	gz    []byte // gzipped JSON

	rescan  chan struct{}
	watcher *fsnotify.Watcher
	watched map[string]bool
}

func NewIndex(folder string, name func() string) *Index {
	return &Index{folder: folder, name: name, rescan: make(chan struct{}, 1), watched: map[string]bool{}}
}

func (ix *Index) Start() error {
	w, err := fsnotify.NewWatcher()
	if err != nil {
		return err
	}
	ix.watcher = w
	go func() {
		for {
			select {
			case _, ok := <-w.Events:
				if !ok {
					return
				}
				ix.Request()
			case err, ok := <-w.Errors:
				if !ok {
					return
				}
				log.Printf("watcher: %v", err)
				ix.Request()
			}
		}
	}()
	go ix.loop()
	ix.Request()
	return nil
}

// Request asks for a rescan; bursts of requests collapse into one.
func (ix *Index) Request() {
	select {
	case ix.rescan <- struct{}{}:
	default:
	}
}

func (ix *Index) loop() {
	for range ix.rescan {
		// Let a burst of file events (e.g. copying many files) settle first.
		time.Sleep(300 * time.Millisecond)
		select {
		case <-ix.rescan:
		default:
		}
		ix.scan()
	}
}

func (ix *Index) scan() {
	start := time.Now()
	var buf bytes.Buffer
	nameJSON, _ := json.Marshal(ix.name())
	buf.WriteString(`{"name":`)
	buf.Write(nameJSON)
	buf.WriteString(`,"entries":[`)

	count := 0
	pending := false
	dirs := map[string]bool{ix.folder: true}
	cutoff := time.Now().Add(-pendingAge)

	_ = filepath.WalkDir(ix.folder, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return nil // unreadable entry: skip it, keep walking
		}
		if p == ix.folder {
			return nil
		}
		if strings.HasPrefix(d.Name(), partPrefix) {
			return nil // a phone is still sending this file
		}
		info, err := d.Info()
		if err != nil {
			return nil
		}
		isDir := d.IsDir()
		if d.Type()&fs.ModeSymlink != 0 {
			return nil // never follow links out of the shared folder
		}
		if !isDir && info.ModTime().After(cutoff) {
			pending = true
			return nil
		}
		if isDir {
			dirs[p] = true
		}
		rel, err := filepath.Rel(ix.folder, p)
		if err != nil {
			return nil
		}
		relJSON, _ := json.Marshal(filepath.ToSlash(rel))
		if count > 0 {
			buf.WriteByte(',')
		}
		buf.WriteByte('[')
		buf.Write(relJSON)
		buf.WriteByte(',')
		size := int64(0)
		if !isDir {
			size = info.Size()
		}
		buf.WriteString(strconv.FormatInt(size, 10))
		buf.WriteByte(',')
		buf.WriteString(strconv.FormatInt(info.ModTime().UnixMilli(), 10))
		if isDir {
			buf.WriteString(",1]")
		} else {
			buf.WriteString(",0]")
		}
		count++
		return nil
	})
	buf.WriteString("]}")

	ix.syncWatches(dirs)

	raw := buf.Bytes()
	sum := sha256.Sum256(raw)
	etag := `"` + hex.EncodeToString(sum[:8]) + `"`
	var gz bytes.Buffer
	zw, _ := gzip.NewWriterLevel(&gz, gzip.BestSpeed)
	_, _ = zw.Write(raw)
	_ = zw.Close()

	ix.mu.Lock()
	changed := etag != ix.etag
	ix.count, ix.etag, ix.raw, ix.gz = count, etag, raw, gz.Bytes()
	ix.mu.Unlock()

	if changed {
		log.Printf("index: %d items in %v", count, time.Since(start).Round(time.Millisecond))
	}
	if pending {
		time.AfterFunc(pendingAge, ix.Request)
	}
}

// syncWatches watches every folder (fsnotify is not recursive) and drops watches for removed ones.
func (ix *Index) syncWatches(dirs map[string]bool) {
	for d := range dirs {
		if !ix.watched[d] {
			if err := ix.watcher.Add(d); err == nil {
				ix.watched[d] = true
			}
		}
	}
	for d := range ix.watched {
		if !dirs[d] {
			_ = ix.watcher.Remove(d)
			delete(ix.watched, d)
		}
	}
}

func (ix *Index) Get() (etag string, raw, gz []byte, count int) {
	ix.mu.RLock()
	defer ix.mu.RUnlock()
	return ix.etag, ix.raw, ix.gz, ix.count
}
