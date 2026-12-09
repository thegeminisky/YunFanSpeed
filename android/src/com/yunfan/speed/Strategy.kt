package com.yunfan.speed

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 新一代优选策略：
 *   - 按网络环境（Wi-Fi/网关/运营商）分档案
 *   - 从历史结果学习 /18 前缀的“快命中率”
 *   - 三档候选集：T1 定向 25 个 / T2 约 500 个 / T3 快前缀 12k + 均匀 3k
 *   - T4 端到端健康探测（香港/STL 各自排名），界面上不出现第四个档位
 */
object Strategy {
    const val FAST_MS = 120.0
    private const val MAX_SAMPLES = 5
    private val HK_DEFAULT: String get() = BuildProfile.HK_HEALTH
    private val STL_DEFAULT: String get() = BuildProfile.STL_HEALTH

    private val ASIA = setOf("HKG", "SIN", "NRT", "KIX", "TPE", "ICN", "BKK", "MNL", "SGN", "HND")
    private val US = setOf(
        "LAX", "SJC", "SEA", "DEN", "DFW", "ORD", "STL", "MCI", "MEM", "IND", "CMH",
        "DTW", "MSP", "ATL", "IAD", "EWR", "JFK", "BOS", "PHX", "SLC", "YVR", "YYZ", "YUL"
    )

    // ───────────────────────── 打分 ─────────────────────────
    fun addSample(r: Rec, ms: Double) {
        if (ms <= 0) return
        r.samples.add(ms)
        while (r.samples.size > MAX_SAMPLES) r.samples.removeAt(0)
        r.latency = ms
        r.ts = System.currentTimeMillis()
        if (ms > FAST_MS * 1.5) r.fails = (r.fails + 1).coerceAtMost(9)
    }

    /** 中位数 + 抖动惩罚；样本不足的 IP 先加 8ms 观察成本。 */
    fun score(r: Rec): Double {
        val s = r.samples.takeLast(MAX_SAMPLES).sorted()
        if (s.isEmpty()) return r.latency + 8.0
        val med = s[s.size / 2]
        val p90 = s[minOf(s.size - 1, (s.size * 0.9).toInt())]
        return med + 0.2 * (p90 - med) + r.fails * 6.0
    }

    fun pickBest(recs: List<Rec>): Rec? =
        recs.filter { it.latency > 0 }.minByOrNull { score(it) }

    // ───────────────────────── 网络档案 ─────────────────────────
    data class NetEnv(val key: String, val label: String)

    fun netEnv(ctx: Context): NetEnv {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm?.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val cell = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val tm = ctx.getSystemService(TelephonyManager::class.java)
        val op = tm?.networkOperatorName?.takeIf { it.isNotBlank() }
            ?: tm?.simOperatorName.orEmpty()
        val lp = net?.let { cm.getLinkProperties(it) }
        val gw = lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress ?: ""
        val dns = lp?.dnsServers?.joinToString(",") { it.hostAddress ?: "" } ?: ""
        val label = when {
            wifi -> "Wi-Fi · ${gw.ifBlank { "未知网关" }}"
            cell -> "移动网络 · ${op.ifBlank { "?" }}"
            else -> "其他网络"
        }
        val raw = listOf(if (wifi) "wifi" else if (cell) "cell" else "other", op, gw, dns)
            .joinToString("|")
        return NetEnv(md5(raw).take(12), label)
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    // ───────────────────────── 前缀学习 ─────────────────────────
    class PrefixBook(private val map: MutableMap<String, Stat> = HashMap()) {
        data class Stat(var n: Int = 0, var fast: Int = 0, var sum: Double = 0.0, var last: Long = 0L)

        fun add(ip: String, ms: Double) {
            if (ms <= 0) return
            val k = Strategy.prefix18(ip)
            if (k.isEmpty()) return
            val s = map.getOrPut(k) { Stat() }
            s.n++
            if (ms <= Strategy.FAST_MS) s.fast++
            s.sum += ms
            s.last = System.currentTimeMillis()
        }

        /** 快命中率（Laplace 平滑），只保留样本 >=5 且至少命中过一次的前缀。 */
        fun top(n: Int): List<String> {
            val rows = map.entries.filter { it.value.n >= 5 && it.value.fast > 0 }
            val sorted = if (rows.isNotEmpty()) {
                rows.sortedWith(
                    compareByDescending<Map.Entry<String, Stat>> { (it.value.fast + 1.0) / (it.value.n + 2.0) }
                        .thenByDescending { it.value.fast }
                        .thenByDescending { it.value.n }
                )
            } else {
                map.entries.filter { it.value.fast > 0 }
                    .sortedByDescending { it.value.fast }
            }
            return sorted.take(n).map { it.key }
        }

        fun save(ctx: Context, key: String) {
            try {
                val o = JSONObject()
                for ((k, s) in map) {
                    o.put(k, JSONArray().put(s.n).put(s.fast).put(s.sum).put(s.last))
                }
                val f = Strategy.prefixFile(ctx, key)
                f.parentFile?.mkdirs()
                f.writeText(o.toString())
            } catch (_: Exception) {
            }
        }

        companion object {
            fun loadOrSeed(ctx: Context): PrefixBook {
                val key = Strategy.netEnv(ctx).key
                val f = Strategy.prefixFile(ctx, key)
                val book = PrefixBook()
                if (f.exists()) {
                    try {
                        val o = JSONObject(f.readText())
                        for (k in o.keys()) {
                            val a = o.optJSONArray(k) ?: continue
                            book.map[k] = Stat(
                                n = a.optInt(0), fast = a.optInt(1),
                                sum = a.optDouble(2), last = a.optLong(3)
                            )
                        }
                        return book
                    } catch (_: Exception) {
                    }
                }
                // 首次/新环境：用现有 Store（含预置结果）做先验
                for (r in Store.all()) book.add(r.ip, r.latency)
                book.save(ctx, key)
                return book
            }

            fun update(ctx: Context, recs: List<Rec>) {
                val b = loadOrSeed(ctx)
                for (r in recs) b.add(r.ip, r.latency)
                b.save(ctx, Strategy.netEnv(ctx).key)
            }
        }
    }

    fun prefix18(ip: String): String {
        val o = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (o.size != 4) return ""
        val v = (o[0].toLong() shl 24) or (o[1].toLong() shl 16) or
                (o[2].toLong() shl 8) or o[3].toLong()
        val base = (v ushr 14) shl 14
        return "${(base shr 24) and 0xFF}.${(base shr 16) and 0xFF}.${(base shr 8) and 0xFF}.${base and 0xFF}/18"
    }

    private fun prefixFile(ctx: Context, key: String): File =
        File(File(ctx.filesDir, "strategy"), "prefix-$key.json")

    // ───────────────────────── 候选集 ─────────────────────────
    fun candidates(ctx: Context, pool: Pool, tier: String): List<String> {
        val ranked = Store.all().filter { it.latency > 0 }.sortedBy { score(it) }
        val fast = ranked.filter { it.latency <= FAST_MS }
        val out = LinkedHashSet<String>()
        when (tier) {
            "quick" -> {
                currentIp(ctx)?.let { out.add(it) }
                ranked.take(20).forEach { out.add(it.ip) }
                out.addAll(newIps(ctx, pool, 5))
                if (out.isEmpty()) out.addAll(pool.sample(30))
            }
            "full" -> {
                val prefixes = PrefixBook.loadOrSeed(ctx).top(12)
                if (prefixes.isNotEmpty()) {
                    val per = (12_000 / prefixes.size).coerceAtLeast(200)
                    for (p in prefixes) randomInPrefix(p, per, out)
                }
                out.addAll(pool.sample(3_000))
                if (out.size < 6_000) out.addAll(pool.sample(6_000 - out.size))
            }
            else -> {
                ranked.take(100).forEach { out.add(it.ip) }
                val rest = fast.filter { it.ip !in out }
                out.addAll(rest.shuffled().take(300).map { it.ip })
                out.addAll(newIps(ctx, pool, 100))
                if (out.isEmpty()) out.addAll(pool.sample(300))
            }
        }
        return out.toList()
    }

    private fun currentIp(ctx: Context): String? =
        ProxyStore.selected(ctx)?.host?.takeIf { it.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}")) }

    /** 从学到的快前缀里取 n 个当前库里没有的 IP。 */
    private fun newIps(ctx: Context, pool: Pool, n: Int): List<String> {
        val prefixes = PrefixBook.loadOrSeed(ctx).top(12)
        if (prefixes.isEmpty()) {
            val out = ArrayList<String>()
            for (ip in pool.sample(n * 2)) if (Store.get(ip) == null) out.add(ip)
            return out.take(n)
        }
        val cand = LinkedHashSet<String>()
        val per = (n / prefixes.size).coerceAtLeast(1)
        for (p in prefixes) {
            if (cand.size >= n * 2) break
            randomInPrefix(p, per, cand)
        }
        var guard = 0
        while (cand.size < n * 3 && guard < n * 30) {
            randomInPrefix(prefixes[guard % prefixes.size], 1, cand)
            guard++
        }
        val fresh = cand.filter { Store.get(it) == null }
        return (fresh + cand).distinct().take(n)
    }

    private fun randomInPrefix(prefix: String, n: Int, existing: MutableSet<String>) {
        val parts = prefix.split("/")
        val bits = parts.getOrNull(1)?.toIntOrNull() ?: 18
        val o = parts[0].split(".").mapNotNull { it.toIntOrNull() }
        if (o.size != 4) return
        val base = (o[0].toLong() shl 24) or (o[1].toLong() shl 16) or
                (o[2].toLong() shl 8) or o[3].toLong()
        val size = 1L shl (32 - bits)
        val mask = size - 1
        val rnd = Random()
        var guard = 0
        var added = 0
        while (added < n && guard < n * 30) {
            val v = base + (rnd.nextLong() and mask)
            val ip = "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"
            if (existing.add(ip)) added++
            guard++
        }
    }

    // ───────────────────────── T4：端到端健康探测 ─────────────────────────
    data class HResult(
        val ip: String, val host: String, val ok: Boolean, val code: Int,
        val ttfbMs: Long, val totalMs: Long, val kbps: Double,
        val colo: String, val node: String, val err: String?
    )

    data class OriginBest(
        val ip: String, val ttfbMs: Long, val kbps: Double,
        val colo: String, val node: String, val ts: Long
    )

    data class T4Result(val hk: OriginBest?, val stl: OriginBest?, val probes: List<HResult>)

    fun t4(
        ctx: Context, tier: String, alive: List<Rec>,
        onProgress: ((Float) -> Unit)? = null
    ): T4Result {
        val cfg = Config.load(ctx)
        val hkHost = hostOf(cfg.hkHealth)
        val stlHost = hostOf(cfg.stlHealth)
        if (hkHost.isBlank() && stlHost.isBlank()) {
            onProgress?.invoke(1f)
            return T4Result(null, null, emptyList())
        }
        val n = when (tier) {
            "T1" -> 3
            "T2" -> 8
            else -> 12
        }
        val ranked = alive.filter { it.latency > 0 }.sortedBy { score(it) }

        fun pick(origin: String): List<String> {
            val out = LinkedHashSet<String>()
            ranked.take(n).forEach { out.add(it.ip) }
            val want = if (origin == "hk") ASIA else US
            alive.filter { it.colo.uppercase(Locale.US) in want }
                .sortedBy { score(it) }.take(maxOf(2, n / 2)).forEach { out.add(it.ip) }
            if (origin == "stl") {
                // 再加几个远端候选（LAX/FRA/AMS 一带），避免只测近端
                alive.filter { it.latency >= 150 }.sortedBy { it.latency }
                    .take(maxOf(2, n / 2)).forEach { out.add(it.ip) }
            }
            return out.toList()
        }

        val probes = ArrayList<HResult>()
        var hk: OriginBest? = null
        var stl: OriginBest? = null
        val useTp = cfg.throughputTest
        val maxFinal = if (tier == "T1") 2 else 3
        val hkIps = if (hkHost.isNotBlank()) pick("hk") else emptyList()
        val stlIps = if (stlHost.isNotBlank()) pick("stl") else emptyList()
        // 进度单位：初筛每个 IP 一份，决赛圈复测 + 吞吐各算一份
        val units = (hkIps.size + stlIps.size + (if (useTp) maxFinal * 2 else 0) + 2).coerceAtLeast(1)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val tick: () -> Unit = {
            if (onProgress != null) {
                val d = done.incrementAndGet()
                onProgress((d.toFloat() / units).coerceIn(0f, 0.99f))
            }
        }
        // 两条线路并行探测：互不干扰，墙钟时间直接对折
        val latch = java.util.concurrent.CountDownLatch(
            (if (hkHost.isNotBlank() && hkIps.isNotEmpty()) 1 else 0) +
                (if (stlHost.isNotBlank() && stlIps.isNotEmpty()) 1 else 0)
        )
        val hkPick = java.util.concurrent.atomic.AtomicReference<HealthPick?>()
        val stlPick = java.util.concurrent.atomic.AtomicReference<HealthPick?>()
        if (hkHost.isNotBlank() && hkIps.isNotEmpty()) {
            Thread {
                try {
                    hkPick.set(healthFor(ctx, hkHost, hkIps, useTp, maxFinal, tick))
                } catch (_: Throwable) {
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        if (stlHost.isNotBlank() && stlIps.isNotEmpty()) {
            Thread {
                try {
                    stlPick.set(healthFor(ctx, stlHost, stlIps, useTp, maxFinal, tick))
                } catch (_: Throwable) {
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        latch.await(60, java.util.concurrent.TimeUnit.SECONDS)
        hkPick.get()?.let { hk = it.best; probes.addAll(it.probes) }
        stlPick.get()?.let { stl = it.best; probes.addAll(it.probes) }
        onProgress?.invoke(1f)
        // 健康探测顺带把 colo 写回（cf-ray 后缀），不再单独逐 IP 解析
        var changed = false
        for (h in probes) {
            if (h.ok && h.colo.isNotBlank()) {
                Store.get(h.ip)?.let { it.colo = h.colo; changed = true }
            }
        }
        if (changed) Store.save(ctx)
        saveBest(ctx, "hk", hk)
        saveBest(ctx, "stl", stl)
        return T4Result(hk, stl, probes)
    }

    private data class HealthPick(val best: OriginBest?, val probes: List<HResult>)

    /** 返回该源站所有 IP 的探测结果，并挑出最优。 */
    private fun healthFor(
        ctx: Context, host: String, ips: List<String>,
        throughput: Boolean, maxFinal: Int, onEach: () -> Unit
    ): HealthPick {
        if (ips.isEmpty()) return HealthPick(null, emptyList())
        val all = ArrayList<HResult>()
        // 第一轮初筛：候选一次性并发探完（正常边缘节点 1s 内回包，3s 已经足够宽松）
        val par = ips.size.coerceIn(1, 24)
        all.addAll(Health.probeAll(ctx, ips, host, 0, 1500, par, onEach))
        var rows = medianRows(all)
        // 网络刚抖过时可能全灭，补一轮，不做第三轮
        if (rows.isEmpty()) {
            all.addAll(Health.probeAll(ctx, ips, host, 0, 1500, par, onEach))
            rows = medianRows(all)
        }
        if (rows.isEmpty()) return HealthPick(null, all)
        val limit = rows.first().second * 13 / 10 + 60
        val finalists = rows.filter { it.second <= limit }.take(maxFinal).map { it.first }

        // 吞吐：128KB 并发量一遍，避免串行两三个 256KB 探针把整轮拖长
        val tps = HashMap<String, HResult>()
        if (throughput && finalists.isNotEmpty()) {
            for (r in Health.probeAll(ctx, finalists, host, 65536, 2500, finalists.size, onEach)) {
                tps[r.ip] = r
            }
        }

        val best = LinkedHashMap<String, HResult>()
        for (ip in finalists) {
            val base = all.filter { it.ip == ip && it.ok }.minByOrNull { it.ttfbMs } ?: continue
            val tp = tps[ip]
            best[ip] = if (tp != null && tp.ok && tp.kbps > 0) {
                // 吞吐探针的 TTFB 只作参考，主排序仍用延迟中位数
                base.copy(kbps = tp.kbps, colo = tp.colo.ifBlank { base.colo })
            } else {
                base
            }
        }
        if (best.isEmpty()) return HealthPick(null, all)
        val maxK = best.values.maxOf { it.kbps }
        val chosen = if (throughput && maxK > 0) {
            // 吞吐不能低于最优的一半，再在这个前提下选 TTFB 最低的
            val floor = maxK * 0.5
            best.values.filter { it.kbps >= floor }.minByOrNull { it.ttfbMs }
                ?: best.values.minByOrNull { it.ttfbMs }!!
        } else {
            best.values.minByOrNull { it.ttfbMs }!!
        }
        val ob = OriginBest(
            chosen.ip, chosen.ttfbMs, chosen.kbps, chosen.colo, chosen.node,
            System.currentTimeMillis()
        )
        return HealthPick(ob, all)
    }

    /** 每个 IP 取成功样本的中位 TTFB，升序。 */
    private fun medianRows(all: List<HResult>): List<Pair<String, Long>> {
        val grouped = all.groupBy { it.ip }
        val rows = ArrayList<Pair<String, Long>>()
        for ((ip, list) in grouped) {
            val ok = list.filter { it.ok && it.ttfbMs > 0 }
            if (ok.isEmpty()) continue
            val t = ok.map { it.ttfbMs }.sorted()
            rows.add(ip to t[t.size / 2])
        }
        rows.sortBy { it.second }
        return rows
    }

    fun bestOf(ctx: Context, origin: String): OriginBest? =
        bestBoth(ctx, netEnv(ctx).key).let { if (origin == "hk") it.first else it.second }

    fun bestBoth(ctx: Context, envKey: String): Pair<OriginBest?, OriginBest?> {
        val f = originFile(ctx, envKey)
        if (!f.exists()) return null to null
        return try {
            val o = JSONObject(f.readText())
            fun parse(k: String): OriginBest? {
                val a = o.optJSONArray(k) ?: return null
                return OriginBest(
                    a.optString(0), a.optLong(1), a.optDouble(2),
                    a.optString(3), a.optString(4), a.optLong(5)
                )
            }
            parse("hk") to parse("stl")
        } catch (_: Exception) {
            null to null
        }
    }

    private fun saveBest(ctx: Context, origin: String, b: OriginBest?) {
        if (b == null) return
        val key = netEnv(ctx).key
        val f = originFile(ctx, key)
        val o = if (f.exists()) try { JSONObject(f.readText()) } catch (_: Exception) { JSONObject() } else JSONObject()
        o.put(origin, JSONArray().put(b.ip).put(b.ttfbMs).put(b.kbps).put(b.colo).put(b.node).put(b.ts))
        try {
            f.parentFile?.mkdirs()
            f.writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    private fun originFile(ctx: Context, key: String): File =
        File(File(ctx.filesDir, "strategy"), "origin-$key.json")

    fun hostOf(s: String): String =
        s.trim().removePrefix("https://").removePrefix("http://").substringBefore('/').trim()

    // ───────────────────────── 首次安装/升级迁移 ─────────────────────────
    fun ensure(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences("strategy_v2", Context.MODE_PRIVATE)
        var changed = false
        if (!sp.getBoolean("init", false)) {
            val c = Config.load(ctx)
            c.timeoutMs = 800
            c.attempts = 2
            c.concurrency = 100
            c.port = 443
            c.throughputTest = true
            c.autoCalibrate = true
            c.replaceAllA = true
            if (c.hkHealth.isBlank()) c.hkHealth = HK_DEFAULT
            if (c.stlHealth.isBlank()) c.stlHealth = STL_DEFAULT
            Config.save(ctx, c)
            PrefixBook.loadOrSeed(ctx)
            sp.edit().putBoolean("init", true).apply()
            RunLog.add("策略初始化：三档候选 + 端到端校验")
            changed = true
        }
        if (!sp.getBoolean("init2", false)) {
            val c = Config.load(ctx)
            c.port = 443
            c.replaceAllA = true
            c.autoCalibrate = true
            if (c.hkHealth.isBlank()) c.hkHealth = HK_DEFAULT
            if (c.stlHealth.isBlank()) c.stlHealth = STL_DEFAULT
            Config.save(ctx, c)
            sp.edit().putBoolean("init2", true).apply()
            changed = true
        }
        return changed
    }
}

/** 端到端健康探测：直连候选 IP，SNI 用健康域名，读 HTTP 状态、TTFB 与吞吐。 */
object Health {
    fun probeAll(
        ctx: Context, ips: List<String>, host: String, bytes: Int,
        timeoutMs: Int, parallel: Int, onEach: (() -> Unit)? = null
    ): List<Strategy.HResult> {
        if (ips.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(parallel, ips.size).coerceAtLeast(1))
        val latch = CountDownLatch(ips.size)
        val out = Collections.synchronizedList(ArrayList<Strategy.HResult>())
        for (ip in ips) {
            pool.execute {
                try {
                    out.add(probe(ctx, ip, host, bytes, timeoutMs))
                } catch (_: Throwable) {
                } finally {
                    latch.countDown()
                    onEach?.invoke()
                }
            }
        }
        try {
            latch.await(timeoutMs.toLong() * 3, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
        pool.shutdownNow()
        return out.toList()
    }

    fun probe(ctx: Context, ip: String, host: String, bytes: Int, timeoutMs: Int): Strategy.HResult {
        val start = System.currentTimeMillis()
        var socket: SSLSocket? = null
        try {
            val f = SSLSocketFactory.getDefault() as SSLSocketFactory
            val plain = Socket()
            bindPhysical(ctx, plain)
            plain.connect(InetSocketAddress(ip, 443), timeoutMs)
            plain.soTimeout = timeoutMs
            val s = f.createSocket(plain, host, 443, true) as SSLSocket
            socket = s
            s.soTimeout = timeoutMs
            val p = s.sslParameters
            p.serverNames = listOf(SNIHostName(host))
            p.endpointIdentificationAlgorithm = "HTTPS"
            s.sslParameters = p
            s.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.session)) {
                throw java.io.IOException("TLS 主机名校验失败")
            }

            val out = s.outputStream
            val path = if (bytes > 0) "/healthz?bytes=$bytes&x=${System.nanoTime()}" else "/healthz?x=${System.nanoTime()}"
            out.write(
                ("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: YunFan/1.8\r\n" +
                        "Accept: */*\r\nConnection: close\r\n\r\n").toByteArray()
            )
            out.flush()

            val input = s.inputStream
            val buf = ByteArray(8192)
            val head = ByteArrayOutputStream()
            var headerEnd = -1
            var firstByte = 0L
            while (headerEnd < 0) {
                val n = input.read(buf)
                if (n <= 0) break
                if (firstByte == 0L) firstByte = System.currentTimeMillis()
                head.write(buf, 0, n)
                headerEnd = indexOf(head.toByteArray(), "\r\n\r\n".toByteArray())
                if (head.size() > 16384) break
            }
            val raw = head.toByteArray()
            val headerText = String(raw, 0, if (headerEnd > 0) headerEnd else raw.size, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val code = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 0
            val headers = HashMap<String, String>()
            for (l in lines.drop(1)) {
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase(Locale.US)] = l.substring(i + 1).trim()
            }
            val colo = headers["cf-ray"]?.substringAfterLast('-')?.uppercase(Locale.US) ?: ""
            val node = headers["x-health-node"] ?: ""
            val bodyStart = if (headerEnd > 0) headerEnd + 4 else raw.size
            var bodyLen = (raw.size - bodyStart).coerceAtLeast(0)
            val want = if (bytes > 0) bytes else 2
            val body = ByteArrayOutputStream()
            if (bodyLen > 0) body.write(raw, bodyStart, bodyLen)
            val bodyT0 = if (firstByte > 0) firstByte else System.currentTimeMillis()
            while (body.size() < want) {
                val n = try { input.read(buf) } catch (_: Exception) { -1 }
                if (n <= 0) break
                body.write(buf, 0, n)
                if (System.currentTimeMillis() - bodyT0 > timeoutMs) break
            }
            val done = System.currentTimeMillis()
            val ttfb = if (firstByte > 0) firstByte - start else done - start
            val total = done - start
            val got = body.toByteArray()
            val ok = code == 200 && if (bytes > 0) got.size >= bytes else String(got, 0, minOf(2, got.size)) == "ok"
            val kbps = if (bytes > 0 && done > bodyT0) bytes.toDouble() / (done - bodyT0) else 0.0
            return Strategy.HResult(ip, host, ok, code, ttfb, total, kbps, colo, node, null)
        } catch (t: Throwable) {
            return Strategy.HResult(
                ip, host, false, 0, 0, System.currentTimeMillis() - start,
                0.0, "", "", t.javaClass.simpleName + ":" + (t.message ?: "")
            )
        } finally {
            try { socket?.close() } catch (_: Exception) {
            }
        }
    }

    /** 绑定物理网络，避免连着 VPN 时探到自己。 */
    private fun bindPhysical(ctx: Context, socket: Socket) {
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
            pick?.bindSocket(socket)
        } catch (_: Exception) {
        }
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || hay.size < needle.size) return -1
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
