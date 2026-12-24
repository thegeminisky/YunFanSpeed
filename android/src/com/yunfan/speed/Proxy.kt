package com.yunfan.speed

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * 隐私安全设备标识（兼容 Remnawave / Happ HWID 规范）：
 * - 收集应用作用域 ANDROID_ID 与设备出厂静态硬件构建信息（manufacturer/model/brand/device/product/board/hardware）
 * - 一次 SHA-256 派生 deviceId，再拼接专属固定盐二次 SHA-256 并格式化为 8-4-4-4-12 UUID（36 位，严格满足 ^[a-zA-Z0-9=-]{10,64}$）
 * - 零额外权限、不随常规系统 OTA 变化、不暴露原始 ANDROID_ID / IMEI / MAC，抗跨设备克隆迁移
 * - 仅用于 HTTPS 订阅请求头（x-hwid / x-device-os / x-ver-os / x-device-model），不对用户展示、不写入日志
 */
object DeviceId {
    private const val K_FALLBACK = "hwid_fallback"
    private const val SALT = "yunfan_hwid_"
    @Volatile
    private var cached: String? = null

    fun hwid(ctx: Context): String {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val rawId = try {
                Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
            } catch (_: Exception) {
                null
            }?.trim().orEmpty()
            val baseId = if (rawId.length >= 8 && !rawId.equals("9774d56d682e549c", true)) {
                rawId
            } else {
                val p = ProxyStore.prefs(ctx)
                val saved = p.getString(K_FALLBACK, "")?.trim().orEmpty()
                if (saved.length >= 16) saved else {
                    val buf = ByteArray(16)
                    SecureRandom().nextBytes(buf)
                    val gen = toHex(buf)
                    p.edit().putString(K_FALLBACK, gen).apply()
                    gen
                }
            }
            val fingerprint = listOf(
                baseId,
                Build.MANUFACTURER.orEmpty().trim(),
                Build.MODEL.orEmpty().trim(),
                Build.BRAND.orEmpty().trim(),
                Build.DEVICE.orEmpty().trim(),
                Build.PRODUCT.orEmpty().trim(),
                Build.BOARD.orEmpty().trim(),
                Build.HARDWARE.orEmpty().trim()
            ).joinToString("|")
            val deviceId = sha256Hex(fingerprint)
            val finalHash = sha256Hex(SALT + deviceId)
            val id = hashToUuid(finalHash)
            cached = id
            return id
        }
    }

    private fun sha256Hex(input: String): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)))

    private fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) append(String.format("%02x", b.toInt() and 0xFF))
    }

    private fun hashToUuid(hex: String): String =
        "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"

    fun osName(): String = "Android"

    fun osVersion(): String = sanitize(Build.VERSION.RELEASE, 32).ifBlank { "13" }

    fun deviceModel(): String {
        val manu = sanitize(Build.MANUFACTURER, 24)
        val model = sanitize(Build.MODEL, 40)
        val combined = when {
            model.isBlank() -> manu
            manu.isBlank() || model.startsWith(manu, true) -> model
            else -> "$manu $model"
        }
        return combined.take(64).ifBlank { "Android" }
    }

    private fun sanitize(s: String?, max: Int): String {
        if (s.isNullOrBlank()) return ""
        return buildString(minOf(s.length, max)) {
            for (ch in s.trim()) {
                if (length >= max) break
                if (ch in ' '..'~') append(ch)
            }
        }.trim()
    }
}

/**
 * 极简代理客户端的数据层：订阅（只认 vless / hysteria2）、节点、地址替换、Xray 配置生成。
 */
data class Node(
    val name: String,
    val host: String,
    val port: Int,
    val uuid: String,
    val net: String,          // tcp / ws / httpupgrade / xhttp / grpc / hysteria2
    val security: String,     // tls / reality / none
    val sni: String,
    val hostHeader: String,
    val path: String,
    val flow: String,
    val fp: String,
    val pbk: String,
    val sid: String,
    val spx: String,
    val encryption: String,
    val mode: String,
    val extra: String,
    val alpn: String,
    val ech: String = "",     // ECHConfigList（Base64 或 domain+https://... DoH 查询）
    val pqv: String = "",     // REALITY ML-DSA-65 后量子验证公钥（mldsa65Verify）
    val pcs: String = "",     // TLS 证书固定 SHA-256（pinnedPeerCertSha256）
    val vcn: String = "",     // TLS 证书主机名校验（verifyPeerCertByName）
    val curves: String = ""   // TLS 椭圆曲线/后量子混合密钥交换偏好（curvePreferences）
) {
    /** 是否启用 VLESS 后量子加密（mlkem768x25519plus 等）。 */
    val hasPqEnc: Boolean
        get() = encryption.isNotBlank() && !encryption.equals("none", true) &&
                encryption.contains("mlkem", true)

    /** 是否启用 REALITY ML-DSA-65 后量子签名校验。 */
    val hasPqVerify: Boolean
        get() = security.equals("reality", true) && pqv.isNotBlank()

    /** 是否启用显式协议级后量子加密/认证。 */
    val hasPq: Boolean get() = hasPqEnc || hasPqVerify

    /** 是否启用 ECH（Encrypted Client Hello）。 */
    val hasEch: Boolean get() = ech.isNotBlank()

    val protoLabel: String get() = "vless · $net" + if (security != "none") " / $security" else ""

    /** 延迟缓存键：地址/端口一变就自动失效。 */
    val key: String get() = "$name|$host|$port"

    /** 出站配置指纹：只有它变了才需要重连内核。 */
    fun signature(): String = listOf(
        host, port.toString(), uuid, net, security, sni, hostHeader, path, flow,
        fp, pbk, sid, spx, encryption, mode, extra, alpn, ech, pqv, pcs, vcn, curves
    ).joinToString("|")

    fun withHost(newHost: String): Node = copy(host = newHost)

    /**
     * 能不能用 Cloudflare 优选 IP 替换地址：只有 CF 标准 HTTPS 端口上的 HTTP 类传输才行。
     * 非 CF 端口直连节点（tcp / reality）和 hysteria2 是直连，替换后必然不通。
     */
    fun isCfCapable(): Boolean {
        if (!security.equals("tls", true)) return false
        if (port !in CF_HTTPS_PORTS) return false
        if (host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) return false
        return net.lowercase() in setOf("ws", "httpupgrade", "xhttp", "grpc")
    }

    companion object {
        /** Cloudflare 官方代理支持的全部标准 HTTPS 端口。 */
        val CF_HTTPS_PORTS = setOf(443, 2053, 2083, 2087, 2096, 8443)
    }
}

/** 订阅拉取结果。 */
data class SubResult(val ok: Boolean, val message: String, val count: Int = 0)

/** 订阅 + 设置 + 节点地址替换，全部存在 SharedPreferences。 */
object ProxyStore {
    private const val PREFS = "proxy_store"
    private const val K_RAW = "sub_raw"
    private const val K_INDEX = "selected"
    private const val K_OVERRIDE = "addr_override"
    private const val K_LAST_FETCH = "last_fetch"
    private const val K_UPDATE_TIME = "update_time"
    private const val K_SUB_URL = "sub_url"
    private const val K_SUB_TITLE = "sub_title"
    private const val K_SUB_SITE = "sub_site"
    private const val K_SUB_EXPIRE = "sub_expire"

    /** 资源更新提示按钮的出现周期：每 168 小时出现一次，点了才消失。 */
    const val NOTICE_INTERVAL = 168L * 60 * 60 * 1000

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun nodes(ctx: Context): List<Node> {
        val arr = try {
            JSONArray(prefs(ctx).getString(K_RAW, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val out = ArrayList<Node>(arr.length())
        for (i in 0 until arr.length()) {
            parse(arr.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    private val EXPIRE_TAG_RE = Regex("(?:剩余\\s*\\d+\\s*天(?:到期)?|不足\\s*1\\s*天到期|已到期)")
    private val EXPIRE_SUFFIX_RE = Regex("\\s*[|｜·\\-]?\\s*⏳?\\s*(?:剩余\\s*\\d+\\s*天(?:到期)?|不足\\s*1\\s*天到期|已到期)\\s*$")

    /** 剥离面板拼在节点名末尾的静态倒计时后缀（如 "|⏳剩余93天到期"），用于更新订阅时稳定匹配节点。 */
    private fun baseName(rawName: String): String = EXPIRE_SUFFIX_RE.replace(rawName, "").trim()

    /** 节点展示名：若订阅带有到期时间戳，将节点名中的静态倒计时实时同步为当前剩余天数，与首页状态卡统一。 */
    fun displayName(ctx: Context, rawName: String): String {
        val label = expireLabel(ctx)
        if (label.isEmpty() || !EXPIRE_TAG_RE.containsMatchIn(rawName)) return rawName
        return EXPIRE_TAG_RE.replace(rawName, label)
    }

    /** 换订阅时保留优选 IP（按节点名沿用，倒计时天数变化时按基础名迁移），并尽量保持当前选中的节点。 */
    fun saveNodes(ctx: Context, list: List<Node>) {
        val p = prefs(ctx)
        val oldList = nodes(ctx)
        val oldName = oldList.getOrNull(selectedIndex(ctx))?.name
        val ov = overrides(ctx)
        val newNames = list.map { it.name }.toSet()
        // 节点名仅因面板倒计时天数变化（如 "odinA01|⏳剩余93天到期" -> "odinA01|⏳剩余86天到期"）时，迁移旧优选覆盖
        val oldByBase = HashMap<String, String>()
        for (o in oldList) {
            val b = baseName(o.name)
            if (b.isNotEmpty()) oldByBase.putIfAbsent(b, o.name)
        }
        for (n in list) {
            if (ov.containsKey(n.name)) continue
            val prevName = oldByBase[baseName(n.name)] ?: continue
            if (prevName in newNames) continue
            ov[prevName]?.let { ov[n.name] = it }
        }
        ov.keys.retainAll(newNames)
        // 换订阅后同名节点可能已变更为非 CF 端口直连节点，残留覆盖必须一并清掉
        val byName = list.associateBy { it.name }
        ov.keys.removeAll { byName[it]?.isCfCapable() != true }

        val arr = JSONArray()
        for (n in list) arr.put(toJson(n))

        var idx = 0
        if (oldName != null) {
            var i = list.indexOfFirst { it.name == oldName }
            if (i < 0) {
                val oldBase = baseName(oldName)
                if (oldBase.isNotEmpty()) i = list.indexOfFirst { baseName(it.name) == oldBase }
            }
            if (i >= 0) idx = i
        }
        p.edit().putString(K_RAW, arr.toString())
            .putLong(K_UPDATE_TIME, System.currentTimeMillis())
            .putString(K_OVERRIDE, JSONObject(ov as Map<*, *>).toString())
            .putInt(K_INDEX, idx)
            .apply()
    }

    fun updateTime(ctx: Context): Long = prefs(ctx).getLong(K_UPDATE_TIME, 0L)

    fun selectedIndex(ctx: Context): Int {
        val list = nodes(ctx)
        if (list.isEmpty()) return -1
        return prefs(ctx).getInt(K_INDEX, 0).coerceIn(0, list.size - 1)
    }

    fun select(ctx: Context, index: Int) = prefs(ctx).edit().putInt(K_INDEX, index).apply()

    fun selected(ctx: Context): Node? {
        val list = nodes(ctx)
        val i = selectedIndex(ctx)
        if (i < 0 || i >= list.size) return null
        return applyOverride(ctx, list[i])
    }

    /** 地址替换：name -> ip。 */
    fun overrides(ctx: Context): MutableMap<String, String> {
        val m = HashMap<String, String>()
        val s = prefs(ctx).getString(K_OVERRIDE, "") ?: ""
        if (s.isNotBlank()) {
            try {
                val o = JSONObject(s)
                for (k in o.keys()) m[k] = o.optString(k)
            } catch (_: Exception) {
            }
        }
        return m
    }

    fun setOverride(ctx: Context, name: String, ip: String) {
        val m = overrides(ctx)
        if (ip.isBlank()) m.remove(name) else m[name] = ip
        prefs(ctx).edit().putString(K_OVERRIDE, JSONObject(m as Map<*, *>).toString()).apply()
    }

    fun clearOverrides(ctx: Context) = prefs(ctx).edit().remove(K_OVERRIDE).apply()

    /** 只保留「当前节点仍是 CF 可优选」的覆盖，界面上算「已优选」个数一律用它。 */
    fun effectiveOverrides(ctx: Context): Map<String, String> {
        val byName = nodes(ctx).associateBy { it.name }
        return overrides(ctx).filterKeys { byName[it]?.isCfCapable() == true }
    }

    /** 清掉直连节点（reality / 非 CF 端口 / hysteria2）上残留的优选覆盖，避免节点被写坏。 */
    fun pruneNonCfOverrides(ctx: Context): Int {
        val list = nodes(ctx)
        if (list.isEmpty()) return 0
        val byName = list.associateBy { it.name }
        val m = overrides(ctx)
        var n = 0
        for (k in m.keys.toList()) {
            val node = byName[k] ?: continue
            if (!node.isCfCapable()) {
                m.remove(k)
                n++
            }
        }
        if (n > 0) {
            prefs(ctx).edit().putString(K_OVERRIDE, JSONObject(m as Map<*, *>).toString()).apply()
        }
        return n
    }

    fun applyOverride(ctx: Context, n: Node): Node {
        // 直连节点（reality / 非 CF 端口 / hysteria2）即使有残留覆盖也绝不套用
        if (!n.isCfCapable()) return n
        val ip = overrides(ctx)[n.name] ?: return n
        return n.withHost(ip)
    }

    // ───────────── 订阅元数据（标题 / 服务通告网址 / 到期时间） ─────────────
    fun subUrl(ctx: Context): String = prefs(ctx).getString(K_SUB_URL, "") ?: ""
    fun subTitle(ctx: Context): String = prefs(ctx).getString(K_SUB_TITLE, "") ?: ""
    fun subSite(ctx: Context): String = prefs(ctx).getString(K_SUB_SITE, "") ?: ""
    fun subExpire(ctx: Context): Long = prefs(ctx).getLong(K_SUB_EXPIRE, 0L)

    /** 到期剩余天数（向下取整，与面板一致）：未配置返回 -1，已到期返回 0，不足 1 天返回 0（配合 expireLabel 区分）。 */
    fun expireDays(ctx: Context): Int {
        val exp = subExpire(ctx)
        if (exp <= 0) return -1
        val diff = exp - System.currentTimeMillis()
        if (diff <= 0) return 0
        return (diff / 86_400_000L).toInt()
    }

    /** 到期文案：按本地保存的到期时间戳自然倒计时，下次更新订阅时再刷新。 */
    fun expireLabel(ctx: Context): String {
        val exp = subExpire(ctx)
        if (exp <= 0) return ""
        val diff = exp - System.currentTimeMillis()
        if (diff <= 0) return "已到期"
        val days = (diff / 86_400_000L).toInt()
        return if (days <= 0) "不足1天到期" else "剩余${days}天到期"
    }

    /** 是否临期（<= 7 天或已到期），用于状态卡弱提醒配色。 */
    fun expireSoon(ctx: Context): Boolean {
        val exp = subExpire(ctx)
        if (exp <= 0) return false
        return exp - System.currentTimeMillis() <= 7L * 86_400_000L
    }

    // ───────────── 资源更新提示（168 小时周期） ─────────────
    fun noticeLast(ctx: Context): Long = prefs(ctx).getLong("notice_last", 0L)
    fun setNoticeLast(ctx: Context, v: Long) = prefs(ctx).edit().putLong("notice_last", v).apply()

    fun noticeDue(ctx: Context): Boolean =
        System.currentTimeMillis() - noticeLast(ctx) >= NOTICE_INTERVAL

    private fun toJson(n: Node) = JSONObject().apply {
        put("name", n.name); put("host", n.host); put("port", n.port); put("uuid", n.uuid)
        put("net", n.net); put("security", n.security); put("sni", n.sni)
        put("hostHeader", n.hostHeader); put("path", n.path); put("flow", n.flow)
        put("fp", n.fp); put("pbk", n.pbk); put("sid", n.sid); put("spx", n.spx)
        put("encryption", n.encryption); put("mode", n.mode); put("extra", n.extra)
        put("alpn", n.alpn); put("ech", n.ech); put("pqv", n.pqv)
        put("pcs", n.pcs); put("vcn", n.vcn); put("curves", n.curves)
    }

    private fun parse(o: JSONObject): Node? = try {
        Node(
            name = o.optString("name"),
            host = o.optString("host"),
            port = o.optInt("port", 443),
            uuid = o.optString("uuid"),
            net = o.optString("net", "tcp"),
            security = o.optString("security", "none"),
            sni = o.optString("sni"),
            hostHeader = o.optString("hostHeader"),
            path = o.optString("path", "/"),
            flow = o.optString("flow"),
            fp = o.optString("fp"),
            pbk = o.optString("pbk"),
            sid = o.optString("sid"),
            spx = o.optString("spx"),
            encryption = o.optString("encryption", "none"),
            mode = o.optString("mode"),
            extra = o.optString("extra"),
            alpn = o.optString("alpn"),
            ech = o.optString("ech"),
            pqv = o.optString("pqv"),
            pcs = o.optString("pcs"),
            vcn = o.optString("vcn"),
            curves = o.optString("curves")
        )
    } catch (_: Exception) {
        null
    }

    // ───────────── 订阅拉取：每分钟最多 2 次 ─────────────
    fun fetchSubscription(ctx: Context, url: String, force: Boolean = false): SubResult {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val last = p.getLong(K_LAST_FETCH, 0L)
        if (!force && now - last < 30_000) {
            val wait = ((30_000 - (now - last)) / 1000).coerceAtLeast(1)
            return SubResult(false, "请求太频繁，请 ${wait}s 后再试（限制 2 次/分钟）")
        }
        // 一分钟窗口内计数（仅统计成功拉取，避免失败重试被误限流）
        val stamps = try {
            JSONArray(p.getString("fetch_stamps", "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val recent = ArrayList<Long>()
        for (i in 0 until stamps.length()) {
            val t = stamps.optLong(i)
            if (now - t < 60_000) recent.add(t)
        }
        if (!force && recent.size >= 2) {
            return SubResult(false, "已达每分钟 2 次上限，请稍后再试")
        }

        // VPN 已连接时优先经节点（避免订阅域直连超时白等 6 秒），失败再试直连；未连接时先直连
        val routes = if (VpnController.isRunning()) booleanArrayOf(true, false) else booleanArrayOf(false)
        var out = SubResult(false, "拉取失败")
        for (viaNode in routes) {
            if (viaNode && !VpnController.isRunning()) continue
            out = fetchOnce(ctx, url, viaNode)
            if (out.ok) {
                recent.add(System.currentTimeMillis())
                val na = JSONArray()
                for (t in recent) na.put(t)
                p.edit().putString("fetch_stamps", na.toString())
                    .putLong(K_LAST_FETCH, System.currentTimeMillis())
                    .apply()
                return out
            }
            if (out.message.startsWith("订阅里没有") ||
                out.message.startsWith("订阅校验未通过") ||
                out.message.startsWith("仅支持 HTTPS")
            ) return out
        }
        return out
    }

    private fun fetchOnce(ctx: Context, url: String, viaNode: Boolean): SubResult {
        if (!url.startsWith("https://", true)) {
            return SubResult(false, "仅支持 HTTPS 订阅链接以保护凭据与设备标识")
        }
        val p = prefs(ctx)
        return try {
            val conn = LocalProxy.open(ctx, url, viaNode).apply {
                connectTimeout = if (viaNode) 10_000 else 6_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "YunFan/2.2.0")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("x-hwid", DeviceId.hwid(ctx))
                setRequestProperty("x-device-os", DeviceId.osName())
                setRequestProperty("x-ver-os", DeviceId.osVersion())
                setRequestProperty("x-device-model", DeviceId.deviceModel())
            }
            val code = conn.responseCode
            val announce = decodeProfileTitle(conn.getHeaderField("announce"))
            val hwidActive = conn.getHeaderField("x-hwid-active").equals("true", true)
            if (code !in 200..299) {
                val hint = when {
                    announce.isNotBlank() -> "订阅校验未通过：$announce（HTTP $code）"
                    hwidActive && (code == 403 || code == 404) -> "订阅校验未通过：设备标识被拒或已达设备数上限（HTTP $code）"
                    else -> "HTTP $code"
                }
                rememberFail(ctx, hint)
                return SubResult(false, hint)
            }
            val title = decodeProfileTitle(conn.getHeaderField("profile-title"))
            val site = conn.getHeaderField("profile-web-page-url")?.trim().orEmpty()
                .ifBlank { conn.getHeaderField("support-url")?.trim().orEmpty() }
            val expire = parseExpire(conn, url)
            var input = conn.inputStream
            if (conn.contentEncoding?.contains("gzip") == true) input = GZIPInputStream(input)
            val raw = input.use { it.readBytes() }
            val text = decodeSubscription(raw)
            val parsed = parseVless(text)
            if (parsed.isEmpty()) {
                val stubReason = extractStubReason(text)
                val reason = announce.ifBlank { stubReason }
                val msg = if (reason.isNotBlank()) "订阅校验未通过：$reason" else "订阅里没有可用的 vless / hysteria2 节点"
                rememberFail(ctx, msg)
                return SubResult(false, msg)
            }

            saveNodes(ctx, parsed)
            p.edit()
                .putString(K_SUB_URL, url)
                .putString(K_SUB_TITLE, title)
                .putString(K_SUB_SITE, site)
                .putLong(K_SUB_EXPIRE, expire)
                .apply()
            RunLog.add("订阅更新成功：${parsed.size} 个节点${if (title.isNotBlank()) " · $title" else ""}")

            val expLabel = expireLabel(ctx)
            val tail = if (expLabel.isNotBlank()) " · $expLabel" else ""
            SubResult(true, "已更新：${parsed.size} 个节点$tail", parsed.size)
        } catch (e: Exception) {
            val msg = "拉取失败：${e.message ?: e.javaClass.simpleName}"
            rememberFail(ctx, msg)
            SubResult(false, msg)
        }
    }

    private fun rememberFail(ctx: Context, msg: String) {
        RunLog.add("订阅更新失败：$msg")
    }

    /** 面板拒绝 HWID 时常返回占位链接（如 socks://192.0.2.1:1#HWID%20limit），提取可读说明。 */
    private fun extractStubReason(text: String): String {
        for (line in text.lines()) {
            val s = line.trim()
            if (s.startsWith("socks://192.0.2.1", true) && s.contains('#')) {
                return decodePercent(s.substringAfter('#')).trim()
            }
        }
        return ""
    }

    /**
     * RFC 3986 百分比解码（保留字面量 '+'，不按表单规范把 '+' 误转为空格）：
     * ECH 参数常见 "cloudflare-ech.com+https://..." 及标准 Base64 里的 '+'，
     * 直接用 URLDecoder.decode 会将其破坏为空格。
     */
    private fun decodePercent(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        s
    }

    private fun decodeProfileTitle(v: String?): String {
        val raw = v?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("base64:", true)) {
            return try {
                String(
                    android.util.Base64.decode(raw.substring(7), android.util.Base64.DEFAULT),
                    Charsets.UTF_8
                ).trim()
            } catch (_: Exception) {
                raw.substring(7)
            }
        }
        return raw
    }

    /** 到期时间：优先取响应头 subscription-userinfo 的 expire=（unix 秒），
     *  其次取订阅链接查询参数里的 expire / exp / deadline（unix 秒或 yyyy-MM-dd / yyyyMMdd）。 */
    private fun parseExpire(conn: HttpURLConnection, url: String): Long {
        val ui = conn.getHeaderField("subscription-userinfo")
            ?: conn.headerFields.entries.firstOrNull { it.key.equals("subscription-userinfo", true) }?.value?.firstOrNull()
        if (!ui.isNullOrBlank()) {
            for (kv in ui.split(';')) {
                val pair = kv.trim().split('=', limit = 2)
                if (pair.size == 2 && pair[0].trim().equals("expire", true)) {
                    val v = pair[1].trim().substringBefore('.').toLongOrNull() ?: continue
                    if (v > 1_000_000_000L) return if (v < 10_000_000_000L) v * 1000 else v
                }
            }
        }
        return try {
            val q = URL(url).query ?: return 0
            for (kv in q.split('&')) {
                val i = kv.indexOf('=')
                if (i <= 0) continue
                val k = kv.substring(0, i).lowercase()
                if (k !in setOf("expire", "exp", "deadline", "expiry", "expired")) continue
                val v = kv.substring(i + 1)
                v.toLongOrNull()?.let {
                    if (it > 1_000_000_000L) return if (it < 10_000_000_000L) it * 1000 else it
                }
                for (fmt in listOf("yyyy-MM-dd", "yyyyMMdd")) {
                    try {
                        java.text.SimpleDateFormat(fmt, java.util.Locale.US).parse(v)?.let {
                            if (it.time > 1_000_000_000L) return it.time
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            0
        } catch (_: Exception) {
            0
        }
    }

    private fun decodeSubscription(raw: ByteArray): String {
        val plain = String(raw, Charsets.UTF_8)
        if (plain.contains("://")) return plain
        // 订阅既可能是标准 base64（含 +/），也可能是 URL-safe（含 -_），统一成标准字母表再解
        val compact = plain.filterNot { it.isWhitespace() }
        val std = compact.replace('-', '+').replace('_', '/').trimEnd('=')
        val padded = std + "=".repeat((4 - std.length % 4) % 4)
        return try {
            String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            plain
        }
    }

    /** 保留 vless 与 hysteria2，其它协议直接丢弃。 */
    fun parseVless(text: String): List<Node> {
        val out = ArrayList<Node>()
        for (line in text.split('\n', '\r')) {
            val s = line.trim()
            if (s.startsWith("hysteria2://", true) || s.startsWith("hy2://", true)) {
                parseHy2(s)?.let { out.add(it) }
                continue
            }
            if (!s.startsWith("vless://", true)) continue
            try {
                val body = s.substring(8)
                val hash = body.indexOf('#')
                val name = if (hash >= 0) decodePercent(body.substring(hash + 1)) else ""
                val main = if (hash >= 0) body.substring(0, hash) else body
                val q = main.indexOf('?')
                val query = if (q >= 0) main.substring(q + 1) else ""
                val hostPart = if (q >= 0) main.substring(0, q) else main
                val at = hostPart.lastIndexOf('@')
                if (at < 0) continue
                val uuid = decodePercent(hostPart.substring(0, at))
                val hp = hostPart.substring(at + 1)
                val colon = hp.lastIndexOf(':')
                if (colon < 0) continue
                val host = hp.substring(0, colon).trim('[', ']')
                val port = hp.substring(colon + 1).toIntOrNull() ?: continue
                val pm = HashMap<String, String>()
                for (kv in query.split('&')) {
                    if (kv.isBlank()) continue
                    val i = kv.indexOf('=')
                    if (i <= 0) continue
                    pm[kv.substring(0, i)] = decodePercent(kv.substring(i + 1))
                }
                fun qv(vararg keys: String): String {
                    for (k in keys) {
                        val v = pm[k]
                        if (!v.isNullOrBlank()) return v
                    }
                    return ""
                }
                out.add(
                    Node(
                        name = name.ifBlank { host },
                        host = host,
                        port = port,
                        uuid = uuid,
                        net = qv("type").ifBlank { "tcp" },
                        security = qv("security").ifBlank { "none" },
                        sni = qv("sni", "host").ifBlank { host },
                        hostHeader = qv("host"),
                        path = qv("serviceName", "path").ifBlank { "/" },
                        flow = qv("flow"),
                        fp = qv("fp").ifBlank { "chrome" },
                        pbk = qv("pbk"),
                        sid = qv("sid"),
                        spx = qv("spx"),
                        encryption = qv("encryption").ifBlank { "none" },
                        mode = qv("mode"),
                        extra = qv("extra"),
                        alpn = qv("alpn"),
                        ech = qv("ech"),
                        pqv = qv("pqv", "mldsa65Verify"),
                        pcs = qv("pcs", "pinnedPeerCertSha256"),
                        vcn = qv("vcn", "verifyPeerCertByName"),
                        curves = qv("curvePreferences", "curves")
                    )
                )
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun parseHy2(s: String): Node? {
        return try {
            val body = s.substringAfter("://")
            val hash = body.indexOf('#')
            val name = if (hash >= 0) decodePercent(body.substring(hash + 1)) else ""
            val main = if (hash >= 0) body.substring(0, hash) else body
            val q = main.indexOf('?')
            val query = if (q >= 0) main.substring(q + 1) else ""
            val hostPart = if (q >= 0) main.substring(0, q) else main
            val at = hostPart.lastIndexOf('@')
            if (at < 0) return null
            val pass = decodePercent(hostPart.substring(0, at))
            val hp = hostPart.substring(at + 1)
            val colon = hp.lastIndexOf(':')
            if (colon < 0) return null
            val host = hp.substring(0, colon).trim('[', ']')
            val port = hp.substring(colon + 1).toIntOrNull() ?: return null
            val pm = HashMap<String, String>()
            for (kv in query.split('&')) {
                val i = kv.indexOf('=')
                if (i <= 0) continue
                pm[kv.substring(0, i)] = decodePercent(kv.substring(i + 1))
            }
            fun qv(vararg keys: String): String {
                for (k in keys) {
                    val v = pm[k]
                    if (!v.isNullOrBlank()) return v
                }
                return ""
            }
            Node(
                name = name.ifBlank { host },
                host = host, port = port, uuid = pass,
                net = "hysteria2",
                security = qv("security").ifBlank { "tls" },
                sni = qv("sni", "peer").ifBlank { host },
                hostHeader = "", path = "/", flow = "",
                fp = qv("fp"), pbk = "", sid = "", spx = "",
                encryption = "none",
                mode = qv("obfs"),
                extra = qv("obfs-password"),
                alpn = qv("alpn"),
                ech = qv("ech"),
                pqv = "",
                pcs = qv("pcs", "pinSHA256", "pinnedPeerCertSha256"),
                vcn = qv("vcn", "verifyPeerCertByName"),
                curves = qv("curvePreferences", "curves")
            )
        } catch (_: Exception) {
            null
        }
    }
}

/** 生成 Xray 的完整配置：tun 入站 + 一个出站 + 路由规则。 */
object XrayConfig {

    fun build(ctx: Context, node: Node): String {
        val ech = node.ech.trim()
        val proxy = if (node.net == "hysteria2") hy2Outbound(node, ech) else vlessOutbound(node, ech)

        val inbounds = JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "tun")
                put("protocol", "tun")
                put("settings", JSONObject().apply {
                    put("name", "xray0")
                    put("MTU", 1280)
                    put("userLevel", 8)
                })
                put("sniffing", JSONObject().apply {
                    put("enabled", true)
                    put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                })
            })
            // 本机 HTTP 入站：给 App 自己的「资源更新」请求走节点用
            LocalProxy.inbound(ctx)?.let { put(it) }
        }

        val mode = RouteStore.mode(ctx)
        val geo = GeoAssets.available(ctx)
        val directDnsList = DirectDns.resolveForConfig(ctx)

        val outbounds = JSONArray().apply {
            put(proxy)
            put(JSONObject().apply {
                put("tag", "direct")
                put("protocol", "freedom")
                put("streamSettings", JSONObject().apply {
                    put("sockopt", JSONObject().apply {
                        put("domainStrategy", "UseIPv4")
                    })
                })
            })
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
            })
            put(JSONObject().apply {
                put("tag", "dns-out")
                put("protocol", "dns")
            })
        }

        // 直连 DNS 负责解析：节点自身域名（防止引导死锁）+ 国内/私有域名（本地 CDN 毫秒级直连）
        val directDomains = LinkedHashSet<String>()
        if (node.host.isNotBlank() && !DirectDns.isIpLiteral(node.host)) {
            directDomains.add("full:${node.host}")
        }
        val echDohHost = DirectDns.extractDohHost(ech)
        if (echDohHost.isNotBlank() && !DirectDns.isIpLiteral(echDohHost)) {
            directDomains.add("full:$echDohHost")
        }
        if (geo && mode != RouteStore.GLOBAL) {
            directDomains.add("geosite:private")
            if (mode != RouteStore.LAN) {
                directDomains.add("geosite:cn")
            }
        }
        if (mode == RouteStore.CUSTOM) {
            for (r in RouteStore.rules(ctx)) {
                if (r.outbound == "direct") {
                    for (d in RouteStore.splitList(r.domains)) directDomains.add(d)
                }
            }
        }

        val dnsServers = JSONArray()
        val directDnsIps = LinkedHashSet<String>()
        val dohBootstrapDomains = LinkedHashSet<String>()
        if (directDomains.isNotEmpty()) {
            val domArr = JSONArray().apply { directDomains.forEach { put(it) } }
            for (entry in directDnsList) {
                if (entry.startsWith("https://", true)) {
                    val localDoh = "https+local://" + entry.substring("https://".length)
                    val host = try { URL(entry).host } catch (_: Exception) { "" }
                    if (host.isNotBlank() && !DirectDns.isIpLiteral(host)) {
                        dohBootstrapDomains.add("full:$host")
                    }
                    dnsServers.put(JSONObject().apply {
                        put("address", localDoh)
                        put("domains", domArr)
                    })
                } else {
                    val (ip, port) = DirectDns.splitHostPort(entry)
                    if (DirectDns.isIpv4(ip)) {
                        directDnsIps.add(ip)
                        dnsServers.put(JSONObject().apply {
                            put("address", ip)
                            put("port", port)
                            put("domains", domArr)
                        })
                    }
                }
            }
            if (dohBootstrapDomains.isNotEmpty()) {
                val bootArr = JSONArray().apply { dohBootstrapDomains.forEach { put(it) } }
                for (ip in DirectDns.resolveAuto(ctx)) {
                    if (DirectDns.isIpv4(ip)) {
                        directDnsIps.add(ip)
                        dnsServers.put(JSONObject().apply {
                            put("address", ip)
                            put("port", 53)
                            put("domains", bootArr)
                        })
                    }
                }
            }
        }
        // 海外/非直连域名统一经代理解析，杜绝 GFW 污染与本地 DNS 泄露
        dnsServers.put(JSONObject().apply {
            put("address", "1.1.1.1")
            put("port", 53)
        })
        dnsServers.put(JSONObject().apply {
            put("address", "8.8.8.8")
            put("port", 53)
        })

        val rules = JSONArray()
        // 1. 拦截 TUN 入站全部 53 端口查询交由内置分流 DNS（dns-out）处理
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().put("tun"))
            put("port", "53")
            put("outboundTag", "dns-out")
        })
        // 2. Xray 内部 DNS 自身发出的查询：直连 DNS IP 走 direct，其余（1.1.1.1 / 8.8.8.8）走 proxy
        if (directDnsIps.isNotEmpty()) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("inboundTag", JSONArray().put("dns-in"))
                put("ip", JSONArray().apply { directDnsIps.forEach { put(it) } })
                put("outboundTag", "direct")
            })
        }
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().put("dns-in"))
            put("outboundTag", "proxy")
        })

        // 3. local-http（本机代理入站）只放行「资源更新」会用到的域名，其余一律拒绝，
        // 这样即便别的应用扫到这个端口也用不出什么名堂。
        val allow = JSONArray().apply {
            listOf(
                "domain:github.com", "domain:githubusercontent.com", "domain:cloudflare.com",
                "domain:ghfast.top", "domain:jsdelivr.net"
            ).forEach { put(it) }
            val subHost = try {
                URL(ProxyStore.subUrl(ctx)).host
            } catch (_: Exception) {
                ""
            }
            if (subHost.isNotBlank()) put("domain:$subHost")
        }
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().put("local-http"))
            put("domain", allow)
            put("outboundTag", "proxy")
        })
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().put("local-http"))
            put("outboundTag", "block")
        })
        val modeRules = RouteStore.buildRules(ctx)
        for (i in 0 until modeRules.length()) rules.put(modeRules.getJSONObject(i))

        return JSONObject().apply {
            put("log", JSONObject().put("loglevel", "warning"))
            put("dns", JSONObject().apply {
                put("tag", "dns-in")
                put("queryStrategy", "UseIPv4")
                put("servers", dnsServers)
            })
            put("inbounds", inbounds)
            put("outbounds", outbounds)
            put("routing", JSONObject().apply {
                put("domainStrategy", RouteStore.strategy(ctx))
                put("rules", rules)
            })
        }.toString()
    }

    private fun vlessOutbound(node: Node, ech: String): JSONObject = JSONObject().apply {
        put("tag", "proxy")
        put("protocol", "vless")
        put("settings", JSONObject().apply {
            put("vnext", JSONArray().put(JSONObject().apply {
                put("address", node.host)
                put("port", node.port)
                put("users", JSONArray().put(JSONObject().apply {
                    put("id", node.uuid)
                    put("encryption", node.encryption.ifBlank { "none" })
                    if (node.flow.isNotBlank()) put("flow", node.flow)
                    put("level", 8)
                }))
            }))
        })
        put("streamSettings", stream(node, ech))
        put("mux", JSONObject().put("enabled", false))
    }

    /** hysteria2：Xray 26 起内置 proxy/hysteria，走 hysteriaSettings + finalmask(salamander)。 */
    private fun hy2Outbound(n: Node, ech: String): JSONObject = JSONObject().apply {
        put("tag", "proxy")
        put("protocol", "hysteria")
        put("settings", JSONObject().apply {
            put("version", 2)
            put("address", n.host)
            put("port", n.port)
        })
        put("streamSettings", JSONObject().apply {
            put("network", "hysteria")
            put("security", "tls")
            put("tlsSettings", JSONObject().apply {
                put("serverName", n.sni)
                put("alpn", csvList(n.alpn) ?: JSONArray().put("h3").put("h2").put("http/1.1"))
                if (ech.isNotBlank()) put("echConfigList", ech)
                if (n.pcs.isNotBlank()) put("pinnedPeerCertSha256", n.pcs)
                if (n.vcn.isNotBlank()) put("verifyPeerCertByName", n.vcn)
                csvList(n.curves)?.let { put("curvePreferences", it) }
            })
            put("hysteriaSettings", JSONObject().apply {
                put("version", 2)
                put("auth", n.uuid)
                put("udpIdleTimeout", 60)
            })
            if (n.mode.equals("salamander", true) && n.extra.isNotBlank()) {
                put("finalmask", JSONObject().apply {
                    put("udp", JSONArray().put(JSONObject().apply {
                        put("type", "salamander")
                        put("settings", JSONObject().put("password", n.extra))
                    }))
                })
            }
        })
    }

    private fun stream(n: Node, ech: String): JSONObject = JSONObject().apply {
        put("network", n.net)
        put("security", n.security)
        when (n.security) {
            "tls" -> put("tlsSettings", JSONObject().apply {
                put("serverName", n.sni)
                if (n.fp.isNotBlank()) put("fingerprint", n.fp)
                csvList(n.alpn)?.let { put("alpn", it) }
                if (ech.isNotBlank()) put("echConfigList", ech)
                if (n.pcs.isNotBlank()) put("pinnedPeerCertSha256", n.pcs)
                if (n.vcn.isNotBlank()) put("verifyPeerCertByName", n.vcn)
                csvList(n.curves)?.let { put("curvePreferences", it) }
            })
            "reality" -> put("realitySettings", JSONObject().apply {
                put("serverName", n.sni)
                put("fingerprint", n.fp.ifBlank { "chrome" })
                put("publicKey", n.pbk)
                put("shortId", n.sid)
                if (n.pqv.isNotBlank()) put("mldsa65Verify", n.pqv)
                if (n.spx.isNotBlank()) put("spiderX", n.spx)
            })
        }
        when (n.net) {
            "ws" -> put("wsSettings", JSONObject().apply {
                put("path", n.path.ifBlank { "/" })
                if (n.hostHeader.isNotBlank()) put("host", n.hostHeader)
            })
            "httpupgrade" -> put("httpupgradeSettings", JSONObject().apply {
                put("path", n.path.ifBlank { "/" })
                put("host", n.hostHeader.ifBlank { n.sni })
            })
            "xhttp" -> put("xhttpSettings", JSONObject().apply {
                put("path", n.path.ifBlank { "/" })
                put("host", n.hostHeader.ifBlank { n.sni })
                put("mode", n.mode.ifBlank { "auto" })
                if (n.extra.isNotBlank()) {
                    try {
                        put("extra", JSONObject(n.extra))
                    } catch (_: Exception) {
                    }
                }
            })
            "grpc" -> put("grpcSettings", JSONObject().apply {
                put("serviceName", n.path.trim('/'))
            })
            "tcp" -> if (n.hostHeader.isNotBlank() && n.hostHeader != n.host) {
                put("tcpSettings", JSONObject().apply {
                    put("header", JSONObject().apply {
                        put("type", "http")
                        put("request", JSONObject().apply {
                            put("path", JSONArray().put("/"))
                            put("headers", JSONObject().put("Host", JSONArray().put(n.hostHeader)))
                        })
                    })
                })
            }
        }
    }

    private fun csvList(s: String): JSONArray? {
        if (s.isBlank()) return null
        val arr = JSONArray()
        for (x in s.split(',')) if (x.isNotBlank()) arr.put(x.trim())
        return if (arr.length() == 0) null else arr
    }
}

/** 路由设置：v2rayNG 式预定义规则 + 域名策略 + 自定义规则。 */
data class RouteRule(
    val outbound: String = "proxy",   // proxy / direct / block
    val domains: String = "",
    val ips: String = "",
    val ports: String = ""
) {
    val outboundLabel: String
        get() = when (outbound) {
            "direct" -> "直连"
            "block" -> "阻止"
            else -> "代理"
        }

    fun summary(): String {
        val d = domains.trim().replace('\n', ' ')
        val i = ips.trim().replace('\n', ' ')
        val body = listOf(d, i).filter { it.isNotBlank() }.joinToString(" · ")
        val p = if (ports.isBlank()) "" else " · :$ports"
        return (if (body.isBlank()) "（空规则）" else body) + p
    }
}

/**
 * 直连 DNS 管理与自动快速探测：
 * - 支持用户在设置页自定义一个或多个国内直连 DNS（IPv4、IPv4:端口 或 https:// DoH）；
 * - 留空（默认自动）时，并行 350ms 探测公共国内 DNS（119.29.29.29 / 223.5.5.5 / 114.114.114.114）与当前物理网卡 DNS，
 *   择优选择真正可达的国内 DNS（规避部分运营商丢弃单点 223.5.5.5:53 导致的 3 秒超时与海外 CDN 污染），按网络档案缓存 60 秒。
 */
object DirectDns {
    val DEFAULT_SERVERS = listOf("119.29.29.29", "223.5.5.5", "114.114.114.114")
    private const val CACHE_TTL_MS = 60_000L

    @Volatile
    private var cacheEnvKey = ""
    @Volatile
    private var cacheAt = 0L
    @Volatile
    private var cacheList: List<String> = emptyList()
    @Volatile
    private var lastSummary = "119.29.29.29"

    fun lastChosenSummary(): String = lastSummary

    fun clearCache() {
        cacheAt = 0L
        cacheList = emptyList()
    }

    fun parseEntries(raw: String): List<String> =
        raw.split('\n', '\r', ',', '，', ';', '；', ' ', '\t')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun isIpv4(s: String): Boolean {
        val parts = s.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            val v = p.toIntOrNull() ?: return false
            v in 0..255 && p == v.toString()
        }
    }

    fun isIpLiteral(s: String): Boolean {
        val t = s.trim().removePrefix("[").removeSuffix("]")
        return isIpv4(t) || t.contains(':')
    }

    fun splitHostPort(entry: String): Pair<String, Int> {
        val i = entry.lastIndexOf(':')
        if (i <= 0) return entry to 53
        val host = entry.substring(0, i)
        val port = entry.substring(i + 1).toIntOrNull() ?: return entry to 53
        return host to port
    }

    fun isValidEntry(entry: String): Boolean {
        if (entry.startsWith("https://", true)) {
            return try {
                val u = URL(entry)
                u.protocol.equals("https", true) && !u.host.isNullOrBlank()
            } catch (_: Exception) {
                false
            }
        }
        val (host, port) = splitHostPort(entry)
        return isIpv4(host) && port in 1..65535
    }

    fun extractDohHost(ech: String): String {
        val idx = ech.indexOf("https://", ignoreCase = true)
        if (idx < 0) return ""
        val urlStr = ech.substring(idx).substringBefore(' ').trim()
        return try { URL(urlStr).host.orEmpty() } catch (_: Exception) { "" }
    }

    private fun isPrivateIpv4(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 ||
            p[0] == 127 ||
            (p[0] == 192 && p[1] == 168) ||
            (p[0] == 172 && p[1] in 16..31) ||
            (p[0] == 100 && p[1] in 64..127)
    }

    private fun physicalDns(ctx: Context): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            val nets = cm.allNetworks.filter { n ->
                val c = cm.getNetworkCapabilities(n) ?: return@filter false
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
            val ordered = nets.sortedByDescending {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            for (n in ordered) {
                val lp = cm.getLinkProperties(n) ?: continue
                for (addr in lp.dnsServers) {
                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("127.") && !ip.startsWith("10.0.0.")) out.add(ip)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out.toList()
    }

    private fun probeUdp53(ctx: Context, ip: String, timeoutMs: Int = 350): Long {
        var sock: DatagramSocket? = null
        return try {
            val s = DatagramSocket()
            sock = s
            bindPhysicalUdp(ctx, s)
            s.soTimeout = timeoutMs
            val idHi = ((System.nanoTime() shr 8) and 0xFF).toByte()
            val idLo = (System.nanoTime() and 0xFF).toByte()
            val query = byteArrayOf(
                idHi, idLo, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x02, 'q'.code.toByte(), 'q'.code.toByte(),
                0x03, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0x00,
                0x00, 0x01, 0x00, 0x01
            )
            val addr = InetAddress.getByName(ip)
            val t0 = System.nanoTime()
            s.send(DatagramPacket(query, query.size, addr, 53))
            val rxBuf = ByteArray(512)
            val rx = DatagramPacket(rxBuf, rxBuf.size)
            s.receive(rx)
            val rtt = (System.nanoTime() - t0) / 1_000_000L
            if (rx.length >= 12 && rxBuf[0] == idHi && rxBuf[1] == idLo && (rxBuf[2].toInt() and 0x80) != 0) {
                rtt.coerceAtLeast(1L)
            } else -1L
        } catch (_: Throwable) {
            -1L
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun bindPhysicalUdp(ctx: Context, sock: DatagramSocket) {
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
            val nets = cm.allNetworks.filter { n ->
                val c = cm.getNetworkCapabilities(n) ?: return@filter false
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
            val pick = nets.firstOrNull {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: nets.firstOrNull()
            pick?.bindSocket(sock)
        } catch (_: Exception) {
        }
    }

    fun resolveAuto(ctx: Context): List<String> {
        val envKey = try { Strategy.netEnv(ctx).key } catch (_: Exception) { "" }
        val now = System.currentTimeMillis()
        if (cacheList.isNotEmpty() && cacheEnvKey == envKey && now - cacheAt < CACHE_TTL_MS) {
            return cacheList
        }
        val candidates = LinkedHashSet<String>()
        candidates.addAll(DEFAULT_SERVERS)
        candidates.addAll(physicalDns(ctx))

        val hits = Collections.synchronizedList(ArrayList<Pair<String, Long>>())
        val latch = CountDownLatch(candidates.size)
        for (ip in candidates) {
            Thread {
                try {
                    val rtt = probeUdp53(ctx, ip, 350)
                    if (rtt > 0) hits.add(ip to rtt)
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        try {
            latch.await(420, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }

        val sorted = synchronized(hits) { hits.sortedBy { it.second } }
        val pubHits = sorted.filter { !isPrivateIpv4(it.first) }.map { it.first }
        val privHits = sorted.filter { isPrivateIpv4(it.first) }.map { it.first }
        // 优先使用跨 Wi-Fi/5G 切换不失效的公共国内 DNS；仅当全部公共 UDP 53 被企业/校园网拦截时退回物理网卡 DNS
        val chosen = when {
            pubHits.isNotEmpty() -> pubHits.take(2)
            privHits.isNotEmpty() -> privHits.take(2)
            else -> DEFAULT_SERVERS
        }
        cacheEnvKey = envKey
        cacheAt = System.currentTimeMillis()
        cacheList = chosen
        lastSummary = chosen.joinToString(",")
        return chosen
    }

    fun resolveForConfig(ctx: Context): List<String> {
        val custom = parseEntries(RouteStore.directDns(ctx)).filter { isValidEntry(it) }
        if (custom.isNotEmpty()) {
            lastSummary = custom.joinToString(",")
            return custom
        }
        return resolveAuto(ctx)
    }
}

object RouteStore {
    private const val P = "route_store"
    private const val K_MODE = "mode"
    private const val K_STRATEGY = "domain_strategy"
    private const val K_RULES = "custom_rules"
    private const val K_DIRECT_DNS = "direct_dns"

    const val GLOBAL = "global"
    const val LAN = "lan"
    const val MAINLAND = "mainland"
    const val LAN_MAINLAND = "lan_mainland"
    const val CUSTOM = "custom"

    fun mode(ctx: Context): String = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
        .getString(K_MODE, LAN_MAINLAND) ?: LAN_MAINLAND

    fun setMode(ctx: Context, v: String) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putString(K_MODE, v).apply()

    fun strategy(ctx: Context): String = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
        .getString(K_STRATEGY, "IPIfNonMatch") ?: "IPIfNonMatch"

    fun setStrategy(ctx: Context, v: String) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putString(K_STRATEGY, v).apply()

    fun directDns(ctx: Context): String = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
        .getString(K_DIRECT_DNS, "")?.trim().orEmpty()

    fun setDirectDns(ctx: Context, v: String) {
        val normalized = DirectDns.parseEntries(v).joinToString(", ")
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putString(K_DIRECT_DNS, normalized).apply()
        DirectDns.clearCache()
    }

    fun rules(ctx: Context): MutableList<RouteRule> {
        val out = ArrayList<RouteRule>()
        val s = ctx.getSharedPreferences(P, Context.MODE_PRIVATE).getString(K_RULES, "") ?: ""
        if (s.isBlank()) return out
        try {
            val arr = JSONArray(s)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    RouteRule(
                        outbound = o.optString("outbound", "proxy"),
                        domains = o.optString("domains", ""),
                        ips = o.optString("ips", ""),
                        ports = o.optString("ports", "")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun setRules(ctx: Context, list: List<RouteRule>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(JSONObject().apply {
                put("outbound", r.outbound)
                put("domains", r.domains)
                put("ips", r.ips)
                put("ports", r.ports)
            })
        }
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putString(K_RULES, arr.toString()).apply()
    }

    fun modeLabel(mode: String): String = when (mode) {
        GLOBAL -> "全局代理"
        LAN -> "绕过局域网"
        MAINLAND -> "绕过大陆"
        CUSTOM -> "自定义"
        else -> "绕过局域网及大陆"
    }

    fun strategyLabel(s: String): String = when (s) {
        "AsIs" -> "AsIs（不解析域名）"
        "IPOnDemand" -> "IPOnDemand（遇到 IP 规则即解析）"
        else -> "IPIfNonMatch（域名规则不中再解析）"
    }

    private val PRIVATE_IPS = arrayOf(
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8",
        "100.64.0.0/10", "169.254.0.0/16", "224.0.0.0/4"
    )

    /**
     * 生成 routing.rules。
     * 注意：Xray 同一条 rule 中的 domain 与 ip 是逻辑与（AND）关系，因此域名规则与 IP 规则必须拆分为独立条目（OR）。
     * geo 资源缺失时自动退化为只绕过局域网，避免内核起不来。
     */
    fun buildRules(ctx: Context): JSONArray {
        val out = JSONArray()
        val geo = GeoAssets.available(ctx)
        val mode = mode(ctx)

        fun rule(outbound: String, domains: List<String>, ips: List<String>, ports: String = "") {
            if (domains.isEmpty() && ips.isEmpty() && ports.isBlank()) return
            out.put(JSONObject().apply {
                put("type", "field")
                put("outboundTag", outbound)
                if (domains.isNotEmpty()) put("domain", JSONArray().apply { domains.forEach { put(it) } })
                if (ips.isNotEmpty()) put("ip", JSONArray().apply { ips.forEach { put(it) } })
                if (ports.isNotBlank()) put("port", ports)
            })
        }

        when (mode) {
            GLOBAL -> Unit
            LAN -> {
                if (geo) {
                    rule("direct", listOf("geosite:private"), emptyList())
                    rule("direct", emptyList(), listOf("geoip:private"))
                } else {
                    rule("direct", emptyList(), PRIVATE_IPS.toList())
                }
            }
            MAINLAND -> if (geo) {
                rule("direct", listOf("geosite:cn"), emptyList())
                rule("direct", emptyList(), listOf("geoip:cn"))
            } else {
                rule("direct", emptyList(), PRIVATE_IPS.toList())
            }
            CUSTOM -> {
                for (r in rules(ctx)) {
                    val d = splitList(r.domains)
                    val i = splitList(r.ips)
                    val tag = when (r.outbound) {
                        "direct" -> "direct"
                        "block" -> "block"
                        else -> "proxy"
                    }
                    val port = r.ports.trim()
                    // 自定义规则同时填了域名与 IP 时按逻辑或拆成两条，避免踩中 Xray 同条目 AND 陷阱
                    if (d.isNotEmpty() && i.isNotEmpty()) {
                        rule(tag, d, emptyList(), port)
                        rule(tag, emptyList(), i, port)
                    } else {
                        rule(tag, d, i, port)
                    }
                }
            }
            else -> if (geo) {
                rule("direct", listOf("geosite:private"), emptyList())
                rule("direct", emptyList(), listOf("geoip:private"))
                rule("direct", listOf("geosite:cn"), emptyList())
                rule("direct", emptyList(), listOf("geoip:cn"))
            } else {
                rule("direct", emptyList(), PRIVATE_IPS.toList())
            }
        }
        return out
    }

    internal fun splitList(s: String): List<String> =
        s.split('\n', '\r', ',', '，', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
}

/**
 * 本机 HTTP 代理入站：App 自己的「资源更新」请求（geo 资源 / CF IP 段 / 订阅）从这里出节点，
 * 这样需要代理才能访问的更新，只要连接在就能完成；App 本体仍被排除在 VPN 之外，不会成环。
 * 只监听 127.0.0.1、端口随机；并且路由上只放行更新相关的域名（见 XrayConfig），防止被其它应用滥用。
 */
object LocalProxy {

    fun inbound(ctx: Context): JSONObject? {
        val p = ProxyStore.prefs(ctx)
        var port = p.getInt("lp_port", 0)
        if (port == 0) {
            port = try {
                java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
            } catch (_: Exception) {
                0
            }
            if (port == 0) return null
            p.edit().putInt("lp_port", port).apply()
        }
        return JSONObject().apply {
            put("tag", "local-http")
            put("protocol", "http")
            put("listen", "127.0.0.1")
            put("port", port)
            put("sniffing", JSONObject().put("enabled", false))
        }
    }

    fun isReady(ctx: Context): Boolean = ProxyStore.prefs(ctx).getInt("lp_port", 0) > 0

    /**
     * 更新类请求：默认**直连**（订阅、CF IP 段、镜像大多本来就能直连；
     * 节点带宽有限，27MB 的 geo 资源经节点要十几分钟）；
     * viaNode=true 时走本机入站出节点，给直连失败的情况兜底。
     */
    fun open(ctx: Context, url: String, viaNode: Boolean = false): HttpURLConnection {
        val u = URL(url)
        if (!viaNode || !VpnController.isRunning()) return u.openConnection() as HttpURLConnection
        val port = ProxyStore.prefs(ctx).getInt("lp_port", 0)
        if (port <= 0) return u.openConnection() as HttpURLConnection
        val proxy = java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", port))
        return u.openConnection(proxy) as HttpURLConnection
    }
}

/** 分应用代理。 */
object AppProxy {    private const val P = "app_proxy"
    fun enabled(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putBoolean("enabled", v).apply()

    fun bypassMode(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE).getBoolean("bypass", false)
    fun setBypassMode(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putBoolean("bypass", v).apply()

    fun selected(ctx: Context): MutableSet<String> =
        HashSet(ctx.getSharedPreferences(P, Context.MODE_PRIVATE).getStringSet("apps", emptySet()) ?: emptySet())

    fun setSelected(ctx: Context, set: Set<String>) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putStringSet("apps", set).apply()

    fun showSystem(ctx: Context) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).getBoolean("show_system", false)

    fun setShowSystem(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putBoolean("show_system", v).apply()

    fun gmsManualOff(ctx: Context) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).getBoolean("gms_manual_off", false)

    fun setGmsManualOff(ctx: Context, v: Boolean) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putBoolean("gms_manual_off", v).apply()

    /** Google / Gemini 等应用的登录令牌刷新、账号校验与推送长连（5228）由 GMS / GSF 系统服务代发。 */
    val GOOGLE_DEPS = listOf("com.google.android.gms", "com.google.android.gsf")

    fun isGoogleApp(pkg: String): Boolean =
        pkg !in GOOGLE_DEPS &&
                (pkg.startsWith("com.google.") || pkg == "com.android.vending" || pkg == "com.android.chrome")

    /** 返回本机实际已安装的 Google 依赖系统服务包名列表。 */
    fun installedGoogleDeps(ctx: Context): List<String> {
        val pm = ctx.packageManager
        return GOOGLE_DEPS.filter { pkg ->
            try {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    pm.getPackageInfo(pkg, android.content.pm.PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    /** 取得包的可读应用名，用于提示用户一并勾选了哪些系统服务。 */
    fun appLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        val ai = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.getApplicationInfo(pkg, android.content.pm.PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
        }
        ai.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
    } catch (_: Throwable) {
        pkg
    }

    /**
     * 代理模式下若已勾选 Google 系应用且用户未手动取消过 GMS，自动将本机已安装的 Google Play 服务
     * 显式写入已选列表（覆盖升级前的旧配置），返回本次新增的包名列表。
     */
    fun syncGoogleDepsIfNeeded(ctx: Context): List<String> {
        if (bypassMode(ctx) || gmsManualOff(ctx)) return emptyList()
        val cur = selected(ctx)
        if (cur.none { isGoogleApp(it) }) return emptyList()
        val missing = installedGoogleDeps(ctx).filter { it !in cur }
        if (missing.isEmpty()) return emptyList()
        cur.addAll(missing)
        setSelected(ctx, cur)
        return missing
    }
}

/** 测速结束后，将优选 IP 写入支持 Cloudflare 代理的节点。 */
object Replacer {
    /**
     * 若构建配置了双路节点前缀，则按源站分别写入（某路失败时保持对应节点不动）；
     * 开源通用模式下未配置特定前缀时，统一写入所有支持 CF 优选的节点。
     * 非 CF 端口直连节点（tcp / reality）和 hysteria2 始终跳过。
     */
    fun afterTest(
        ctx: android.content.Context, best: Rec?, records: List<Rec>,
        hkIp: String? = null, stlIp: String? = null
    ): String {
        val cfg = Config.load(ctx)
        if (best == null && hkIp == null && stlIp == null) return ""
        if (!cfg.replaceAllA) return ""
        val nodes = ProxyStore.nodes(ctx)
        if (nodes.isEmpty()) return "测速完成，但还没有订阅节点"
        ProxyStore.pruneNonCfOverrides(ctx)
        var n = 0
        val hkPrefixes = splitPrefixes(BuildProfile.HK_PREFIX)
        val stlPrefixes = splitPrefixes(BuildProfile.STL_PREFIX)
        if (hkPrefixes.isNotEmpty() || stlPrefixes.isNotEmpty()) {
            val fallback = best?.ip ?: hkIp ?: stlIp
            for (x in nodes) {
                if (!x.isCfCapable()) continue
                val isHk = hkPrefixes.any { x.name.startsWith(it, true) }
                val isStl = stlPrefixes.any { x.name.startsWith(it, true) }
                when {
                    isHk -> if (hkIp != null) { ProxyStore.setOverride(ctx, x.name, hkIp); n++ }
                    isStl -> if (stlIp != null) { ProxyStore.setOverride(ctx, x.name, stlIp); n++ }
                    fallback != null -> { ProxyStore.setOverride(ctx, x.name, fallback); n++ }
                }
            }
            if (n > 0) VpnController.restartIfNodeChanged(ctx)
            return if (n > 0) "双路最优 → $n 个 CF 节点" else ""
        }
        val ip = hkIp ?: stlIp ?: best?.ip ?: return ""
        for (x in nodes) if (x.isCfCapable()) {
            ProxyStore.setOverride(ctx, x.name, ip); n++
        }
        if (n > 0) VpnController.restartIfNodeChanged(ctx)
        return if (n > 0) "优选 IP → $n 个 CF 节点" else ""
    }

    private fun splitPrefixes(raw: String): List<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}
