package main

import (
	"errors"
	"io"
	"io/fs"
	"log"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	// inboxDir is where files sent from phones land, inside the shared folder.
	inboxDir = "Inbox"
	// partPrefix marks an upload still in progress. The index never lists these.
	partPrefix = ".everythose-upload-"
	// uploadStall drops a phone that stops sending (it left the Wi-Fi, for example).
	uploadStall = 60 * time.Second
	maxNameLen  = 200 // bytes; Windows allows 255 characters
)

var errStopped = errors.New("receiving was stopped on the PC")

// nameMu keeps two uploads from picking the same free file name.
var nameMu sync.Mutex

// handleUploadCheck tells a phone whether it may send files, before it sends a large body.
func (a *App) handleUploadCheck(w http.ResponseWriter, r *http.Request) {
	if !a.cfg.UploadsAllowed() {
		errJSON(w, http.StatusForbidden, "receiving files is off")
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

// handleUpload saves the request body as a new file in the inbox. It only ever adds files:
// an existing name gets " (1)" and so on, and a broken upload leaves nothing behind.
func (a *App) handleUpload(w http.ResponseWriter, r *http.Request) {
	if !a.cfg.UploadsAllowed() {
		errJSON(w, http.StatusForbidden, "receiving files is off")
		return
	}
	name, ok := safeName(r.URL.Query().Get("name"))
	if !ok {
		errJSON(w, http.StatusBadRequest, "bad file name")
		return
	}
	if err := a.root.MkdirAll(inboxDir, 0o755); err != nil {
		log.Printf("inbox: %v", err)
		errJSON(w, http.StatusInternalServerError, "could not create the Inbox folder")
		return
	}
	tmp := filepath.Join(inboxDir, partPrefix+randomHex(8))
	f, err := a.root.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		log.Printf("upload: %v", err)
		errJSON(w, http.StatusInternalServerError, "could not save the file")
		return
	}
	defer a.root.Remove(tmp) // does nothing once the file has been renamed

	body := &uploadReader{r: r.Body, rc: http.NewResponseController(w), allowed: func() bool {
		return a.cfg.UploadsAllowed() && !a.cfg.IsPaused()
	}}
	size, err := io.Copy(f, body)
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		log.Printf("upload of %q failed: %v", name, err)
		if errors.Is(err, errStopped) {
			errJSON(w, http.StatusForbidden, "receiving files is off")
		} else {
			errJSON(w, http.StatusInternalServerError, "the file did not arrive completely")
		}
		return
	}
	// Keep the file's own date, so photos still sort by when they were taken.
	if ms, err := strconv.ParseInt(r.URL.Query().Get("mtime"), 10, 64); err == nil && ms > 0 {
		t := time.UnixMilli(ms)
		_ = a.root.Chtimes(tmp, t, t)
	}
	saved, err := a.finishUpload(tmp, name)
	if err != nil {
		log.Printf("upload of %q failed: %v", name, err)
		errJSON(w, http.StatusInternalServerError, "could not save the file")
		return
	}
	log.Printf("received %s (%d bytes)", saved, size)
	a.idx.Request()
	writeJSON(w, http.StatusOK, map[string]any{"name": saved, "size": size})
}

// finishUpload gives the finished file the first free name. The name is claimed with an
// exclusive create, so a file that already exists can never be replaced.
func (a *App) finishUpload(tmp, name string) (string, error) {
	nameMu.Lock()
	defer nameMu.Unlock()
	ext := path.Ext(name)
	stem := strings.TrimSuffix(name, ext)
	if stem == "" {
		stem, ext = name, ""
	}
	for i := 0; i < 10_000; i++ {
		candidate := name
		if i > 0 {
			candidate = stem + " (" + strconv.Itoa(i) + ")" + ext
		}
		dest := filepath.Join(inboxDir, candidate)
		claim, err := a.root.OpenFile(dest, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
		if errors.Is(err, fs.ErrExist) {
			continue
		}
		if err != nil {
			// A folder with this name is reported differently by some systems.
			if _, serr := a.root.Lstat(dest); serr == nil {
				continue
			}
			return "", err
		}
		claim.Close()
		if err := a.root.Rename(tmp, dest); err != nil {
			_ = a.root.Remove(dest)
			return "", err
		}
		return candidate, nil
	}
	return "", errors.New("no free name")
}

// cleanUploads removes leftovers of uploads that were cut off when the app was closed.
func (a *App) cleanUploads() {
	entries, err := fs.ReadDir(a.root.FS(), inboxDir)
	if err != nil {
		return
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), partPrefix) {
			_ = a.root.Remove(filepath.Join(inboxDir, e.Name()))
		}
	}
}

// uploadReader stops an upload when receiving is switched off, sharing is paused, or the phone stalls.
type uploadReader struct {
	r       io.Reader
	rc      *http.ResponseController
	allowed func() bool
}

func (u *uploadReader) Read(p []byte) (int, error) {
	if !u.allowed() {
		return 0, errStopped
	}
	_ = u.rc.SetReadDeadline(time.Now().Add(uploadStall))
	return u.r.Read(p)
}

// safeName turns a phone-supplied name into a plain file name that Windows accepts:
// no folders, no reserved characters or device names, no trailing dots or spaces.
func safeName(raw string) (string, bool) {
	s := strings.ReplaceAll(strings.ToValidUTF8(raw, "_"), `\`, "/")
	s = s[strings.LastIndexByte(s, '/')+1:]
	s = strings.Map(func(r rune) rune {
		if r < 32 || r == 127 {
			return -1
		}
		if strings.ContainsRune(`<>:"|?*`, r) {
			return '_'
		}
		return r
	}, s)
	s = strings.TrimSpace(strings.TrimRight(s, ". "))
	if s == "" {
		return "", false
	}
	if strings.HasPrefix(s, partPrefix) {
		s = "_" + s
	}
	stem, _, _ := strings.Cut(s, ".")
	switch strings.ToUpper(strings.TrimSpace(stem)) {
	case "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
		"COM0", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "COM¹", "COM²", "COM³",
		"LPT0", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9", "LPT¹", "LPT²", "LPT³":
		s = "_" + s
	}
	if len(s) > maxNameLen {
		ext := path.Ext(s)
		if len(ext) > 20 {
			ext = ""
		}
		cut := maxNameLen - len(ext)
		for cut > 0 && !utf8.RuneStart(s[cut]) {
			cut--
		}
		s = strings.TrimRight(s[:cut], ". ") + ext
	}
	return s, true
}
