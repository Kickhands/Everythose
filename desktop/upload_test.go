package main

import (
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func testApp(t *testing.T) (*App, *httptest.Server, string) {
	t.Helper()
	dir := t.TempDir()
	cfg, err := LoadConfig(filepath.Join(t.TempDir(), "config.json"))
	if err != nil {
		t.Fatal(err)
	}
	if err := cfg.AddDevice(Device{ID: "a", Name: "phone", TokenHash: hashToken("tok")}); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { root.Close() })
	app := &App{cfg: cfg, idx: NewIndex(dir, func() string { return "pc" }), root: root, pair: &Pairing{}}
	srv := httptest.NewServer(app.routes())
	t.Cleanup(srv.Close)
	return app, srv, dir
}

func send(t *testing.T, srv *httptest.Server, token, name, body string) int {
	t.Helper()
	req, _ := http.NewRequest("POST", srv.URL+"/api/upload?mtime=1600000000000&name="+url.QueryEscape(name), strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+token)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Error(err)
		return 0
	}
	defer res.Body.Close()
	_, _ = io.Copy(io.Discard, res.Body)
	return res.StatusCode
}

func files(t *testing.T, dir string) []string {
	t.Helper()
	var out []string
	_ = filepath.WalkDir(dir, func(p string, d os.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			rel, _ := filepath.Rel(dir, p)
			out = append(out, filepath.ToSlash(rel))
		}
		return nil
	})
	return out
}

func TestUploadOffByDefault(t *testing.T) {
	_, srv, dir := testApp(t)
	if got := send(t, srv, "tok", "a.txt", "x"); got != 403 {
		t.Fatalf("status %d, want 403", got)
	}
	if f := files(t, dir); len(f) != 0 {
		t.Fatalf("files written: %v", f)
	}
}

func TestUploadNeedsPairingAndNotPaused(t *testing.T) {
	app, srv, dir := testApp(t)
	_ = app.cfg.SetUploads(true)
	if got := send(t, srv, "wrong", "a.txt", "x"); got != 401 {
		t.Fatalf("status %d, want 401", got)
	}
	_ = app.cfg.SetPaused(true)
	if got := send(t, srv, "tok", "a.txt", "x"); got != 503 {
		t.Fatalf("status %d, want 503", got)
	}
	if f := files(t, dir); len(f) != 0 {
		t.Fatalf("files written: %v", f)
	}
}

func TestUploadSavesAndNeverOverwrites(t *testing.T) {
	app, srv, dir := testApp(t)
	_ = app.cfg.SetUploads(true)
	for _, body := range []string{"one", "two", "three"} {
		if got := send(t, srv, "tok", "note.txt", body); got != 200 {
			t.Fatalf("status %d", got)
		}
	}
	for name, want := range map[string]string{"note.txt": "one", "note (1).txt": "two", "note (2).txt": "three"} {
		p := filepath.Join(dir, inboxDir, name)
		b, err := os.ReadFile(p)
		if err != nil || string(b) != want {
			t.Fatalf("%s = %q, %v", name, b, err)
		}
		if info, _ := os.Stat(p); info.ModTime().UnixMilli() != 1600000000000 {
			t.Fatalf("%s date not kept: %v", name, info.ModTime())
		}
	}
	if n := len(files(t, dir)); n != 3 {
		t.Fatalf("%d files, want 3", n)
	}
}

func TestUploadParallelSameName(t *testing.T) {
	app, srv, dir := testApp(t)
	_ = app.cfg.SetUploads(true)
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() { defer wg.Done(); send(t, srv, "tok", "same.bin", "x") }()
	}
	wg.Wait()
	if n := len(files(t, dir)); n != 20 {
		t.Fatalf("%d files, want 20", n)
	}
}

func TestUploadStaysInInbox(t *testing.T) {
	app, srv, dir := testApp(t)
	_ = app.cfg.SetUploads(true)
	for _, n := range []string{"../../evil.txt", `..\..\evil.txt`, "/etc/evil.txt", `C:\Windows\evil.txt`} {
		if got := send(t, srv, "tok", n, "x"); got != 200 {
			t.Fatalf("%q: status %d", n, got)
		}
	}
	for _, f := range files(t, dir) {
		if !strings.HasPrefix(f, inboxDir+"/evil") {
			t.Fatalf("escaped inbox: %s", f)
		}
	}
	if _, err := os.Stat(filepath.Join(filepath.Dir(dir), "evil.txt")); err == nil {
		t.Fatal("escaped shared folder")
	}
	for _, n := range []string{"", "..", ".", "a/"} {
		if got := send(t, srv, "tok", n, "x"); got != 400 {
			t.Fatalf("%q: status %d, want 400", n, got)
		}
	}
}

func TestCutOffUploadLeavesNothing(t *testing.T) {
	app, srv, dir := testApp(t)
	_ = app.cfg.SetUploads(true)
	c, err := net.Dial("tcp", srv.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	_, _ = io.WriteString(c, "POST /api/upload?name=half.bin HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer tok\r\nContent-Length: 1000\r\n\r\nonly a little")
	time.Sleep(200 * time.Millisecond)
	c.Close()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if len(files(t, dir)) == 0 {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatalf("left behind: %v", files(t, dir))
}

func TestTurningOffStopsUpload(t *testing.T) {
	app, srv, dir := testApp(t)
	_ = app.cfg.SetUploads(true)
	pr, pw := io.Pipe()
	go func() {
		_, _ = pw.Write([]byte("start"))
		time.Sleep(200 * time.Millisecond)
		_ = app.cfg.SetUploads(false)
		_, _ = pw.Write([]byte("more"))
		_, _ = pw.Write([]byte("end"))
		pw.Close()
	}()
	req, _ := http.NewRequest("POST", srv.URL+"/api/upload?name=x.bin", pr)
	req.Header.Set("Authorization", "Bearer tok")
	if res, err := http.DefaultClient.Do(req); err == nil {
		res.Body.Close()
		if res.StatusCode != 403 {
			t.Fatalf("status %d, want 403", res.StatusCode)
		}
	}
	time.Sleep(200 * time.Millisecond)
	if f := files(t, dir); len(f) != 0 {
		t.Fatalf("left behind: %v", f)
	}
}

func TestSafeName(t *testing.T) {
	for in, want := range map[string]string{
		"photo.jpg": "photo.jpg", "a:b?.txt": "a_b_.txt", "NUL.txt": "_NUL.txt", "con": "_con",
		"end. . ": "end", "line\nbreak.txt": "linebreak.txt", "résumé 日本.pdf": "résumé 日本.pdf", ".hidden": ".hidden",
		partPrefix + "x": "_" + partPrefix + "x",
	} {
		if got, ok := safeName(in); !ok || got != want {
			t.Errorf("safeName(%q) = %q, %v; want %q", in, got, ok, want)
		}
	}
	long, ok := safeName(strings.Repeat("日", 200) + ".pdf")
	if !ok || len(long) > maxNameLen || !strings.HasSuffix(long, "日.pdf") {
		t.Errorf("long name: %d bytes, %q", len(long), long)
	}
}
