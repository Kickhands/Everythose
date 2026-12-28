package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

const linkLifetime = 6 * time.Hour

//go:embed dashboard.html
var dashboardHTML []byte

type App struct {
	cfg  *Config
	idx  *Index
	root *os.Root // all file access goes through this: paths cannot escape the shared folder
	pair *Pairing
}

func (a *App) routes() http.Handler {
	mux := http.NewServeMux()

	// Phone API.
	mux.HandleFunc("GET /api/info", a.handleInfo)
	mux.HandleFunc("POST /api/pair", a.handlePair)
	mux.HandleFunc("GET /api/index", a.phoneAuth(a.handleIndex))
	mux.HandleFunc("GET /api/link", a.phoneAuth(a.handleLink))
	mux.HandleFunc("GET /api/upload", a.phoneAuth(a.handleUploadCheck))
	mux.HandleFunc("POST /api/upload", a.phoneAuth(a.handleUpload))
	mux.HandleFunc("GET /dl", a.handleDownload) // authorized by its signature

	// Dashboard: this PC only.
	mux.HandleFunc("GET /{$}", a.adminOnly(a.handleDashboard))
	mux.HandleFunc("GET /admin/state", a.adminOnly(a.handleState))
	mux.HandleFunc("GET /admin/qr.png", a.adminOnly(a.handleQR))
	mux.HandleFunc("POST /admin/newcode", a.adminOnly(a.handleNewCode))
	mux.HandleFunc("POST /admin/pause", a.adminOnly(a.handlePause))
	mux.HandleFunc("POST /admin/uploads", a.adminOnly(a.handleUploads))
	mux.HandleFunc("POST /admin/revoke", a.adminOnly(a.handleRevoke))
	mux.HandleFunc("POST /admin/openfolder", a.adminOnly(a.handleOpenFolder))
	return mux
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func errJSON(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]string{"error": msg})
}

func hashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func constEq(a, b string) bool { return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1 }

// ---------- phone API ----------

func (a *App) phoneAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		if !ok || token == "" {
			errJSON(w, http.StatusUnauthorized, "not paired")
			return
		}
		if _, found := a.cfg.FindDevice(hashToken(token), constEq); !found {
			errJSON(w, http.StatusUnauthorized, "not paired")
			return
		}
		if a.cfg.IsPaused() {
			errJSON(w, http.StatusServiceUnavailable, "paused")
			return
		}
		next(w, r)
	}
}

func (a *App) handleInfo(w http.ResponseWriter, r *http.Request) {
	name, _, _, _, _ := a.cfg.Snapshot()
	writeJSON(w, http.StatusOK, map[string]string{"app": "everythose", "name": name, "version": version})
}

func (a *App) handlePair(w http.ResponseWriter, r *http.Request) {
	if a.cfg.IsPaused() {
		errJSON(w, http.StatusServiceUnavailable, "paused")
		return
	}
	if a.pair.TooManyFailures() {
		errJSON(w, http.StatusTooManyRequests, "too many attempts, wait a minute")
		return
	}
	var req struct {
		Code string `json:"code"`
		Name string `json:"name"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		errJSON(w, http.StatusBadRequest, "bad request")
		return
	}
	if !a.pair.Try(strings.TrimSpace(req.Code)) {
		errJSON(w, http.StatusForbidden, "wrong or expired code")
		return
	}
	name := strings.TrimSpace(req.Name)
	if name == "" {
		name = "Phone"
	}
	if len(name) > 60 {
		name = name[:60]
	}
	token := randomHex(32)
	dev := Device{ID: randomHex(6), Name: name, TokenHash: hashToken(token), Created: time.Now(), LastSeen: time.Now()}
	if err := a.cfg.AddDevice(dev); err != nil {
		errJSON(w, http.StatusInternalServerError, "could not save")
		return
	}
	serverName, _, _, _, _ := a.cfg.Snapshot()
	writeJSON(w, http.StatusOK, map[string]string{
		"token": token, "deviceId": dev.ID, "serverId": a.cfg.ServerID, "name": serverName,
	})
}

func (a *App) handleIndex(w http.ResponseWriter, r *http.Request) {
	etag, raw, gz, _ := a.idx.Get()
	if raw == nil {
		errJSON(w, http.StatusServiceUnavailable, "indexing")
		return
	}
	w.Header().Set("ETag", etag)
	w.Header().Set("Cache-Control", "no-cache")
	if r.Header.Get("If-None-Match") == etag {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	if strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") {
		w.Header().Set("Content-Encoding", "gzip")
		w.Header().Set("Content-Length", strconv.Itoa(len(gz)))
		_, _ = w.Write(gz)
		return
	}
	w.Header().Set("Content-Length", strconv.Itoa(len(raw)))
	_, _ = w.Write(raw)
}

// cleanRel turns a phone-supplied path into a clean, relative, slash-separated path.
// os.Root enforces the real boundary; this just rejects obvious junk early.
func cleanRel(p string) (string, bool) {
	p = strings.ReplaceAll(p, `\`, "/")
	c := strings.TrimPrefix(path.Clean("/"+p), "/")
	if c == "" || c == "." {
		return "", false
	}
	return c, true
}

func (a *App) sign(rel string, exp int64) string {
	m := hmac.New(sha256.New, []byte(a.cfg.LinkKey))
	m.Write([]byte(rel + "\n" + strconv.FormatInt(exp, 10)))
	return hex.EncodeToString(m.Sum(nil))
}

// handleLink returns a short-lived signed URL for one file. Media players and browsers can
// stream it (with seeking) without ever seeing the phone's token.
func (a *App) handleLink(w http.ResponseWriter, r *http.Request) {
	rel, ok := cleanRel(r.URL.Query().Get("path"))
	if !ok {
		errJSON(w, http.StatusBadRequest, "bad path")
		return
	}
	info, err := a.root.Stat(filepath.FromSlash(rel))
	if err != nil || info.IsDir() {
		errJSON(w, http.StatusNotFound, "not found")
		return
	}
	exp := time.Now().Add(linkLifetime).Unix()
	u := "/dl?p=" + url.QueryEscape(rel) + "&e=" + strconv.FormatInt(exp, 10) + "&s=" + a.sign(rel, exp)
	writeJSON(w, http.StatusOK, map[string]any{"url": u, "size": info.Size()})
}

func (a *App) handleDownload(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	rel, ok := cleanRel(q.Get("p"))
	exp, err := strconv.ParseInt(q.Get("e"), 10, 64)
	if !ok || err != nil || time.Now().Unix() > exp || !constEq(q.Get("s"), a.sign(rel, exp)) {
		http.Error(w, "link expired or invalid", http.StatusForbidden)
		return
	}
	if a.cfg.IsPaused() {
		http.Error(w, "sharing is paused", http.StatusServiceUnavailable)
		return
	}
	f, err := a.root.Open(filepath.FromSlash(rel))
	if err != nil {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || info.IsDir() {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	name := path.Base(rel)
	if ct := mime.TypeByExtension(strings.ToLower(path.Ext(name))); ct != "" {
		w.Header().Set("Content-Type", ct)
	}
	w.Header().Set("Content-Disposition", mime.FormatMediaType("inline", map[string]string{"filename": name}))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	// ServeContent handles Range requests, so video can be seeked without downloading it all.
	http.ServeContent(w, r, name, info.ModTime(), f)
}

// ---------- dashboard (this PC only) ----------

// adminOnly allows only requests from this PC to the dashboard's own address.
//   - remote must be loopback (phones on the network can never reach it);
//   - Host must be localhost (defeats DNS rebinding; the Android emulator, which
//     reaches the PC as 10.0.2.2, is also refused);
//   - POSTs must carry a custom header, which other websites cannot send without
//     a CORS preflight that this server never approves.
func (a *App) adminOnly(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		ip := net.ParseIP(host)
		if err != nil || ip == nil || !ip.IsLoopback() {
			http.NotFound(w, r)
			return
		}
		reqHost, _, err := net.SplitHostPort(r.Host)
		if err != nil {
			reqHost = r.Host
		}
		if reqHost != "127.0.0.1" && reqHost != "localhost" {
			http.NotFound(w, r)
			return
		}
		if r.Method == http.MethodPost && r.Header.Get("X-Everythose") != "1" {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		w.Header().Set("X-Frame-Options", "DENY")
		next(w, r)
	}
}

func (a *App) handleDashboard(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(dashboardHTML)
}

// lanAddresses lists this PC's IPv4 addresses that phones on the same Wi-Fi could use.
func lanAddresses() []string {
	var out []string
	ifaces, _ := net.Interfaces()
	for _, ifc := range ifaces {
		if ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, _ := ifc.Addrs()
		for _, ad := range addrs {
			ipn, ok := ad.(*net.IPNet)
			if !ok {
				continue
			}
			ip := ipn.IP.To4()
			if ip == nil || ip.IsLinkLocalUnicast() {
				continue
			}
			if ip.IsPrivate() {
				out = append([]string{ip.String()}, out...) // private (home network) first
			} else {
				out = append(out, ip.String())
			}
		}
	}
	return out
}

func (a *App) pairURL() string {
	name, _, port, _, _ := a.cfg.Snapshot()
	code, _ := a.pair.Current()
	host := "127.0.0.1"
	if addrs := lanAddresses(); len(addrs) > 0 {
		host = addrs[0]
	}
	v := url.Values{}
	v.Set("h", host)
	v.Set("p", strconv.Itoa(port))
	v.Set("c", code)
	v.Set("n", name)
	return "everythose://pair?" + v.Encode()
}

func (a *App) handleState(w http.ResponseWriter, r *http.Request) {
	name, folder, port, paused, devices := a.cfg.Snapshot()
	code, expires := a.pair.Current()
	_, _, _, count := a.idx.Get()
	type dev struct {
		ID       string `json:"id"`
		Name     string `json:"name"`
		Created  int64  `json:"created"`
		LastSeen int64  `json:"lastSeen"`
	}
	devs := make([]dev, 0, len(devices))
	for _, d := range devices {
		devs = append(devs, dev{d.ID, d.Name, d.Created.UnixMilli(), d.LastSeen.UnixMilli()})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name": name, "folder": folder, "port": port, "paused": paused, "uploads": a.cfg.UploadsAllowed(),
		"addresses": lanAddresses(), "code": code, "expiresIn": int(time.Until(expires).Seconds()),
		"files": count, "devices": devs, "version": version,
	})
}

func (a *App) handleQR(w http.ResponseWriter, r *http.Request) {
	png, err := qrcode.Encode(a.pairURL(), qrcode.Medium, 320)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(png)
}

func (a *App) handleNewCode(w http.ResponseWriter, r *http.Request) {
	a.pair.Renew()
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (a *App) handlePause(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Paused bool `json:"paused"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&req); err != nil {
		errJSON(w, http.StatusBadRequest, "bad request")
		return
	}
	if err := a.cfg.SetPaused(req.Paused); err != nil {
		errJSON(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (a *App) handleUploads(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Enabled bool `json:"enabled"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&req); err != nil {
		errJSON(w, http.StatusBadRequest, "bad request")
		return
	}
	if err := a.cfg.SetUploads(req.Enabled); err != nil {
		errJSON(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (a *App) handleRevoke(w http.ResponseWriter, r *http.Request) {
	var req struct {
		ID string `json:"id"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&req); err != nil || req.ID == "" {
		errJSON(w, http.StatusBadRequest, "bad request")
		return
	}
	if err := a.cfg.RemoveDevice(req.ID); err != nil {
		errJSON(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (a *App) handleOpenFolder(w http.ResponseWriter, r *http.Request) {
	_, folder, _, _, _ := a.cfg.Snapshot()
	if _, err := os.Stat(folder); errors.Is(err, fs.ErrNotExist) {
		errJSON(w, http.StatusNotFound, "folder missing")
		return
	}
	_ = exec.Command("explorer", folder).Start()
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}
