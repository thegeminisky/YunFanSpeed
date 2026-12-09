package com.yunfan.speed

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.Locale

/**
 * 一轮测速的统一执行器：主页的「CF优选」按钮与「CF优选IP」页共用同一条流水线。
 *
 * 进度不再直接用「完成数 / 总数」——那样前半段成功探针扎堆完成，进度条会瞬间冲到 70%，
 * 然后剩下的超时探针再一点点爬。这里改成三档合成：
 *   1. 阶段配额（延迟扫描 0–58%、地区码 58–72%、端到端 72–98%）；
 *   2. 阶段内的实际完成量；
 *   3. 阶段内的「时间爬升」——按预计耗时做指数逼近，保证实测比预估慢时进度条仍然在动。
 * 三者取较大值后再做指数平滑，所以看起来是匀速推进会、临近阶段结束自然减速。
 */
object TestFlow {

    data class Summary(
        val kind: String,
        val tier: String,
        val alive: Int,
        val stopped: Boolean,
        val elapsedMs: Long,
        val replaced: String
    )

    @Volatile
    var running = false
        private set

    /** 0–1 的展示进度，由内部泵每 50ms 刷新。 */
    @Volatile
    var fraction = 0f
        private set

    private const val DEBUG = false
    private val ui = Handler(Looper.getMainLooper())
    private var engine: Engine? = null

    fun stop() {
        engine?.stop?.set(true)
    }

    /** 阶段进度：起点、配额、预计耗时、实际完成比例。 */
    private class Track {
        @Volatile var base = 0f
        @Volatile var span = 0f
        @Volatile var startAt = System.currentTimeMillis()
        @Volatile var est = 1000L
        @Volatile var data = 0f

        /** 实际完成量参与合成的权重：扫描/地区码阶段探针完成扎堆，全按完成量算会一跳一大截。 */
        @Volatile var dataWeight = 0.45f

        fun begin(base: Float, span: Float, estMs: Long, dw: Float = 0.45f) {
            if (DEBUG) Log.d("YunFanP", "stage base=$base span=$span est=$estMs dw=$dw")
            this.base = base
            this.span = span
            this.est = estMs.coerceAtLeast(400L)
            this.data = 0f
            this.dataWeight = dw
            this.startAt = System.currentTimeMillis()
        }
    }

    fun start(
        ctx: Context,
        kind: String,
        pool: Pool,
        onStatus: (String) -> Unit,
        onProgress: (Float) -> Unit,
        onDone: (Summary) -> Unit
    ): Boolean {
        if (running) return false
        running = true
        fraction = 0f
        ui.post { onProgress(0f) }

        val app = ctx.applicationContext
        Store.load(app)
        val cfg = Config.load(app)
        val cfgSnapshot = cfg.copy()
        val listBefore = Store.size()
        val tier = when (kind) {
            "quick" -> "T1"
            "full" -> "T3"
            else -> "T2"
        }
        val e = Engine(cfg)
        engine = e
        val track = Track()
        val t0 = System.currentTimeMillis()

        var lastStatusAt = 0L
        val status = { s: String ->
            val now = System.currentTimeMillis()
            if (now - lastStatusAt >= 120 || now - lastStatusAt < 0) {
                lastStatusAt = now
                ui.post { onStatus(s) }
            }
        }

        Thread {
            val pump = Thread {
                var shown = 0f
                while (running) {
                    val el = System.currentTimeMillis() - track.startAt
                    // 时间爬升按「预计耗时」线性推进，越过预估后再极缓地补一点尾巴，
                    // 这样既不抢在实际进度前面冲高，也不会卡住不动
                    val ratio = el.toFloat() / track.est.toFloat()
                    val lin = ratio.coerceAtMost(0.94f)
                    val tail = if (ratio > 0.94f) ((ratio - 0.94f) * 0.03f).coerceAtMost(0.05f) else 0f
                    val timeFrac = lin + tail
                    // 实际完成量只占 45%：扫描阶段成功探针扎堆返回，全按完成量算会一冲一大截
                    val dw = track.dataWeight
                    val frac = maxOf(timeFrac, dw * track.data + (1f - dw) * timeFrac)
                    var want = track.base + track.span * frac.coerceIn(0f, 1f)
                    if (want < shown) want = shown
                    shown += (want - shown) * 0.22f
                    fraction = shown.coerceIn(0f, 0.995f)
                    if (DEBUG && (System.currentTimeMillis() / 500) % 2 == 0L) {
                        Log.d("YunFanP", "frac=${"%.3f".format(fraction)} base=${track.base} span=${track.span} data=${track.data} el=$el")
                    }
                    ui.post { onProgress(fraction) }
                    try {
                        Thread.sleep(50)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            pump.isDaemon = true
            pump.start()

            var tried: List<String> = emptyList()
            var alive: List<Rec> = emptyList()
            var scanMs = 0L
            var coloMs = 0L
            var best: Rec? = null
            var replaced = ""
            try {
                status("准备中…")
                val cand = Strategy.candidates(app, pool, kind)
                tried = cand
                // 三段配额按预计耗时分配：实测扫描比「平均等满超时」的经验值快得多，乘 0.6 校正
                // 扫描阶段的粗估（不含地区码），经验系数 0.35：实际远快于「每个 IP 都等满超时」
                val scanRaw = (cand.size.toDouble() * cfg.attempts * cfg.timeoutMs * 0.95 /
                        cfg.effectiveConcurrency).toLong()
                val scanEst = (scanRaw * 0.35).toLong().coerceAtLeast(700L)
                val coloEst = 2600L
                val t4Est = when (tier) {
                    "T1" -> 3800L
                    "T3" -> 8500L
                    else -> 6000L
                }
                val totalEst = (scanEst + coloEst + t4Est).toFloat()
                val sScan = 0.96f * scanEst / totalEst
                val sColo = 0.96f * coloEst / totalEst
                val sT4 = (0.96f - sScan - sColo).coerceAtLeast(0.05f)
                track.begin(0f, sScan, scanEst, dw = 0f)
                status("候选 ${fmt(cand.size)} 个 · 延迟测速")
                alive = e.scan(cand) { d, t, a ->
                    track.data = if (t <= 0) 1f else d.toFloat() / t
                    status("延迟测速 ${fmt(d)}/${fmt(t)} · 可用 ${fmt(a)}")
                }
                scanMs = System.currentTimeMillis() - t0
                track.data = 1f
                Store.upsert(app, alive)
                Strategy.PrefixBook.update(app, alive)

                // 只给上游候选补 colo（结果页筛选/地区统计用），不再全量逐 IP 解析
                val topForColo = alive.sortedBy { Strategy.score(it) }.take(60)
                track.begin(sScan, sColo, coloEst, dw = 0f)
                if (!e.stop.get() && topForColo.isNotEmpty()) {
                    status("解析地区码 ${fmt(topForColo.size)} 个")
                    val tColo = System.currentTimeMillis()
                    e.fillColo(topForColo) { d ->
                        track.data = d.toFloat() / topForColo.size
                    }
                    coloMs = System.currentTimeMillis() - tColo
                    Store.save(app)
                }
                track.data = 1f

                best = Strategy.pickBest(alive)
                val miss = alive.isEmpty()
                track.begin(sScan + sColo, sT4, t4Est)
                status(if (miss) "本轮没有可用 IP · 试着换档或稍后重试" else "端到端校验 香港 / STL…")
                val t4Start = System.currentTimeMillis()
                // 中途中断就不再跑端到端（否则用户要多等 5–8 秒），也不写节点
                val t4 = if (e.stop.get()) Strategy.T4Result(null, null, emptyList())
                else Strategy.t4(app, tier, alive) { f -> track.data = f }
                track.data = 1f
                val t4Ms = System.currentTimeMillis() - t4Start

                val elapsed = System.currentTimeMillis() - t0
                RunLog.add(
                    "测速完成 $kind：扫描 ${scanMs}ms · 地区码 ${coloMs}ms · 端到端 ${t4Ms}ms " +
                        "· 候选 ${tried.size} · 可用 ${alive.size}"
                )
                replaced = Replacer.afterTest(app, best, alive, t4.hk?.ip, t4.stl?.ip)
                if (cfgSnapshot.recordTests) {
                    TestRecords.record(
                        app, kind, cfgSnapshot, pool, listBefore, tried, alive,
                        scanMs, coloMs, elapsed, e.stop.get(), best, replaced,
                        tier = tier, profile = Strategy.netEnv(app).label,
                        hk = t4.hk, stl = t4.stl, probes = t4.probes
                    )
                }
                running = false
                fraction = 1f
                val s = Summary(kind, tier, alive.size, e.stop.get(), elapsed, replaced)
                ui.post {
                    onProgress(1f)
                    onDone(s)
                }
            } catch (t: Throwable) {
                running = false
                RunLog.add("测速异常：${t.javaClass.simpleName} ${t.message ?: ""}")
                val s = Summary(
                    kind, tier, alive.size, true,
                    System.currentTimeMillis() - t0,
                    "出错：${t.javaClass.simpleName} ${t.message ?: ""}"
                )
                ui.post { onDone(s) }
            } finally {
                pump.interrupt()
                engine = null
            }
        }.start()
        return true
    }

    private fun fmt(n: Int): String = String.format(Locale.US, "%,d", n)
}
