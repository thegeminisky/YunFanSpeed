package com.yunfan.speed

import android.content.Context
import org.json.JSONArray

/** 全部可变参数。手机端并发上限固定 50。 */
data class Config(
    var ratio: Double = 1.0,
    var concurrency: Int = 100,
    var timeoutMs: Int = 800,
    var port: Int = 443,
    var attempts: Int = 2,
    var tlMax: Int = 9999,
    var tlrMax: Double = 1.0,
    var quickCount: Int = 1000,
    var speedNormal: Int = 20,
    var speedQuick: Int = 5,
    var speedSeconds: Int = 8,
    var speedMin: Double = 0.0,
    var colo: String = "",
    var customPool: String = "",
    // 一键替换支持优选的 Cloudflare 节点
    var replaceAllA: Boolean = true,
    // 记录每轮完整测速结果（只落盘，界面不可查看，随加密日志导出）
    var recordTests: Boolean = true,
    // 端到端健康检查：可选源站 /healthz 域名（由本地构建配置注入，开源默认留空）
    var hkHealth: String = BuildProfile.HK_HEALTH,
    var stlHealth: String = BuildProfile.STL_HEALTH,
    var throughputTest: Boolean = true,
    var autoCalibrate: Boolean = true,
    var autoConnectOnLaunch: Boolean = false
) {
    val effectiveConcurrency: Int get() = concurrency.coerceIn(1, 100)

    companion object {
        private const val PREFS = "cf_config"

        fun load(ctx: Context): Config {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = Config()
            return Config(
                ratio = sp.getString("ratio", d.ratio.toString())!!.toDoubleOrNull() ?: d.ratio,
                concurrency = (sp.getString("concurrency", "100")!!.toIntOrNull() ?: 100).coerceIn(1, 100),
                timeoutMs = sp.getString("timeoutMs", "${d.timeoutMs}")!!.toIntOrNull() ?: d.timeoutMs,
                port = 443,
                attempts = sp.getString("attempts", "${d.attempts}")!!.toIntOrNull() ?: d.attempts,
                tlMax = sp.getString("tlMax", "${d.tlMax}")!!.toIntOrNull() ?: d.tlMax,
                tlrMax = sp.getString("tlrMax", "${d.tlrMax}")!!.toDoubleOrNull() ?: d.tlrMax,
                quickCount = sp.getString("quickCount", "${d.quickCount}")!!.toIntOrNull() ?: d.quickCount,
                speedNormal = sp.getString("speedNormal", "${d.speedNormal}")!!.toIntOrNull() ?: d.speedNormal,
                speedQuick = sp.getString("speedQuick", "${d.speedQuick}")!!.toIntOrNull() ?: d.speedQuick,
                speedSeconds = sp.getString("speedSeconds", "${d.speedSeconds}")!!.toIntOrNull() ?: d.speedSeconds,
                speedMin = sp.getString("speedMin", "${d.speedMin}")!!.toDoubleOrNull() ?: d.speedMin,
                colo = sp.getString("colo", "") ?: "",
                customPool = sp.getString("customPool", "") ?: "",
                replaceAllA = sp.getBoolean("replaceAllA", true),
                recordTests = sp.getBoolean("recordTests", true),
                hkHealth = sp.getString("hkHealth", null)?.takeIf { it.isNotBlank() } ?: d.hkHealth,
                stlHealth = sp.getString("stlHealth", null)?.takeIf { it.isNotBlank() } ?: d.stlHealth,
                throughputTest = sp.getBoolean("throughputTest", true),
                autoCalibrate = sp.getBoolean("autoCalibrate", true),
                autoConnectOnLaunch = sp.getBoolean("autoConnectOnLaunch", false)
            )
        }

        fun save(ctx: Context, c: Config) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
                putString("ratio", c.ratio.toString())
                putString("concurrency", c.concurrency.toString())
                putString("timeoutMs", c.timeoutMs.toString())
                putString("port", c.port.toString())
                putString("attempts", c.attempts.toString())
                putString("tlMax", c.tlMax.toString())
                putString("tlrMax", c.tlrMax.toString())
                putString("quickCount", c.quickCount.toString())
                putString("speedNormal", c.speedNormal.toString())
                putString("speedQuick", c.speedQuick.toString())
                putString("speedSeconds", c.speedSeconds.toString())
                putString("speedMin", c.speedMin.toString())
                putString("colo", c.colo)
                putString("customPool", c.customPool)
                putBoolean("replaceAllA", c.replaceAllA)
                putBoolean("recordTests", c.recordTests)
                putString("hkHealth", c.hkHealth)
                putString("stlHealth", c.stlHealth)
                putBoolean("throughputTest", c.throughputTest)
                putBoolean("autoCalibrate", c.autoCalibrate)
                putBoolean("autoConnectOnLaunch", c.autoConnectOnLaunch)
                apply()
            }
        }
    }
}

/** 单个 IP 的测试结果。 */
data class Rec(
    val ip: String,
    var latency: Double = 0.0,
    var loss: Double = 0.0,
    var colo: String = "N/A",
    var speed: Double = 0.0,
    var ts: Long = System.currentTimeMillis(),
    /** 最近几次延迟样本，用于中位数/抖动打分；旧数据文件没有这一列。 */
    val samples: MutableList<Double> = ArrayList(),
    var fails: Int = 0
)

/** 可连通 IP 列表：存 filesDir/ips.json，避免 SharedPreferences 体积问题。 */
object Store {
    private const val FILE = "ips.json"
    private val map = LinkedHashMap<String, Rec>()
    private var loaded = false
    var updated: Long = 0L
        private set

    fun all(): List<Rec> = map.values.toList()
    fun size(): Int = map.size
    fun get(ip: String): Rec? = map[ip]

    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        map.clear()
        val f = ctx.getFileStreamPath(FILE)
        if (!f.exists()) {
            // 首次安装：从 APK 内置的预置结果导入，省掉第一次十几分钟的等待
            try {
                ctx.assets.open("ips_seed.json").use { input ->
                    f.writeBytes(input.readBytes())
                }
            } catch (_: Exception) {
            }
        }
        if (!f.exists()) return
        try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                val samples = ArrayList<Double>()
                a.optJSONArray(6)?.let { arr ->
                    for (j in 0 until arr.length()) samples.add(arr.optDouble(j))
                }
                val r = Rec(
                    ip = a.getString(0),
                    latency = a.optDouble(1, 0.0),
                    loss = a.optDouble(2, 0.0),
                    colo = a.optString(3, "N/A"),
                    speed = a.optDouble(4, 0.0),
                    ts = a.optLong(5, 0L),
                    samples = samples,
                    fails = a.optInt(7, 0)
                )
                map[r.ip] = r
            }
            updated = f.lastModified()
        } catch (_: Exception) {
        }
    }

    fun save(ctx: Context) {
        val arr = JSONArray()
        for (r in map.values) {
            val samples = JSONArray()
            for (v in r.samples) samples.put(v)
            arr.put(
                JSONArray()
                    .put(r.ip).put(r.latency).put(r.loss).put(r.colo).put(r.speed).put(r.ts)
                    .put(samples).put(r.fails)
            )
        }
        try {
            ctx.getFileStreamPath(FILE).writeText(arr.toString())
            updated = System.currentTimeMillis()
        } catch (_: Exception) {
        }
    }

    fun upsert(ctx: Context, recs: List<Rec>) {
        for (r in recs) {
            val old = map[r.ip]
            if (old != null) {
                r.samples.clear()
                r.samples.addAll(old.samples.takeLast(4))
                r.fails = old.fails
            }
            Strategy.addSample(r, r.latency)
            map[r.ip] = r
        }
        save(ctx)
    }

    fun remove(ctx: Context, ip: String) {
        map.remove(ip)
    }

    fun clear(ctx: Context) {
        map.clear()
        save(ctx)
    }

    /** 地区码清单：按字母 A–Z 排列，N/A（未知）排在最后。 */
    fun colos(): List<Pair<String, Int>> {
        val c = HashMap<String, Int>()
        for (r in map.values) {
            val k = r.colo.ifBlank { "N/A" }
            c[k] = (c[k] ?: 0) + 1
        }
        return c.entries
            .sortedWith(compareBy({ it.key == "N/A" }, { it.key }))
            .map { it.key to it.value }
    }

    fun coloCount(colo: String): Int =
        if (colo.isBlank()) map.size else map.values.count { it.colo.equals(colo, true) }

    fun hasColo(colo: String): Boolean = colo.isNotBlank() && coloCount(colo) > 0

    fun filterColo(colo: String): List<Rec> =
        if (colo.isBlank()) all() else all().filter { it.colo.equals(colo, true) }
}
