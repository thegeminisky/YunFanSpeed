<div align="center">

# 云帆 · YunFanSpeed

**集 Cloudflare 优选 IP 与轻量化代理连接于一体的极简工具**

[![Version](https://img.shields.io/badge/Version-v2.1.6-B0372B?style=flat-square)](https://github.com/thegeminisky/YunFanSpeed/releases/latest)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(arm64)-2E7D5B?style=flat-square)](#手机端云帆-app)
[![APK Size](https://img.shields.io/badge/APK%20Size-~11.6%20MB-1C1A16?style=flat-square)](#核心优势)
[![Core](https://img.shields.io/badge/Core-Xray--core%20%7C%20VLESS%20%26%20Hysteria%202-5B4B8A?style=flat-square)](#核心优势)
[![Desktop](https://img.shields.io/badge/Desktop-Python%203%20CLI%20零依赖-3A6B7C?style=flat-square)](#电脑端命令行工具)

</div>

---

传统使用 Cloudflare 节点时，往往要先打开测速软件跑一遍 IP、再手动复制粘贴到代理客户端里逐个修改节点地址，繁琐且容易改错。

**云帆**把「Cloudflare IP 优选」与「轻量代理客户端」融为一体：在首页点一下 **CF 优选**，十余秒内自动筛选当前网络下的优质 IP 并写入所有支持的节点，再点一下 **启动连接** 即可高速上网——告别来回切换软件与繁琐配置。

---

## 界面预览

<div align="center">

| 首页 · 一键优选与连接 | 优选测速结果 · 点按即复制 | 路由与设置 · 清晰克制 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/phone-home.png" width="240" alt="首页" /> | <img src="docs/screenshots/phone-results.png" width="240" alt="测速结果" /> | <img src="docs/screenshots/phone-settings.png" width="240" alt="设置页" /> |

</div>

> 延续「宣纸 · 墨 · 朱砂 · 翡翠」视觉风格，全部采用系统原生字体与克制的三档字号层次，久看不刺眼、信息一目了然。

---

## 核心优势

### 1. 一键优选，自动回填，免去手动折腾
- **原地一键优选**：首页点击「CF 优选」即可原地完成测速并自动将最优 IP 写入所有支持的 Cloudflare 节点（TLS + CF 标准 HTTPS 端口 `443/2053/2083/2087/2096/8443` + `ws` / `httpupgrade` / `xhttp` / `grpc`），按钮实时以朱砂填充显示进度。
- **智能保护直连节点**：自动识别并跳过非 CF 标准端口直连线路与 `Hysteria 2` 节点，绝不误改导致断连；随时点击「撤销优选」即可一键还原原始地址。
- **越用越准的网络学习**：内置 **快速 / 普通 / 全量** 三档测试策略，按当前 Wi-Fi / 运营商网络自动记录优质 `/18` IP 段命中率，换网络自动适配。
- **TCP 延迟 & 真连接双测速**：支持快速握手测速与经节点端到端真实延迟检测，真实网络体验一眼可见。

### 2. 极致轻量，开箱即用
- **仅 ~11.6 MB 安装包**：内置完整 `Xray-core`（支持 **VLESS** 与 **Hysteria 2**，原生支持 **ML-KEM-768 后量子 VLESS 加密**、**REALITY ML-DSA-65 后量子验签**、**TLS 1.3 `X25519MLKEM768` 混合密钥交换** 与 **ECH（含 DoH 动态查询与静态配置）**），经深度代码裁剪与极限压缩，体积极致小巧，启动飞快、内存占用低。
- **开箱离线智能分流**：随包内置精简大陆与局域网分流规则（`geoip` / `geosite`），首次安装无需先翻墙下载规则即可默认实现「绕过局域网及大陆」智能分流，亦支持全局代理与自定义规则。
- **零打扰、零常驻**：没有开机自启、没有后台保活、没有广告与统计上报，仅在按 7 天周期更新资源或已连接节点满 7 天时自动经安全通道核验新版本。

### 3. 零权限拍照 / 相册极速导入，原生支持 HWID
- **拍照识别 + 相册选图，全程零隐私权限**：通过系统相机（`ACTION_IMAGE_CAPTURE` 临时缓存回传，识别后立即销毁）与系统相册选择器（Android 13+ 免权限）导入订阅二维码，无需声明相机或存储权限；内置多尺度双线性滤波，手机拍电脑屏幕产生的摩尔纹二维码也能轻松秒解。
- **原生兼容 HWID 设备校验**：自动携带标准 `x-hwid` / `x-device-os` / `x-ver-os` / `x-device-model` 请求头，完美支持强制开启 HWID 校验的 Remnawave / Happ 等现代订阅面板；标识全程静默派生，不对界面暴露。
- **连接策略改动即时生效**：切换节点、调整路由模式/域名策略/直连 DNS/自定义规则、修改分应用代理勾选，或完成/撤销 CF 优选后，若当前已开启连接将自动平滑重连应用最新策略。

### 4. 可掌控的高速资源更新与自动化版本核验
- 每 168 小时（7 天）在首页状态卡右侧温和提示一次资源更新（其余时间显示订阅剩余天数），一键依次更新 **完整版分流规则（Loyalsoldier） → Cloudflare 最新 IP 段 → 订阅节点 → 客户端版本（严格经 VPN 节点核验）**。
- 客户端版本检查与更新包下载均由程序按 7 天周期自动主持（严格仅经本机隔离代理走 VPN 节点，绝不直连暴露请求），下载后强制校验 SHA-256 与同源签名证书一致并调起系统安装器完成覆盖升级。
- 接入多 CDN 镜像自动容错与低速熔断切换，几秒即可完成数十 MB 规则下载；点击「后台运行」后右上角实时显示更新百分比，随时点击即可回到弹窗查看进度。

### 5. 从底层贯彻的安全与隐私保护
| 防护维度 | 具体实现 |
| :--- | :--- |
| **强制加密传输** | 全局禁用明文 HTTP（`usesCleartextTraffic=false`），订阅拉取强制仅接受 `https://` 链接；代理链路全面支持后量子加密（VLESS `mlkem768x25519plus`、REALITY `mldsa65Verify`、TLS 1.3 `X25519MLKEM768`）与 ECH（`echConfigList`），并支持证书固定（`pcs`/`pinSHA256`）与主机名校验（`vcn`） |
| **严格证书校验** | 所有 HTTPS 探测与下载均强制执行系统 CA 证书链与主机名校验，杜绝中间人劫持 |
| **隐私安全 HWID** | 基于应用签名作用域 `ANDROID_ID` 与出厂静态硬件构建信息（`manufacturer/model/brand/device/product/board/hardware`）做双重加盐 SHA-256 派生并格式化为 UUID，零额外权限、绝不读取 IMEI / MAC；仅向您的 HTTPS 订阅地址发送，不在界面展示、绝不写入日志或发送至第三方 |
| **最小化权限（0 隐私敏感权限）** | 不声明相机、存储、相册、通知或全量软件包读取权限；拍照识别委托系统相机临时回传，相册选图与日志导出均经系统选择器完成，仅保留 VPN 运行必需的常规网络/前台服务权限及应用内覆盖升级所需的系统安装拉起声明（`REQUEST_INSTALL_PACKAGES`） |
| **防日志泄露** | 运行日志仅保存在应用私有目录，绝不向系统全局 `logcat` 输出订阅链接、设备标识或节点地址 |
| **端到端加密导出** | 诊断日志与测速记录采用 **ML-KEM-768 (FIPS 203) + X25519 混合后量子封装 + AES-256-GCM (AAD)** 加密导出（`YFLOG2` `.yflog`），仅本地私钥持有者可解密 |
| **本地代理隔离** | 按需临时代理仅监听 `127.0.0.1` 随机端口，路由白名单仅放行更新域名，更新结束自动断开 |

---

## 快速上手（手机端）

1. **安装应用**：下载并安装 `YunFanSpeed-2.1.6.apk`（支持 Android 8.0 及以上 arm64 机型）。
2. **导入订阅**：点击左上角三横杠打开抽屉 → **添加订阅**，点击「拍照识别二维码」调用系统相机拍摄或点击「从相册选取二维码」。
3. **优选并连接**：回到首页，点击节点栏的 **CF 优选** 等待十余秒完成优化，随后点击中央朱砂印章 **启动连接** 即可畅享高速网络。

> **实用小贴士**
> - **分应用代理**：抽屉 → **分应用代理**，支持「仅代理勾选应用」与「绕行勾选应用」两种模式，点选即存。
> - **查看全部优选结果**：抽屉 → **CF 优选 IP**，可按需发起快速 / 普通 / 全量测试，结果页点击任意一行即可复制 IP。

---

## 电脑端命令行工具

仓库同步附带面向 Windows / 跨平台的轻量命令行测速工具（`cfspeed/`），**纯 Python 3 标准库实现，零第三方依赖**，与手机端共用同一套抽样与优选思路。

双击根目录的 `cfst_tool.cmd`（或终端执行 `python -m cfspeed.main`）即可使用：

| 按键 | 模式 | 说明 |
| :---: | :--- | :--- |
| `1` | **全量测试** | 按比例无重复抽样 Cloudflare IPv4 池，开始前给出预估耗时，结果写入本地可用库 |
| `2` | **普通测试** | 复测本地可用库，对延迟前 20 名做下载测速，支持按机房（colo）筛选 |
| `3` | **快速测试** | 随机抽测 1000 个可用 IP，前 5 名下载测速，快速找出当前最优线路 |
| `4` | **查看列表** | 浏览已保存的可连通 IP，支持按延迟 / 速度排序与机房筛选 |
| `5` | **参数设置** | 自定义抽样比例、并发数、超时时间、测速数量与阈值 |

---

## 目录概览

```text
YunFanSpeed/
├─ android/                 # Android 客户端源码（Kotlin，零第三方 UI 框架，支持离线构建）
│  ├─ src/com/yunfan/speed/ # 代理内核调度、CF 优选策略、HWID 订阅、二维码导入与宣纸 UI
│  ├─ assets/               # 随包精简离线分流规则与优选种子
│  ├─ res/                  # 应用图标、主题配色与基础资源
│  ├─ build.py              # 离线构建脚本（aapt2 → kotlinc → R8 → 极限压缩 → v2+v3 签名）
│  └─ local_profile.example.json # 可选的本地构建扩展配置模板
├─ cfspeed/                 # 电脑端 Python 命令行测速工具（纯标准库）
├─ cfst_tool.cmd            # Windows 电脑端一键启动器
├─ ip.txt                   # Cloudflare 官方 IPv4 网段列表
├─ khan-node/               # 极轻量纯 Go 3x-ui Multi-Node 协议适配器（零第三方依赖）
├─ tools/decrypt_log.py     # .yflog 加密日志本地解密工具（依赖本机 openssl）
└─ docs/screenshots/        # 客户端界面预览图
```

---

## 从源码自行构建（可选）

项目采用零 Gradle 离线构建流程，仅需 JDK 17、Android Build-Tools 与 Platform SDK：

```bash
# 1. 拉取 Kotlin 编译器与 Xray 内核组件
python android/fetch_deps.py
python android/fetch_core.py

# 2. 指定本地 Android 工具链目录并构建 APK（产物输出至 dist/）
#    Windows PowerShell 示例：
$env:ANDROID_TOOLS = "C:\path\to\android-tools"
python android/build.py
```

- 首次构建会自动在 `android/keystore/` 下生成专属匿名签名证书与随机口令（已加入 `.gitignore`，请自行离线备份以保证后续升级签名一致）。
- 若需配置自定义端到端健康检查端点，可复制 `android/local_profile.example.json` 为 `android/local_profile.json`（同样已加入 `.gitignore`），或通过环境变量 `YUNFAN_HK_HEALTH` / `YUNFAN_STL_HEALTH` / `YUNFAN_HK_NODE_PREFIX` / `YUNFAN_STL_NODE_PREFIX` 注入后重新构建；GitHub Actions 发布流水线（[release.yml](.github/workflows/release.yml)）会自动从仓库 Secrets / Variables 注入这些参数与签名证书构建发行版安装包。
- 如需解密手机端导出的 `.yflog` 日志，请使用 `python tools/decrypt_log.py <文件.yflog>`（支持 `YFLOG2` 后量子混合加密与历史 `YFLOG1` 归档，详见 [keys/README.md](keys/README.md)）。

---

## 致谢

- 测速与优选思路致敬 [XIU2/CloudflareSpeedTest](https://github.com/XIU2/CloudflareSpeedTest)
- 移动端代理内核基于 [XTLS/Xray-core](https://github.com/XTLS/Xray-core) 与 [2dust/AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite)
- 分流规则数据来自 [Loyalsoldier/v2ray-rules-dat](https://github.com/Loyalsoldier/v2ray-rules-dat)
- 二维码解码基于 [ZXing](https://github.com/zxing/zxing)
