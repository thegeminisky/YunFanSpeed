package com.yunfan.speed

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** 主页：顶部页眉（标题 + 右侧到期/更新提示）+ 顶部直出节点列表 + 底部悬浮播放器栏 + 左侧抽屉。 */
class MainActivity : Activity() {

    companion object {
        const val CHIP_TRANSPORT = 0xFF7C5CBF.toInt()   // 传输：紫
        const val CHIP_SECURITY = 0xFF2E7D8F.toInt()    // 加密：青
        const val CHIP_PQ = Ink.JADE                    // 后量子：翡翠
        const val CHIP_PREFERRED = 0xFFF6821F.toInt()   // 优选：Cloudflare 橙
        private const val REQ_VPN_CONNECT = 100
    }

    private lateinit var noticeSlot: FrameLayout
    private lateinit var noticeBtn: NoticeButton
    private lateinit var expireText: TextView
    private lateinit var playerBar: FloatingPlayerBar
    private lateinit var listBox: LinearLayout
    private var lastExpireWarn: Boolean? = null
    private var lastListSig = ""
    private var lastListVer = ""
    private val latencyViews = HashMap<String, TextView>()

    private lateinit var menu: SideMenu
    private val ui = Handler(Looper.getMainLooper())
    private var latencyRunning = false
    private var optHoldActive = false

    private val ticker = object : Runnable {
        override fun run() {
            refreshState()
            ui.postDelayed(this, 600)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.load(this)
        setContentView(buildUi())
        Ink.edgeToEdge(this)
        if (savedInstanceState == null) {
            ui.post { maybeAutoConnect() }
        }
    }

    override fun onResume() {
        super.onResume()
        UpdateFlow.setStateListener {
            if (!isFinishing && !isDestroyed) refreshState()
        }
        refreshList()
        refreshState()
        ui.removeCallbacks(ticker)
        ui.post(ticker)
        if (TestFlow.running) {
            playerBar.showOptProgress(TestFlow.fraction)
            ui.removeCallbacks(pillTicker)
            ui.post(pillTicker)
        } else if (!optHoldActive) {
            playerBar.hideOptProgress()
        }
    }

    override fun onPause() {
        super.onPause()
        UpdateFlow.setStateListener(null)
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(pillTicker)
    }

    // ───────────────────────── 界面 ─────────────────────────
    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.addView(PaperBackdrop(this), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(this@MainActivity, 20f), Ink.dp(this@MainActivity, 10f),
                Ink.dp(this@MainActivity, 20f), 0
            )
            clipToPadding = false
        }
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        menu = SideMenu(this, SideMenu.KEY_MAIN)

        // 页眉：三横杠 + 云帆标题 + 右侧更新提示/订阅到期时间
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tap = FrameLayout(this).apply {
            isClickable = true
            background = Ink.ripple(Ink.roundRect(this@MainActivity, 0x00FFFFFF, 12f))
            setOnClickListener { menu.toggle(true) }
        }
        tap.addView(MenuGlyph(this, 22f), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL
        ))
        head.addView(tap, LinearLayout.LayoutParams(
            Ink.dp(this, 44f), Ink.dp(this, 44f)
        ).apply { rightMargin = Ink.dp(this@MainActivity, 2f) })
        head.addView(Views.text(this, "云帆", Ink.T_TITLE, Ink.INK, Ink.serifBold, 0.05f))
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        noticeSlot = FrameLayout(this)
        noticeBtn = NoticeButton(this).apply {
            setOnClickListener { runUpdateFlow() }
        }
        noticeSlot.addView(noticeBtn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, Ink.dp(this, 34f), Gravity.END or Gravity.CENTER_VERTICAL
        ))
        expireText = TextView(this).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            typeface = Ink.serifBold
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Ink.INK2)
            setPadding(Ink.dp(this@MainActivity, 10f), 0, Ink.dp(this@MainActivity, 10f), 0)
            background = Ink.roundRect(this@MainActivity, Ink.PAPER_SUB, 13f, Ink.LINE, 0.85f)
        }
        noticeSlot.addView(expireText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, Ink.dp(this, 34f), Gravity.END or Gravity.CENTER_VERTICAL
        ))
        head.addView(noticeSlot, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = Ink.dp(this@MainActivity, 10f)
            gravity = Gravity.CENTER_VERTICAL
        })
        col.addView(head)

        col.addView(Views.space(this, 6f))

        // 节点列表：直接从顶部开始展示，底部留足悬浮播放器栏净空
        val sv = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(0, Ink.dp(this@MainActivity, 2f), 0, Ink.dp(this@MainActivity, 104f))
        }
        sv.addView(listBox)
        col.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 底部悬浮栏
        playerBar = FloatingPlayerBar(this).apply {
            connectBtn.setOnClickListener {
                if (TestFlow.running) onCfPill() else toggleConnection()
            }
            cfBtn.setOnClickListener { onCfPill() }
            tcpBtn.setOnClickListener { runLatency(Latency.Kind.TCP) }
            realBtn.setOnClickListener { runLatency(Latency.Kind.REAL) }
        }
        val barLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            leftMargin = Ink.dp(this@MainActivity, 24f)
            rightMargin = Ink.dp(this@MainActivity, 24f)
            bottomMargin = Ink.dp(this@MainActivity, 18f)
        }
        root.addView(playerBar, barLp)

        // 全面屏安全区：顶部内容避让状态栏，底部悬浮栏避让导航栏，列表底边距同步预留净空
        val baseH = Ink.dp(this, 20f)
        val baseTop = Ink.dp(this, 10f)
        val barBaseH = Ink.dp(this, 24f)
        val barBaseBottom = Ink.dp(this, 18f)
        val listBaseBottom = Ink.dp(this, 104f)
        root.setOnApplyWindowInsetsListener { _, insets ->
            var top = insets.systemWindowInsetTop
            var bottom = insets.systemWindowInsetBottom
            var left = insets.systemWindowInsetLeft
            var right = insets.systemWindowInsetRight
            if (Build.VERSION.SDK_INT >= 28) {
                insets.displayCutout?.let { c ->
                    top = maxOf(top, c.safeInsetTop)
                    bottom = maxOf(bottom, c.safeInsetBottom)
                    left = maxOf(left, c.safeInsetLeft)
                    right = maxOf(right, c.safeInsetRight)
                }
            }
            col.setPadding(baseH + left, baseTop + top, baseH + right, 0)
            listBox.setPadding(0, Ink.dp(this@MainActivity, 2f), 0, listBaseBottom + bottom)
            val lp = playerBar.layoutParams as FrameLayout.LayoutParams
            val nl = barBaseH + left
            val nr = barBaseH + right
            val nb = barBaseBottom + bottom
            if (lp.leftMargin != nl || lp.rightMargin != nr || lp.bottomMargin != nb) {
                lp.leftMargin = nl
                lp.rightMargin = nr
                lp.bottomMargin = nb
                playerBar.layoutParams = lp
            }
            insets
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                v.requestApplyInsets()
            }
            override fun onViewDetachedFromWindow(v: View) {}
        })

        menu.attach(root)
        return root
    }

    // ───────────────────────── 状态 ─────────────────────────
    private fun refreshState() {
        val running = VpnController.isRunning()
        val connecting = VpnController.connecting
        val node = ProxyStore.selected(this)
        val stateCode = when {
            running -> 2
            connecting -> 1
            else -> 0
        }
        playerBar.setConnectionState(stateCode)

        if (running && !UpdateFlow.isRunning()) {
            AppUpdate.maybeAutoCheck(this)
        }

        // 标题右侧槽位：后台更新进行中始终展示实时进度按钮（点击可回到弹窗）；否则按 168h 周期显示提醒或到期倒计时
        val updating = UpdateFlow.isRunning()
        val due = ProxyStore.noticeDue(this)
        val exp = ProxyStore.subExpire(this)
        if (updating || due) {
            noticeSlot.visibility = View.VISIBLE
            noticeBtn.visibility = View.VISIBLE
            noticeBtn.updating = updating
            if (updating) {
                noticeBtn.progress = UpdateFlow.progressFraction()
                noticeBtn.label = "更新中 ${UpdateFlow.progressPercent()}%"
            } else {
                noticeBtn.progress = 0f
                noticeBtn.label = "⚠️更新提示⚠️"
            }
            expireText.visibility = View.GONE
        } else {
            noticeBtn.visibility = View.GONE
            if (exp > 0) {
                noticeSlot.visibility = View.VISIBLE
                val label = ProxyStore.expireLabel(this)
                if (expireText.text != label) expireText.text = label
                val warn = ProxyStore.expireSoon(this)
                if (lastExpireWarn != warn) {
                    lastExpireWarn = warn
                    expireText.setTextColor(if (warn) Ink.SEAL else Ink.INK2)
                    expireText.background = if (warn) {
                        Ink.roundRect(this, Ink.SEAL_SOFT, 13f, 0x55B0372B, 0.85f)
                    } else {
                        Ink.roundRect(this, Ink.PAPER_SUB, 13f, Ink.LINE, 0.85f)
                    }
                }
                expireText.visibility = View.VISIBLE
            } else {
                expireText.visibility = View.GONE
                noticeSlot.visibility = View.GONE
            }
        }

        val shownName = if (node != null) ProxyStore.displayName(this, node.name) else "尚未选择节点"
        playerBar.setNodeTitle(shownName)

        // 后台订阅更新完成或自然倒计时跨天时，自动刷新节点列表保持同步
        val listVer = "${ProxyStore.updateTime(this)}|${ProxyStore.expireLabel(this)}"
        if (listVer != lastListVer) {
            lastListVer = listVer
            refreshList()
        }
    }

    private fun refreshList() {
        val nodes = ProxyStore.nodes(this).map { ProxyStore.applyOverride(this, it) }
        val sel = ProxyStore.selectedIndex(this)
        val ov = ProxyStore.effectiveOverrides(this)
        syncCfButton(ov.isNotEmpty())
        val expLabel = ProxyStore.expireLabel(this)
        val sig = buildString {
            append(sel).append('|').append(Latency.display.ordinal).append('|').append(expLabel).append('|')
            for (n in nodes) {
                append(n.key).append(':').append(ov[n.name].orEmpty())
                    .append(':').append(n.hasEch).append(':').append(n.hasPq).append(';')
            }
        }
        if (sig == lastListSig && listBox.childCount > 0) {
            for (n in nodes) {
                latencyViews[n.key]?.let { applyLatency(it, n) }
            }
            updateLatencyButtons()
            return
        }
        lastListSig = sig
        listBox.removeAllViews()
        latencyViews.clear()
        if (nodes.isEmpty()) {
            val emptyCard = Views.card(this, padH = 18f, padV = 18f, cornerDp = 16f, topMarginDp = 4f)
            emptyCard.addView(Views.text(this, "还没有订阅节点", Ink.T_ROW, Ink.INK, Ink.serifBold))
            emptyCard.addView(Views.space(this, 4f))
            emptyCard.addView(Views.text(this, "点左上角三横杠 →「添加订阅」导入节点", Ink.T_AUX, Ink.INK3, Ink.serif))
            listBox.addView(emptyCard)
            return
        }
        for ((i, n) in nodes.withIndex()) {
            val selected = i == sel
            val replaced = ov[n.name] != null

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    Ink.dp(this@MainActivity, 10f), Ink.dp(this@MainActivity, 9f),
                    Ink.dp(this@MainActivity, 14f), Ink.dp(this@MainActivity, 9f)
                )
                val bg = if (selected) {
                    Ink.roundRect(this@MainActivity, 0xFFFFF8F5.toInt(), 14f, 0x88B0372B.toInt(), 1.15f)
                } else {
                    Ink.roundRect(this@MainActivity, 0xE8FFFDF8.toInt(), 14f, Ink.LINE_SOFT, 0.8f)
                }
                background = Ink.ripple(bg)
                if (selected) Ink.elevate(this, 2f, 0x33B0372B)
                setOnClickListener {
                    val prevIdx = ProxyStore.selectedIndex(this@MainActivity)
                    ProxyStore.select(this@MainActivity, i)
                    refreshList()
                    refreshState()
                    if ((VpnController.isRunning() || VpnController.connecting) && i != prevIdx) {
                        VpnController.start(this@MainActivity)
                        toast("已切换至 ${ProxyStore.displayName(this@MainActivity, n.name)}")
                    }
                }
            }

            // 左侧指示条：选中朱砂，未选暖纸浅标
            val bar = View(this).apply {
                background = Ink.roundRect(
                    this@MainActivity,
                    if (selected) Ink.SEAL else 0x55CFC6B0,
                    2f
                )
            }
            row.addView(bar, LinearLayout.LayoutParams(
                Ink.dp(this, 3f), Ink.dp(this, 26f)
            ).apply { rightMargin = Ink.dp(this@MainActivity, 9f) })

            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val name = Views.text(
                this, ProxyStore.displayName(this, n.name), Ink.T_ROW,
                if (selected) Ink.SEAL else Ink.INK,
                if (selected) Ink.serifBold else Ink.serif, 0.02f
            ).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            content.addView(name, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))

            val chips = Views.WrapRow(
                this,
                hGapPx = Ink.dp(this, 5f),
                vGapPx = Ink.dp(this, 4f)
            ).apply {
                setPadding(0, Ink.dp(this@MainActivity, 5f), 0, 0)
            }
            addNodeChips(chips, n, replaced)
            content.addView(chips, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))

            row.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val lat = Views.ms(this, null)
            latencyViews[n.key] = lat
            applyLatency(lat, n)
            row.addView(lat, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = Ink.dp(this@MainActivity, 8f)
                gravity = Gravity.CENTER_VERTICAL
            })
            listBox.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = Ink.dp(this@MainActivity, 7f)
            })
        }
        updateLatencyButtons()
    }

    private fun addNodeChips(parent: ViewGroup, node: Node, replaced: Boolean) {
        fun append(v: View) {
            v.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            parent.addView(v)
        }
        val sec = node.security.trim()
        val isPqLabel = sec.equals("tls", true) || sec.equals("reality", true) || node.hasPq
        if (isPqLabel) {
            append(makeChip("后量子加密", CHIP_PQ))
        } else if (sec.isNotBlank() && !sec.equals("none", true)) {
            append(makeChip(sec, CHIP_SECURITY))
        }
        // 直连 TCP/RAW 节点（如 odinB / thorB01）标签不再显示 tcp，改按实际传输安全协议显示 TLS / Reality
        val transportLabel = if (node.net.equals("tcp", true) || node.net.equals("raw", true)) {
            when {
                sec.equals("reality", true) -> "Reality"
                sec.equals("tls", true) -> "TLS"
                else -> node.net
            }
        } else {
            node.net
        }
        append(makeChip(transportLabel, CHIP_TRANSPORT))
        if (node.hasEch) append(makeChip("ECH", CHIP_SECURITY))
        if (replaced) append(makeChip("已优选", CHIP_PREFERRED, solid = true))
    }

    private fun makeChip(label: String, color: Int, solid: Boolean = false): View =
        if (label == "hysteria2") RainbowChip(this, "Hysteria 2")
        else Views.chip(this, label, color, solid)

    private fun applyLatency(tv: TextView, n: Node) {
        val kind = Latency.display
        val testing = Latency.isTesting(kind, n)
        val v = Latency.get(kind, n)
        tv.text = when {
            testing -> "…"
            v == null || v <= 0 -> "—"
            else -> "$v ms"
        }
        tv.setTextColor(
            when {
                testing -> Ink.INK3
                v == null || v <= 0 -> Ink.INK3
                else -> Ink.DELAY_OK
            }
        )
    }

    private fun updateLatencyButtons() {
        playerBar.setLatencyBusy(latencyRunning)
    }

    private fun runLatency(kind: Latency.Kind) {
        if (latencyRunning) return
        val nodes = ProxyStore.nodes(this).map { ProxyStore.applyOverride(this, it) }
        if (nodes.isEmpty()) {
            toast("先添加订阅")
            return
        }
        latencyRunning = true
        Latency.setDisplay(kind)
        for (n in nodes) Latency.markTesting(kind, n, true)
        refreshList()
        updateLatencyButtons()
        toast(if (kind == Latency.Kind.TCP) "测试TCPing中" else "测试真连接延迟中")
        val onEach: (Node) -> Unit = { n ->
            runOnUiThread {
                latencyViews[n.key]?.let { applyLatency(it, n) }
            }
        }
        val onDone = {
            runOnUiThread {
                latencyRunning = false
                updateLatencyButtons()
                refreshList()
                toast("延迟测试完成")
            }
        }
        if (kind == Latency.Kind.TCP) LatencyTester.testTcp(this, nodes, onEach, onDone)
        else LatencyTester.testReal(this, nodes, onEach, onDone)
    }

    // ───────────────────────── 交互 ─────────────────────────
    private fun maybeAutoConnect() {
        if (isFinishing || isDestroyed) return
        if (!Config.load(this).autoConnectOnLaunch) return
        if (VpnController.isRunning() || VpnController.connecting) return
        if (ProxyStore.nodes(this).isEmpty()) return
        val prep = VpnService.prepare(this)
        if (prep != null) {
            startActivityForResult(prep, REQ_VPN_CONNECT)
        } else {
            VpnController.start(this)
        }
    }

    private fun toggleConnection() {
        if (VpnController.isRunning() || VpnController.connecting) {
            VpnController.stop(this)
            toast("已断开")
            return
        }
        if (ProxyStore.nodes(this).isEmpty()) {
            toast("先添加订阅")
            startActivity(Intent(this, QrActivity::class.java))
            NavTransition.open(this)
            return
        }
        val prep = VpnService.prepare(this)
        if (prep != null) {
            startActivityForResult(prep, REQ_VPN_CONNECT)
        } else {
            VpnController.start(this)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_CONNECT) {
            if (resultCode == RESULT_OK) VpnController.start(this)
            else toast("没有授予 VPN 权限")
        }
    }

    private fun runUpdateFlow() {
        openUpdateDialog()
    }

    private fun openUpdateDialog() {
        UpdateFlow.start(this) {
            refreshList()
            refreshState()
        }
    }

    /**
     * 悬浮栏「CF优选」图标：
     * - 已有优选 → 撤销；
     * - 尚未优选 → 就地跑一轮普通测试（T2），悬浮栏全栏从左到右覆盖填充「正在进行IP优选」；
     * - 测试进行中再点一次 → 中断本轮。
     */
    private fun onCfPill() {
        if (TestFlow.running) {
            TestFlow.stop()
            toast("正在中断本轮…")
            return
        }
        if (ProxyStore.effectiveOverrides(this).isNotEmpty()) {
            undoPreferred()
            return
        }
        if (ProxyStore.nodes(this).isEmpty()) {
            toast("先扫码添加订阅")
            return
        }
        optHoldActive = false
        val ok = TestFlow.start(
            this, "normal", Pool.default(this),
            onStatus = { },
            onProgress = { f -> if (!isFinishing && !isDestroyed) playerBar.showOptProgress(f) },
            onDone = { s ->
                if (!isFinishing && !isDestroyed) {
                    ui.removeCallbacks(pillTicker)
                    refreshList()
                    refreshState()
                    val finishedNormally = !s.stopped && !s.replaced.startsWith("出错")
                    if (finishedNormally) {
                        optHoldActive = true
                        playerBar.showOptProgress(1f)
                        ui.postDelayed({
                            optHoldActive = false
                            if (!isFinishing && !isDestroyed && !TestFlow.running) {
                                playerBar.hideOptProgress()
                            }
                        }, 450L)
                    } else {
                        optHoldActive = false
                        playerBar.hideOptProgress()
                    }
                    toast(
                        when {
                            s.replaced.startsWith("出错") -> s.replaced
                            s.stopped -> "已中断优选"
                            else -> "优选完成"
                        }
                    )
                }
            }
        )
        if (ok) {
            playerBar.showOptProgress(0f)
            ui.removeCallbacks(pillTicker)
            ui.post(pillTicker)
        } else {
            toast("已经有一轮测速在进行")
        }
    }

    private val pillTicker = object : Runnable {
        override fun run() {
            if (!TestFlow.running) return
            playerBar.showOptProgress(TestFlow.fraction)
            ui.postDelayed(this, 50)
        }
    }

    private fun syncCfButton(hasOverrides: Boolean) {
        if (!::playerBar.isInitialized) return
        playerBar.setCfActive(hasOverrides)
    }

    private fun undoPreferred() {
        val n = ProxyStore.effectiveOverrides(this).size
        if (n == 0) {
            toast("当前没有已优选的节点")
            return
        }
        ProxyStore.clearOverrides(this)
        refreshList()
        refreshState()
        VpnController.restartIfNodeChanged(this)
        toast(if (VpnController.isRunning() || VpnController.connecting) "已撤销 $n 个节点的优选并重连" else "已撤销 $n 个节点的优选")
    }

    override fun onBackPressed() {
        if (menu.isOpen()) menu.toggle(false) else super.onBackPressed()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
