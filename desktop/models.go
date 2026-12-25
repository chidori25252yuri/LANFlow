package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"
)

type Config struct {
	DeviceID       string `json:"deviceId"`
	Name           string `json:"name"`
	Platform       string `json:"platform"`
	Port           int    `json:"port"`
	ArchiveEnabled bool   `json:"archiveEnabled"`
	NotifySystem   bool   `json:"notifySystem"`
	NotifyInApp    bool   `json:"notifyInApp"`
	PublicDir      string `json:"publicDir"`
	ReceivedDir    string `json:"receivedDir"`
}

type Peer struct {
	DeviceID       string `json:"deviceId"`
	Name           string `json:"name"`
	Platform       string `json:"platform"`
	IP             string `json:"ip"`
	Port           int    `json:"port"`
	ArchiveEnabled bool   `json:"archiveEnabled"`
	Online         bool   `json:"online"`
	LastSeen       int64  `json:"lastSeen"`
}

type FileMeta struct {
	FileID             string `json:"fileId"`
	Name               string `json:"name"`
	Size               int64  `json:"size"`
	Mime               string `json:"mime,omitempty"`
	SourceDeviceID     string `json:"sourceDeviceId"`
	SourceIP           string `json:"sourceIp"`
	SourcePort         int    `json:"sourcePort"`
	ArchivedByDeviceID string `json:"archivedByDeviceId,omitempty"`
	ArchivedByName     string `json:"archivedByName,omitempty"`
	ArchivedIP         string `json:"archivedIp,omitempty"`
	ArchivedPort       int    `json:"archivedPort,omitempty"`
	Status             string `json:"status"`
	BytesTransferred   int64  `json:"bytesTransferred"`
	SpeedBps           int64  `json:"speedBps"`
	LocalPath          string `json:"localPath,omitempty"`
}

type Message struct {
	ID             string    `json:"id"`
	RoomID         string    `json:"roomId"`
	Scope          string    `json:"scope"` // "public" | "direct"
	SenderID       string    `json:"senderId"`
	SenderName     string    `json:"senderName"`
	SenderPlatform string    `json:"senderPlatform"`
	TargetID       string    `json:"targetId,omitempty"`
	Kind           string    `json:"kind"` // "text" | "file"
	Text           string    `json:"text,omitempty"`
	Timestamp      int64     `json:"timestamp"`
	File           *FileMeta `json:"file,omitempty"`
}

type DiscoveryPacket struct {
	Type           string `json:"type"` // "hello" | "bye"
	Version        int    `json:"version"`
	DeviceID       string `json:"deviceId"`
	Name           string `json:"name"`
	Platform       string `json:"platform"`
	Port           int    `json:"port"`
	ArchiveEnabled bool   `json:"archiveEnabled"`
}

type ArchiveNotify struct {
	MessageID          string `json:"messageId"`
	FileID             string `json:"fileId"`
	ArchivedByDeviceID string `json:"archivedByDeviceId"`
	ArchivedByName     string `json:"archivedByName"`
	ArchivedPort       int    `json:"archivedPort"`
}

type TransferStatusNotify struct {
	MessageID        string `json:"messageId"`
	FileID           string `json:"fileId"`
	Status           string `json:"status"`
	BytesTransferred int64  `json:"bytesTransferred"`
	SpeedBps         int64  `json:"speedBps"`
}

type Store struct {
	mu       sync.RWMutex
	dataDir  string
	config   Config
	peers    map[string]*Peer
	messages map[string]*Message
	// fileID -> local absolute path on disk (for serving files we own or archived)
	fileRegistry map[string]string
}

func newUUID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%s-%s-%s-%s-%s",
		hex.EncodeToString(b[0:4]),
		hex.EncodeToString(b[4:6]),
		hex.EncodeToString(b[6:8]),
		hex.EncodeToString(b[8:10]),
		hex.EncodeToString(b[10:16]),
	)
}

func defaultPlatform() string {
	if runtime.GOOS == "windows" {
		return "windows"
	}
	return "linux"
}

func defaultDirs(baseDir string) (publicDir, receivedDir string) {
	publicDir = filepath.Join(baseDir, "Public")
	receivedDir = filepath.Join(baseDir, "Received")
	return
}

func NewStore(dataDir, baseDir string, portOverride int, nameOverride string, archiveFlag *bool) (*Store, error) {
	if err := os.MkdirAll(dataDir, 0o755); err != nil {
		return nil, err
	}
	s := &Store{
		dataDir:      dataDir,
		peers:        make(map[string]*Peer),
		messages:     make(map[string]*Message),
		fileRegistry: make(map[string]string),
	}

	cfgPath := filepath.Join(dataDir, "config.json")
	s.config.NotifySystem = true
	s.config.NotifyInApp = true
	if raw, err := os.ReadFile(cfgPath); err == nil {
		_ = json.Unmarshal(raw, &s.config)
	}
	if s.config.DeviceID == "" {
		s.config.DeviceID = newUUID()
		s.config.ArchiveEnabled = true
	}
	if s.config.Name == "" {
		host, err := os.Hostname()
		if err != nil || host == "" {
			host = "PC"
		}
		s.config.Name = host
	}
	s.config.Platform = defaultPlatform()
	if s.config.PublicDir == "" || s.config.ReceivedDir == "" {
		pub, rec := defaultDirs(baseDir)
		if s.config.PublicDir == "" {
			s.config.PublicDir = pub
		}
		if s.config.ReceivedDir == "" {
			s.config.ReceivedDir = rec
		}
	}
	if nameOverride != "" {
		s.config.Name = nameOverride
	}
	if portOverride > 0 {
		s.config.Port = portOverride
	}
	if archiveFlag != nil {
		s.config.ArchiveEnabled = *archiveFlag
	}

	_ = os.MkdirAll(s.config.PublicDir, 0o755)
	_ = os.MkdirAll(s.config.ReceivedDir, 0o755)

	// Load persisted messages
	msgPath := filepath.Join(dataDir, "messages.json")
	if raw, err := os.ReadFile(msgPath); err == nil {
		var list []*Message
		if json.Unmarshal(raw, &list) == nil {
			for _, m := range list {
				// Any previously interrupted transfer becomes paused on restart
				if m.File != nil && m.File.Status == "transferring" {
					m.File.Status = "paused"
					m.File.SpeedBps = 0
				}
				s.messages[m.ID] = m
				if m.File != nil && m.File.LocalPath != "" {
					if _, statErr := os.Stat(m.File.LocalPath); statErr == nil {
						s.fileRegistry[m.File.FileID] = m.File.LocalPath
					}
				}
			}
		}
	}

	// Load persisted peers (initially offline until UDP hello)
	peersPath := filepath.Join(dataDir, "peers.json")
	if raw, err := os.ReadFile(peersPath); err == nil {
		var list []*Peer
		if json.Unmarshal(raw, &list) == nil {
			for _, p := range list {
				if p.DeviceID != "" && p.DeviceID != s.config.DeviceID {
					p.Online = false
					s.peers[p.DeviceID] = p
				}
			}
		}
	}

	_ = s.saveConfigLocked()
	return s, nil
}

func atomicWriteJSON(path string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

func (s *Store) saveConfigLocked() error {
	return atomicWriteJSON(filepath.Join(s.dataDir, "config.json"), s.config)
}

func (s *Store) saveMessagesLocked() error {
	list := make([]*Message, 0, len(s.messages))
	for _, m := range s.messages {
		list = append(list, m)
	}
	return atomicWriteJSON(filepath.Join(s.dataDir, "messages.json"), list)
}

func (s *Store) savePeersLocked() error {
	list := make([]*Peer, 0, len(s.peers))
	for _, p := range s.peers {
		list = append(list, p)
	}
	return atomicWriteJSON(filepath.Join(s.dataDir, "peers.json"), list)
}

func (s *Store) Config() Config {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.config
}

func (s *Store) SetPort(port int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.config.Port = port
	_ = s.saveConfigLocked()
}

func (s *Store) UpdateConfig(name, publicDir string, archiveEnabled, notifySystem, notifyInApp *bool) Config {
	s.mu.Lock()
	defer s.mu.Unlock()
	if name != "" {
		s.config.Name = name
	}
	if publicDir != "" {
		s.config.PublicDir = publicDir
		_ = os.MkdirAll(publicDir, 0o755)
	}
	if archiveEnabled != nil {
		s.config.ArchiveEnabled = *archiveEnabled
	}
	if notifySystem != nil {
		s.config.NotifySystem = *notifySystem
	}
	if notifyInApp != nil {
		s.config.NotifyInApp = *notifyInApp
	}
	_ = s.saveConfigLocked()
	return s.config
}

func (s *Store) UpsertPeer(p Peer) (changed bool, newlyOnline bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if p.DeviceID == "" || p.DeviceID == s.config.DeviceID {
		return false, false
	}
	existing, ok := s.peers[p.DeviceID]
	if !ok {
		cp := p
		cp.Online = true
		cp.LastSeen = time.Now().UnixMilli()
		s.peers[p.DeviceID] = &cp
		_ = s.savePeersLocked()
		return true, true
	}
	wasOffline := !existing.Online
	if existing.Name != p.Name || existing.IP != p.IP || existing.Port != p.Port ||
		existing.Platform != p.Platform || existing.ArchiveEnabled != p.ArchiveEnabled || wasOffline {
		changed = true
	}
	existing.Name = p.Name
	existing.IP = p.IP
	existing.Port = p.Port
	existing.Platform = p.Platform
	existing.ArchiveEnabled = p.ArchiveEnabled
	existing.Online = true
	existing.LastSeen = time.Now().UnixMilli()
	if changed {
		_ = s.savePeersLocked()
	}
	return changed, wasOffline
}

func (s *Store) MarkPeerOffline(deviceID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if p, ok := s.peers[deviceID]; ok && p.Online {
		p.Online = false
		return true
	}
	return false
}

func (s *Store) ExpirePeers(timeout time.Duration) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UnixMilli()
	changed := false
	for _, p := range s.peers {
		if p.Online && now-p.LastSeen > timeout.Milliseconds() {
			p.Online = false
			changed = true
		}
	}
	return changed
}

func (s *Store) ListPeers() []Peer {
	s.mu.RLock()
	defer s.mu.RUnlock()
	res := make([]Peer, 0, len(s.peers))
	for _, p := range s.peers {
		res = append(res, *p)
	}
	return res
}

func (s *Store) GetPeer(deviceID string) (Peer, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if p, ok := s.peers[deviceID]; ok {
		return *p, true
	}
	return Peer{}, false
}

func (s *Store) UpsertMessage(m Message, persist bool) Message {
	s.mu.Lock()
	defer s.mu.Unlock()
	cp := m
	if m.File != nil {
		f := *m.File
		cp.File = &f
		if f.LocalPath != "" {
			s.fileRegistry[f.FileID] = f.LocalPath
		}
	}
	s.messages[cp.ID] = &cp
	if persist {
		_ = s.saveMessagesLocked()
	}
	return cp
}

func (s *Store) GetMessage(id string) (Message, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	m, ok := s.messages[id]
	if !ok {
		return Message{}, false
	}
	cp := *m
	if m.File != nil {
		f := *m.File
		cp.File = &f
	}
	return cp, true
}

func (s *Store) ListMessages() []Message {
	s.mu.RLock()
	defer s.mu.RUnlock()
	res := make([]Message, 0, len(s.messages))
	for _, m := range s.messages {
		cp := *m
		if m.File != nil {
			f := *m.File
			cp.File = &f
		}
		res = append(res, cp)
	}
	return res
}

func (s *Store) PublicMessagesSince(since int64) []Message {
	s.mu.RLock()
	defer s.mu.RUnlock()
	res := make([]Message, 0)
	for _, m := range s.messages {
		if m.Scope == "public" && m.Timestamp > since {
			cp := *m
			if m.File != nil {
				f := *m.File
				// Never leak our private LocalPath to remote peers
				f.LocalPath = ""
				cp.File = &f
			}
			res = append(res, cp)
		}
	}
	return res
}

func (s *Store) LatestPublicTimestamp() int64 {
	s.mu.RLock()
	defer s.mu.RUnlock()
	var maxTs int64
	for _, m := range s.messages {
		if m.Scope == "public" && m.Timestamp > maxTs {
			maxTs = m.Timestamp
		}
	}
	return maxTs
}

func (s *Store) RegisterFile(fileID, localPath string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.fileRegistry[fileID] = localPath
}

func (s *Store) LookupFile(fileID string) (string, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	p, ok := s.fileRegistry[fileID]
	return p, ok
}
