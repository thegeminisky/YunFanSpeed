package main

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	nodeCapsHeader = "X-3x-Node-Caps"
	nodeCapsValue  = "traffic-snapshot-v1"
	hashHeader     = "X-Config-Sha256"
	maxReqBody     = 8 << 20
)

type Server struct {
	cfg       *AppConfig
	store     *Store
	sampler   *sysSampler
	stats     *xrayStatsClient
	applyMu   sync.Mutex
	apiPrefix string
}

func NewServer(cfg *AppConfig, store *Store) *Server {
	bp := strings.TrimSpace(cfg.BasePath)
	if !strings.HasPrefix(bp, "/") {
		bp = "/" + bp
	}
	if !strings.HasSuffix(bp, "/") {
		bp += "/"
	}
	var statsClient *xrayStatsClient
	if cfg.XrayAPIPort > 0 {
		statsClient = newXrayStatsClient(fmt.Sprintf("127.0.0.1:%d", cfg.XrayAPIPort))
	}
	return &Server{
		cfg:       cfg,
		store:     store,
		sampler:   newSysSampler(cfg.XrayBin),
		stats:     statsClient,
		apiPrefix: bp + "panel/api",
	}
}

func writeEnvelope(w http.ResponseWriter, status int, success bool, msg string, obj any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set(nodeCapsHeader, nodeCapsValue)
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"success": success,
		"msg":     msg,
		"obj":     obj,
	})
}

func (s *Server) authenticate(w http.ResponseWriter, r *http.Request) bool {
	auth := r.Header.Get("Authorization")
	if !strings.HasPrefix(auth, "Bearer ") {
		w.WriteHeader(http.StatusNotFound)
		return false
	}
	tok := strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
	if subtle.ConstantTimeCompare([]byte(tok), []byte(s.cfg.APIToken)) != 1 {
		w.WriteHeader(http.StatusUnauthorized)
		return false
	}
	return true
}

func readVerifiedBody(r *http.Request) ([]byte, error) {
	raw, err := io.ReadAll(io.LimitReader(r.Body, maxReqBody+1))
	if err != nil {
		return nil, err
	}
	if len(raw) > maxReqBody {
		return nil, fmt.Errorf("request body too large")
	}
	if expected := strings.TrimSpace(r.Header.Get(hashHeader)); expected != "" {
		sum := sha256.Sum256(raw)
		got := hex.EncodeToString(sum[:])
		if !strings.EqualFold(got, expected) {
			return nil, fmt.Errorf("X-Config-Sha256 mismatch")
		}
	}
	return raw, nil
}

func (s *Server) applyAndSync(forceRestart bool) error {
	s.applyMu.Lock()
	defer s.applyMu.Unlock()
	return applyXrayConfig(s.store.InboundsSnapshot(), s.cfg, forceRestart)
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if !strings.HasPrefix(r.URL.Path, s.apiPrefix+"/") {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	if !s.authenticate(w, r) {
		return
	}
	rel := strings.TrimPrefix(r.URL.Path, s.apiPrefix)

	switch {
	case rel == "/server/status" && r.Method == http.MethodGet:
		writeEnvelope(w, http.StatusOK, true, "", s.sampler.Snapshot(s.store.PanelGuid()))
	case rel == "/server/descendants" && r.Method == http.MethodGet:
		writeEnvelope(w, http.StatusOK, true, "", []any{})
	case rel == "/server/getWebCertFiles" && r.Method == http.MethodGet:
		writeEnvelope(w, http.StatusOK, true, "", map[string]string{"webCertFile": "", "webKeyFile": ""})
	case rel == "/server/clientIps" && r.Method == http.MethodGet:
		writeEnvelope(w, http.StatusOK, true, "", []any{})
	case rel == "/server/clientIps" && r.Method == http.MethodPost:
		_, _ = io.Copy(io.Discard, io.LimitReader(r.Body, maxReqBody))
		writeEnvelope(w, http.StatusOK, true, "success", nil)
	case rel == "/server/restartXrayService" && r.Method == http.MethodPost:
		if err := s.applyAndSync(true); err != nil {
			writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
			return
		}
		writeEnvelope(w, http.StatusOK, true, "success", nil)
	case rel == "/setting/restartPanel" && r.Method == http.MethodPost:
		writeEnvelope(w, http.StatusOK, true, "restarting", nil)
		if len(s.cfg.PanelRestart) > 0 {
			go func() {
				time.Sleep(2 * time.Second)
				_ = exec.Command(s.cfg.PanelRestart[0], s.cfg.PanelRestart[1:]...).Run()
			}()
		}
	case rel == "/hosts/list" && r.Method == http.MethodGet:
		writeEnvelope(w, http.StatusOK, true, "", []any{})

	// Inbounds
	case rel == "/inbounds/list" && r.Method == http.MethodGet:
		writeEnvelope(w, http.StatusOK, true, "", s.store.ListWireInbounds())
	case rel == "/inbounds/trafficSnapshot" && r.Method == http.MethodGet:
		snap := s.store.BuildTrafficSnapshot(r.URL.Query().Get("revision"))
		writeEnvelope(w, http.StatusOK, true, "", snap)
	case rel == "/inbounds/add" && r.Method == http.MethodPost:
		s.handleAddInbound(w, r)
	case strings.HasPrefix(rel, "/inbounds/update/") && r.Method == http.MethodPost:
		s.handleUpdateInbound(w, r, strings.TrimPrefix(rel, "/inbounds/update/"))
	case strings.HasPrefix(rel, "/inbounds/del/") && r.Method == http.MethodPost:
		s.handleDelInbound(w, strings.TrimPrefix(rel, "/inbounds/del/"))
	case rel == "/inbounds/resetAllTraffics" && r.Method == http.MethodPost:
		if err := s.store.ResetAllTraffics(); err != nil {
			writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
			return
		}
		writeEnvelope(w, http.StatusOK, true, "success", nil)
	case rel == "/inbounds/pushClientTraffics" && r.Method == http.MethodPost:
		if _, err := readVerifiedBody(r); err != nil {
			writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
			return
		}
		writeEnvelope(w, http.StatusOK, true, "success", nil)
	case strings.HasPrefix(rel, "/inbounds/") && strings.HasSuffix(rel, "/subSortIndex") && r.Method == http.MethodPost:
		idStr := strings.TrimSuffix(strings.TrimPrefix(rel, "/inbounds/"), "/subSortIndex")
		s.handleSubSortIndex(w, r, idStr)
	case strings.HasPrefix(rel, "/inbounds/") && strings.HasSuffix(rel, "/resetTraffic") && r.Method == http.MethodPost:
		idStr := strings.TrimSuffix(strings.TrimPrefix(rel, "/inbounds/"), "/resetTraffic")
		id, err := strconv.Atoi(idStr)
		if err != nil {
			writeEnvelope(w, http.StatusOK, false, "invalid inbound id", nil)
			return
		}
		_ = s.store.ResetInboundTraffic(id)
		writeEnvelope(w, http.StatusOK, true, "success", nil)

	// Clients
	case rel == "/clients/add" && r.Method == http.MethodPost:
		s.handleAddClient(w, r)
	case (rel == "/clients/update" || strings.HasPrefix(rel, "/clients/update/")) && r.Method == http.MethodPost:
		s.handleUpdateClient(w, r, strings.TrimPrefix(rel, "/clients/update"))
	case (rel == "/clients/del" || strings.HasPrefix(rel, "/clients/del/")) && r.Method == http.MethodPost:
		s.handleDeleteClient(w, r, strings.TrimPrefix(rel, "/clients/del"))
	case strings.HasPrefix(rel, "/clients/") && strings.HasSuffix(rel, "/detach") && r.Method == http.MethodPost:
		rawEmail := strings.TrimSuffix(strings.TrimPrefix(rel, "/clients/"), "/detach")
		email, _ := url.PathUnescape(rawEmail)
		s.handleDetachClient(w, r, email)
	case strings.HasPrefix(rel, "/clients/resetTraffic/") && r.Method == http.MethodPost:
		rawEmail := strings.TrimPrefix(rel, "/clients/resetTraffic/")
		email, _ := url.PathUnescape(rawEmail)
		_, err := s.store.ResetClientTraffics([]string{email})
		if err != nil {
			writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
			return
		}
		writeEnvelope(w, http.StatusOK, true, "success", nil)
	case rel == "/clients/bulkResetTraffic" && r.Method == http.MethodPost:
		raw, err := readVerifiedBody(r)
		if err != nil {
			writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
			return
		}
		var req struct {
			Emails []string `json:"emails"`
		}
		_ = json.Unmarshal(raw, &req)
		aff, err := s.store.ResetClientTraffics(req.Emails)
		if err != nil {
			writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
			return
		}
		writeEnvelope(w, http.StatusOK, true, "", map[string]int{"affected": aff})
	case rel == "/clients/onlines" && r.Method == http.MethodPost:
		emails, _, _, _ := s.store.OnlineViews()
		writeEnvelope(w, http.StatusOK, true, "", emails)
	case rel == "/clients/onlinesByGuid" && r.Method == http.MethodPost:
		_, onlineTree, _, _ := s.store.OnlineViews()
		writeEnvelope(w, http.StatusOK, true, "", onlineTree)
	case rel == "/clients/activeInbounds" && r.Method == http.MethodPost:
		_, _, activeTree, _ := s.store.OnlineViews()
		writeEnvelope(w, http.StatusOK, true, "", activeTree)
	case rel == "/clients/lastOnline" && r.Method == http.MethodPost:
		_, _, _, lastOnline := s.store.OnlineViews()
		writeEnvelope(w, http.StatusOK, true, "", lastOnline)
	case rel == "/clients/clientIpsByGuid" && r.Method == http.MethodPost:
		writeEnvelope(w, http.StatusOK, true, "", map[string]any{})
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

func parseInboundPayload(r *http.Request, raw []byte) (*InboundRecord, error) {
	ct := strings.ToLower(r.Header.Get("Content-Type"))
	ib := &InboundRecord{Enable: true}
	if strings.Contains(ct, "application/json") {
		var aux map[string]json.RawMessage
		if err := json.Unmarshal(raw, &aux); err != nil {
			return nil, err
		}
		ib.Total = rawToInt64(aux["total"])
		ib.Remark = rawToString(aux["remark"])
		ib.SubSortIndex = int(rawToInt64(aux["subSortIndex"]))
		ib.ExcludeFromSub = rawToBool(aux["excludeFromSub"], false)
		ib.Enable = rawToBool(aux["enable"], true)
		ib.ExpiryTime = rawToInt64(aux["expiryTime"])
		ib.Listen = rawToString(aux["listen"])
		ib.Port = int(rawToInt64(aux["port"]))
		ib.Protocol = rawToString(aux["protocol"])
		ib.Settings = rawToJSONText(aux["settings"])
		ib.StreamSettings = rawToJSONText(aux["streamSettings"])
		ib.Tag = rawToString(aux["tag"])
		ib.Sniffing = rawToJSONText(aux["sniffing"])
		ib.ShareAddrStrategy = rawToString(aux["shareAddrStrategy"])
		ib.ShareAddr = rawToString(aux["shareAddr"])
		ib.DisableFlow = rawToBool(aux["disableFlow"], false)
		ib.TrafficReset = rawToString(aux["trafficReset"])
		ib.TrafficResetDay = int(rawToInt64(aux["trafficResetDay"]))
		if v, ok := aux["preserveClientTraffic"]; ok {
			b := rawToBool(v, false)
			ib.PreserveClientTraffic = &b
		}
		return ib, nil
	}

	vals, err := url.ParseQuery(string(raw))
	if err != nil {
		return nil, err
	}
	ib.Total, _ = strconv.ParseInt(vals.Get("total"), 10, 64)
	ib.Remark = vals.Get("remark")
	ib.SubSortIndex, _ = strconv.Atoi(vals.Get("subSortIndex"))
	ib.ExcludeFromSub, _ = strconv.ParseBool(vals.Get("excludeFromSub"))
	if vals.Has("enable") {
		ib.Enable, _ = strconv.ParseBool(vals.Get("enable"))
	}
	ib.ExpiryTime, _ = strconv.ParseInt(vals.Get("expiryTime"), 10, 64)
	ib.Listen = vals.Get("listen")
	ib.Port, _ = strconv.Atoi(vals.Get("port"))
	ib.Protocol = vals.Get("protocol")
	ib.Settings = vals.Get("settings")
	ib.StreamSettings = vals.Get("streamSettings")
	ib.Tag = vals.Get("tag")
	ib.Sniffing = vals.Get("sniffing")
	ib.ShareAddrStrategy = vals.Get("shareAddrStrategy")
	ib.ShareAddr = vals.Get("shareAddr")
	ib.DisableFlow, _ = strconv.ParseBool(vals.Get("disableFlow"))
	ib.TrafficReset = vals.Get("trafficReset")
	ib.TrafficResetDay, _ = strconv.Atoi(vals.Get("trafficResetDay"))
	if vals.Has("preserveClientTraffic") {
		b, _ := strconv.ParseBool(vals.Get("preserveClientTraffic"))
		ib.PreserveClientTraffic = &b
	}
	return ib, nil
}

func rawToString(r json.RawMessage) string {
	var s string
	_ = json.Unmarshal(r, &s)
	return s
}

func rawToInt64(r json.RawMessage) int64 {
	var i int64
	if json.Unmarshal(r, &i) == nil {
		return i
	}
	var s string
	if json.Unmarshal(r, &s) == nil {
		i, _ = strconv.ParseInt(s, 10, 64)
	}
	return i
}

func rawToBool(r json.RawMessage, def bool) bool {
	if len(r) == 0 {
		return def
	}
	var b bool
	if json.Unmarshal(r, &b) == nil {
		return b
	}
	return def
}

func rawToJSONText(r json.RawMessage) string {
	t := strings.TrimSpace(string(r))
	if t == "" || t == "null" {
		return ""
	}
	if t[0] == '"' {
		var s string
		if json.Unmarshal(r, &s) == nil {
			return s
		}
	}
	return t
}

func (s *Server) handleAddInbound(w http.ResponseWriter, r *http.Request) {
	raw, err := readVerifiedBody(r)
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
		return
	}
	ib, err := parseInboundPayload(r, raw)
	if err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	wire, err := s.store.AddInbound(ib)
	if err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.applyAndSync(false); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", wire)
}

func (s *Server) handleUpdateInbound(w http.ResponseWriter, r *http.Request, idStr string) {
	id, err := strconv.Atoi(idStr)
	if err != nil {
		writeEnvelope(w, http.StatusOK, false, "invalid inbound id", nil)
		return
	}
	raw, err := readVerifiedBody(r)
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
		return
	}
	ib, err := parseInboundPayload(r, raw)
	if err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	wire, err := s.store.UpdateInbound(id, ib)
	if err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.applyAndSync(false); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", wire)
}

func (s *Server) handleDelInbound(w http.ResponseWriter, idStr string) {
	id, err := strconv.Atoi(idStr)
	if err != nil {
		writeEnvelope(w, http.StatusOK, false, "invalid inbound id", nil)
		return
	}
	if err := s.store.DelInbound(id); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.applyAndSync(false); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", id)
}

func (s *Server) handleSubSortIndex(w http.ResponseWriter, r *http.Request, idStr string) {
	id, err := strconv.Atoi(idStr)
	if err != nil {
		writeEnvelope(w, http.StatusOK, false, "invalid inbound id", nil)
		return
	}
	raw, err := readVerifiedBody(r)
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
		return
	}
	var sortIdx int
	if strings.Contains(strings.ToLower(r.Header.Get("Content-Type")), "application/json") {
		var body struct {
			SubSortIndex int `json:"subSortIndex"`
		}
		_ = json.Unmarshal(raw, &body)
		sortIdx = body.SubSortIndex
	} else {
		vals, _ := url.ParseQuery(string(raw))
		sortIdx, _ = strconv.Atoi(vals.Get("subSortIndex"))
	}
	if err := s.store.SetInboundSubSortIndex(id, sortIdx); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", nil)
}

func (s *Server) handleAddClient(w http.ResponseWriter, r *http.Request) {
	raw, err := readVerifiedBody(r)
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
		return
	}
	var req struct {
		Client     map[string]any `json:"client"`
		InboundIds []int          `json:"inboundIds"`
	}
	if err := json.Unmarshal(raw, &req); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.store.AddClientToInbounds(req.Client, req.InboundIds); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.applyAndSync(false); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", nil)
}

func (s *Server) handleUpdateClient(w http.ResponseWriter, r *http.Request, suffix string) {
	email := strings.TrimPrefix(suffix, "/")
	if email != "" {
		email, _ = url.PathUnescape(email)
	} else {
		email = r.URL.Query().Get("email")
	}
	if email == "" {
		writeEnvelope(w, http.StatusOK, false, "client email is required", nil)
		return
	}
	raw, err := readVerifiedBody(r)
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
		return
	}
	var client map[string]any
	if err := json.Unmarshal(raw, &client); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	var inboundIDs []int
	if q := strings.TrimSpace(r.URL.Query().Get("inboundIds")); q != "" {
		for _, p := range strings.Split(q, ",") {
			if id, err := strconv.Atoi(strings.TrimSpace(p)); err == nil {
				inboundIDs = append(inboundIDs, id)
			}
		}
	}
	if err := s.store.UpdateClient(email, client, inboundIDs); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.applyAndSync(false); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", nil)
}

func (s *Server) handleDeleteClient(w http.ResponseWriter, r *http.Request, suffix string) {
	email := strings.TrimPrefix(suffix, "/")
	if email != "" {
		email, _ = url.PathUnescape(email)
	} else {
		email = r.URL.Query().Get("email")
	}
	if email == "" {
		writeEnvelope(w, http.StatusOK, false, "client email is required", nil)
		return
	}
	if err := s.store.DeleteClient(email); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.applyAndSync(false); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", nil)
}

func (s *Server) handleDetachClient(w http.ResponseWriter, r *http.Request, email string) {
	raw, err := readVerifiedBody(r)
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, false, err.Error(), nil)
		return
	}
	var body struct {
		InboundIds []int `json:"inboundIds"`
	}
	_ = json.Unmarshal(raw, &body)
	if err := s.store.DetachClient(email, body.InboundIds); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	if err := s.applyAndSync(false); err != nil {
		writeEnvelope(w, http.StatusOK, false, err.Error(), nil)
		return
	}
	writeEnvelope(w, http.StatusOK, true, "success", nil)
}

func (s *Server) startStatsLoop(ctx context.Context) {
	if s.stats == nil {
		return
	}
	pollTicker := time.NewTicker(5 * time.Second)
	saveTicker := time.NewTicker(60 * time.Second)
	go func() {
		defer pollTicker.Stop()
		defer saveTicker.Stop()
		for {
			select {
			case <-ctx.Done():
				_ = s.store.FlushTrafficIfDirty()
				return
			case <-pollTicker.C:
				qctx, cancel := context.WithTimeout(ctx, 2*time.Second)
				stats, err := s.stats.QueryStats(qctx, "", true)
				cancel()
				if err == nil && len(stats) > 0 {
					s.store.ApplyXrayStats(stats)
				}
			case <-saveTicker.C:
				if err := s.store.FlushTrafficIfDirty(); err != nil {
					log.Printf("flush traffic state error: %v", err)
				}
			}
		}
	}()
}

func main() {
	cfgPath := flag.String("config", "/usr/local/khan-node/config.json", "path to config.json")
	flag.Parse()

	raw, err := os.ReadFile(*cfgPath)
	if err != nil {
		log.Fatalf("read config %s: %v", *cfgPath, err)
	}
	var cfg AppConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		log.Fatalf("parse config: %v", err)
	}
	if cfg.ListenAddr == "" {
		cfg.ListenAddr = "127.0.0.1:2096"
	}
	if cfg.BasePath == "" || cfg.APIToken == "" {
		log.Fatalf("basePath and apiToken are required")
	}

	store, err := NewStore(&cfg)
	if err != nil {
		log.Fatalf("init store: %v", err)
	}

	srv := NewServer(&cfg, store)

	// Ensure xray config is synced on startup if we already have inbounds
	if len(store.InboundsSnapshot()) > 0 {
		if err := srv.applyAndSync(false); err != nil {
			log.Printf("startup xray sync warning: %v", err)
		}
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	srv.startStatsLoop(ctx)

	httpSrv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           srv,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      15 * time.Second,
		IdleTimeout:       60 * time.Second,
	}

	go func() {
		<-ctx.Done()
		shutCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpSrv.Shutdown(shutCtx)
	}()

	log.Printf("khan-node listening on %s (guid=%s, xrayApiPort=%d)", cfg.ListenAddr, store.PanelGuid(), cfg.XrayAPIPort)
	if err := httpSrv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatalf("http server error: %v", err)
	}
	_ = store.FlushTrafficIfDirty()
}
