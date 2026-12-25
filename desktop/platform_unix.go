//go:build !windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
)

func getFreeDiskBytes(dir string) uint64 {
	var st syscall.Statfs_t
	if err := syscall.Statfs(dir, &st); err != nil {
		return 0
	}
	return st.Bavail * uint64(st.Bsize)
}

func pickLocalFilesNative() ([]string, bool) {
	if bin, err := exec.LookPath("zenity"); err == nil {
		out, err := exec.Command(bin, "--file-selection", "--multiple", "--separator=\n", "--title=选择要发送的文件").Output()
		if err != nil {
			return nil, true
		}
		lines := strings.Split(strings.TrimSpace(string(out)), "\n")
		var files []string
		for _, l := range lines {
			if s := strings.TrimSpace(l); s != "" {
				files = append(files, s)
			}
		}
		return files, true
	}
	return nil, false // fallback to web file input
}

func openPathInExplorer(path string, selectFile bool) error {
	target := path
	if selectFile {
		target = filepath.Dir(path)
	}
	return exec.Command("xdg-open", target).Start()
}

func launchDesktopWindow(url, dataDir string) {
	for _, name := range []string{"chromium", "chromium-browser", "google-chrome", "microsoft-edge"} {
		if bin, err := exec.LookPath(name); err == nil {
			profileDir := filepath.Join(dataDir, "window-profile")
			_ = os.MkdirAll(profileDir, 0o755)
			cmd := exec.Command(bin, "--app="+url, "--user-data-dir="+profileDir, "--window-size=960,680")
			if err := cmd.Start(); err == nil {
				return
			}
		}
	}
	_ = exec.Command("xdg-open", url).Start()
}

func setSocketReuseAddr(network, address string, c syscall.RawConn) error {
	var sockErr error
	err := c.Control(func(fd uintptr) {
		sockErr = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
	})
	if err != nil {
		return err
	}
	return sockErr
}

func sanitizeFilename(name string) string {
	name = filepath.Base(strings.TrimSpace(name))
	if name == "" || name == "." || name == ".." {
		return "file.bin"
	}
	clean := strings.ReplaceAll(name, "/", "_")
	if len(clean) > 200 {
		ext := filepath.Ext(clean)
		clean = clean[:200-len(ext)] + ext
	}
	return clean
}

func uniquePath(dir, name string) string {
	clean := sanitizeFilename(name)
	full := filepath.Join(dir, clean)
	if _, err := os.Stat(full); os.IsNotExist(err) {
		return full
	}
	ext := filepath.Ext(clean)
	stem := strings.TrimSuffix(clean, ext)
	for i := 1; i < 10000; i++ {
		cand := filepath.Join(dir, fmt.Sprintf("%s (%d)%s", stem, i, ext))
		if _, err := os.Stat(cand); os.IsNotExist(err) {
			return cand
		}
	}
	return full
}
