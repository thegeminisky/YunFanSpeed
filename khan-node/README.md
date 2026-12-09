# khan-node

零依赖纯 Go 标准库实现的轻量级 `3x-ui 3.12.0` Multi-Node 协议适配器，专为极低内存（如 244 MB RAM / 0 Swap Alpine LXC）节点设计。

## 特性
- **纯 Go 标准库 / 零第三方依赖 / 静态编译**（`CGO_ENABLED=0`），产物仅 ~7.1 MB，常驻约 **7–10 MB RSS**。
- 完整兼容 `3x-ui 3.12.0` Master→Node API（认证、`/server/status`、`/inbounds/*`、`/clients/*`、`traffic-snapshot-v1`、`X-Config-Sha256`）。
- 基于 Go 1.24+ 原生 `http.Protocols.SetUnencryptedHTTP2(true)` 直连 Xray `StatsService` gRPC（`127.0.0.1:62789`），零子进程实时采集入站/用户流量与在线状态。
- 优先读取 Linux cgroup v2 `memory.current`/`memory.max` 上报真实容器内存占比。
- 生成 `/usr/local/etc/xray/config.json` 时自动合并 `/usr/local/xray-cmd/warp.json`（WireGuard 分流 + `sniffing.routeOnly=true`），自动剥离 VLESS `encryption` / `externalProxy` / 面板元数据并通过 `xray run -test` 校验后原子生效。

## 构建（Go 1.24+，Windows PowerShell 示例）

```powershell
$env:CGO_ENABLED = '0'
$env:GOOS = 'linux'
$env:GOARCH = 'amd64'
go test -v ./...
go build -trimpath -ldflags="-s -w" -o build\khan-node-linux-amd64 .
```
