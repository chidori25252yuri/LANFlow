package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"
)

func listenPort(preferred int) (net.Listener, int, error) {
	if preferred > 0 {
		ln, err := net.Listen("tcp", fmt.Sprintf("0.0.0.0:%d", preferred))
		if err == nil {
			return ln, preferred, nil
		}
	}
	for p := 53319; p <= 53349; p++ {
		ln, err := net.Listen("tcp", fmt.Sprintf("0.0.0.0:%d", p))
		if err == nil {
			return ln, p, nil
		}
	}
	ln, err := net.Listen("tcp", "0.0.0.0:0")
	if err != nil {
		return nil, 0, err
	}
	return ln, ln.Addr().(*net.TCPAddr).Port, nil
}

func main() {
	exePath, _ := os.Executable()
	exeDir := filepath.Dir(exePath)
	// When running from D:\LANFlow\dist or D:\LANFlow\desktop, keep default data in D:\LANFlow
	baseDir := exeDir
	if filepath.Base(exeDir) == "dist" || filepath.Base(exeDir) == "desktop" {
		baseDir = filepath.Dir(exeDir)
	}

	dataDirFlag := flag.String("data", filepath.Join(baseDir, "data"), "data directory")
	portFlag := flag.Int("port", 53319, "HTTP/P2P listen port")
	discoveryPortFlag := flag.Int("discovery-port", DiscoveryPort, "UDP discovery port")
	nameFlag := flag.String("name", "", "override device name")
	noUIFlag := flag.Bool("no-ui", false, "run headless without launching desktop window")
	archiveMode := flag.String("archive", "", "override archive enabled (true/false)")
	flag.Parse()

	var archivePtr *bool
	if *archiveMode == "true" {
		v := true
		archivePtr = &v
	} else if *archiveMode == "false" {
		v := false
		archivePtr = &v
	}

	if !*noUIFlag && *portFlag == 53319 {
		// Single-instance check: if LANFlow is already running on 53319, just open its window
		c := &http.Client{Timeout: 600 * time.Millisecond}
		if resp, err := c.Get("http://127.0.0.1:53319/api/state"); err == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				launchDesktopWindow("http://127.0.0.1:53319", *dataDirFlag)
				return
			}
		}
	}

	store, err := NewStore(*dataDirFlag, baseDir, *portFlag, *nameFlag, archivePtr)
	if err != nil {
		log.Fatalf("init store: %v", err)
	}

	ln, actualPort, err := listenPort(store.Config().Port)
	if err != nil {
		log.Fatalf("listen: %v", err)
	}
	store.SetPort(actualPort)

	app := NewApp(store, *discoveryPortFlag)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	app.discovery.Start(ctx)

	srv := &http.Server{
		Handler:           app.Handler(),
		ReadHeaderTimeout: 15 * time.Second,
	}

	go func() {
		log.Printf("LANFlow listening on http://127.0.0.1:%d (device=%s, archive=%v)",
			actualPort, store.Config().Name, store.Config().ArchiveEnabled)
		if err := srv.Serve(ln); err != nil && err != http.ErrServerClosed {
			log.Fatalf("http serve: %v", err)
		}
	}()

	if !*noUIFlag {
		time.Sleep(150 * time.Millisecond)
		launchDesktopWindow(fmt.Sprintf("http://127.0.0.1:%d", actualPort), *dataDirFlag)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	<-sigCh

	cancel()
	shutCtx, shutCancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer shutCancel()
	_ = srv.Shutdown(shutCtx)
}
