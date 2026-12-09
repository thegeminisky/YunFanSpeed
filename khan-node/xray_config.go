package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

type warpConfig struct {
	Enabled        bool     `json:"enabled"`
	Tag            string   `json:"tag"`
	SecretKey      string   `json:"secretKey"`
	Address        []string `json:"address"`
	PeerPublicKey  string   `json:"peerPublicKey"`
	Endpoint       string   `json:"endpoint"`
	AllowedIPs     []string `json:"allowedIPs"`
	Reserved       []int    `json:"reserved"`
	MTU            int      `json:"mtu"`
	KeepAlive      int      `json:"keepAlive"`
	NoKernelTun    bool     `json:"noKernelTun"`
	DomainStrategy string   `json:"domainStrategy"`
	RoutingDomains []string `json:"routingDomains"`
}

func loadWarpConfig(path string) *warpConfig {
	if path == "" {
		return nil
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return nil
	}
	var w warpConfig
	if err := json.Unmarshal(b, &w); err != nil {
		return nil
	}
	if !w.Enabled {
		return nil
	}
	if w.Tag == "" {
		w.Tag = "warp"
	}
	if len(w.AllowedIPs) == 0 {
		w.AllowedIPs = []string{"0.0.0.0/0", "::/0"}
	}
	if w.MTU <= 0 {
		w.MTU = 1280
	}
	if w.DomainStrategy == "" {
		w.DomainStrategy = "ForceIPv4v6"
	}
	return &w
}

func buildXrayConfig(inbounds []*InboundRecord, cfg *AppConfig) ([]byte, error) {
	warp := loadWarpConfig(cfg.WarpConfigPath)

	xrayInbounds := make([]any, 0, len(inbounds)+1)
	if cfg.XrayAPIPort > 0 {
		xrayInbounds = append(xrayInbounds, map[string]any{
			"tag":      "api",
			"listen":   "127.0.0.1",
			"port":     cfg.XrayAPIPort,
			"protocol": "dokodemo-door",
			"settings": map[string]any{
				"address": "127.0.0.1",
			},
		})
	}

	nowMs := time.Now().UnixMilli()
	// Sort by id for deterministic output so byte-equality check avoids needless restarts.
	sorted := make([]*InboundRecord, len(inbounds))
	copy(sorted, inbounds)
	sort.Slice(sorted, func(i, j int) bool { return sorted[i].Id < sorted[j].Id })

	for _, ib := range sorted {
		if !ib.Enable {
			continue
		}
		if ib.ExpiryTime > 0 && ib.ExpiryTime <= nowMs {
			continue
		}
		if ib.Total > 0 && (ib.Up+ib.Down) >= ib.Total {
			continue
		}
		listen := ib.Listen
		if listen == "" {
			listen = "127.0.0.1"
		}
		settingsObj := sanitizeSettingsForXray(ib.Protocol, ib.Settings, ib.DisableFlow, nowMs)
		streamObj := sanitizeStreamForXray(ib.StreamSettings)
		sniffObj := ensureSniffing(ib.Sniffing, warp != nil)

		xrayInbounds = append(xrayInbounds, map[string]any{
			"tag":            ib.Tag,
			"listen":         listen,
			"port":           ib.Port,
			"protocol":       ib.Protocol,
			"settings":       settingsObj,
			"streamSettings": streamObj,
			"sniffing":       sniffObj,
		})
	}

	outbounds := []any{
		map[string]any{
			"protocol": "freedom",
			"tag":      "direct",
		},
	}
	rules := []any{}
	if cfg.XrayAPIPort > 0 {
		rules = append(rules, map[string]any{
			"type":        "field",
			"inboundTag":  []string{"api"},
			"outboundTag": "api",
		})
	}
	if warp != nil {
		wgSettings := map[string]any{
			"secretKey": warp.SecretKey,
			"address":   warp.Address,
			"peers": []any{
				map[string]any{
					"publicKey":  warp.PeerPublicKey,
					"allowedIPs": warp.AllowedIPs,
					"endpoint":   warp.Endpoint,
					"keepAlive":  warp.KeepAlive,
				},
			},
			"mtu":            warp.MTU,
			"noKernelTun":    warp.NoKernelTun,
			"domainStrategy": warp.DomainStrategy,
		}
		if len(warp.Reserved) > 0 {
			wgSettings["reserved"] = warp.Reserved
		}
		outbounds = append(outbounds, map[string]any{
			"tag":      warp.Tag,
			"protocol": "wireguard",
			"settings": wgSettings,
		})
		if len(warp.RoutingDomains) > 0 {
			rules = append(rules, map[string]any{
				"type":        "field",
				"domain":      warp.RoutingDomains,
				"outboundTag": warp.Tag,
			})
		}
	}

	doc := map[string]any{
		"log": map[string]any{
			"loglevel": "warning",
		},
		"stats": map[string]any{},
		"policy": map[string]any{
			"levels": map[string]any{
				"0": map[string]any{
					"statsUserUplink":   true,
					"statsUserDownlink": true,
				},
			},
			"system": map[string]any{
				"statsInboundUplink":   true,
				"statsInboundDownlink": true,
			},
		},
		"dns": map[string]any{
			"tag":           "dns-inbound",
			"queryStrategy": "UseIPv4",
			"servers": []any{
				map[string]any{"address": "https://1.1.1.1/dns-query", "skipFallback": false},
				map[string]any{"address": "1.1.1.1", "skipFallback": true},
			},
		},
		"inbounds":  xrayInbounds,
		"outbounds": outbounds,
	}
	if cfg.XrayAPIPort > 0 {
		doc["api"] = map[string]any{
			"tag":      "api",
			"services": []string{"StatsService"},
		}
	}
	if len(rules) > 0 {
		doc["routing"] = map[string]any{
			"domainStrategy": "AsIs",
			"rules":          rules,
		}
	}
	return json.MarshalIndent(doc, "", "  ")
}

func sanitizeSettingsForXray(protocol, raw string, disableFlow bool, nowMs int64) map[string]any {
	m := map[string]any{}
	if strings.TrimSpace(raw) != "" {
		_ = json.Unmarshal([]byte(raw), &m)
	}
	if protocol == "vless" {
		// Mirror 3x-ui StripVlessInboundEncryption: Xray inbound only accepts decryption, not client encryption.
		delete(m, "encryption")
		delete(m, "testseed")
		if _, hasDec := m["decryption"]; !hasDec {
			m["decryption"] = "none"
		}
	}
	if clientsRaw, ok := m["clients"].([]any); ok {
		outClients := make([]any, 0, len(clientsRaw))
		for _, item := range clientsRaw {
			cm, ok := item.(map[string]any)
			if !ok {
				continue
			}
			// Filter disabled or expired clients
			if en, has := cm["enable"]; has {
				if b, ok := en.(bool); ok && !b {
					continue
				}
			}
			if exp := asInt64(cm["expiryTime"]); exp > 0 && exp <= nowMs {
				continue
			}
			c := map[string]any{
				"level": 0,
			}
			if id, _ := cm["id"].(string); id != "" {
				c["id"] = id
			}
			if pw, _ := cm["password"].(string); pw != "" && protocol != "vless" {
				c["password"] = pw
			}
			if em, _ := cm["email"].(string); em != "" {
				c["email"] = em
			}
			if !disableFlow {
				if fl, _ := cm["flow"].(string); fl != "" {
					c["flow"] = fl
				}
			}
			outClients = append(outClients, c)
		}
		m["clients"] = outClients
	}
	return m
}

func sanitizeStreamForXray(raw string) map[string]any {
	m := map[string]any{}
	if strings.TrimSpace(raw) != "" {
		_ = json.Unmarshal([]byte(raw), &m)
	}
	delete(m, "externalProxy")
	if m["network"] == "xhttp" {
		if xh, ok := m["xhttpSettings"].(map[string]any); ok {
			for _, k := range []string{"xmux", "downloadSettings", "scMinPostsIntervalMs", "uplinkChunkSize", "noGRPCHeader"} {
				delete(xh, k)
			}
		}
	}
	return m
}

func ensureSniffing(raw string, forceForWarp bool) map[string]any {
	m := map[string]any{}
	if strings.TrimSpace(raw) != "" {
		_ = json.Unmarshal([]byte(raw), &m)
	}
	if forceForWarp {
		m["enabled"] = true
		m["destOverride"] = []string{"http", "tls", "quic"}
		m["routeOnly"] = true
		return m
	}
	if len(m) == 0 {
		return map[string]any{"enabled": false}
	}
	return m
}

func applyXrayConfig(inbounds []*InboundRecord, cfg *AppConfig, forceRestart bool) error {
	data, err := buildXrayConfig(inbounds, cfg)
	if err != nil {
		return fmt.Errorf("build xray config: %w", err)
	}
	if cfg.XrayConfigPath == "" {
		return nil
	}
	if !forceRestart {
		if existing, err := os.ReadFile(cfg.XrayConfigPath); err == nil && bytes.Equal(bytes.TrimSpace(existing), bytes.TrimSpace(data)) {
			return nil
		}
	}
	dir := filepath.Dir(cfg.XrayConfigPath)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return err
	}
	testPath := filepath.Join(dir, "config.test.json")
	if err := os.WriteFile(testPath, data, 0600); err != nil {
		return err
	}
	defer os.Remove(testPath)

	if cfg.XrayBin != "" {
		cmd := exec.Command(cfg.XrayBin, "run", "-test", "-config", testPath)
		if out, err := cmd.CombinedOutput(); err != nil {
			return fmt.Errorf("xray config test failed: %v: %s", err, strings.TrimSpace(string(out)))
		}
	}
	tmpPath := filepath.Join(dir, "config.new.json")
	if err := os.WriteFile(tmpPath, data, 0600); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, cfg.XrayConfigPath); err != nil {
		os.Remove(tmpPath)
		return err
	}
	return restartXrayService(cfg)
}

func restartXrayService(cfg *AppConfig) error {
	if len(cfg.RestartCmd) == 0 {
		return nil
	}
	cmd := exec.Command(cfg.RestartCmd[0], cfg.RestartCmd[1:]...)
	if out, err := cmd.CombinedOutput(); err != nil {
		return fmt.Errorf("restart xray failed: %v: %s", err, strings.TrimSpace(string(out)))
	}
	return nil
}
