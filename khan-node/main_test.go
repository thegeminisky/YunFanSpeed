package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestFullNodeContract(t *testing.T) {
	dir := t.TempDir()
	warpPath := filepath.Join(dir, "warp.json")
	warpJSON := `{
		"enabled": true,
		"tag": "warp",
		"secretKey": "TESTSECRETKEY",
		"address": ["172.16.0.2/32"],
		"peerPublicKey": "TESTPUBKEY",
		"endpoint": "[2606:4700:d0::a29f:c002]:2408",
		"allowedIPs": ["0.0.0.0/0", "::/0"],
		"reserved": [31, 229, 123],
		"mtu": 1280,
		"keepAlive": 25,
		"noKernelTun": true,
		"domainStrategy": "ForceIPv4v6",
		"routingDomains": ["domain:google.com", "domain:antigravity.google"]
	}`
	if err := os.WriteFile(warpPath, []byte(warpJSON), 0600); err != nil {
		t.Fatal(err)
	}

	cfg := &AppConfig{
		ListenAddr:     "127.0.0.1:0",
		BasePath:       "/TestBasePath32Chars1234567890AB/",
		APIToken:       "TestApiToken32Chars1234567890XYZ",
		StatePath:      filepath.Join(dir, "state.json"),
		XrayConfigPath: filepath.Join(dir, "config.json"),
		WarpConfigPath: warpPath,
		XrayBin:        "", // skip exec in unit test
		XrayAPIPort:    62789,
	}
	store, err := NewStore(cfg)
	if err != nil {
		t.Fatal(err)
	}
	srv := NewServer(cfg, store)
	ts := httptest.NewServer(srv)
	defer ts.Close()

	base := ts.URL + "/TestBasePath32Chars1234567890AB/panel/api"
	doReq := func(method, path string, body []byte, contentType string, token string) (*http.Response, []byte) {
		t.Helper()
		var r io.Reader
		if body != nil {
			r = bytes.NewReader(body)
		}
		req, err := http.NewRequest(method, base+path, r)
		if err != nil {
			t.Fatal(err)
		}
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		if contentType != "" {
			req.Header.Set("Content-Type", contentType)
		}
		if body != nil {
			sum := sha256.Sum256(body)
			req.Header.Set(hashHeader, hex.EncodeToString(sum[:]))
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		out, _ := io.ReadAll(resp.Body)
		return resp, out
	}

	// 1. Auth checks
	resp, _ := doReq("GET", "/server/status", nil, "", "")
	if resp.StatusCode != 404 {
		t.Fatalf("expected 404 without token, got %d", resp.StatusCode)
	}
	resp, _ = doReq("GET", "/server/status", nil, "", "wrong")
	if resp.StatusCode != 401 {
		t.Fatalf("expected 401 with bad token, got %d", resp.StatusCode)
	}

	// 2. Status check + caps header
	resp, out := doReq("GET", "/server/status", nil, "", cfg.APIToken)
	if resp.StatusCode != 200 {
		t.Fatalf("status failed: %d %s", resp.StatusCode, out)
	}
	if resp.Header.Get(nodeCapsHeader) != nodeCapsValue {
		t.Fatalf("unexpected caps header: %q", resp.Header.Get(nodeCapsHeader))
	}

	// 3. Add VLESS PQ inbound (form-urlencoded like 3x-ui wireInbound)
	form := url.Values{}
	form.Set("remark", "nodeA01")
	form.Set("enable", "true")
	form.Set("listen", "127.0.0.1")
	form.Set("port", "58592")
	form.Set("protocol", "vless")
	form.Set("tag", "in-58592-tcp")
	form.Set("disableFlow", "true")
	form.Set("settings", `{"clients":[{"id":"11111111-1111-1111-1111-111111111111","email":"alice","enable":true,"flow":"xtls-rprx-vision"}],"decryption":"mlkem768x25519plus.native.600s.FAKEPRIV","encryption":"mlkem768x25519plus.native.0rtt.FAKEPUB"}`)
	form.Set("streamSettings", `{"network":"ws","security":"none","wsSettings":{"path":"/testpath"},"externalProxy":[{"dest":"node.example.com","port":443,"forceTls":"tls"}]}`)
	form.Set("sniffing", `{"enabled":false}`)

	resp, out = doReq("POST", "/inbounds/add", []byte(form.Encode()), "application/x-www-form-urlencoded", cfg.APIToken)
	if resp.StatusCode != 200 || !strings.Contains(string(out), `"success":true`) {
		t.Fatalf("add inbound failed: %d %s", resp.StatusCode, out)
	}

	// Verify generated xray config strips encryption, externalProxy, flow (since disableFlow=true) and injects warp + stats api
	cfgBytes, err := os.ReadFile(cfg.XrayConfigPath)
	if err != nil {
		t.Fatal(err)
	}
	cfgStr := string(cfgBytes)
	if strings.Contains(cfgStr, "FAKEPUB") {
		t.Fatalf("xray config must strip VLESS encryption key: %s", cfgStr)
	}
	if !strings.Contains(cfgStr, "FAKEPRIV") {
		t.Fatalf("xray config missing VLESS decryption key: %s", cfgStr)
	}
	if strings.Contains(cfgStr, "externalProxy") {
		t.Fatalf("xray config must strip externalProxy")
	}
	if strings.Contains(cfgStr, "xtls-rprx-vision") {
		t.Fatalf("xray config must strip flow when disableFlow=true")
	}
	if !strings.Contains(cfgStr, `"protocol": "wireguard"`) || !strings.Contains(cfgStr, `"routeOnly": true`) {
		t.Fatalf("xray config missing warp or sniffing routeOnly: %s", cfgStr)
	}

	// 4. Add client via /clients/add
	addClientBody := `{"client":{"id":"22222222-2222-2222-2222-222222222222","email":"bob","enable":true},"inboundIds":[1]}`
	resp, out = doReq("POST", "/clients/add", []byte(addClientBody), "application/json", cfg.APIToken)
	if resp.StatusCode != 200 || !strings.Contains(string(out), `"success":true`) {
		t.Fatalf("add client failed: %d %s", resp.StatusCode, out)
	}

	// 5. Simulate stats + check trafficSnapshot v1 (initial with structure, second without structure)
	store.ApplyXrayStats([]xrayStat{
		{Name: "inbound>>>in-58592-tcp>>>traffic>>>uplink", Value: 1234},
		{Name: "inbound>>>in-58592-tcp>>>traffic>>>downlink", Value: 5678},
		{Name: "user>>>alice>>>traffic>>>uplink", Value: 1000},
		{Name: "user>>>alice>>>traffic>>>downlink", Value: 5000},
	})
	resp, out = doReq("GET", "/inbounds/trafficSnapshot?revision=", nil, "", cfg.APIToken)
	var env1 struct {
		Success bool                  `json:"success"`
		Obj     nodeTrafficSnapshotV1 `json:"obj"`
	}
	if err := json.Unmarshal(out, &env1); err != nil || !env1.Success {
		t.Fatalf("snapshot1 failed: %v %s", err, out)
	}
	if env1.Obj.Structure == nil || len(env1.Obj.Structure.Inbounds) != 1 || len(env1.Obj.Clients) != 2 {
		t.Fatalf("unexpected snapshot1 structure: %+v", env1.Obj)
	}
	if env1.Obj.InboundTraffic[0].Up != 1234 || env1.Obj.InboundTraffic[0].Down != 5678 {
		t.Fatalf("unexpected inbound traffic: %+v", env1.Obj.InboundTraffic)
	}

	// Second call with known revision should omit Structure
	resp, out = doReq("GET", "/inbounds/trafficSnapshot?revision="+env1.Obj.Revision, nil, "", cfg.APIToken)
	var env2 struct {
		Success bool                  `json:"success"`
		Obj     nodeTrafficSnapshotV1 `json:"obj"`
	}
	if err := json.Unmarshal(out, &env2); err != nil || !env2.Success {
		t.Fatalf("snapshot2 failed: %v %s", err, out)
	}
	if env2.Obj.Structure != nil {
		t.Fatalf("expected Structure omitted when revision matches")
	}

	// 6. Verify protobuf decode roundtrip for QueryStatsResponse
	var statMsg []byte
	name := "user>>>alice>>>traffic>>>downlink"
	statMsg = append(statMsg, (1<<3)|2)
	statMsg = binary.AppendUvarint(statMsg, uint64(len(name)))
	statMsg = append(statMsg, name...)
	statMsg = append(statMsg, (2<<3)|0)
	statMsg = binary.AppendUvarint(statMsg, 998877)

	var respMsg []byte
	respMsg = append(respMsg, (1<<3)|2)
	respMsg = binary.AppendUvarint(respMsg, uint64(len(statMsg)))
	respMsg = append(respMsg, statMsg...)

	decoded, err := decodeQueryStatsResponse(respMsg)
	if err != nil || len(decoded) != 1 || decoded[0].Name != name || decoded[0].Value != 998877 {
		t.Fatalf("decodeQueryStatsResponse failed: %v %+v", err, decoded)
	}

	// 7. Verify h2c gRPC transport end-to-end against a mock h2c server
	p := new(http.Protocols)
	p.SetUnencryptedHTTP2(true)
	h2Srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/xray.app.stats.command.StatsService/QueryStats" {
			t.Errorf("unexpected grpc path %s", r.URL.Path)
		}
		w.Header().Set("Content-Type", "application/grpc")
		w.Header().Set("Trailer", "Grpc-Status")
		frame := make([]byte, 5+len(respMsg))
		binary.BigEndian.PutUint32(frame[1:5], uint32(len(respMsg)))
		copy(frame[5:], respMsg)
		_, _ = w.Write(frame)
		w.Header().Set("Grpc-Status", "0")
	}))
	h2Srv.Config.Protocols = p
	h2Srv.Start()
	defer h2Srv.Close()

	gc := newXrayStatsClient(strings.TrimPrefix(h2Srv.URL, "http://"))
	gotStats, err := gc.QueryStats(context.Background(), "", true)
	if err != nil || len(gotStats) != 1 || gotStats[0].Value != 998877 {
		t.Fatalf("h2c QueryStats failed: %v %+v", err, gotStats)
	}
}
