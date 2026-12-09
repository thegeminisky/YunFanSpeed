package com.yunfan.speed

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/** CF 优选 IP 页：双路优选浮卡 + 立体朱砂测速印章 + 全量/快速印章按钮。 */
class SpeedTestActivity : Activity() {

    private lateinit var cfg: Config
    @Volatile
    private var pool: Pool? = null

    private lateinit var routeHkIp: TextView
    private lateinit var routeHkMs: TextView
    private lateinit var routeHkKb: TextView
    private lateinit var routeHkMeta: LinearLayout
    private lateinit var routeStlIp: TextView
    private lateinit var routeStlMs: TextView
    private lateinit var routeStlKb: TextView
    private lateinit var routeStlMeta: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var bar: Views.LineBar
    private lateinit var startBtn: StartButton

    private var running = false
    private lateinit var menu: SideMenu

    override fun finish() {
        super.finish()
        NavTransition.close(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = Config.load(this)
        setContentView(buildUi())
        Ink.edgeToEdge(this)
        refreshAsync(initial = true)
    }

    override fun onResume() {
        super.onResume()
        cfg = Config.load(this)
        refreshAsync(initial = false)
    }

    override fun onBackPressed() {
        if (::menu.isInitialized && menu.isOpen()) {
            menu.toggle(false)
            return
        }
        if (running) {
            TestFlow.stop()
            statusText.text = "正在中断本轮…"
        } else {
            super.onBackPressed()
        }
    }

    // ─────────────────────────── UI ───────────────────────────
    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.addView(PaperBackdrop(this), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(this@SpeedTestActivity, 20f), Ink.dp(this@SpeedTestActivity, 10f),
                Ink.dp(this@SpeedTestActivity, 20f), Ink.dp(this@SpeedTestActivity, 12f)
            )
            clipToPadding = false
        }
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        menu = SideMenu(this, SideMenu.KEY_SPEED)
        col.addView(PageBar.build(this, menu, "CF优选IP"))

        // 双路优选主浮卡
        val card = Views.card(this, padH = 16f, padV = 14f, cornerDp = 18f, topMarginDp = 10f)
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(Views.sectionHeader(this, "双 路 优 选"), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        topRow.addView(Views.text(this, "全部结果 ›", Ink.T_AUX, Ink.SEAL, Ink.serifBold).apply {
            setPadding(
                Ink.dp(this@SpeedTestActivity, 10f), Ink.dp(this@SpeedTestActivity, 4f),
                Ink.dp(this@SpeedTestActivity, 8f), Ink.dp(this@SpeedTestActivity, 4f)
            )
            background = Ink.ripple(Ink.roundRect(this@SpeedTestActivity, Ink.SEAL_SOFT, 10f))
            setOnClickListener { openResults("latency") }
        })
        card.addView(topRow)
        card.addView(Views.space(this, 10f))

        val hkRow = routeTile(card, "香港")
        routeHkIp = hkRow.ip
        routeHkMs = hkRow.ms
        routeHkKb = hkRow.kb
        routeHkMeta = hkRow.meta

        card.addView(Views.space(this, 8f))

        val stlRow = routeTile(card, "STL")
        routeStlIp = stlRow.ip
        routeStlMs = stlRow.ms
        routeStlKb = stlRow.kb
        routeStlMeta = stlRow.meta
        col.addView(card)

        // 进度条 + 状态行
        col.addView(Views.space(this, 14f))
        bar = Views.LineBar(this)
        col.addView(bar)
        col.addView(Views.space(this, 8f))
        statusText = Views.text(this, "", Ink.T_AUX, Ink.INK2, Ink.serif).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(statusText)

        // 圆形朱砂主按钮
        val btnWrap = FrameLayout(this)
        startBtn = StartButton(this)
        startBtn.setOnClickListener { onPrimary() }
        btnWrap.addView(startBtn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        col.addView(btnWrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // 使用说明胶囊入口
        val helpWrap = FrameLayout(this)
        helpWrap.addView(Views.text(this, "使用说明", Ink.T_AUX, Ink.SEAL, Ink.serifBold, 0.06f).apply {
            gravity = Gravity.CENTER
            setPadding(
                Ink.dp(this@SpeedTestActivity, 16f), Ink.dp(this@SpeedTestActivity, 6f),
                Ink.dp(this@SpeedTestActivity, 16f), Ink.dp(this@SpeedTestActivity, 6f)
            )
            background = Ink.ripple(Ink.roundRect(this@SpeedTestActivity, Ink.SEAL_SOFT, 14f))
            setOnClickListener { HelpDialog.show(this@SpeedTestActivity) }
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        col.addView(helpWrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = Ink.dp(this@SpeedTestActivity, 12f) })

        // 两个印章次按钮
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipToPadding = false
        }
        val gap = Ink.dp(this, 14f)
        val sealFull = SealButton(this, "全量测试").apply {
            setOnClickListener { runTest("full") }
        }
        val sealQuick = SealButton(this, "快速测试").apply {
            setOnClickListener { runTest("quick") }
        }
        fun lp(left: Int): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(0, Ink.dp(this, 48f)).also {
                it.weight = 1f
                it.leftMargin = left
            }
        row.addView(sealFull, lp(0))
        row.addView(sealQuick, lp(gap))
        col.addView(row)

        Ink.insetPadding(col, Ink.dp(this, 20f), Ink.dp(this, 10f), Ink.dp(this, 14f))
        menu.attach(root)
        return root
    }

    private data class RouteViews(
        val ip: TextView,
        val ms: TextView,
        val kb: TextView,
        val meta: LinearLayout
    )

    private fun routeTile(card: LinearLayout, label: String): RouteViews {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(this@SpeedTestActivity, 12f), Ink.dp(this@SpeedTestActivity, 10f),
                Ink.dp(this@SpeedTestActivity, 12f), Ink.dp(this@SpeedTestActivity, 10f)
            )
            background = Ink.roundRect(this@SpeedTestActivity, Ink.PAPER, 13f, Ink.LINE_SOFT, 0.8f)
        }

        val line1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tag = Views.text(this, label, Ink.T_AUX, Ink.SEAL, Ink.serifBold, 0.06f).apply {
            gravity = Gravity.CENTER
            setPadding(
                Ink.dp(this@SpeedTestActivity, 8f), Ink.dp(this@SpeedTestActivity, 3f),
                Ink.dp(this@SpeedTestActivity, 8f), Ink.dp(this@SpeedTestActivity, 3f)
            )
            background = Ink.roundRect(this@SpeedTestActivity, Ink.SEAL_SOFT, 7f)
        }
        line1.addView(tag, LinearLayout.LayoutParams(
            Ink.dp(this, 48f), ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = Ink.dp(this@SpeedTestActivity, 10f) })

        val ip = Views.text(this, "—", Ink.T_BASE, Ink.INK3, Ink.serifBold, 0.02f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        line1.addView(ip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(line1)

        val line2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ink.dp(this@SpeedTestActivity, 58f), Ink.dp(this@SpeedTestActivity, 4f), 0, 0)
            visibility = View.GONE
        }
        val ms = Views.text(this, "", Ink.T_AUX, Ink.DELAY_OK, Ink.monoBold)
        line2.addView(ms)
        val kb = Views.text(this, "", Ink.T_AUX, Ink.INK2, Ink.mono).apply {
            setPadding(Ink.dp(this@SpeedTestActivity, 8f), 0, 0, 0)
        }
        line2.addView(kb)
        box.addView(line2)

        card.addView(box)
        return RouteViews(ip, ms, kb, line2)
    }

    private fun refreshAsync(initial: Boolean) {
        val app = applicationContext
        val customPool = cfg.customPool
        Thread {
            Store.load(app)
            val first = if (initial) Strategy.ensure(app) else false
            if (pool == null) {
                pool = if (customPool.isBlank()) Pool.default(app) else Pool.parse(customPool)
            }
            val env = Strategy.netEnv(app)
            val (hk, stl) = Strategy.bestBoth(app, env.key)
            val count = Store.size()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (statusText.text.isBlank()) {
                    statusText.text = "候选 ${fmt(count)} 个 · ${env.label}"
                }
                setRoute(routeHkIp, routeHkMs, routeHkKb, routeHkMeta, hk)
                setRoute(routeStlIp, routeStlMs, routeStlKb, routeStlMeta, stl)
                if (first) toast("已按新策略初始化：预置候选可用")
            }
        }.start()
    }

    private fun refreshRoutes() {
        if (!::routeHkIp.isInitialized) return
        val app = applicationContext
        Thread {
            val env = Strategy.netEnv(app)
            val (hk, stl) = Strategy.bestBoth(app, env.key)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setRoute(routeHkIp, routeHkMs, routeHkKb, routeHkMeta, hk)
                setRoute(routeStlIp, routeStlMs, routeStlKb, routeStlMeta, stl)
            }
        }.start()
    }

    private fun setRoute(ip: TextView, ms: TextView, kb: TextView, meta: LinearLayout, b: Strategy.OriginBest?) {
        if (b == null) {
            ip.text = "—"
            ip.setTextColor(Ink.INK3)
            ms.text = ""
            kb.text = ""
            meta.visibility = View.GONE
            return
        }
        ip.text = b.ip
        ip.setTextColor(Ink.INK)
        ms.text = "${b.ttfbMs} ms"
        ms.setTextColor(Ink.DELAY_OK)
        kb.text = if (b.kbps > 0) "·  ${b.kbps.toInt()} KB/s" else ""
        kb.setTextColor(Ink.INK2)
        meta.visibility = View.VISIBLE
    }

    private fun fmt(n: Int): String = String.format(Locale.US, "%,d", n)

    private fun openResults(sort: String) {
        if (Store.size() == 0) {
            toast("还没有可查看的结果")
            return
        }
        startActivity(Intent(this, ResultActivity::class.java).putExtra("sort", sort))
        NavTransition.open(this)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ─────────────────────────── 动作 ───────────────────────────
    private fun onPrimary() {
        if (running) {
            TestFlow.stop()
            statusText.text = "正在中断本轮…"
            return
        }
        runTest("normal")
    }

    private fun runTest(kind: String) {
        if (running) return
        running = true
        startBtn.busy = true
        startBtn.progress = 0f
        bar.value = 0f
        statusText.text = "准备中…"
        val activePool = pool ?: (if (cfg.customPool.isBlank()) Pool.default(this) else Pool.parse(cfg.customPool)).also { pool = it }
        val started = TestFlow.start(
            this, kind, activePool,
            onStatus = { s ->
                if (!isFinishing && !isDestroyed) statusText.text = s
            },
            onProgress = { f ->
                if (!isFinishing && !isDestroyed) {
                    bar.value = f
                    startBtn.progress = f
                }
            },
            onDone = { s ->
                running = false
                if (!isFinishing && !isDestroyed) {
                    startBtn.busy = false
                    startBtn.progress = 0f
                    bar.value = 1f
                    statusText.text = when {
                        s.replaced.startsWith("出错") -> s.replaced
                        s.stopped -> "已中断 · 用时 ${Engine.fmtDuration(s.elapsedMs / 1000)}"
                        s.alive == 0 -> "本轮没有可用 IP · 用时 ${Engine.fmtDuration(s.elapsedMs / 1000)}"
                        else -> "优选完成 · 用时 ${Engine.fmtDuration(s.elapsedMs / 1000)} · 可用 ${fmt(s.alive)}"
                    }
                    if (!s.stopped && s.alive > 0 && !s.replaced.startsWith("出错")) {
                        toast("优选完成")
                    }
                    refreshRoutes()
                    cfg = Config.load(this)
                }
            }
        )
        if (!started) {
            running = false
            startBtn.busy = false
            toast("已经有一轮测速在进行")
        }
    }
}
