package com.yunfan.speed

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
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

/** 主页：宣纸浮卡状态栏 + 立体朱砂/翡翠连接印章 + 卡片化节点列表 + 左侧抽屉。 */
class MainActivity : Activity() {

    companion object {
        const val CHIP_TRANSPORT = 0xFF7C5CBF.toInt()   // 传输：紫
        const val CHIP_SECURITY = 0xFF2E7D8F.toInt()    // 加密：青
        const val CHIP_PQ = Ink.JADE                    // 后量子：翡翠
        const val CHIP_PREFERRED = 0xFFF6821F.toInt()   // 优选：Cloudflare 橙
        private const val REQ_VPN_CONNECT = 100
    }

    private lateinit var statusCard: LinearLayout
    private lateinit var statusHalo: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var cardRow: LinearLayout
    private lateinit var cardChips: LinearLayout
    private lateinit var noticeSlot: FrameLayout
    private lateinit var nodeName: TextView
    private lateinit var noticeBtn: NoticeButton
    private lateinit var expireText: TextView
    private var chipsKey = ""
    private var lastCardState = -1
    private var lastExpireWarn: Boolean? = null
    private var lastListSig = ""
    private var lastListVer = ""
    private lateinit var connectBtn: ConnectButton
    private lateinit var listBox: LinearLayout
    private lateinit var cfPill: FillPill
    private lateinit var tcpBtn: TextView
    private lateinit var realBtn: TextView
    private val latencyViews = HashMap<String, TextView>()

    private lateinit var menu: SideMenu
    private val ui = Handler(Looper.getMainLooper())
    private var latencyRunning = false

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
            ui.removeCallbacks(pillTicker)
            ui.post(pillTicker)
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
                Ink.dp(this@MainActivity, 20f), Ink.dp(this@MainActivity, 10f)
            )
            clipToPadding = false
        }
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        menu = SideMenu(this, SideMenu.KEY_MAIN)

        // 页眉：三横杠 + 应用名（与二级页 PageBar 逐像素对齐）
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
        col.addView(head)

        col.addView(Views.space(this, 4f))

        // 状态卡：上方左侧状态+节点名、右侧更新提醒/进度或到期倒计时严格对齐；下方通栏展示节点标签，永不与右侧按钮重叠裁切
        statusCard = Views.card(this, padH = 16f, padV = 13f, cornerDp = 18f, topMarginDp = 4f)
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val srow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dotWrap = FrameLayout(this)
        statusHalo = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x228F887A)
            }
        }
        dotWrap.addView(statusHalo, FrameLayout.LayoutParams(
            Ink.dp(this, 15f), Ink.dp(this, 15f), Gravity.CENTER
        ))
        statusDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Ink.INK3)
            }
        }
        dotWrap.addView(statusDot, FrameLayout.LayoutParams(
            Ink.dp(this, 7f), Ink.dp(this, 7f), Gravity.CENTER
        ))
        srow.addView(dotWrap, LinearLayout.LayoutParams(Ink.dp(this, 15f), Ink.dp(this, 15f)))

        statusText = Views.text(this, "未连接", Ink.T_AUX, Ink.INK2, Ink.serifBold, 0.06f).apply {
            setPadding(Ink.dp(this@MainActivity, 6f), 0, 0, 0)
        }
        srow.addView(statusText)
        left.addView(srow)
        left.addView(Views.space(this, 4f))

        cardRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nodeName = Views.text(this, "尚未选择节点", Ink.T_ROW, Ink.INK, Ink.serifBold, 0.02f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        cardRow.addView(nodeName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        left.addView(cardRow)
        topRow.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        noticeSlot = FrameLayout(this)
        noticeBtn = NoticeButton(this).apply {
            setOnClickListener { runUpdateFlow() }
        }
        noticeSlot.addView(noticeBtn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ink.dp(this, 38f), Gravity.CENTER
        ))
        expireText = TextView(this).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            typeface = Ink.serifBold
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Ink.INK2)
            setPadding(Ink.dp(this@MainActivity, 8f), 0, Ink.dp(this@MainActivity, 8f), 0)
            background = Ink.roundRect(this@MainActivity, Ink.PAPER_SUB, 13f, Ink.LINE, 0.85f)
        }
        noticeSlot.addView(expireText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ink.dp(this, 38f), Gravity.CENTER
        ))
        topRow.addView(noticeSlot, LinearLayout.LayoutParams(
            Ink.dp(this, 128f), ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = Ink.dp(this@MainActivity, 10f)
            gravity = Gravity.CENTER_VERTICAL
        })
        statusCard.addView(topRow)

        val chipScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        cardChips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ink.dp(this@MainActivity, 9f), 0, 0)
        }
        chipScroll.addView(cardChips)
        statusCard.addView(chipScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        col.addView(statusCard)

        // 连接主按钮
        val wrap = FrameLayout(this)
        connectBtn = ConnectButton(this)
        connectBtn.setOnClickListener { toggleConnection() }
        wrap.addView(connectBtn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        col.addView(wrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Ink.dp(this@MainActivity, 4f); bottomMargin = Ink.dp(this@MainActivity, 4f) })

        // 节点标题行：左侧朱砂竖标 + 节 点，右侧三枚操作胶囊
        val lrow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lrow.addView(Views.sectionHeader(this, "节 点"), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        cfPill = FillPill(this)
        cfPill.setOnClickListener { onCfPill() }
        tcpBtn = Views.pill(this, "TCP 延迟", Ink.SEAL) { runLatency(Latency.Kind.TCP) }
        realBtn = Views.pill(this, "真连接", Ink.SEAL) { runLatency(Latency.Kind.REAL) }
        lrow.addView(cfPill)
        lrow.addView(tcpBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = Ink.dp(this@MainActivity, 6f) })
        lrow.addView(realBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = Ink.dp(this@MainActivity, 6f) })
        col.addView(lrow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Ink.dp(this@MainActivity, 4f); bottomMargin = Ink.dp(this@MainActivity, 8f) })

        // 节点列表（卡片化排布，边缘圆角自然清晰）
        val sv = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(0, Ink.dp(this@MainActivity, 2f), 0, Ink.dp(this@MainActivity, 6f))
        }
        sv.addView(listBox)
        col.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        Ink.insetPadding(col, Ink.dp(this, 20f), Ink.dp(this, 10f), Ink.dp(this, 10f))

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
        if (stateCode != lastCardState) {
            lastCardState = stateCode
            when (stateCode) {
                2 -> {
                    (statusDot.background as GradientDrawable).setColor(Ink.JADE)
                    (statusHalo.background as GradientDrawable).setColor(0x2E2F6F55)
                    statusText.text = "已连接"
                    statusText.setTextColor(Ink.JADE)
                    connectBtn.mode = ConnectButton.Mode.CONNECTED
                    statusCard.background = Ink.roundRect(this, Ink.PAPER_CARD, 18f, 0x552F6F55, 1.0f)
                }
                1 -> {
                    (statusDot.background as GradientDrawable).setColor(Ink.SEAL)
                    (statusHalo.background as GradientDrawable).setColor(0x2EB0372B)
                    statusText.text = "连接中…"
                    statusText.setTextColor(Ink.SEAL)
                    connectBtn.mode = ConnectButton.Mode.CONNECTING
                    statusCard.background = Ink.roundRect(this, Ink.PAPER_CARD, 18f, 0x55B0372B, 1.0f)
                }
                else -> {
                    (statusDot.background as GradientDrawable).setColor(Ink.INK3)
                    (statusHalo.background as GradientDrawable).setColor(0x228F887A)
                    statusText.text = "未连接"
                    statusText.setTextColor(Ink.INK2)
                    connectBtn.mode = ConnectButton.Mode.IDLE
                    statusCard.background = Ink.roundRect(this, Ink.PAPER_CARD, 18f, Ink.LINE, 0.85f)
                }
            }
        }

        if (running && !UpdateFlow.isRunning()) {
            AppUpdate.maybeAutoCheck(this)
        }

        // 右侧槽位：后台更新进行中始终展示实时进度按钮（点击可回到弹窗）；否则按 168h 周期显示提醒或到期倒计时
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
                noticeBtn.label = "! 资源更新提示 !"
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

        if (node != null) {
            val replaced = ProxyStore.effectiveOverrides(this)[node.name] != null
            val echOn = node.hasEch
            val shownName = ProxyStore.displayName(this, node.name)
            if (nodeName.text != shownName) nodeName.text = shownName
            val key = "${node.name}|${node.net}|${node.security}|$echOn|${node.hasPq}|$replaced"
            if (key != chipsKey) {
                chipsKey = key
                cardChips.removeAllViews()
                addNodeChips(cardChips, node, replaced, compact = true)
            }
        } else {
            nodeName.text = "尚未选择节点"
            nodeName.visibility = View.VISIBLE
            cardChips.removeAllViews()
            chipsKey = ""
        }

        // 后台订阅更新完成或自然倒计时跨天时，自动刷新下方节点列表保持与顶部状态卡同步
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
        syncPill(ov.isNotEmpty())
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

            // 左侧指示条：选中朱砂，未选暖纸浅标，保持视觉对齐与节奏感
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

    private fun addNodeChips(parent: ViewGroup, node: Node, replaced: Boolean, compact: Boolean = false) {
        var first = true
        val gap = Ink.dp(this, if (compact) 4f else 5f)
        val useLinearMargin = parent is LinearLayout
        fun append(v: View) {
            if (compact && v is TextView) {
                v.setPadding(Ink.dp(this, 5.5f), Ink.dp(this, 2.5f), Ink.dp(this, 5.5f), Ink.dp(this, 3f))
            }
            v.layoutParams = if (useLinearMargin) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = if (first) 0 else gap }
            } else {
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            first = false
            parent.addView(v)
        }
        val sec = node.security.trim()
        val isPqLabel = sec.equals("tls", true) || sec.equals("reality", true) || node.hasPq
        if (isPqLabel) {
            append(makeChip("后量子加密", CHIP_PQ))
        } else if (sec.isNotBlank() && !sec.equals("none", true)) {
            append(makeChip(sec, CHIP_SECURITY))
        }
        append(makeChip(node.net, CHIP_TRANSPORT))
        if (node.hasEch) append(makeChip("ech", CHIP_SECURITY))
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
        tcpBtn.alpha = if (latencyRunning) 0.45f else 1f
        realBtn.alpha = if (latencyRunning) 0.45f else 1f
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
        if (kind == Latency.Kind.REAL) toast("真连接延迟：逐个建立完整连接，请稍候…")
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
        // 优先走高速直连 CDN，不预先弹窗索要 VPN 权限（仅已授过 VPN 权限时按需借节点）
        openUpdateDialog()
    }

    private fun openUpdateDialog() {
        UpdateFlow.start(this) {
            refreshList()
            refreshState()
        }
    }

    /**
     * 「CF优选 / 撤销优选」按钮：
     * - 已有优选 → 撤销；
     * - 尚未优选 → 就地跑一轮普通测试（T2），完成后写入最优 IP 并弹出简洁提示「优选完成」；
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
        val ok = TestFlow.start(
            this, "normal", Pool.default(this),
            onStatus = { },
            onProgress = { f -> if (!isFinishing && !isDestroyed) cfPill.fraction = f },
            onDone = { s ->
                if (!isFinishing && !isDestroyed) {
                    ui.removeCallbacks(pillTicker)
                    cfPill.fraction = 0f
                    chipsKey = ""
                    refreshList()
                    refreshState()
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
            cfPill.fraction = 0f
            ui.removeCallbacks(pillTicker)
            ui.post(pillTicker)
        } else {
            toast("已经有一轮测速在进行")
        }
    }

    private val pillTicker = object : Runnable {
        override fun run() {
            if (!TestFlow.running) return
            cfPill.fraction = TestFlow.fraction
            ui.postDelayed(this, 50)
        }
    }

    private fun syncPill(hasOverrides: Boolean) {
        if (!::cfPill.isInitialized) return
        cfPill.label = if (hasOverrides) "撤销优选" else "CF优选"
        cfPill.active = hasOverrides
        if (!TestFlow.running) cfPill.fraction = 0f
    }

    private fun undoPreferred() {
        val n = ProxyStore.effectiveOverrides(this).size
        if (n == 0) {
            toast("当前没有已优选的节点")
            return
        }
        ProxyStore.clearOverrides(this)
        chipsKey = ""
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
