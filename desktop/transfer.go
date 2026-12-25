package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

const streamBufferSize = 2 * 1024 * 1024 // 2 MB streaming buffer for 10GB+ files

type TransferManager struct {
	app    *App
	client *http.Client

	mu      sync.Mutex
	cancels map[string]context.CancelFunc
}

func NewTransferManager(app *App) *TransferManager {
	// Proxy: nil guarantees direct LAN TCP transfers bypassing system proxies (e.g. Clash)
	tr := &http.Transport{
		Proxy: nil,
		DialContext: (&net.Dialer{
			Timeout:   8 * time.Second,
			KeepAlive: 30 * time.Second,
		}).DialContext,
		MaxIdleConns:        32,
		IdleConnTimeout:     60 * time.Second,
		DisableCompression:  true, // never waste CPU compressing already-compressed video/archives
		WriteBufferSize:     256 * 1024,
		ReadBufferSize:      256 * 1024,
	}
	return &TransferManager{
		app: app,
		client: &http.Client{
			Transport: tr,
			Timeout:   0, // no overall timeout for 10GB+ streaming transfers
		},
		cancels: make(map[string]context.CancelFunc),
	}
}

func (tm *TransferManager) Cancel(messageID string) bool {
	tm.mu.Lock()
	cancel, ok := tm.cancels[messageID]
	tm.mu.Unlock()
	if ok && cancel != nil {
		cancel()
		return true
	}
	return false
}

// ServeFile serves a local file by fileID with full 64-bit HTTP Range resume support (10GB+ safe).
func (tm *TransferManager) ServeFile(w http.ResponseWriter, r *http.Request, fileID string) {
	path, ok := tm.app.store.LookupFile(fileID)
	if !ok {
		http.Error(w, "file not found", http.StatusNotFound)
		return
	}
	f, err := os.Open(path)
	if err != nil {
		http.Error(w, "cannot open file", http.StatusNotFound)
		return
	}
	defer f.Close()

	st, err := f.Stat()
	if err != nil || st.IsDir() {
		http.Error(w, "invalid file", http.StatusNotFound)
		return
	}
	totalSize := st.Size()

	var start int64
	end := totalSize - 1
	statusCode := http.StatusOK

	rangeHdr := r.Header.Get("Range")
	if strings.HasPrefix(rangeHdr, "bytes=") {
		spec := strings.TrimPrefix(rangeHdr, "bytes=")
		parts := strings.SplitN(spec, "-", 2)
		if len(parts) == 2 {
			if s, err := strconv.ParseInt(strings.TrimSpace(parts[0]), 10, 64); err == nil && s >= 0 {
				start = s
			}
			if strings.TrimSpace(parts[1]) != "" {
				if e, err := strconv.ParseInt(strings.TrimSpace(parts[1]), 10, 64); err == nil && e < totalSize {
					end = e
				}
			}
			if start >= totalSize && totalSize > 0 {
				w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", totalSize))
				http.Error(w, "range not satisfiable", http.StatusRequestedRangeNotSatisfiable)
				return
			}
			statusCode = http.StatusPartialContent
		}
	}

	var length int64
	if totalSize > 0 {
		length = end - start + 1
	}

	if start > 0 {
		if _, err := f.Seek(start, io.SeekStart); err != nil {
			http.Error(w, "seek failed", http.StatusInternalServerError)
			return
		}
	}

	w.Header().Set("Accept-Ranges", "bytes")
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.FormatInt(length, 10))
	if statusCode == http.StatusPartialContent {
		w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end, totalSize))
	}
	w.WriteHeader(statusCode)

	if r.Method == http.MethodHead || length == 0 {
		return
	}

	buf := make([]byte, streamBufferSize)
	_, _ = io.CopyBuffer(w, io.LimitReader(f, length), buf)
}

func (tm *TransferManager) resolveSourceURL(f *FileMeta) (string, error) {
	// Prefer live peer table IP/port in case IP updated
	tryDevice := func(devID, fallbackIP string, fallbackPort int) (string, bool) {
		if devID != "" {
			if p, ok := tm.app.store.GetPeer(devID); ok && p.Online && p.IP != "" && p.Port > 0 {
				return fmt.Sprintf("http://%s:%d/p2p/files/%s", p.IP, p.Port, f.FileID), true
			}
		}
		if fallbackIP != "" && fallbackPort > 0 {
			return fmt.Sprintf("http://%s:%d/p2p/files/%s", fallbackIP, fallbackPort, f.FileID), true
		}
		return "", false
	}

	// For public files, prefer PC archive node if available
	if f.ArchivedByDeviceID != "" {
		if u, ok := tryDevice(f.ArchivedByDeviceID, f.ArchivedIP, f.ArchivedPort); ok {
			return u, nil
		}
	}
	if u, ok := tryDevice(f.SourceDeviceID, f.SourceIP, f.SourcePort); ok {
		return u, nil
	}
	return "", fmt.Errorf("发送方离线")
}

// StartDownload streams a file (up to 10GB+) with automatic .part resume & disk space check.
func (tm *TransferManager) StartDownload(messageID, destDir string, isArchive bool) error {
	msg, ok := tm.app.store.GetMessage(messageID)
	if !ok || msg.File == nil {
		return fmt.Errorf("文件记录不存在")
	}

	tm.mu.Lock()
	if _, active := tm.cancels[messageID]; active {
		tm.mu.Unlock()
		return nil
	}
	ctx, cancel := context.WithCancel(context.Background())
	tm.cancels[messageID] = cancel
	tm.mu.Unlock()

	go func() {
		defer func() {
			tm.mu.Lock()
			delete(tm.cancels, messageID)
			tm.mu.Unlock()
			cancel()
		}()
		tm.runDownload(ctx, messageID, destDir, isArchive)
	}()
	return nil
}

func (tm *TransferManager) runDownload(ctx context.Context, messageID, destDir string, isArchive bool) {
	msg, ok := tm.app.store.GetMessage(messageID)
	if !ok || msg.File == nil {
		return
	}
	f := msg.File
	_ = os.MkdirAll(destDir, 0o755)

	url, err := tm.resolveSourceURL(f)
	if err != nil {
		tm.failTransfer(msg, err.Error())
		return
	}

	// Deterministic part file per fileId so pausing & resuming always reuses the same .part file
	safeName := sanitizeFilename(f.Name)
	partPath := filepath.Join(destDir, fmt.Sprintf(".%s_%s.part", f.FileID[:8], safeName))

	var existing int64
	if st, err := os.Stat(partPath); err == nil {
		existing = st.Size()
		if existing > f.Size && f.Size > 0 {
			existing = 0
			_ = os.Remove(partPath)
		}
	}

	// Pre-check free disk space for remaining bytes (+ 64MB safety headroom)
	remaining := f.Size - existing
	if remaining > 0 {
		freeBytes := getFreeDiskBytes(destDir)
		if freeBytes > 0 && uint64(remaining)+64*1024*1024 > freeBytes {
			tm.failTransfer(msg, "磁盘空间不足")
			return
		}
	}

	f.Status = "transferring"
	f.BytesTransferred = existing
	f.SpeedBps = 0
	tm.app.saveAndEmitMessage(msg, true)
	tm.notifySenderIfDirect(msg)

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		tm.failTransfer(msg, err.Error())
		return
	}
	if existing > 0 {
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-", existing))
	}

	resp, err := tm.client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			tm.pauseTransfer(msg, existing)
		} else {
			tm.failTransfer(msg, "连接失败")
		}
		return
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent {
		tm.failTransfer(msg, fmt.Sprintf("对方返回 %d", resp.StatusCode))
		return
	}

	flags := os.O_CREATE | os.O_WRONLY
	if resp.StatusCode == http.StatusPartialContent && existing > 0 {
		flags |= os.O_APPEND
	} else {
		existing = 0
		flags |= os.O_TRUNC
	}

	out, err := os.OpenFile(partPath, flags, 0o644)
	if err != nil {
		tm.failTransfer(msg, "无法写入文件")
		return
	}

	buf := make([]byte, streamBufferSize)
	transferred := existing
	lastTick := time.Now()
	lastBytes := transferred

	for {
		n, readErr := resp.Body.Read(buf)
		if n > 0 {
			if _, wErr := out.Write(buf[:n]); wErr != nil {
				_ = out.Close()
				tm.failTransfer(msg, "磁盘写入失败")
				return
			}
			transferred += int64(n)
			now := time.Now()
			if elapsed := now.Sub(lastTick); elapsed >= 250*time.Millisecond {
				speed := int64(float64(transferred-lastBytes) / elapsed.Seconds())
				lastTick = now
				lastBytes = transferred

				msg.File.BytesTransferred = transferred
				msg.File.SpeedBps = speed
				tm.app.saveAndEmitMessage(msg, false)
				tm.notifySenderIfDirect(msg)
			}
		}
		if readErr != nil {
			if readErr == io.EOF {
				break
			}
			_ = out.Close()
			if ctx.Err() != nil {
				tm.pauseTransfer(msg, transferred)
			} else {
				msg.File.BytesTransferred = transferred
				msg.File.SpeedBps = 0
				tm.failTransfer(msg, "连接中断，可断点续传")
			}
			return
		}
	}

	_ = out.Sync()
	_ = out.Close()

	finalPath := uniquePath(destDir, safeName)
	if err := os.Rename(partPath, finalPath); err != nil {
		tm.failTransfer(msg, "重命名文件失败")
		return
	}

	cfg := tm.app.store.Config()
	msg.File.LocalPath = finalPath
	msg.File.BytesTransferred = transferred
	msg.File.SpeedBps = 0
	if isArchive {
		msg.File.Status = "archived"
		msg.File.ArchivedByDeviceID = cfg.DeviceID
		msg.File.ArchivedByName = cfg.Name
		msg.File.ArchivedPort = cfg.Port
	} else {
		msg.File.Status = "completed"
	}

	tm.app.store.RegisterFile(msg.File.FileID, finalPath)
	tm.app.saveAndEmitMessage(msg, true)
	tm.notifySenderIfDirect(msg)

	if isArchive {
		tm.broadcastArchiveNotify(msg)
	}
}

func (tm *TransferManager) pauseTransfer(msg Message, transferred int64) {
	msg.File.Status = "paused"
	msg.File.BytesTransferred = transferred
	msg.File.SpeedBps = 0
	tm.app.saveAndEmitMessage(msg, true)
	tm.notifySenderIfDirect(msg)
}

func (tm *TransferManager) failTransfer(msg Message, reason string) {
	msg.File.Status = "failed"
	msg.File.SpeedBps = 0
	tm.app.saveAndEmitMessage(msg, true)
	tm.notifySenderIfDirect(msg)
	tm.app.broadcastSSE(map[string]any{"type": "toast", "text": reason})
}

func (tm *TransferManager) notifySenderIfDirect(msg Message) {
	if msg.Scope != "direct" || msg.File == nil {
		return
	}
	cfg := tm.app.store.Config()
	if msg.SenderID == cfg.DeviceID {
		return
	}
	peer, ok := tm.app.store.GetPeer(msg.SenderID)
	ip := msg.File.SourceIP
	port := msg.File.SourcePort
	if ok && peer.IP != "" && peer.Port > 0 {
		ip = peer.IP
		port = peer.Port
	}
	if ip == "" || port == 0 {
		return
	}
	payload := TransferStatusNotify{
		MessageID:        msg.ID,
		FileID:           msg.File.FileID,
		Status:           msg.File.Status,
		BytesTransferred: msg.File.BytesTransferred,
		SpeedBps:         msg.File.SpeedBps,
	}
	go tm.postJSON(fmt.Sprintf("http://%s:%d/p2p/transfer-status", ip, port), payload)
}

func (tm *TransferManager) broadcastArchiveNotify(msg Message) {
	cfg := tm.app.store.Config()
	payload := ArchiveNotify{
		MessageID:          msg.ID,
		FileID:             msg.File.FileID,
		ArchivedByDeviceID: cfg.DeviceID,
		ArchivedByName:     cfg.Name,
		ArchivedPort:       cfg.Port,
	}
	for _, p := range tm.app.store.ListPeers() {
		if p.Online && p.IP != "" && p.Port > 0 {
			go tm.postJSON(fmt.Sprintf("http://%s:%d/p2p/archive-notify", p.IP, p.Port), payload)
		}
	}
}

func (tm *TransferManager) postJSON(url string, v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(b))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := tm.client.Do(req)
	if err != nil {
		return err
	}
	_ = resp.Body.Close()
	return nil
}
