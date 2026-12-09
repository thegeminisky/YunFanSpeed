package com.yunfan.speed

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 测速记录：每轮测速把完整结果作为一行 JSON 追加到 files/test-records/tests.jsonl。
 *
 * 设计约束（来自需求）：
 * - 不设文件大小上限，有多少留多少；
 * - 界面不提供任何查看入口，只能随「导出加密日志」以 yunfan-tests-*.yflog 加密导出；
 * - 记录内容足够复盘策略：参数快照、池子规模、阶段耗时、每个 IP 的结果、失败 IP、最终最优。
 */
object TestRecords {
    private const val DIR = "test-records"
    private const val NAME = "tests.jsonl"
    private const val META = "test_records_meta"
    private const val K_ROUNDS = "rounds"
    private const val K_BYTES = "bytes"

    private var app: Context? = null
    private val exec = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

    fun bind(ctx: Context) {
        app = ctx.applicationContext
    }

    fun file(ctx: Context): File = File(File(ctx.filesDir, DIR), NAME)

    /** 只返回轮数与占用字节，用于设置页提示；不含任何测试内容。 */
    fun stats(ctx: Context): Pair<Int, Long> {
        val sp = ctx.getSharedPreferences(META, Context.MODE_PRIVATE)
        val bytes = maxOf(sp.getLong(K_BYTES, 0L), file(ctx).length())
        return sp.getInt(K_ROUNDS, 0) to bytes
    }

    fun fmtBytes(n: Long): String = when {
        n >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", n / 1073741824.0)
        n >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", n / 1048576.0)
        n >= 1024L -> String.format(Locale.US, "%.0f KB", n / 1024.0)
        else -> "$n B"
    }

    fun record(
        ctx: Context,
        mode: String,
        cfg: Config,
        pool: Pool,
        listSize: Int,
        tried: List<String>,
        alive: List<Rec>,
        scanMs: Long,
        coloMs: Long,
        totalMs: Long,
        stopped: Boolean,
        best: Rec?,
        replaced: String,
        tier: String = "",
        profile: String = "",
        hk: Strategy.OriginBest? = null,
        stl: Strategy.OriginBest? = null,
        probes: List<Strategy.HResult> = emptyList()
    ) {
        val appCtx = app ?: ctx.applicationContext
        exec.execute {
            try {
                val aliveIps = HashSet<String>(alive.size * 2)
                val results = JSONArray()
                var speedTested = 0
                for (r in alive) {
                    aliveIps.add(r.ip)
                    if (r.speed > 0) speedTested++
                    results.put(JSONObject().apply {
                        put("ip", r.ip)
                        put("ms", r.latency)
                        put("loss", r.loss)
                        put("colo", r.colo)
                        put("mbps", r.speed)
                    })
                }
                val failed = JSONArray()
                for (ip in tried) if (ip !in aliveIps) failed.put(ip)

                val line = JSONObject().apply {
                    put("v", 1)
                    put("ts", System.currentTimeMillis())
                    put("iso", iso.format(Date()))
                    put("app", versionName(appCtx))
                    put("mode", mode)
                    put("tier", tier)
                    put("profile", profile)
                    put("stopped", stopped)
                    put("cfg", JSONObject().apply {
                        put("ratio", cfg.ratio)
                        put("concurrency", cfg.effectiveConcurrency)
                        put("timeoutMs", cfg.timeoutMs)
                        put("port", cfg.port)
                        put("attempts", cfg.attempts)
                        put("tlMax", cfg.tlMax)
                        put("tlrMax", cfg.tlrMax)
                        put("speedMin", cfg.speedMin)
                        put("quickCount", cfg.quickCount)
                        put("speedNormal", cfg.speedNormal)
                        put("speedQuick", cfg.speedQuick)
                        put("speedSeconds", cfg.speedSeconds)
                        put("colo", cfg.colo)
                        put("customPool", cfg.customPool.isNotBlank())
                    })
                    put("pool", JSONObject().apply {
                        put("total", pool.total)
                        put("custom", cfg.customPool.isNotBlank())
                    })
                    put("scope", JSONObject().apply {
                        put("listSize", listSize)
                        put("tried", tried.size)
                    })
                    put("counts", JSONObject().apply {
                        put("alive", alive.size)
                        put("speedTested", speedTested)
                    })
                    put("timing", JSONObject().apply {
                        put("scanMs", scanMs)
                        put("coloMs", coloMs)
                        put("speedMs", (totalMs - scanMs - coloMs).coerceAtLeast(0))
                        put("totalMs", totalMs)
                    })
                    put("results", results)
                    put("failed", failed)
                    put("best", best?.ip ?: "")
                    put("replaced", replaced)
                    put("origins", JSONObject().apply {
                        hk?.let {
                            put("hk", JSONObject().apply {
                                put("ip", it.ip); put("ttfbMs", it.ttfbMs)
                                put("kbps", it.kbps); put("colo", it.colo)
                                put("node", it.node); put("ts", it.ts)
                            })
                        }
                        stl?.let {
                            put("stl", JSONObject().apply {
                                put("ip", it.ip); put("ttfbMs", it.ttfbMs)
                                put("kbps", it.kbps); put("colo", it.colo)
                                put("node", it.node); put("ts", it.ts)
                            })
                        }
                    })
                    put("health", JSONArray().apply {
                        for (h in probes) put(JSONObject().apply {
                            put("ip", h.ip); put("host", h.host); put("ok", h.ok)
                            put("code", h.code); put("ttfbMs", h.ttfbMs)
                            put("totalMs", h.totalMs); put("kbps", h.kbps)
                            put("colo", h.colo); put("node", h.node)
                            put("err", h.err ?: "")
                        })
                    })
                }.toString()

                synchronized(lock) {
                    val dir = File(appCtx.filesDir, DIR)
                    if (!dir.exists()) dir.mkdirs()
                    val bytes = line.toByteArray(Charsets.UTF_8)
                    java.io.FileOutputStream(file(appCtx), true).use { out ->
                        out.write(bytes)
                        out.write('\n'.code)
                    }
                    val sp = appCtx.getSharedPreferences(META, Context.MODE_PRIVATE)
                    sp.edit()
                        .putInt(K_ROUNDS, sp.getInt(K_ROUNDS, 0) + 1)
                        .putLong(K_BYTES, sp.getLong(K_BYTES, 0L) + bytes.size + 1)
                        .apply()
                }
            } catch (e: Exception) {
                RunLog.add("测速记录写入失败：${e.javaClass.simpleName} ${e.message ?: ""}")
            }
        }
    }

    /** 导出前把队列里积压的轮次刷完。 */
    fun flush() {
        try {
            exec.submit { }.get(8, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }

    fun readBytes(ctx: Context): ByteArray = try {
        flush()
        synchronized(lock) {
            val f = file(ctx)
            if (f.exists()) f.readBytes() else ByteArray(0)
        }
    } catch (_: Exception) {
        ByteArray(0)
    }

    private fun versionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }
}
