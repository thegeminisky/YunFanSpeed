package com.yunfan.speed

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 资源更新流程：geo 资源文件 → Cloudflare IP 段 → 订阅节点 → 客户端版本（经节点核验）。
 *
 * 架构：后台 Session 与前景 Dialog 完全解耦。
 * - 点击「后台运行」（或返回/点空白关闭弹窗）只卸载当前弹窗视图，后台任务照常推进；
 * - 再次点击首页右上角更新按钮时，直接重新挂载弹窗并同步展示实时进度、速度与各步骤状态；
 * - geo 与 CF IP 段优先走高速直连 CDN（jsDelivr / Cloudflare），直连失败、拉取订阅及检查客户端版本时按需借用节点并在结束时自动复原。
 */
object UpdateFlow {

    enum class StepState { WAIT, ACTIVE, OK, FAIL, SKIP }

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var session: Session? = null

    @Volatile
    private var dialogHolder: DialogHolder? = null

    private var onDoneCallback: (() -> Unit)? = null
    private var onTickCallback: (() -> Unit)? = null

    fun isRunning(): Boolean = session?.running == true

    fun progressFraction(): Float = session?.progress ?: 0f

    fun progressPercent(): Int = (progressFraction() * 100f).toInt().coerceIn(0, 100)

    /** 注册进度/状态刷新监听（供首页按钮实时同步百分比）。 */
    fun setStateListener(listener: (() -> Unit)?) {
        onTickCallback = listener
    }

    /**
     * 打开或启动资源更新：
     * - 若后台已有进行中的更新，立即重新打开弹窗并同步当前实时进度；
     * - 否则开启新一轮资源更新并弹出进度窗口；
     * - manual=true（如从设置「关于」手动触发）时自动重置 7 天检查倒计时。
     */
    fun start(act: Activity, manual: Boolean = false, onDone: (() -> Unit)? = null) {
        if (onDone != null) onDoneCallback = onDone
        if (manual) {
            val app = act.applicationContext
            ProxyStore.setNoticeLast(app, System.currentTimeMillis())
            AppUpdate.resetCheckTimer(app)
            notifyRender()
        }
        val cur = session
        if (cur != null && cur.running) {
            showDialog(act, cur)
            return
        }
        val fresh = Session(act.applicationContext)
        session = fresh
        showDialog(act, fresh)
        fresh.launch()
    }

    private fun showDialog(act: Activity, s: Session) {
        if (act.isFinishing || act.isDestroyed) return
        val existing = dialogHolder
        if (existing != null && existing.act === act && existing.dlg.isShowing) {
            existing.render(s)
            return
        }
        existing?.dismissQuietly()
        val holder = DialogHolder(act, s)
        dialogHolder = holder
        holder.show()
        holder.render(s)
    }

    private fun notifyRender() {
        main.post {
            val s = session
            if (s != null) {
                val h = dialogHolder
                if (h != null && h.dlg.isShowing && !h.act.isFinishing && !h.act.isDestroyed) {
                    h.render(s)
                }
            }
            onTickCallback?.invoke()
        }
    }

    private fun notifyFinished(app: Context, s: Session) {
        main.post {
            val h = dialogHolder
            val visible = h != null && h.dlg.isShowing && !h.act.isFinishing && !h.act.isDestroyed
            if (visible) {
                h!!.render(s)
            } else {
                val msg = when {
                    s.okAll && s.foundNewAppVer.isNotBlank() ->
                        "资源已更新 · 发现客户端新版本 v${s.foundNewAppVer}"
                    s.okAll -> "资源更新完成"
                    else -> "资源更新未完成，点右上角可重试"
                }
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
                session = null
            }
            onTickCallback?.invoke()
            onDoneCallback?.invoke()
        }
    }

    private class Session(private val app: Context) {
        @Volatile var running = true
        @Volatile var finished = false
        @Volatile var okAll = true
        @Volatile var connText = "连接：直连高速通道"
        @Volatile var connAccent = Ink.JADE
        @Volatile var progress = 0f
        @Volatile var detail = "准备检查更新…"
        @Volatile var foundNewAppVer = ""

        val stepNames = listOf("geo 资源文件", "Cloudflare IP 段", "订阅节点", "客户端版本")
        val stepStates = arrayOf(StepState.WAIT, StepState.WAIT, StepState.WAIT, StepState.WAIT)
        val stepTexts = arrayOf("等待中", "等待中", "等待中", "等待中")

        private var startedVpnHere = false

        fun setConn(text: String, accent: Int = Ink.INK2) {
            connText = text
            connAccent = accent
            notifyRender()
        }

        fun setStep(idx: Int, state: StepState, text: String) {
            stepStates[idx] = state
            stepTexts[idx] = text
            notifyRender()
        }

        fun setProgress(p: Float, msg: String? = null) {
            val clamped = p.coerceIn(0f, 1f)
            if (clamped >= progress || clamped == 0f) progress = clamped
            if (msg != null) detail = msg
            notifyRender()
        }

        fun launch() {
            Thread { run() }.start()
        }

        private fun awaitRunning(timeoutMs: Long): Boolean {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                if (VpnController.isRunning()) return true
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    return VpnController.isRunning()
                }
            }
            return VpnController.isRunning()
        }

        private fun awaitStopped(timeoutMs: Long) {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                if (!VpnController.isRunning()) return
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }

        /** 按需拉起 VPN（已有连接直接复用；无权限或无节点则返回 false）。 */
        private fun ensureVpn(): Boolean {
            if (VpnController.isRunning()) {
                if (!startedVpnHere) setConn("连接：复用当前节点", Ink.JADE)
                return true
            }
            if (ProxyStore.nodes(app).isEmpty()) {
                setConn("连接：无节点，保持直连", Ink.INK3)
                return false
            }
            if (VpnService.prepare(app) != null) {
                setConn("连接：未授 VPN 权限，保持直连", Ink.INK3)
                RunLog.add("资源更新：未授予 VPN 权限，保持直连")
                return false
            }
            setConn("连接：按需连接节点…", Ink.SEAL)
            VpnController.start(app)
            if (awaitRunning(10_000)) {
                startedVpnHere = true
                setConn("连接：已借用节点通道", Ink.JADE)
                return true
            }
            setConn("连接：节点未连通，改用直连", Ink.INK3)
            RunLog.add("资源更新：按需 VPN 启动超时，改用直连")
            runCatching { VpnController.stop(app) }
            return false
        }

        private fun run() {
            val alreadyConnected = VpnController.isRunning()
            var geoUpdated = false
            try {
                if (alreadyConnected) {
                    setConn("连接：复用当前节点", Ink.JADE)
                } else {
                    setConn("连接：优先高速直连，按需借用节点", Ink.INK2)
                }

                // ───────────── ① geo 资源文件（0% → 54%） ─────────────
                setStep(0, StepState.ACTIVE, "正在检查最新版本…")
                setProgress(0.03f, "检查 geoip / geosite 版本…")

                var latest = GeoAssets.checkLatest(app)
                if (latest == null && !VpnController.isRunning() && ensureVpn()) {
                    latest = GeoAssets.checkLatest(app)
                }

                if (latest == null) {
                    setStep(0, StepState.FAIL, "检查失败（网络不可达）")
                    okAll = false
                    setProgress(0.54f)
                } else {
                    val cur = GeoAssets.version(app)
                    val newer = (latest.toLongOrNull() ?: 0L) > (cur.toLongOrNull() ?: 0L)
                    if (!newer && GeoAssets.available(app)) {
                        setStep(0, StepState.OK, "已是最新 $cur")
                        setProgress(0.54f, "geo 资源已是最新")
                    } else {
                        var dlRes = downloadGeo(latest)
                        if (!dlRes.first && !VpnController.isRunning() && ensureVpn()) {
                            setStep(0, StepState.ACTIVE, "直连受阻，切换节点重试…")
                            dlRes = downloadGeo(latest)
                        }
                        setProgress(0.54f)
                        if (dlRes.first) {
                            geoUpdated = true
                            setStep(0, StepState.OK, "已更新到 $latest")
                        } else {
                            setStep(0, StepState.FAIL, dlRes.second)
                            okAll = false
                        }
                    }
                }

                // ───────────── ② Cloudflare IP 段（54% → 66%） ─────────────
                setStep(1, StepState.ACTIVE, "正在获取最新 IPv4 段…")
                setProgress(0.58f, "更新 Cloudflare IP 段…")
                var cfRes = CfIps.fetch(app)
                if (!cfRes.first && !VpnController.isRunning() && ensureVpn()) {
                    cfRes = CfIps.fetch(app)
                }
                setProgress(0.66f)
                if (cfRes.first) {
                    setStep(1, StepState.OK, cfRes.second)
                } else {
                    setStep(1, StepState.FAIL, cfRes.second)
                    okAll = false
                }

                // ───────────── ③ 订阅节点（66% → 86%） ─────────────
                val url = ProxyStore.subUrl(app)
                if (url.isBlank()) {
                    setStep(2, StepState.SKIP, "未配置订阅")
                    setProgress(0.86f)
                } else {
                    setStep(2, StepState.ACTIVE, "正在刷新订阅…")
                    setProgress(0.70f, "更新订阅节点…")
                    // 若已有节点且未连接，优先按需连接节点（多数订阅域直连易超时）
                    if (!VpnController.isRunning() && ProxyStore.nodes(app).isNotEmpty()) {
                        ensureVpn()
                    }
                    setProgress(0.78f, "拉取最新节点列表…")
                    var r = ProxyStore.fetchSubscription(app, url, force = true)
                    if (!r.ok && !VpnController.isRunning() && ensureVpn()) {
                        r = ProxyStore.fetchSubscription(app, url, force = true)
                    }
                    setProgress(0.86f)
                    if (r.ok) {
                        setStep(2, StepState.OK, r.message)
                    } else {
                        setStep(2, StepState.FAIL, r.message)
                        okAll = false
                    }
                }

                // ───────────── ④ 客户端版本（86% → 98%，严格经 VPN 节点核验） ─────────────
                setStep(3, StepState.ACTIVE, "正在经节点检查客户端版本…")
                setProgress(0.90f, "检查客户端最新版本…")
                if (!VpnController.isRunning()) {
                    ensureVpn()
                }
                if (!VpnController.isRunning()) {
                    setStep(3, StepState.SKIP, "未连接节点，已跳过")
                } else {
                    val appRes = AppUpdate.checkViaVpn(app)
                    if (appRes.ok) {
                        if (appRes.hasUpdate) foundNewAppVer = appRes.latest
                        setStep(3, StepState.OK, appRes.message)
                    } else if (appRes.needVpn) {
                        setStep(3, StepState.SKIP, appRes.message)
                    } else {
                        setStep(3, StepState.FAIL, appRes.message)
                        okAll = false
                    }
                }
                setProgress(0.98f)
            } catch (t: Throwable) {
                RunLog.add("资源更新异常：${t.message ?: t.javaClass.simpleName}")
                detail = "更新异常：${t.message ?: t.javaClass.simpleName}"
                okAll = false
            } finally {
                if (startedVpnHere) {
                    setConn("连接：正在断开临时节点…", Ink.INK2)
                    VpnController.stop(app)
                    awaitStopped(6_000)
                } else if (alreadyConnected && VpnController.isRunning()) {
                    if (geoUpdated) {
                        VpnController.restartIfActive(app)
                    } else {
                        VpnController.restartIfNodeChanged(app)
                    }
                }
                if (okAll) ProxyStore.setNoticeLast(app, System.currentTimeMillis())
                progress = 1f
                running = false
                finished = true
                if (okAll) {
                    if (foundNewAppVer.isNotBlank()) {
                        connText = "已更新完毕 · 发现客户端新版本 v$foundNewAppVer"
                        connAccent = Ink.SEAL
                        detail = "客户端已有新版本 v$foundNewAppVer，请及时获取升级"
                    } else {
                        connText = "全部资源已更新完毕"
                        connAccent = Ink.JADE
                        detail = "已同步最新资源，首页提醒已收起 7 天"
                    }
                } else {
                    connText = "部分步骤未完成"
                    connAccent = Ink.SEAL
                    detail = "可点击下方「重试」或稍后再试"
                }
                notifyFinished(app, this)
            }
        }

        private fun downloadGeo(tag: String): Pair<Boolean, String> =
            GeoAssets.download(app, tag) { p ->
                // geoip 占 0.05..0.33，geosite 占 0.33..0.54，单调不回退
                val segStart = if (p.fileIndex == 0) 0.05f else 0.33f
                val segSpan = if (p.fileIndex == 0) 0.28f else 0.21f
                val pct = (p.fileFrac * 100f).toInt().coerceIn(0, 100)
                val speed = if (p.kbps > 0) " · ${GeoAssets.speedText(p.kbps)}" else ""
                val route = if (p.viaNode) "节点" else p.sourceName
                val sizePart = if (p.doneBytes > 0) {
                    if (p.totalBytes > 0) "${GeoAssets.sizeText(p.doneBytes)} / ${GeoAssets.sizeText(p.totalBytes)}"
                    else GeoAssets.sizeText(p.doneBytes)
                } else "连接中…"

                stepStates[0] = StepState.ACTIVE
                stepTexts[0] = "正在下载 ${p.fileName}（${p.fileIndex + 1}/${p.fileCount}） $pct%$speed"
                detail = "$route · $sizePart"
                val nextP = segStart + segSpan * p.fileFrac
                if (nextP > progress) progress = nextP
                notifyRender()
            }
    }

    /** 绑定在当前 Activity 上的进度弹窗，可随时安全卸载与重新挂载。 */
    private class DialogHolder(val act: Activity, private var s: Session) {
        val dlg = Dialog(act)
        private lateinit var connBadge: TextView
        private lateinit var pctText: TextView
        private lateinit var bar: Views.LineBar
        private lateinit var detail: TextView
        private lateinit var footer: LinearLayout
        private val badges = ArrayList<TextView>()
        private val statuses = ArrayList<TextView>()
        private var renderedFinished = false

        fun show() {
            val content = buildView()
            Views.prepareDialog(act, dlg, content, widthFraction = 0.91f)
            dlg.setCanceledOnTouchOutside(true)
            dlg.setOnDismissListener {
                if (dialogHolder === this) dialogHolder = null
                if (s.running) {
                    Toast.makeText(act, "已在后台更新，点右上角可随时查看进度", Toast.LENGTH_SHORT).show()
                } else if (s.finished && session === s) {
                    session = null
                }
                onTickCallback?.invoke()
            }
            runCatching { dlg.show() }
        }

        fun dismissQuietly() {
            dlg.setOnDismissListener(null)
            runCatching { if (dlg.isShowing) dlg.dismiss() }
        }

        private fun buildView(): LinearLayout {
            val col = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ink.dp(act, 20f), Ink.dp(act, 20f), Ink.dp(act, 20f), Ink.dp(act, 18f))
            }

            // 标题 + 进度百分比
            val head = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleBox = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val accent = View(act).apply { background = Ink.roundRect(act, Ink.SEAL, 2f) }
            titleBox.addView(accent, LinearLayout.LayoutParams(Ink.dp(act, 4f), Ink.dp(act, 20f)).apply {
                rightMargin = Ink.dp(act, 10f)
            })
            titleBox.addView(Views.text(act, "资源更新", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.04f))
            head.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            pctText = Views.text(act, "0%", Ink.T_AUX, Ink.SEAL, Ink.monoBold).apply {
                setPadding(Ink.dp(act, 9f), Ink.dp(act, 3f), Ink.dp(act, 9f), Ink.dp(act, 3f))
                background = Ink.roundRect(act, Ink.SEAL_SOFT, 10f)
            }
            head.addView(pctText)
            col.addView(head)

            col.addView(Views.space(act, 10f))

            // 连接通道胶囊
            connBadge = Views.text(act, "", Ink.T_AUX, Ink.INK2, Ink.serif).apply {
                setPadding(Ink.dp(act, 10f), Ink.dp(act, 5f), Ink.dp(act, 10f), Ink.dp(act, 5f))
                background = Ink.roundRect(act, Ink.PAPER_SUB, 8f)
            }
            col.addView(connBadge, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))

            col.addView(Views.space(act, 12f))

            // 三步任务卡
            val stepsBox = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ink.dp(act, 12f), Ink.dp(act, 4f), Ink.dp(act, 12f), Ink.dp(act, 4f))
                background = Ink.roundRect(act, Ink.PAPER, 14f, Ink.LINE_SOFT, 0.8f)
            }
            for ((idx, name) in s.stepNames.withIndex()) {
                val row = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, Ink.dp(act, 10f), 0, Ink.dp(act, 10f))
                }
                val badge = TextView(act).apply {
                    text = "${idx + 1}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
                    typeface = Ink.monoBold
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    setTextColor(Ink.INK3)
                    background = Ink.roundRect(act, Ink.PAPER_CARD, 12f, Ink.LINE, 0.9f)
                }
                badges.add(badge)
                row.addView(badge, LinearLayout.LayoutParams(
                    Ink.dp(act, 24f), Ink.dp(act, 24f)
                ).apply { rightMargin = Ink.dp(act, 11f) })

                val texts = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(Views.text(act, name, Ink.T_AUX, Ink.INK, Ink.serifBold, 0.02f))
                val st = Views.text(act, "等待中", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
                    setPadding(0, Ink.dp(act, 2f), 0, 0)
                    maxLines = 2
                }
                statuses.add(st)
                texts.addView(st)
                row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                stepsBox.addView(row)
                if (idx < s.stepNames.lastIndex) {
                    stepsBox.addView(Views.hairline(act, Ink.LINE_SOFT))
                }
            }
            col.addView(stepsBox)

            col.addView(Views.space(act, 14f))
            bar = Views.LineBar(act)
            col.addView(bar)
            col.addView(Views.space(act, 7f))
            detail = Views.text(act, "准备中…", Ink.T_AUX, Ink.INK3, Ink.mono).apply {
                maxLines = 2
            }
            col.addView(detail)

            col.addView(Views.space(act, 14f))
            footer = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            buildRunningFooter()
            col.addView(footer)
            return col
        }

        private fun buildRunningFooter() {
            footer.removeAllViews()
            renderedFinished = false
            val tip = Views.text(act, "后台更新时可点右上角返回", Ink.T_AUX, Ink.INK3, Ink.serif)
            footer.addView(tip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = Ink.dp(act, 10f)
            })
            val bgBtn = Views.outlineButton(act, "后台运行", Ink.SEAL, 0x55B0372B) {
                dlg.dismiss()
            }
            footer.addView(bgBtn)
        }

        private fun buildFinishedFooter(okAll: Boolean) {
            footer.removeAllViews()
            renderedFinished = true
            val newVer = s.foundNewAppVer
            if (!okAll) {
                val retry = Views.outlineButton(act, "重 试", Ink.SEAL, 0x66B0372B) {
                    val fresh = Session(act.applicationContext)
                    session = fresh
                    s = fresh
                    buildRunningFooter()
                    render(fresh)
                    fresh.launch()
                }
                footer.addView(retry, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { rightMargin = Ink.dp(act, 10f) })
            }
            if (okAll && newVer.isNotBlank()) {
                val close = Views.outlineButton(act, "关 闭") {
                    if (session === s) session = null
                    dlg.dismiss()
                }
                footer.addView(close, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { rightMargin = Ink.dp(act, 10f) })
                val update = Views.primaryButton(
                    act, "立即更新", startColor = Ink.SEAL_LIGHT, endColor = Ink.SEAL
                ) {
                    if (session === s) session = null
                    dlg.dismiss()
                    AppUpdate.startDownloadAndInstall(act, newVer)
                }
                footer.addView(update, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ))
                return
            }
            val close = Views.primaryButton(
                act,
                "关 闭",
                startColor = if (okAll) Ink.JADE_LIGHT else Ink.SEAL_LIGHT,
                endColor = if (okAll) Ink.JADE else Ink.SEAL
            ) {
                if (session === s) session = null
                dlg.dismiss()
            }
            footer.addView(close, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ))
        }

        fun render(state: Session) {
            connBadge.text = state.connText
            connBadge.setTextColor(state.connAccent)

            val pct = (state.progress * 100f).toInt().coerceIn(0, 100)
            pctText.text = "$pct%"
            if (state.finished && state.okAll) {
                pctText.setTextColor(Ink.JADE)
                pctText.background = Ink.roundRect(act, Ink.JADE_SOFT, 10f)
            } else {
                pctText.setTextColor(Ink.SEAL)
                pctText.background = Ink.roundRect(act, Ink.SEAL_SOFT, 10f)
            }

            bar.value = state.progress
            detail.text = state.detail

            for (i in state.stepNames.indices) {
                val st = state.stepStates[i]
                val tv = statuses[i]
                val badge = badges[i]
                tv.text = state.stepTexts[i]
                when (st) {
                    StepState.WAIT -> {
                        badge.text = "${i + 1}"
                        badge.setTextColor(Ink.INK3)
                        badge.background = Ink.roundRect(act, Ink.PAPER_CARD, 12f, Ink.LINE, 0.9f)
                        tv.setTextColor(Ink.INK3)
                    }
                    StepState.ACTIVE -> {
                        badge.text = "⋯"
                        badge.setTextColor(Ink.PAPER_CARD)
                        badge.background = Ink.roundRect(act, Ink.SEAL, 12f)
                        tv.setTextColor(Ink.SEAL)
                    }
                    StepState.OK -> {
                        badge.text = "✓"
                        badge.setTextColor(Ink.PAPER_CARD)
                        badge.background = Ink.roundRect(act, Ink.JADE, 12f)
                        tv.setTextColor(Ink.JADE)
                    }
                    StepState.FAIL -> {
                        badge.text = "!"
                        badge.setTextColor(Ink.PAPER_CARD)
                        badge.background = Ink.roundRect(act, Ink.SEAL, 12f)
                        tv.setTextColor(Ink.SEAL)
                    }
                    StepState.SKIP -> {
                        badge.text = "—"
                        badge.setTextColor(Ink.INK3)
                        badge.background = Ink.roundRect(act, Ink.PAPER_SUB, 12f)
                        tv.setTextColor(Ink.INK3)
                    }
                }
            }

            if (state.finished && !renderedFinished) {
                buildFinishedFooter(state.okAll)
            }
        }
    }
}
