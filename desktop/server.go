package main

import (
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

type App struct {
	store     *Store
	discovery *Discovery
	transfers *TransferManager

	sseMu      sync.Mutex
	sseClients map[chan []byte]struct{}
}

func NewApp(store *Store, discoveryPort int) *App {
	app := &App{
		store:      store,
		sseClients: make(map[chan []byte]struct{}),
	}
	app.transfers = NewTransferManager(app)
	app.discovery = NewDiscovery(app, discoveryPort)
	return app
}

func (a *App) broadcastSSE(evt map[string]any) {
	b, err := json.Marshal(evt)
	if err != nil {
		return
	}
	a.sseMu.Lock()
	defer a.sseMu.Unlock()
	for ch := range a.sseClients {
		select {
		case ch <- b:
		default:
		}
	}
}

func (a *App) saveAndEmitMessage(m Message, persist bool) Message {
	saved := a.store.UpsertMessage(m, persist)
	a.broadcastSSE(map[string]any{"type": "message", "message": saved})
	return saved
}

func (a *App) Handler() http.Handler {
	mux := http.NewServeMux()

	// Local UI API
	mux.HandleFunc("/api/state", a.handleAPIState)
	mux.HandleFunc("/api/events", a.handleAPIEvents)
	mux.HandleFunc("/api/send-text", a.handleAPISendText)
	mux.HandleFunc("/api/pick-files", a.handleAPIPickFiles)
	mux.HandleFunc("/api/send-local-path", a.handleAPISendLocalPath)
	mux.HandleFunc("/api/send-upload", a.handleAPISendUpload)
	mux.HandleFunc("/api/transfer/accept", a.handleAPITransferAccept)
	mux.HandleFunc("/api/transfer/decline", a.handleAPITransferDecline)
	mux.HandleFunc("/api/transfer/download", a.handleAPITransferDownload)
	mux.HandleFunc("/api/transfer/cancel", a.handleAPITransferCancel)
	mux.HandleFunc("/api/open-file", a.handleAPIOpenFile)
	mux.HandleFunc("/api/open-public-dir", a.handleAPIOpenPublicDir)
	mux.HandleFunc("/api/preview/", a.handleAPIPreview)
	mux.HandleFunc("/api/settings", a.handleAPISettings)
	mux.HandleFunc("/api/discover", a.handleAPIDiscover)

	// P2P Protocol API (shared with Android & Linux peers)
	mux.HandleFunc("/p2p/message", a.handleP2PMessage)
	mux.HandleFunc("/p2p/archive-notify", a.handleP2PArchiveNotify)
	mux.HandleFunc("/p2p/transfer-status", a.handleP2PTransferStatus)
	mux.HandleFunc("/p2p/public/sync", a.handleP2PPublicSync)
	mux.HandleFunc("/p2p/files/", a.handleP2PServeFile)

	// Embedded Minimalist UI
	mux.Handle("/", http.FileServer(http.FS(uiSubFS())))
	return mux
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(v)
}

func remoteIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func (a *App) handleAPIState(w http.ResponseWriter, r *http.Request) {
	cfg := a.store.Config()
	writeJSON(w, map[string]any{
		"self":          cfg,
		"peers":         a.store.ListPeers(),
		"messages":      a.store.ListMessages(),
		"freeDiskBytes": getFreeDiskBytes(cfg.PublicDir),
	})
}

func (a *App) handleAPIEvents(w http.ResponseWriter, r *http.Request) {
	flusher, ok := w.(http.Flusher)
	if !ok {
		http.Error(w, "streaming unsupported", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Connection", "keep-alive")

	ch := make(chan []byte, 64)
	a.sseMu.Lock()
	a.sseClients[ch] = struct{}{}
	a.sseMu.Unlock()
	defer func() {
		a.sseMu.Lock()
		delete(a.sseClients, ch)
		a.sseMu.Unlock()
	}()

	_, _ = fmt.Fprintf(w, ": connected\n\n")
	flusher.Flush()

	keepalive := time.NewTicker(20 * time.Second)
	defer keepalive.Stop()
	for {
		select {
		case <-r.Context().Done():
			return
		case msg := <-ch:
			_, _ = fmt.Fprintf(w, "data: %s\n\n", msg)
			flusher.Flush()
		case <-keepalive.C:
			_, _ = fmt.Fprintf(w, ": ping\n\n")
			flusher.Flush()
		}
	}
}

func (a *App) handleAPISendText(w http.ResponseWriter, r *http.Request) {
	var body struct {
		RoomID string `json:"roomId"`
		Text   string `json:"text"`
	}
	if json.NewDecoder(r.Body).Decode(&body) != nil || strings.TrimSpace(body.Text) == "" {
		http.Error(w, "invalid text", http.StatusBadRequest)
		return
	}

	cfg := a.store.Config()
	scope := "public"
	targetID := ""
	roomID := "all"
	if body.RoomID != "" && body.RoomID != "all" {
		scope = "direct"
		targetID = body.RoomID
		roomID = body.RoomID
	}

	msg := Message{
		ID:             newUUID(),
		RoomID:         roomID,
		Scope:          scope,
		SenderID:       cfg.DeviceID,
		SenderName:     cfg.Name,
		SenderPlatform: cfg.Platform,
		TargetID:       targetID,
		Kind:           "text",
		Text:           body.Text,
		Timestamp:      time.Now().UnixMilli(),
	}

	if scope == "direct" {
		peer, ok := a.store.GetPeer(targetID)
		if !ok || !peer.Online {
			http.Error(w, "对方离线", http.StatusBadRequest)
			return
		}
		if err := a.transfers.postJSON(fmt.Sprintf("http://%s:%d/p2p/message", peer.IP, peer.Port), msg); err != nil {
			http.Error(w, "发送失败", http.StatusBadGateway)
			return
		}
		saved := a.saveAndEmitMessage(msg, true)
		writeJSON(w, saved)
		return
	}

	// Public broadcast to all online peers
	saved := a.saveAndEmitMessage(msg, true)
	for _, p := range a.store.ListPeers() {
		if p.Online && p.IP != "" && p.Port > 0 {
			go a.transfers.postJSON(fmt.Sprintf("http://%s:%d/p2p/message", p.IP, p.Port), msg)
		}
	}
	writeJSON(w, saved)
}

func (a *App) announceLocalFile(roomID, localPath, displayName string) (Message, error) {
	st, err := os.Stat(localPath)
	if err != nil || st.IsDir() {
		return Message{}, fmt.Errorf("无法读取文件")
	}
	cfg := a.store.Config()
	if displayName == "" {
		displayName = filepath.Base(localPath)
	}

	scope := "public"
	targetID := ""
	if roomID != "" && roomID != "all" {
		scope = "direct"
		targetID = roomID
	} else {
		roomID = "all"
	}

	fileID := newUUID()
	servePath := localPath
	status := "offered"
	archivedByID := ""
	archivedByName := ""
	archivedPort := 0

	if scope == "public" {
		if cfg.ArchiveEnabled {
			// If this PC itself is an archive node, keep it directly accessible and mark archived
			status = "archived"
			archivedByID = cfg.DeviceID
			archivedByName = cfg.Name
			archivedPort = cfg.Port
		} else {
			status = "available"
		}
	}

	a.store.RegisterFile(fileID, servePath)

	msg := Message{
		ID:             newUUID(),
		RoomID:         roomID,
		Scope:          scope,
		SenderID:       cfg.DeviceID,
		SenderName:     cfg.Name,
		SenderPlatform: cfg.Platform,
		TargetID:       targetID,
		Kind:           "file",
		Timestamp:      time.Now().UnixMilli(),
		File: &FileMeta{
			FileID:             fileID,
			Name:               displayName,
			Size:               st.Size(),
			SourceDeviceID:     cfg.DeviceID,
			SourcePort:         cfg.Port,
			ArchivedByDeviceID: archivedByID,
			ArchivedByName:     archivedByName,
			ArchivedPort:       archivedPort,
			Status:             status,
			LocalPath:          servePath,
		},
	}

	// Wire copy omits private LocalPath
	wireMsg := msg
	wf := *msg.File
	wf.LocalPath = ""
	wireMsg.File = &wf

	if scope == "direct" {
		peer, ok := a.store.GetPeer(targetID)
		if !ok || !peer.Online {
			return Message{}, fmt.Errorf("对方离线")
		}
		if err := a.transfers.postJSON(fmt.Sprintf("http://%s:%d/p2p/message", peer.IP, peer.Port), wireMsg); err != nil {
			return Message{}, fmt.Errorf("发送请求失败")
		}
		return a.saveAndEmitMessage(msg, true), nil
	}

	saved := a.saveAndEmitMessage(msg, true)
	for _, p := range a.store.ListPeers() {
		if p.Online && p.IP != "" && p.Port > 0 {
			go a.transfers.postJSON(fmt.Sprintf("http://%s:%d/p2p/message", p.IP, p.Port), wireMsg)
		}
	}
	return saved, nil
}

func (a *App) handleAPIPickFiles(w http.ResponseWriter, r *http.Request) {
	var body struct {
		RoomID string `json:"roomId"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	paths, handled := pickLocalFilesNative()
	if !handled {
		writeJSON(w, map[string]any{"fallback": true})
		return
	}
	sent := make([]Message, 0, len(paths))
	for _, p := range paths {
		if msg, err := a.announceLocalFile(body.RoomID, p, filepath.Base(p)); err == nil {
			sent = append(sent, msg)
		} else {
			a.broadcastSSE(map[string]any{"type": "toast", "text": err.Error()})
		}
	}
	writeJSON(w, map[string]any{"count": len(sent)})
}

func (a *App) handleAPISendLocalPath(w http.ResponseWriter, r *http.Request) {
	var body struct {
		RoomID string `json:"roomId"`
		Path   string `json:"path"`
	}
	if json.NewDecoder(r.Body).Decode(&body) != nil || body.Path == "" {
		http.Error(w, "invalid path", http.StatusBadRequest)
		return
	}
	msg, err := a.announceLocalFile(body.RoomID, body.Path, filepath.Base(body.Path))
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	writeJSON(w, msg)
}

// handleAPISendUpload streams dropped files from browser directly to disk (constant RAM) then announces.
func (a *App) handleAPISendUpload(w http.ResponseWriter, r *http.Request) {
	roomID := r.URL.Query().Get("roomId")
	filename := sanitizeFilename(r.URL.Query().Get("filename"))
	cfg := a.store.Config()

	destDir := cfg.ReceivedDir
	if roomID == "" || roomID == "all" {
		destDir = cfg.PublicDir
	}
	_ = os.MkdirAll(destDir, 0o755)
	destPath := uniquePath(destDir, filename)

	out, err := os.Create(destPath)
	if err != nil {
		http.Error(w, "create failed", http.StatusInternalServerError)
		return
	}
	buf := make([]byte, streamBufferSize)
	_, copyErr := io.CopyBuffer(out, r.Body, buf)
	_ = out.Close()
	if copyErr != nil {
		_ = os.Remove(destPath)
		http.Error(w, "upload failed", http.StatusInternalServerError)
		return
	}

	msg, err := a.announceLocalFile(roomID, destPath, filename)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	writeJSON(w, msg)
}

func (a *App) handleAPITransferAccept(w http.ResponseWriter, r *http.Request) {
	var body struct {
		MessageID string `json:"messageId"`
	}
	if json.NewDecoder(r.Body).Decode(&body) != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	cfg := a.store.Config()
	if err := a.transfers.StartDownload(body.MessageID, cfg.ReceivedDir, false); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleAPITransferDecline(w http.ResponseWriter, r *http.Request) {
	var body struct {
		MessageID string `json:"messageId"`
	}
	if json.NewDecoder(r.Body).Decode(&body) != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	a.transfers.Cancel(body.MessageID)
	msg, ok := a.store.GetMessage(body.MessageID)
	if !ok || msg.File == nil {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	msg.File.Status = "declined"
	msg.File.SpeedBps = 0
	a.saveAndEmitMessage(msg, true)
	a.transfers.notifySenderIfDirect(msg)
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleAPITransferDownload(w http.ResponseWriter, r *http.Request) {
	var body struct {
		MessageID string `json:"messageId"`
	}
	if json.NewDecoder(r.Body).Decode(&body) != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	cfg := a.store.Config()
	dest := cfg.ReceivedDir
	isArchive := false
	if msg, ok := a.store.GetMessage(body.MessageID); ok && msg.Scope == "public" && cfg.ArchiveEnabled {
		dest = cfg.PublicDir
		isArchive = true
	}
	if err := a.transfers.StartDownload(body.MessageID, dest, isArchive); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleAPITransferCancel(w http.ResponseWriter, r *http.Request) {
	var body struct {
		MessageID string `json:"messageId"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	a.transfers.Cancel(body.MessageID)
	writeJSON(w, map[string]any{"ok": true})
}

func imageContentType(name string) string {
	switch strings.ToLower(filepath.Ext(name)) {
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".png":
		return "image/png"
	case ".gif":
		return "image/gif"
	case ".webp":
		return "image/webp"
	case ".bmp":
		return "image/bmp"
	case ".avif":
		return "image/avif"
	default:
		return "application/octet-stream"
	}
}

func (a *App) handleAPIPreview(w http.ResponseWriter, r *http.Request) {
	msgID := strings.TrimPrefix(r.URL.Path, "/api/preview/")
	msg, ok := a.store.GetMessage(msgID)
	if !ok || msg.File == nil {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	f := msg.File
	ct := imageContentType(f.Name)

	// 1. Local file (owned or archived/downloaded)
	if path, found := a.store.LookupFile(f.FileID); found {
		file, err := os.Open(path)
		if err == nil {
			defer file.Close()
			if st, err := file.Stat(); err == nil && !st.IsDir() {
				w.Header().Set("Content-Type", ct)
				w.Header().Set("Content-Length", strconv.FormatInt(st.Size(), 10))
				w.Header().Set("Cache-Control", "private, max-age=3600")
				_, _ = io.Copy(w, file)
				return
			}
		}
	}

	// 2. Remote proxy for public ("所有人") images not yet downloaded locally
	if msg.Scope != "public" || f.Size > 30*1024*1024 {
		http.Error(w, "unavailable", http.StatusNotFound)
		return
	}
	url, err := a.transfers.resolveSourceURL(f)
	if err != nil {
		http.Error(w, "offline", http.StatusBadGateway)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		http.Error(w, "bad request", http.StatusInternalServerError)
		return
	}
	resp, err := a.transfers.client.Do(req)
	if err != nil || resp.StatusCode != http.StatusOK {
		if resp != nil {
			_ = resp.Body.Close()
		}
		http.Error(w, "upstream error", http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()
	w.Header().Set("Content-Type", ct)
	w.Header().Set("Cache-Control", "private, max-age=3600")
	if resp.ContentLength > 0 {
		w.Header().Set("Content-Length", strconv.FormatInt(resp.ContentLength, 10))
	}
	_, _ = io.Copy(w, resp.Body)
}

func (a *App) handleAPIOpenFile(w http.ResponseWriter, r *http.Request) {
	var body struct {
		MessageID string `json:"messageId"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	msg, ok := a.store.GetMessage(body.MessageID)
	if !ok || msg.File == nil || msg.File.LocalPath == "" {
		http.Error(w, "文件不在本机", http.StatusNotFound)
		return
	}
	_ = openPathInExplorer(msg.File.LocalPath, true)
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleAPIOpenPublicDir(w http.ResponseWriter, r *http.Request) {
	cfg := a.store.Config()
	_ = os.MkdirAll(cfg.PublicDir, 0o755)
	_ = openPathInExplorer(cfg.PublicDir, false)
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleAPISettings(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Name           string `json:"name"`
		PublicDir      string `json:"publicDir"`
		ArchiveEnabled *bool  `json:"archiveEnabled"`
		NotifySystem   *bool  `json:"notifySystem"`
		NotifyInApp    *bool  `json:"notifyInApp"`
	}
	if json.NewDecoder(r.Body).Decode(&body) != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	updated := a.store.UpdateConfig(body.Name, body.PublicDir, body.ArchiveEnabled, body.NotifySystem, body.NotifyInApp)
	go a.discovery.BroadcastHello()
	a.broadcastSSE(map[string]any{"type": "self", "self": updated})
	writeJSON(w, updated)
}

func (a *App) handleAPIDiscover(w http.ResponseWriter, r *http.Request) {
	go a.discovery.BroadcastHello()
	writeJSON(w, map[string]any{"ok": true})
}

// --- P2P Protocol Handlers ---

func (a *App) handleP2PMessage(w http.ResponseWriter, r *http.Request) {
	var msg Message
	if json.NewDecoder(r.Body).Decode(&msg) != nil || msg.ID == "" {
		http.Error(w, "invalid message", http.StatusBadRequest)
		return
	}
	cfg := a.store.Config()
	if msg.SenderID == cfg.DeviceID {
		writeJSON(w, map[string]any{"ok": true})
		return
	}

	srcIP := remoteIP(r)

	// Normalize roomId from receiver's perspective
	if msg.Scope == "public" {
		msg.RoomID = "all"
	} else {
		msg.RoomID = msg.SenderID
	}

	if msg.File != nil {
		if msg.File.SourceIP == "" {
			msg.File.SourceIP = srcIP
		}
		if msg.File.ArchivedByDeviceID == msg.SenderID && msg.File.ArchivedIP == "" {
			msg.File.ArchivedIP = srcIP
		}
		msg.File.LocalPath = ""
		if msg.Scope == "direct" {
			msg.File.Status = "offered"
		} else if msg.File.Status == "" {
			msg.File.Status = "available"
		}
	}

	// Ensure sender is known in peers list
	if msg.SenderID != "" && msg.File != nil && msg.File.SourcePort > 0 {
		a.store.UpsertPeer(Peer{
			DeviceID: msg.SenderID,
			Name:     msg.SenderName,
			Platform: msg.SenderPlatform,
			IP:       srcIP,
			Port:     msg.File.SourcePort,
		})
	}

	saved := a.saveAndEmitMessage(msg, true)

	// KEY RULE: Only "所有人" (public) files are automatically saved on PC!
	if saved.Scope == "public" && saved.Kind == "file" && saved.File != nil && cfg.ArchiveEnabled {
		if saved.File.ArchivedByDeviceID == "" {
			_ = a.transfers.StartDownload(saved.ID, cfg.PublicDir, true)
		}
	}

	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleP2PArchiveNotify(w http.ResponseWriter, r *http.Request) {
	var n ArchiveNotify
	if json.NewDecoder(r.Body).Decode(&n) != nil || n.MessageID == "" {
		http.Error(w, "invalid notify", http.StatusBadRequest)
		return
	}
	msg, ok := a.store.GetMessage(n.MessageID)
	if !ok || msg.File == nil {
		writeJSON(w, map[string]any{"ok": true})
		return
	}
	msg.File.ArchivedByDeviceID = n.ArchivedByDeviceID
	msg.File.ArchivedByName = n.ArchivedByName
	msg.File.ArchivedIP = remoteIP(r)
	msg.File.ArchivedPort = n.ArchivedPort
	if msg.File.Status != "completed" && msg.File.Status != "transferring" {
		msg.File.Status = "archived"
	}
	a.saveAndEmitMessage(msg, true)
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleP2PTransferStatus(w http.ResponseWriter, r *http.Request) {
	var n TransferStatusNotify
	if json.NewDecoder(r.Body).Decode(&n) != nil || n.MessageID == "" {
		http.Error(w, "invalid status", http.StatusBadRequest)
		return
	}
	msg, ok := a.store.GetMessage(n.MessageID)
	if !ok || msg.File == nil {
		writeJSON(w, map[string]any{"ok": true})
		return
	}
	msg.File.Status = n.Status
	msg.File.BytesTransferred = n.BytesTransferred
	msg.File.SpeedBps = n.SpeedBps
	persist := n.Status != "transferring"
	a.saveAndEmitMessage(msg, persist)
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleP2PPublicSync(w http.ResponseWriter, r *http.Request) {
	since, _ := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
	msgs := a.store.PublicMessagesSince(since)
	writeJSON(w, msgs)
}

func (a *App) handleP2PServeFile(w http.ResponseWriter, r *http.Request) {
	fileID := strings.TrimPrefix(r.URL.Path, "/p2p/files/")
	if fileID == "" || strings.Contains(fileID, "/") {
		http.Error(w, "invalid fileId", http.StatusBadRequest)
		return
	}
	a.transfers.ServeFile(w, r, fileID)
}

func (a *App) syncPublicFromPeer(peer Peer) {
	url := fmt.Sprintf("http://%s:%d/p2p/public/sync?since=0", peer.IP, peer.Port)
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return
	}
	resp, err := a.transfers.client.Do(req)
	if err != nil {
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return
	}
	var list []Message
	if json.NewDecoder(resp.Body).Decode(&list) != nil || len(list) == 0 {
		return
	}
	cfg := a.store.Config()
	changed := false
	for _, m := range list {
		if _, exists := a.store.GetMessage(m.ID); exists {
			continue
		}
		m.RoomID = "all"
		if m.File != nil {
			if m.File.ArchivedByDeviceID == peer.DeviceID {
				m.File.ArchivedIP = peer.IP
				m.File.ArchivedPort = peer.Port
			}
			if m.File.SourceDeviceID == peer.DeviceID {
				m.File.SourceIP = peer.IP
				m.File.SourcePort = peer.Port
			}
			m.File.LocalPath = ""
		}
		saved := a.store.UpsertMessage(m, true)
		changed = true
		if cfg.ArchiveEnabled && saved.Kind == "file" && saved.File != nil && saved.File.ArchivedByDeviceID == "" {
			_ = a.transfers.StartDownload(saved.ID, cfg.PublicDir, true)
		}
	}
	if changed {
		a.broadcastSSE(map[string]any{"type": "sync"})
	}
}
