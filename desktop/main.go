// Everythose Desktop shares one folder on this PC with paired phones on the same Wi-Fi.
// Phones can list, search, stream and download. If receiving is turned on, they can also add
// new files to the Inbox folder. They can never change or delete anything.
package main

import (
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"time"
)

const version = "0.2.0"

func main() {
	folder := flag.String("folder", "", `folder to share (default: %USERPROFILE%\Everythose)`)
	port := flag.Int("port", 0, "port to listen on (default 8787)")
	listen := flag.String("listen", "0.0.0.0", "address to listen on; 127.0.0.1 = this PC only")
	cfgPath := flag.String("config", "", `config file (default: %APPDATA%\Everythose\config.json)`)
	noBrowser := flag.Bool("no-browser", false, "do not open the dashboard on start")
	flag.Parse()

	if *cfgPath == "" {
		dir, err := os.UserConfigDir()
		if err != nil {
			log.Fatal(err)
		}
		*cfgPath = filepath.Join(dir, "Everythose", "config.json")
	}
	cfg, err := LoadConfig(*cfgPath)
	if err != nil {
		log.Fatalf("config %s: %v", *cfgPath, err)
	}
	if *folder != "" {
		abs, err := filepath.Abs(*folder)
		if err != nil {
			log.Fatal(err)
		}
		cfg.Folder = abs
	}
	if cfg.Folder == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			log.Fatal(err)
		}
		cfg.Folder = filepath.Join(home, "Everythose")
	}
	if *port != 0 {
		cfg.Port = *port
	}
	if cfg.Port == 0 {
		cfg.Port = 8787
	}
	if err := os.MkdirAll(cfg.Folder, 0o755); err != nil {
		log.Fatalf("shared folder: %v", err)
	}
	if err := cfg.Save(); err != nil {
		log.Fatalf("saving config: %v", err)
	}

	root, err := os.OpenRoot(cfg.Folder)
	if err != nil {
		log.Fatalf("shared folder: %v", err)
	}
	idx := NewIndex(cfg.Folder, func() string { n, _, _, _, _ := cfg.Snapshot(); return n })
	if err := idx.Start(); err != nil {
		log.Fatalf("watching folder: %v", err)
	}
	app := &App{cfg: cfg, idx: idx, root: root, pair: &Pairing{}}
	app.cleanUploads()

	addr := net.JoinHostPort(*listen, strconv.Itoa(cfg.Port))
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		log.Fatalf("cannot listen on %s (is Everythose already running?): %v", addr, err)
	}
	srv := &http.Server{
		Handler:           app.routes(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       2 * time.Minute,
	}

	dash := fmt.Sprintf("http://127.0.0.1:%d/", cfg.Port)
	code, _ := app.pair.Current()
	fmt.Printf("Everythose Desktop %s\n", version)
	fmt.Printf("  Sharing:    %s\n", cfg.Folder)
	if cfg.UploadsAllowed() {
		fmt.Printf("  Receiving:  on, files from phones go to %s\n", filepath.Join(cfg.Folder, inboxDir))
	} else {
		fmt.Println("  Receiving:  off (turn it on in the dashboard)")
	}
	fmt.Printf("  Dashboard:  %s\n", dash)
	if *listen == "0.0.0.0" {
		for _, a := range lanAddresses() {
			fmt.Printf("  Phone address: %s:%d\n", a, cfg.Port)
		}
	} else {
		fmt.Printf("  Listening on %s only\n", addr)
	}
	fmt.Printf("  Pairing code: %s (also on the dashboard)\n", code)
	fmt.Println("Close this window to stop sharing.")

	if !*noBrowser {
		_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", dash).Start()
	}
	log.Fatal(srv.Serve(ln))
}
