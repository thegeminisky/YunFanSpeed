package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

type AppConfig struct {
	ListenAddr     string   `json:"listenAddr"`
	BasePath       string   `json:"basePath"`
	APIToken       string   `json:"apiToken"`
	StatePath      string   `json:"statePath"`
	XrayConfigPath string   `json:"xrayConfigPath"`
	WarpConfigPath string   `json:"warpConfigPath"`
	XrayBin        string   `json:"xrayBin"`
	XrayAPIPort    int      `json:"xrayApiPort"`
	RestartCmd     []string `json:"restartCmd"`
	PanelRestart   []string `json:"panelRestartCmd,omitempty"`
}

type InboundRecord struct {
	Id                    int    `json:"id"`
	Up                    int64  `json:"up"`
	Down                  int64  `json:"down"`
	Total                 int64  `json:"total"`
	Remark                string `json:"remark"`
	SubSortIndex          int    `json:"subSortIndex"`
	ExcludeFromSub        bool   `json:"excludeFromSub"`
	Enable                bool   `json:"enable"`
	ExpiryTime            int64  `json:"expiryTime"`
	TrafficReset          string `json:"trafficReset"`
	TrafficResetDay       int    `json:"trafficResetDay"`
	LastTrafficResetTime  int64  `json:"lastTrafficResetTime"`
	PreserveClientTraffic *bool  `json:"preserveClientTraffic,omitempty"`
	Listen                string `json:"listen"`
	Port                  int    `json:"port"`
	Protocol              string `json:"protocol"`
	Settings              string `json:"settings"`
	StreamSettings        string `json:"streamSettings"`
	Tag                   string `json:"tag"`
	Sniffing              string `json:"sniffing"`
	ShareAddrStrategy     string `json:"shareAddrStrategy"`
	ShareAddr             string `json:"shareAddr"`
	DisableFlow           bool   `json:"disableFlow"`
	OriginNodeGuid        string `json:"originNodeGuid,omitempty"`
}

type ClientStatRecord struct {
	ID           int    `json:"id"`
	InboundID    int    `json:"inboundId"`
	Email        string `json:"email"`
	Enable       bool   `json:"enable"`
	Up           int64  `json:"up"`
	Down         int64  `json:"down"`
	Total        int64  `json:"total"`
	ExpiryTime   int64  `json:"expiryTime"`
	Reset        int    `json:"reset"`
	ResetDay     int    `json:"resetDay"`
	ResetWeekday int    `json:"resetWeekday"`
	ResetMax     int    `json:"resetMax"`
	ResetCount   int    `json:"resetCount"`
	LastOnline   int64  `json:"lastOnline"`
}

// Wire representation of Inbound matching 3x-ui 3.12.0 model.Inbound.MarshalJSON.
type wireInboundJSON struct {
	Id                    int                `json:"id"`
	Up                    int64              `json:"up"`
	Down                  int64              `json:"down"`
	Total                 int64              `json:"total"`
	Remark                string             `json:"remark"`
	SubSortIndex          int                `json:"subSortIndex"`
	ExcludeFromSub        bool               `json:"excludeFromSub"`
	Enable                bool               `json:"enable"`
	ExpiryTime            int64              `json:"expiryTime"`
	TrafficReset          string             `json:"trafficReset"`
	TrafficResetDay       int                `json:"trafficResetDay"`
	LastTrafficResetTime  int64              `json:"lastTrafficResetTime"`
	ClientStats           []ClientStatRecord `json:"clientStats"`
	PreserveClientTraffic *bool              `json:"preserveClientTraffic,omitempty"`
	Listen                string             `json:"listen"`
	Port                  int                `json:"port"`
	Protocol              string             `json:"protocol"`
	Settings              json.RawMessage    `json:"settings"`
	StreamSettings        json.RawMessage    `json:"streamSettings"`
	Tag                   string             `json:"tag"`
	Sniffing              json.RawMessage    `json:"sniffing"`
	ShareAddrStrategy     string             `json:"shareAddrStrategy"`
	ShareAddr             string             `json:"shareAddr"`
	DisableFlow           bool               `json:"disableFlow"`
	OriginNodeGuid        string             `json:"originNodeGuid,omitempty"`
}

func jsonStringToRaw(s string) json.RawMessage {
	t := strings.TrimSpace(s)
	if t == "" {
		return json.RawMessage("null")
	}
	if json.Valid([]byte(t)) {
		return json.RawMessage(t)
	}
	b, _ := json.Marshal(s)
	return b
}

type persistedState struct {
	PanelGuid     string                       `json:"panelGuid"`
	NextInboundID int                          `json:"nextInboundId"`
	NextClientID  int                          `json:"nextClientId"`
	Inbounds      []*InboundRecord             `json:"inbounds"`
	ClientStats   map[string]*ClientStatRecord `json:"clientStats"`
}

type Store struct {
	mu            sync.RWMutex
	cfg           *AppConfig
	bootID        string
	state         persistedState
	dirtyTraffic  bool
	onlineEmails  map[string]time.Time // email -> last active time
	activeInbound map[string]time.Time // tag -> last active time
}

func newUUIDv4() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%08x-%04x-%04x-%04x-%012x",
		b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}

func NewStore(cfg *AppConfig) (*Store, error) {
	s := &Store{
		cfg:           cfg,
		bootID:        newUUIDv4(),
		onlineEmails:  make(map[string]time.Time),
		activeInbound: make(map[string]time.Time),
		state: persistedState{
			NextInboundID: 1,
			NextClientID:  1,
			Inbounds:      []*InboundRecord{},
			ClientStats:   map[string]*ClientStatRecord{},
		},
	}
	if cfg.StatePath != "" {
		if raw, err := os.ReadFile(cfg.StatePath); err == nil && len(raw) > 0 {
			if err := json.Unmarshal(raw, &s.state); err != nil {
				return nil, fmt.Errorf("load state %s: %w", cfg.StatePath, err)
			}
		}
	}
	if s.state.PanelGuid == "" {
		s.state.PanelGuid = newUUIDv4()
	}
	if s.state.NextInboundID < 1 {
		s.state.NextInboundID = 1
	}
	if s.state.NextClientID < 1 {
		s.state.NextClientID = 1
	}
	if s.state.Inbounds == nil {
		s.state.Inbounds = []*InboundRecord{}
	}
	if s.state.ClientStats == nil {
		s.state.ClientStats = map[string]*ClientStatRecord{}
	}
	s.reconcileClientStatsLocked()
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *Store) PanelGuid() string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.state.PanelGuid
}

func (s *Store) saveLocked() error {
	if s.cfg.StatePath == "" {
		return nil
	}
	if err := os.MkdirAll(filepath.Dir(s.cfg.StatePath), 0755); err != nil {
		return err
	}
	data, err := json.MarshalIndent(&s.state, "", "  ")
	if err != nil {
		return err
	}
	tmp := s.cfg.StatePath + ".tmp"
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0600)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		os.Remove(tmp)
		return err
	}
	s.dirtyTraffic = false
	return os.Rename(tmp, s.cfg.StatePath)
}

func (s *Store) FlushTrafficIfDirty() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.dirtyTraffic {
		return nil
	}
	return s.saveLocked()
}

func (s *Store) InboundsSnapshot() []*InboundRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*InboundRecord, len(s.state.Inbounds))
	for i, ib := range s.state.Inbounds {
		cp := *ib
		out[i] = &cp
	}
	return out
}

func extractClientsFromSettings(settings string) []map[string]any {
	if strings.TrimSpace(settings) == "" {
		return nil
	}
	var m map[string]any
	if err := json.Unmarshal([]byte(settings), &m); err != nil {
		return nil
	}
	raw, ok := m["clients"].([]any)
	if !ok {
		return nil
	}
	out := make([]map[string]any, 0, len(raw))
	for _, item := range raw {
		if cm, ok := item.(map[string]any); ok {
			out = append(out, cm)
		}
	}
	return out
}

func asInt64(v any) int64 {
	switch t := v.(type) {
	case float64:
		return int64(t)
	case int64:
		return t
	case int:
		return int64(t)
	case json.Number:
		i, _ := t.Int64()
		return i
	case string:
		i, _ := strconv.ParseInt(strings.TrimSpace(t), 10, 64)
		return i
	}
	return 0
}

func asInt(v any) int {
	return int(asInt64(v))
}

func asBoolDefault(v any, def bool) bool {
	if b, ok := v.(bool); ok {
		return b
	}
	return def
}

// reconcileClientStatsLocked ensures every client referenced in any inbound has
// a stable ClientStatRecord with ID > 0 and valid home InboundID.
func (s *Store) reconcileClientStatsLocked() {
	sort.Slice(s.state.Inbounds, func(i, j int) bool { return s.state.Inbounds[i].Id < s.state.Inbounds[j].Id })
	ibExists := make(map[int]bool, len(s.state.Inbounds))
	for _, ib := range s.state.Inbounds {
		ibExists[ib.Id] = true
		if ib.OriginNodeGuid == "" {
			ib.OriginNodeGuid = s.state.PanelGuid
		}
	}

	attachedHome := make(map[string]int)
	clientMeta := make(map[string]map[string]any)
	for _, ib := range s.state.Inbounds {
		for _, cm := range extractClientsFromSettings(ib.Settings) {
			email, _ := cm["email"].(string)
			email = strings.TrimSpace(email)
			if email == "" {
				continue
			}
			if _, ok := attachedHome[email]; !ok {
				attachedHome[email] = ib.Id
			}
			if _, ok := clientMeta[email]; !ok {
				clientMeta[email] = cm
			}
		}
	}

	// Ensure existing stats have valid IDs and update home inbound + metadata.
	for email, homeID := range attachedHome {
		cm := clientMeta[email]
		st, ok := s.state.ClientStats[email]
		if !ok {
			st = &ClientStatRecord{
				ID:        s.state.NextClientID,
				InboundID: homeID,
				Email:     email,
				Enable:    true,
			}
			s.state.NextClientID++
			s.state.ClientStats[email] = st
		}
		if st.ID <= 0 {
			st.ID = s.state.NextClientID
			s.state.NextClientID++
		}
		if !ibExists[st.InboundID] {
			st.InboundID = homeID
		}
		st.Enable = asBoolDefault(cm["enable"], true)
		st.Total = asInt64(cm["totalGB"])
		st.ExpiryTime = asInt64(cm["expiryTime"])
		st.Reset = asInt(cm["reset"])
	}

	// Prune stats for emails no longer attached to any inbound so snapshot stays tight.
	for email := range s.state.ClientStats {
		if _, ok := attachedHome[email]; !ok {
			delete(s.state.ClientStats, email)
		}
	}
}

func (s *Store) ListWireInbounds() []wireInboundJSON {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.buildWireInboundsLocked(false)
}

func (s *Store) buildWireInboundsLocked(zeroCounters bool) []wireInboundJSON {
	out := make([]wireInboundJSON, 0, len(s.state.Inbounds))
	for _, ib := range s.state.Inbounds {
		stats := make([]ClientStatRecord, 0)
		if !zeroCounters {
			seen := make(map[string]bool)
			for _, cm := range extractClientsFromSettings(ib.Settings) {
				email, _ := cm["email"].(string)
				if email == "" || seen[email] {
					continue
				}
				seen[email] = true
				if cs, ok := s.state.ClientStats[email]; ok {
					cp := *cs
					stats = append(stats, cp)
				}
			}
		}
		up, down := ib.Up, ib.Down
		if zeroCounters {
			up, down = 0, 0
		}
		guid := ib.OriginNodeGuid
		if guid == "" {
			guid = s.state.PanelGuid
		}
		out = append(out, wireInboundJSON{
			Id:                    ib.Id,
			Up:                    up,
			Down:                  down,
			Total:                 ib.Total,
			Remark:                ib.Remark,
			SubSortIndex:          ib.SubSortIndex,
			ExcludeFromSub:        ib.ExcludeFromSub,
			Enable:                ib.Enable,
			ExpiryTime:            ib.ExpiryTime,
			TrafficReset:          ib.TrafficReset,
			TrafficResetDay:       ib.TrafficResetDay,
			LastTrafficResetTime:  ib.LastTrafficResetTime,
			ClientStats:           stats,
			PreserveClientTraffic: ib.PreserveClientTraffic,
			Listen:                ib.Listen,
			Port:                  ib.Port,
			Protocol:              ib.Protocol,
			Settings:              jsonStringToRaw(ib.Settings),
			StreamSettings:        jsonStringToRaw(ib.StreamSettings),
			Tag:                   ib.Tag,
			Sniffing:              jsonStringToRaw(ib.Sniffing),
			ShareAddrStrategy:     ib.ShareAddrStrategy,
			ShareAddr:             ib.ShareAddr,
			DisableFlow:           ib.DisableFlow,
			OriginNodeGuid:        guid,
		})
	}
	return out
}

type nodeSnapshotAttachment struct {
	InboundID int    `json:"inboundId"`
	Email     string `json:"email"`
}

type nodeSnapshotStructure struct {
	Inbounds    []wireInboundJSON        `json:"inbounds"`
	Attachments []nodeSnapshotAttachment `json:"attachments"`
}

type nodeInboundTraffic struct {
	ID   int   `json:"id"`
	Up   int64 `json:"up"`
	Down int64 `json:"down"`
}

type nodeTrafficSnapshotV1 struct {
	Version           int                    `json:"version"`
	Revision          string                 `json:"revision"`
	Structure         *nodeSnapshotStructure `json:"structure,omitempty"`
	InboundTraffic    []nodeInboundTraffic   `json:"inboundTraffic"`
	Clients           []ClientStatRecord     `json:"clients"`
	OnlineEmails      []string               `json:"onlineEmails"`
	OnlineTree        map[string][]string    `json:"onlineTree"`
	ActiveInboundTree map[string][]string    `json:"activeInboundTree"`
	LastOnlineMap     map[string]int64       `json:"lastOnlineMap"`
}

const onlineGraceWindow = 30 * time.Second

func (s *Store) onlineSnapshotLocked() (emails []string, onlineTree map[string][]string, activeTree map[string][]string, lastOnline map[string]int64) {
	now := time.Now()
	emails = make([]string, 0)
	for em, ts := range s.onlineEmails {
		if now.Sub(ts) <= onlineGraceWindow {
			emails = append(emails, em)
		} else {
			delete(s.onlineEmails, em)
		}
	}
	sort.Strings(emails)

	tags := make([]string, 0)
	for tag, ts := range s.activeInbound {
		if now.Sub(ts) <= onlineGraceWindow {
			tags = append(tags, tag)
		} else {
			delete(s.activeInbound, tag)
		}
	}
	sort.Strings(tags)

	onlineTree = map[string][]string{}
	if len(emails) > 0 {
		onlineTree[s.state.PanelGuid] = emails
	}
	activeTree = map[string][]string{}
	if len(tags) > 0 {
		activeTree[s.state.PanelGuid] = tags
	}
	lastOnline = make(map[string]int64, len(s.state.ClientStats))
	for em, cs := range s.state.ClientStats {
		if cs.LastOnline > 0 {
			lastOnline[em] = cs.LastOnline
		}
	}
	return
}

func (s *Store) BuildTrafficSnapshot(knownRevision string) *nodeTrafficSnapshotV1 {
	s.mu.Lock()
	defer s.mu.Unlock()

	ibTraffic := make([]nodeInboundTraffic, 0, len(s.state.Inbounds))
	attachments := make([]nodeSnapshotAttachment, 0)
	for _, ib := range s.state.Inbounds {
		ibTraffic = append(ibTraffic, nodeInboundTraffic{
			ID:   ib.Id,
			Up:   ib.Up,
			Down: ib.Down,
		})
		seen := make(map[string]bool)
		var ems []string
		for _, cm := range extractClientsFromSettings(ib.Settings) {
			em, _ := cm["email"].(string)
			em = strings.TrimSpace(em)
			if em != "" && !seen[em] {
				seen[em] = true
				ems = append(ems, em)
			}
		}
		sort.Strings(ems)
		for _, em := range ems {
			attachments = append(attachments, nodeSnapshotAttachment{InboundID: ib.Id, Email: em})
		}
	}

	clients := make([]ClientStatRecord, 0, len(s.state.ClientStats))
	for _, cs := range s.state.ClientStats {
		clients = append(clients, *cs)
	}
	sort.Slice(clients, func(i, j int) bool { return clients[i].ID < clients[j].ID })

	wireInbounds := s.buildWireInboundsLocked(true)

	// Hash structure + client identities/lifecycle (excluding Up/Down/LastOnline)
	h := sha256.New()
	enc := json.NewEncoder(h)
	_ = enc.Encode(s.bootID)
	_ = enc.Encode(s.state.PanelGuid)
	_ = enc.Encode(wireInbounds)
	_ = enc.Encode(attachments)
	for _, c := range clients {
		c.Up = 0
		c.Down = 0
		c.LastOnline = 0
		_ = enc.Encode(c)
	}
	rev := hex.EncodeToString(h.Sum(nil))

	emails, onlineTree, activeTree, lastOnline := s.onlineSnapshotLocked()

	snap := &nodeTrafficSnapshotV1{
		Version:           1,
		Revision:          rev,
		InboundTraffic:    ibTraffic,
		Clients:           clients,
		OnlineEmails:      emails,
		OnlineTree:        onlineTree,
		ActiveInboundTree: activeTree,
		LastOnlineMap:     lastOnline,
	}
	if rev != knownRevision {
		snap.Structure = &nodeSnapshotStructure{
			Inbounds:    wireInbounds,
			Attachments: attachments,
		}
	}
	return snap
}

func (s *Store) ApplyXrayStats(stats []xrayStat) {
	if len(stats) == 0 {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	nowMs := now.UnixMilli()

	ibByTag := make(map[string]*InboundRecord, len(s.state.Inbounds))
	for _, ib := range s.state.Inbounds {
		ibByTag[ib.Tag] = ib
	}

	changed := false
	for _, st := range stats {
		if st.Value <= 0 {
			continue
		}
		parts := strings.Split(st.Name, ">>>")
		if len(parts) != 4 || parts[2] != "traffic" {
			continue
		}
		kind, name, dir := parts[0], parts[1], parts[3]
		switch kind {
		case "inbound":
			if ib, ok := ibByTag[name]; ok {
				if dir == "uplink" {
					ib.Up += st.Value
				} else if dir == "downlink" {
					ib.Down += st.Value
				}
				s.activeInbound[name] = now
				changed = true
			}
		case "user":
			if cs, ok := s.state.ClientStats[name]; ok {
				if dir == "uplink" {
					cs.Up += st.Value
				} else if dir == "downlink" {
					cs.Down += st.Value
				}
				cs.LastOnline = nowMs
				s.onlineEmails[name] = now
				changed = true
			}
		}
	}
	if changed {
		s.dirtyTraffic = true
	}
}

func (s *Store) AddInbound(ib *InboundRecord) (*wireInboundJSON, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if ib.Tag == "" {
		ib.Tag = fmt.Sprintf("inbound-%s:%d", ib.Listen, ib.Port)
	}
	// If tag already exists, treat as update (idempotent for master retries)
	for _, existing := range s.state.Inbounds {
		if existing.Tag == ib.Tag {
			ib.Id = existing.Id
			ib.Up = existing.Up
			ib.Down = existing.Down
			ib.OriginNodeGuid = s.state.PanelGuid
			*existing = *ib
			s.reconcileClientStatsLocked()
			if err := s.saveLocked(); err != nil {
				return nil, err
			}
			wire := s.wireForIDLocked(existing.Id)
			return wire, nil
		}
	}

	ib.Id = s.state.NextInboundID
	s.state.NextInboundID++
	ib.OriginNodeGuid = s.state.PanelGuid
	if ib.TrafficReset == "" {
		ib.TrafficReset = "never"
	}
	if ib.TrafficResetDay <= 0 {
		ib.TrafficResetDay = 1
	}
	if ib.SubSortIndex == 0 {
		ib.SubSortIndex = 1
	}
	if ib.ShareAddrStrategy == "" {
		ib.ShareAddrStrategy = "node"
	}
	s.state.Inbounds = append(s.state.Inbounds, ib)
	s.reconcileClientStatsLocked()
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	return s.wireForIDLocked(ib.Id), nil
}

func (s *Store) UpdateInbound(id int, in *InboundRecord) (*wireInboundJSON, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, existing := range s.state.Inbounds {
		if existing.Id == id {
			in.Id = id
			in.Up = existing.Up
			in.Down = existing.Down
			in.OriginNodeGuid = s.state.PanelGuid
			if in.Tag == "" {
				in.Tag = existing.Tag
			}
			if in.TrafficReset == "" {
				in.TrafficReset = "never"
			}
			if in.TrafficResetDay <= 0 {
				in.TrafficResetDay = 1
			}
			if in.ShareAddrStrategy == "" {
				in.ShareAddrStrategy = "node"
			}
			*existing = *in
			s.reconcileClientStatsLocked()
			if err := s.saveLocked(); err != nil {
				return nil, err
			}
			return s.wireForIDLocked(id), nil
		}
	}
	return nil, fmt.Errorf("inbound %d not found", id)
}

func (s *Store) DelInbound(id int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i, ib := range s.state.Inbounds {
		if ib.Id == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return nil
	}
	s.state.Inbounds = append(s.state.Inbounds[:idx], s.state.Inbounds[idx+1:]...)
	s.reconcileClientStatsLocked()
	return s.saveLocked()
}

func (s *Store) SetInboundSubSortIndex(id, sortIdx int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, ib := range s.state.Inbounds {
		if ib.Id == id {
			ib.SubSortIndex = sortIdx
			return s.saveLocked()
		}
	}
	return fmt.Errorf("inbound %d not found", id)
}

func (s *Store) ResetInboundTraffic(id int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, ib := range s.state.Inbounds {
		if ib.Id == id {
			ib.Up = 0
			ib.Down = 0
			return s.saveLocked()
		}
	}
	return nil
}

func (s *Store) ResetAllTraffics() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, ib := range s.state.Inbounds {
		ib.Up = 0
		ib.Down = 0
	}
	for _, cs := range s.state.ClientStats {
		cs.Up = 0
		cs.Down = 0
	}
	return s.saveLocked()
}

func (s *Store) ResetClientTraffics(emails []string) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	affected := 0
	for _, em := range emails {
		if cs, ok := s.state.ClientStats[em]; ok {
			cs.Up = 0
			cs.Down = 0
			affected++
		}
	}
	return affected, s.saveLocked()
}

func (s *Store) AddClientToInbounds(client map[string]any, inboundIDs []int) error {
	email, _ := client["email"].(string)
	email = strings.TrimSpace(email)
	if email == "" {
		return fmt.Errorf("client email is required")
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	idSet := make(map[int]bool, len(inboundIDs))
	for _, id := range inboundIDs {
		idSet[id] = true
	}
	for _, ib := range s.state.Inbounds {
		if !idSet[ib.Id] {
			continue
		}
		if err := upsertInboundClient(ib, email, client); err != nil {
			return err
		}
	}
	s.reconcileClientStatsLocked()
	return s.saveLocked()
}

func (s *Store) UpdateClient(oldEmail string, client map[string]any, inboundIDs []int) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	newEmail, _ := client["email"].(string)
	newEmail = strings.TrimSpace(newEmail)
	if newEmail == "" {
		newEmail = oldEmail
		client["email"] = newEmail
	}
	idSet := make(map[int]bool, len(inboundIDs))
	for _, id := range inboundIDs {
		idSet[id] = true
	}

	for _, ib := range s.state.Inbounds {
		if len(idSet) > 0 && !idSet[ib.Id] {
			continue
		}
		if err := replaceInboundClient(ib, oldEmail, client); err != nil {
			return err
		}
	}
	if oldEmail != newEmail {
		if cs, ok := s.state.ClientStats[oldEmail]; ok {
			cs.Email = newEmail
			s.state.ClientStats[newEmail] = cs
			delete(s.state.ClientStats, oldEmail)
		}
	}
	s.reconcileClientStatsLocked()
	return s.saveLocked()
}

func (s *Store) DetachClient(email string, inboundIDs []int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idSet := make(map[int]bool, len(inboundIDs))
	for _, id := range inboundIDs {
		idSet[id] = true
	}
	for _, ib := range s.state.Inbounds {
		if len(idSet) > 0 && !idSet[ib.Id] {
			continue
		}
		removeInboundClient(ib, email)
	}
	s.reconcileClientStatsLocked()
	return s.saveLocked()
}

func (s *Store) DeleteClient(email string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, ib := range s.state.Inbounds {
		removeInboundClient(ib, email)
	}
	delete(s.state.ClientStats, email)
	delete(s.onlineEmails, email)
	s.reconcileClientStatsLocked()
	return s.saveLocked()
}

func (s *Store) wireForIDLocked(id int) *wireInboundJSON {
	for _, w := range s.buildWireInboundsLocked(false) {
		if w.Id == id {
			cp := w
			return &cp
		}
	}
	return nil
}

func upsertInboundClient(ib *InboundRecord, email string, client map[string]any) error {
	m := map[string]any{}
	if strings.TrimSpace(ib.Settings) != "" {
		if err := json.Unmarshal([]byte(ib.Settings), &m); err != nil {
			return err
		}
	}
	var list []any
	if existing, ok := m["clients"].([]any); ok {
		list = existing
	}
	replaced := false
	for i, item := range list {
		if cm, ok := item.(map[string]any); ok {
			if em, _ := cm["email"].(string); em == email {
				list[i] = client
				replaced = true
				break
			}
		}
	}
	if !replaced {
		list = append(list, client)
	}
	m["clients"] = list
	b, err := json.Marshal(m)
	if err != nil {
		return err
	}
	ib.Settings = string(b)
	return nil
}

func replaceInboundClient(ib *InboundRecord, oldEmail string, client map[string]any) error {
	m := map[string]any{}
	if strings.TrimSpace(ib.Settings) != "" {
		if err := json.Unmarshal([]byte(ib.Settings), &m); err != nil {
			return err
		}
	}
	list, ok := m["clients"].([]any)
	if !ok {
		return nil
	}
	changed := false
	for i, item := range list {
		if cm, ok := item.(map[string]any); ok {
			if em, _ := cm["email"].(string); em == oldEmail {
				// Merge fields so partial updates preserve existing keys
				merged := make(map[string]any, len(cm)+len(client))
				for k, v := range cm {
					merged[k] = v
				}
				for k, v := range client {
					merged[k] = v
				}
				list[i] = merged
				changed = true
				break
			}
		}
	}
	if !changed {
		return nil
	}
	m["clients"] = list
	b, err := json.Marshal(m)
	if err != nil {
		return err
	}
	ib.Settings = string(b)
	return nil
}

func removeInboundClient(ib *InboundRecord, email string) {
	m := map[string]any{}
	if strings.TrimSpace(ib.Settings) == "" || json.Unmarshal([]byte(ib.Settings), &m) != nil {
		return
	}
	list, ok := m["clients"].([]any)
	if !ok {
		return
	}
	next := make([]any, 0, len(list))
	changed := false
	for _, item := range list {
		if cm, ok := item.(map[string]any); ok {
			if em, _ := cm["email"].(string); em == email {
				changed = true
				continue
			}
		}
		next = append(next, item)
	}
	if !changed {
		return
	}
	m["clients"] = next
	if b, err := json.Marshal(m); err == nil {
		ib.Settings = string(b)
	}
}

func (s *Store) OnlineViews() (emails []string, onlineTree map[string][]string, activeTree map[string][]string, lastOnline map[string]int64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.onlineSnapshotLocked()
}
