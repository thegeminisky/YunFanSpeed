package com.yunfan.speed

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** 分应用列表的进程内轻量缓存：单次 LAUNCHER 查询 + 后台异步图标解码，切页零阻塞。 */
private object AppListCache {
    data class Entry(
        val label: String,
        val labelLower: String,
        val pkg: String,
        val appInfo: ApplicationInfo,
        val noLauncher: Boolean = false
    )

    private const val TTL_MS = 60_000L
    private val ioExec = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val icons = LruCache<String, Drawable>(128)

    @Volatile private var cached: List<Entry>? = null
    @Volatile private var cachedAt = 0L
    @Volatile private var cachedSystem = false

    fun peek(includeSystem: Boolean): List<Entry>? {
        val list = cached ?: return null
        if (cachedSystem != includeSystem) return null
        return if (System.currentTimeMillis() - cachedAt <= TTL_MS) list else null
    }

    fun icon(pkg: String): Drawable? = icons.get(pkg)

    /**
     * 默认只列出有桌面图标的应用；includeSystem 时额外列出无桌面图标的系统组件（Google Play 服务、WebView 等）。
     * 已勾选的系统组件始终保留在列表中，确保关闭「显示系统应用」后依然可见、可取消。
     */
    fun loadAsync(ctx: Context, includeSystem: Boolean, pinned: Set<String>, onLoaded: (List<Entry>) -> Unit) {
        val app = ctx.applicationContext
        val pinnedCopy = HashSet(pinned)
        ioExec.execute {
            val pm = app.packageManager
            val self = app.packageName
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.queryIntentActivities(query, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(query, 0)
                }
            } catch (_: Throwable) {
                emptyList()
            }
            val seen = HashSet<String>(resolved.size)
            val list = ArrayList<Entry>(resolved.size)
            for (ri in resolved) {
                val ai = ri.activityInfo?.applicationInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == self || !seen.add(pkg)) continue
                val label = try {
                    ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                } catch (_: Throwable) {
                    ""
                }.ifBlank { pkg }
                list.add(Entry(label, label.lowercase(), pkg, ai, noLauncher = false))
            }
            val installed: List<ApplicationInfo> = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }
            } catch (_: Throwable) {
                emptyList()
            }
            for (ai in installed) {
                val pkg = ai.packageName ?: continue
                if (pkg == self || pkg in seen) continue
                if (!includeSystem && pkg !in pinnedCopy) continue
                seen.add(pkg)
                val label = try {
                    ai.loadLabel(pm)?.toString()?.trim().orEmpty()
                } catch (_: Throwable) {
                    ""
                }.ifBlank { pkg }
                list.add(Entry(label, label.lowercase(), pkg, ai, noLauncher = true))
            }
            list.sortBy { it.labelLower }
            cached = list
            cachedAt = System.currentTimeMillis()
            cachedSystem = includeSystem
            main.post { onLoaded(list) }
        }
    }

    fun loadIconAsync(ctx: Context, entry: Entry, onLoaded: (Drawable?) -> Unit) {
        icons.get(entry.pkg)?.let {
            onLoaded(it)
            return
        }
        val app = ctx.applicationContext
        ioExec.execute {
            val d = icons.get(entry.pkg) ?: try {
                app.packageManager.getApplicationIcon(entry.appInfo)?.also { icons.put(entry.pkg, it) }
            } catch (_: Throwable) {
                null
            }
            main.post { onLoaded(d) }
        }
    }
}

/** 分应用代理：卡片化开关与搜索栏 + 异步加载与应用图标复用列表，改动即存。 */
class AppListActivity : Activity() {

    private var all: List<AppListCache.Entry> = emptyList()
    private var shown: List<AppListCache.Entry> = emptyList()
    private val selected = HashSet<String>()
    private var query = ""
    private var loading = true
    private lateinit var adapter: Adapter
    private lateinit var countText: TextView
    private lateinit var menu: SideMenu
    private lateinit var iconPlaceholder: Drawable

    override fun finish() {
        super.finish()
        NavTransition.close(this)
    }

    override fun onPause() {
        super.onPause()
        VpnController.flushPendingRestart()
    }

    override fun onBackPressed() {
        if (::menu.isInitialized && menu.isOpen()) menu.toggle(false) else super.onBackPressed()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val synced = AppProxy.syncGoogleDepsIfNeeded(this)
        selected.addAll(AppProxy.selected(this))
        iconPlaceholder = Ink.roundRect(this, Ink.PAPER_SUB, 8f)
        val warm = AppListCache.peek(AppProxy.showSystem(this))
        val warmOk = warm != null && warm.map { it.pkg }.toSet().let { s -> selected.all { it in s } }
        if (warm != null && warmOk) {
            all = sortEntries(warm)
            shown = all
            loading = false
        }
        setContentView(buildUi())
        Ink.edgeToEdge(this)
        if (!warmOk) reload()
        if (synced.isNotEmpty()) notifyGoogleDepsAdded(synced)
    }

    private fun reload() {
        loading = true
        if (::countText.isInitialized) refreshCount()
        AppListCache.loadAsync(this, AppProxy.showSystem(this), selected) { list ->
            if (isFinishing || isDestroyed) return@loadAsync
            all = sortEntries(list)
            loading = false
            applyFilter()
            refreshCount()
        }
    }

    /** 代理模式下勾选 Google 系应用时，显式一并勾选本机已安装的 Google Play 服务并提醒用户。 */
    private fun autoCheckGoogleDeps(): Boolean {
        if (AppProxy.bypassMode(this)) return false
        val missing = AppProxy.installedGoogleDeps(this).filter { it !in selected }
        if (missing.isEmpty()) return false
        selected.addAll(missing)
        AppProxy.setSelected(this, selected)
        notifyGoogleDepsAdded(missing)
        val allPkgs = all.map { it.pkg }.toSet()
        if (missing.any { it !in allPkgs }) {
            reload()
        } else {
            adapter.notifyDataSetChanged()
        }
        return true
    }

    private fun notifyGoogleDepsAdded(pkgs: List<String>) {
        val names = pkgs.map { AppProxy.appLabel(this, it) }.distinct().joinToString("、")
        Toast.makeText(this, "已一并勾选 $names", Toast.LENGTH_LONG).show()
    }

    private fun sortEntries(list: List<AppListCache.Entry>): List<AppListCache.Entry> {
        if (selected.isEmpty()) return list
        return list.sortedWith(
            compareByDescending<AppListCache.Entry> { selected.contains(it.pkg) }
                .thenBy { it.labelLower }
        )
    }

    private fun applyFilter() {
        val q = query
        shown = if (q.isBlank()) all else all.filter {
            it.labelLower.contains(q) || it.pkg.contains(q)
        }
        adapter.notifyDataSetChanged()
    }

    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.addView(PaperBackdrop(this))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            setPadding(
                Ink.dp(this@AppListActivity, 20f), Ink.dp(this@AppListActivity, 10f),
                Ink.dp(this@AppListActivity, 20f), Ink.dp(this@AppListActivity, 12f)
            )
            clipToPadding = false
        }
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        menu = SideMenu(this, SideMenu.KEY_APPS)
        col.addView(PageBar.build(this, menu, "分应用代理"))

        // 顶部开关卡片
        val toggleCard = Views.card(this, padH = 16f, padV = 6f, cornerDp = 16f, topMarginDp = 10f)
        val swRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ink.dp(this@AppListActivity, 8f), 0, Ink.dp(this@AppListActivity, 8f))
        }
        swRow.addView(Views.text(this, "启用分应用代理", Ink.T_BASE, Ink.INK, Ink.serif), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        val sw = android.widget.Switch(this).apply {
            isChecked = AppProxy.enabled(this@AppListActivity)
            setOnCheckedChangeListener { _, v ->
                AppProxy.setEnabled(this@AppListActivity, v)
                VpnController.restartIfActive(this@AppListActivity, "已应用分应用代理并重连", debounceMs = 250L)
            }
            Ink.tintSwitch(this)
        }
        swRow.addView(sw)
        toggleCard.addView(swRow)
        toggleCard.addView(Views.hairline(this, Ink.LINE_SOFT))

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ink.dp(this@AppListActivity, 8f), 0, Ink.dp(this@AppListActivity, 8f))
        }
        modeRow.addView(Views.text(this, "绕行模式", Ink.T_BASE, Ink.INK, Ink.serif), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        val modeSw = android.widget.Switch(this).apply {
            isChecked = AppProxy.bypassMode(this@AppListActivity)
            setOnCheckedChangeListener { _, v ->
                AppProxy.setBypassMode(this@AppListActivity, v)
                if (!v && !AppProxy.gmsManualOff(this@AppListActivity) && selected.any { AppProxy.isGoogleApp(it) }) {
                    autoCheckGoogleDeps()
                    refreshCount()
                }
                VpnController.restartIfActive(this@AppListActivity, "已应用分应用模式并重连", debounceMs = 250L)
            }
            Ink.tintSwitch(this)
        }
        modeRow.addView(modeSw)
        toggleCard.addView(modeRow)
        toggleCard.addView(Views.hairline(this, Ink.LINE_SOFT))

        val sysRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ink.dp(this@AppListActivity, 8f), 0, Ink.dp(this@AppListActivity, 8f))
        }
        val sysTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sysTexts.addView(Views.text(this, "显示系统应用", Ink.T_BASE, Ink.INK, Ink.serif))
        sysTexts.addView(Views.text(this, "列出 Google Play 服务、WebView 等无桌面图标组件", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
            setPadding(0, Ink.dp(this@AppListActivity, 2f), 0, 0)
        })
        sysRow.addView(sysTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sysSw = android.widget.Switch(this).apply {
            isChecked = AppProxy.showSystem(this@AppListActivity)
            setOnCheckedChangeListener { _, v ->
                AppProxy.setShowSystem(this@AppListActivity, v)
                reload()
            }
            Ink.tintSwitch(this)
        }
        sysRow.addView(sysSw)
        toggleCard.addView(sysRow)
        col.addView(toggleCard)

        col.addView(Views.space(this, 10f))

        // 圆角搜索框
        val search = EditText(this).apply {
            hint = "搜索应用名称或包名"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            setTextColor(Ink.INK)
            setHintTextColor(Ink.INK3)
            setSingleLine(true)
            setPadding(
                Ink.dp(this@AppListActivity, 14f), Ink.dp(this@AppListActivity, 10f),
                Ink.dp(this@AppListActivity, 14f), Ink.dp(this@AppListActivity, 10f)
            )
            background = Ink.roundRect(this@AppListActivity, Ink.PAPER_CARD, 13f, Ink.LINE, 0.9f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase().orEmpty()
                    applyFilter()
                }
            })
        }
        col.addView(search, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        countText = Views.text(this, "", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
            setPadding(Ink.dp(this@AppListActivity, 2f), Ink.dp(this@AppListActivity, 8f), 0, Ink.dp(this@AppListActivity, 6f))
        }
        col.addView(countText)
        refreshCount()

        val lv = ListView(this).apply {
            divider = null
            dividerHeight = Ink.dp(this@AppListActivity, 6f)
            setSelector(android.graphics.drawable.ColorDrawable(0x00000000))
            setBackgroundColor(0x00000000)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, Ink.dp(this@AppListActivity, 2f), 0, Ink.dp(this@AppListActivity, 6f))
        }
        adapter = Adapter()
        lv.adapter = adapter
        col.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        Ink.insetPadding(col, Ink.dp(this, 20f), Ink.dp(this, 10f), Ink.dp(this, 12f))
        menu.attach(root)
        return root
    }

    private fun refreshCount() {
        countText.text = if (loading) {
            "正在加载应用列表…"
        } else {
            "已选 ${selected.size} 个 · 共 ${all.size} 个应用"
        }
    }

    private class Holder(
        val row: LinearLayout,
        val box: TextView,
        val ic: ImageView,
        val label: TextView,
        val pkg: TextView,
        val bgChecked: Drawable,
        val bgNormal: Drawable,
        val boxChecked: Drawable,
        val boxNormal: Drawable
    ) {
        var boundPkg: String = ""
        var boundChecked: Boolean? = null
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int): Long = position.toLong()

        private fun applyChecked(h: Holder, checked: Boolean) {
            if (h.boundChecked == checked) return
            h.boundChecked = checked
            h.row.background = if (checked) h.bgChecked else h.bgNormal
            h.box.text = if (checked) "✓" else ""
            h.box.background = if (checked) h.boxChecked else h.boxNormal
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val h: Holder = if (convertView != null) {
                convertView.tag as Holder
            } else {
                val bgChecked = Ink.ripple(Ink.roundRect(this@AppListActivity, 0xFFFFF8F5.toInt(), 13f, 0x66B0372B, 1.0f))
                val bgNormal = Ink.ripple(Ink.roundRect(this@AppListActivity, Ink.PAPER_CARD, 13f, Ink.LINE_SOFT, 0.8f))
                val boxChecked = Ink.roundRect(this@AppListActivity, Ink.SEAL, 6f)
                val boxNormal = Ink.roundRect(this@AppListActivity, Ink.PAPER, 6f, Ink.LINE, 1.0f)

                val row = LinearLayout(this@AppListActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        Ink.dp(this@AppListActivity, 12f), Ink.dp(this@AppListActivity, 9f),
                        Ink.dp(this@AppListActivity, 12f), Ink.dp(this@AppListActivity, 9f)
                    )
                }
                val box = TextView(this@AppListActivity).apply {
                    setTextColor(Ink.PAPER_CARD)
                    typeface = Ink.serifBold
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
                }
                row.addView(box, LinearLayout.LayoutParams(
                    Ink.dp(this@AppListActivity, 22f), Ink.dp(this@AppListActivity, 22f)
                ).apply { rightMargin = Ink.dp(this@AppListActivity, 12f) })

                val ic = ImageView(this@AppListActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                row.addView(ic, LinearLayout.LayoutParams(
                    Ink.dp(this@AppListActivity, 36f), Ink.dp(this@AppListActivity, 36f)
                ).apply { rightMargin = Ink.dp(this@AppListActivity, 11f) })

                val texts = LinearLayout(this@AppListActivity).apply { orientation = LinearLayout.VERTICAL }
                val label = Views.text(this@AppListActivity, "", Ink.T_BASE, Ink.INK, Ink.serif).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val pkg = Views.text(this@AppListActivity, "", Ink.T_AUX, Ink.INK3, Ink.mono).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, Ink.dp(this@AppListActivity, 2f), 0, 0)
                }
                texts.addView(label)
                texts.addView(pkg)
                row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                val created = Holder(row, box, ic, label, pkg, bgChecked, bgNormal, boxChecked, boxNormal)
                row.tag = created
                row.setOnClickListener {
                    val target = created.boundPkg
                    if (target.isEmpty()) return@setOnClickListener
                    val nowChecked = if (selected.contains(target)) {
                        selected.remove(target); false
                    } else {
                        selected.add(target); true
                    }
                    if (target in AppProxy.GOOGLE_DEPS) {
                        AppProxy.setGmsManualOff(this@AppListActivity, !nowChecked)
                    }
                    AppProxy.setSelected(this@AppListActivity, selected)
                    applyChecked(created, nowChecked)
                    if (nowChecked && AppProxy.isGoogleApp(target)) {
                        AppProxy.setGmsManualOff(this@AppListActivity, false)
                        autoCheckGoogleDeps()
                    }
                    refreshCount()
                    VpnController.restartIfActive(this@AppListActivity, "已应用分应用设置并重连", debounceMs = 450L)
                }
                created
            }

            val app = shown[position]
            val checked = selected.contains(app.pkg)
            val samePkg = h.boundPkg == app.pkg
            h.boundPkg = app.pkg
            h.label.text = app.label
            h.pkg.text = if (app.noLauncher) "系统组件 · ${app.pkg}" else app.pkg
            applyChecked(h, checked)

            val cachedIcon = AppListCache.icon(app.pkg)
            if (cachedIcon != null) {
                h.ic.setImageDrawable(cachedIcon)
            } else if (!samePkg || h.ic.drawable == null) {
                h.ic.setImageDrawable(iconPlaceholder)
                val expectPkg = app.pkg
                AppListCache.loadIconAsync(this@AppListActivity, app) { d ->
                    if (!isFinishing && !isDestroyed && h.boundPkg == expectPkg && d != null) {
                        h.ic.setImageDrawable(d)
                    }
                }
            }
            return h.row
        }
    }
}

/** 设置：分组宣纸浮卡布局（路由规则 / 延迟测试 / 高级优选 / 日志 / 关于），改动即存。 */
class PrefsActivity : Activity() {

    override fun finish() {
        super.finish()
        NavTransition.close(this)
    }

    override fun onPause() {
        super.onPause()
        VpnController.flushPendingRestart()
    }

    override fun onBackPressed() {
        if (::menu.isInitialized && menu.isOpen()) menu.toggle(false) else super.onBackPressed()
    }

    private lateinit var cfg: Config
    private lateinit var menu: SideMenu
    private lateinit var customBox: LinearLayout
    private lateinit var customHint: TextView
    private lateinit var directDnsState: TextView
    private lateinit var urlState: TextView
    private var recordHintView: TextView? = null
    private val fields = LinkedHashMap<String, EditText>()
    private val modeDots = HashMap<String, Pair<View, View>>()
    private val strategyDots = HashMap<String, Pair<View, View>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = Config.load(this)
        setContentView(buildUi())
        Ink.edgeToEdge(this)
        Thread {
            Strategy.ensure(applicationContext)
            val hint = recordHint()
            runOnUiThread {
                if (!isFinishing && !isDestroyed && hint.isNotBlank()) {
                    recordHintView?.let { tv ->
                        tv.text = hint
                        tv.visibility = View.VISIBLE
                    }
                }
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        refreshCustom()
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName
    } catch (_: Exception) {
        "?"
    }

    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.addView(PaperBackdrop(this))
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            setPadding(
                Ink.dp(this@PrefsActivity, 20f), Ink.dp(this@PrefsActivity, 10f),
                Ink.dp(this@PrefsActivity, 20f), 0
            )
            clipToPadding = false
        }
        root.addView(outer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        menu = SideMenu(this, SideMenu.KEY_PREFS)
        outer.addView(PageBar.build(this, menu, "设置"))

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ink.dp(this@PrefsActivity, 8f), 0, Ink.dp(this@PrefsActivity, 32f))
            clipToPadding = false
        }
        scroll.addView(col)
        outer.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // ───────────── 常规 ─────────────
        section(col, "常规", first = true)
        val generalCard = groupCard(col, padV = 4f)
        switchRow(generalCard, "打开软件自动连接",
            "启动云帆时自动连接当前选中节点",
            { cfg.autoConnectOnLaunch }, { cfg.autoConnectOnLaunch = it; autosave() }, last = true)

        // ───────────── 预定义规则 ─────────────
        section(col, "预定义规则")
        val modeCard = groupCard(col)
        choice(modeCard, modeDots, RouteStore.GLOBAL, "全局代理", "所有流量都走节点")
        choice(modeCard, modeDots, RouteStore.LAN, "绕过局域网", "内网地址直连，其余走节点")
        choice(modeCard, modeDots, RouteStore.MAINLAND, "绕过大陆", "国内网站与 IP 直连，其余走节点")
        choice(modeCard, modeDots, RouteStore.LAN_MAINLAND, "绕过局域网及大陆", "内网 + 国内直连，国外走节点（推荐）")
        choice(modeCard, modeDots, RouteStore.CUSTOM, "自定义", "按下面的规则逐条匹配", last = true)
        refreshDots(modeDots, RouteStore.mode(this))

        // ───────────── 域名解析策略 ─────────────
        section(col, "域名解析策略")
        val stratCard = groupCard(col)
        choice(stratCard, strategyDots, "IPIfNonMatch", "IPIfNonMatch", "域名未命中再查 IP 匹配，兼顾速度与分流（推荐）")
        choice(stratCard, strategyDots, "AsIs", "AsIs", "不解析域名，只按域名规则匹配")
        choice(stratCard, strategyDots, "IPOnDemand", "IPOnDemand", "遇到 IP 规则立即解析，命中率更高也更慢", last = true)
        refreshDots(strategyDots, RouteStore.strategy(this))

        // ───────────── 直连 DNS ─────────────
        section(col, "直连 DNS")
        val dnsCard = groupCard(col, padV = 4f)
        val dnsRow = row("直连 DNS 服务器", "修改 ›")
        directDnsState = dnsRow.second.apply {
            typeface = Ink.serif
            text = directDnsLabel()
        }
        dnsRow.first.setOnClickListener { editDirectDns() }
        dnsCard.addView(dnsRow.first)

        // ───────────── 自定义规则 ─────────────
        section(col, "自定义规则")
        val customCard = groupCard(col, padV = 12f)
        customHint = Views.text(this, "", Ink.T_AUX, Ink.INK3, Ink.serif)
        customCard.addView(customHint)
        customBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        customCard.addView(customBox)
        customCard.addView(Views.space(this, 8f))
        val add = Views.outlineButton(this, "＋ 添加规则", Ink.SEAL, 0x55B0372B) {
            editRule(null)
        }.apply {
            background = Ink.ripple(Ink.roundRect(this@PrefsActivity, Ink.SEAL_SOFT, 11f, 0x44B0372B, 0.85f))
        }
        customCard.addView(add, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // ───────────── 延迟测试 ─────────────
        section(col, "延迟测试")
        val latCard = groupCard(col, padV = 4f)
        val urlRow = row("真连接测速网址", "修改 ›")
        urlState = urlRow.second.apply {
            typeface = Ink.serif
            text = realUrlState()
        }
        urlRow.first.setOnClickListener { editRealUrl() }
        latCard.addView(urlRow.first)

        // ───────────── 高级优选设置 ─────────────
        section(col, "高级优选设置")
        val optCard = groupCard(col, padV = 4f)
        switchRow(optCard, "吞吐测试", "",
            { cfg.throughputTest }, { cfg.throughputTest = it; autosave() })
        switchRow(optCard, "自动优选所有 CF 节点",
            "测速后自动将最优 IP 写入支持的 Cloudflare 节点，直连节点不受影响",
            { cfg.replaceAllA }, { cfg.replaceAllA = it; autosave() })
        field(optCard, "attempts", "每 IP 探测次数", cfg.attempts.toString(), "默认 2；只影响延迟粗筛")
        field(optCard, "timeoutMs", "单次超时 ms", cfg.timeoutMs.toString(), "默认 800；超过即判失败")
        field(optCard, "concurrency", "并发", cfg.concurrency.toString(),
            "同时探测的 IP 数；过高易被限速且更耗电", last = true)

        // ───────────── 日志 ─────────────
        section(col, "日志")
        val logCard = groupCard(col, padV = 4f)
        action(logCard, "导出加密日志") {
            LogExporter.exportWithToast(this)
        }
        recordHintView = switchRow(logCard, "记录每轮完整测速结果", "",
            { cfg.recordTests }, { cfg.recordTests = it; autosave() }, last = true, keepHintSlot = true)

        // ───────────── 关于 ─────────────
        section(col, "关于")
        val aboutCard = groupCard(col, padV = 4f)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, Ink.dp(this@PrefsActivity, 16f), 0, Ink.dp(this@PrefsActivity, 14f))
        }
        top.addView(Logo(this, 52f))
        top.addView(Views.space(this, 10f))
        top.addView(Views.text(this, "云帆", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.14f).apply {
            gravity = Gravity.CENTER
        })
        top.addView(Views.space(this, 3f))
        top.addView(Views.text(this, "v${versionName()}  ·  优选 · 测速 · 一键连接", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
            gravity = Gravity.CENTER
        })
        top.addView(Views.space(this, 4f))
        top.addView(Views.text(this, "内置 Xray-core · 延迟筛选与安全代理", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
            gravity = Gravity.CENTER
        })
        aboutCard.addView(top)
        aboutCard.addView(Views.hairline(this, Ink.LINE_SOFT))
        action(aboutCard, "检查更新", actionText = "检查 ›", last = true) {
            UpdateFlow.start(this, manual = true)
        }

        Ink.insetPadding(outer, Ink.dp(this, 20f), Ink.dp(this, 10f), 0)
        menu.attach(root)
        return root
    }

    // ───────────── 通用构件 ─────────────
    private fun section(parent: LinearLayout, title: String, first: Boolean = false) {
        if (!first) parent.addView(Views.space(this, 18f))
        parent.addView(Views.sectionHeader(this, title))
        parent.addView(Views.space(this, 8f))
    }

    private fun groupCard(parent: LinearLayout, padV: Float = 4f): LinearLayout {
        val card = Views.card(this, padH = 16f, padV = padV, cornerDp = 16f, topMarginDp = 0f)
        parent.addView(card)
        return card
    }

    private fun choice(
        parent: LinearLayout,
        dots: HashMap<String, Pair<View, View>>,
        key: String,
        title: String,
        hint: String,
        last: Boolean = false
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ink.dp(this@PrefsActivity, 10f), 0, Ink.dp(this@PrefsActivity, 10f))
            background = Ink.ripple(Ink.roundRect(this@PrefsActivity, 0x00FFFFFF, 10f))
            setOnClickListener {
                val changed = if (dots === modeDots) {
                    val prev = RouteStore.mode(this@PrefsActivity)
                    RouteStore.setMode(this@PrefsActivity, key)
                    prev != key
                } else {
                    val prev = RouteStore.strategy(this@PrefsActivity)
                    RouteStore.setStrategy(this@PrefsActivity, key)
                    prev != key
                }
                refreshDots(dots, key)
                refreshCustom()
                if (changed) {
                    VpnController.restartIfActive(this@PrefsActivity, "路由策略已生效，正在重连")
                }
            }
        }
        // 双环单选指示器
        val radioWrap = FrameLayout(this)
        val outerRing = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x00FFFFFF)
                setStroke(Ink.dp(this@PrefsActivity, 1.5f), Ink.LINE)
            }
        }
        val innerDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Ink.SEAL)
            }
            visibility = View.INVISIBLE
        }
        radioWrap.addView(outerRing, FrameLayout.LayoutParams(
            Ink.dp(this, 18f), Ink.dp(this, 18f), Gravity.CENTER
        ))
        radioWrap.addView(innerDot, FrameLayout.LayoutParams(
            Ink.dp(this, 9f), Ink.dp(this, 9f), Gravity.CENTER
        ))
        row.addView(radioWrap, LinearLayout.LayoutParams(
            Ink.dp(this, 18f), Ink.dp(this, 18f)
        ).apply { rightMargin = Ink.dp(this@PrefsActivity, 12f) })
        dots[key] = outerRing to innerDot

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Views.text(this, title, Ink.T_BASE, Ink.INK, Ink.serif))
        texts.addView(Views.text(this, hint, Ink.T_AUX, Ink.INK3, Ink.serif).apply {
            setPadding(0, Ink.dp(this@PrefsActivity, 2f), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(row)
        if (!last) parent.addView(Views.hairline(this, Ink.LINE_SOFT))
    }

    private fun refreshDots(dots: HashMap<String, Pair<View, View>>, selected: String) {
        for ((k, pair) in dots) {
            val on = k == selected
            (pair.first.background as GradientDrawable).apply {
                setColor(if (on) Ink.SEAL_SOFT else 0x00FFFFFF)
                setStroke(Ink.dp(this@PrefsActivity, 1.5f), if (on) Ink.SEAL else Ink.LINE)
            }
            pair.second.visibility = if (on) View.VISIBLE else View.INVISIBLE
            pair.first.invalidate()
        }
    }

    private fun refreshCustom() {
        if (!::customBox.isInitialized) return
        val custom = RouteStore.mode(this) == RouteStore.CUSTOM
        customHint.text = if (custom) "按顺序匹配，未命中的走节点" else "当前不是「自定义」模式，下面的规则暂不生效"
        customBox.removeAllViews()
        val rules = RouteStore.rules(this)
        if (rules.isEmpty()) {
            customBox.addView(Views.text(this, "还没有自定义规则", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
                setPadding(0, Ink.dp(this@PrefsActivity, 8f), 0, Ink.dp(this@PrefsActivity, 4f))
            })
            return
        }
        for ((i, r) in rules.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, Ink.dp(this@PrefsActivity, 10f), 0, Ink.dp(this@PrefsActivity, 10f))
                background = Ink.ripple(Ink.roundRect(this@PrefsActivity, 0x00FFFFFF, 8f))
                setOnClickListener { editRule(i) }
            }
            val color = when (r.outbound) {
                "direct" -> Ink.JADE
                "block" -> Ink.SEAL
                else -> 0xFF7C5CBF.toInt()
            }
            row.addView(Views.chip(this, r.outboundLabel, color), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = Ink.dp(this@PrefsActivity, 10f) })
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(Views.text(this, r.summary(), Ink.T_BASE, Ink.INK, Ink.serif).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Views.text(this, "×", Ink.T_BASE, Ink.INK3, Ink.serif).apply {
                setPadding(Ink.dp(this@PrefsActivity, 12f), 0, Ink.dp(this@PrefsActivity, 4f), 0)
                setOnClickListener {
                    val list = RouteStore.rules(this@PrefsActivity)
                    if (i in list.indices) {
                        list.removeAt(i)
                        RouteStore.setRules(this@PrefsActivity, list)
                        refreshCustom()
                        if (RouteStore.mode(this@PrefsActivity) == RouteStore.CUSTOM) {
                            VpnController.restartIfActive(this@PrefsActivity, "自定义规则已生效，正在重连")
                        }
                    }
                }
            })
            customBox.addView(row)
            if (i < rules.lastIndex) customBox.addView(Views.hairline(this, Ink.LINE_SOFT))
        }
    }

    private fun editRule(index: Int?) {
        val list = RouteStore.rules(this)
        val old = if (index != null && index in list.indices) list[index] else null
        RuleDialog(this, old) { r ->
            val cur = RouteStore.rules(this)
            if (index != null && index in cur.indices) cur[index] = r else cur.add(r)
            RouteStore.setRules(this, cur)
            refreshCustom()
            if (RouteStore.mode(this) == RouteStore.CUSTOM) {
                VpnController.restartIfActive(this, "自定义规则已生效，正在重连")
            }
        }.show()
    }

    private fun directDnsLabel(): String {
        val raw = RouteStore.directDns(this)
        if (raw.isBlank()) return "自动"
        val list = DirectDns.parseEntries(raw)
        return when {
            list.isEmpty() -> "自动"
            list.size == 1 -> list[0].removePrefix("https://").take(18)
            else -> "${list[0].removePrefix("https://").take(12)} 等${list.size}项"
        }
    }

    private fun editDirectDns() {
        val dlg = Dialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(this@PrefsActivity, 22f), Ink.dp(this@PrefsActivity, 20f),
                Ink.dp(this@PrefsActivity, 22f), Ink.dp(this@PrefsActivity, 18f)
            )
        }
        col.addView(Views.text(this, "直连 DNS 服务器", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.04f))
        col.addView(Views.space(this, 6f))
        col.addView(Views.text(
            this,
            "用于解析国内域名与节点地址。留空则自动择优选择当前网络可达的国内 DNS；也可填 IPv4（如 119.29.29.29，多个用逗号分隔）或 https:// DoH 地址。",
            Ink.T_AUX, Ink.INK3, Ink.serif
        ).apply { setLineSpacing(Ink.dp(this@PrefsActivity, 2.5f).toFloat(), 1f) })
        col.addView(Views.space(this, 10f))

        val et = EditText(this).apply {
            setText(RouteStore.directDns(this@PrefsActivity))
            hint = "留空自动（如 119.29.29.29, 223.5.5.5）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            setTextColor(Ink.INK)
            typeface = Ink.mono
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            setPadding(
                Ink.dp(this@PrefsActivity, 12f), Ink.dp(this@PrefsActivity, 11f),
                Ink.dp(this@PrefsActivity, 12f), Ink.dp(this@PrefsActivity, 11f)
            )
            background = Ink.roundRect(this@PrefsActivity, Ink.PAPER, 11f, Ink.LINE, 0.9f)
        }
        col.addView(et)
        col.addView(Views.space(this, 10f))

        // 常用国内 DNS 快捷填入胶囊
        val presets = Views.WrapRow(this, Ink.dp(this, 6f), Ink.dp(this, 6f))
        for ((label, value) in listOf(
            "自动" to "",
            "119.29.29.29" to "119.29.29.29",
            "223.5.5.5" to "223.5.5.5",
            "114.114.114.114" to "114.114.114.114"
        )) {
            presets.addView(Views.pill(this, label, Ink.INK2) {
                et.setText(value)
                et.setSelection(et.text.length)
            })
        }
        col.addView(presets)
        col.addView(Views.space(this, 14f))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(Views.text(this, "恢复自动", Ink.T_AUX, Ink.INK3, Ink.serifBold).apply {
            setPadding(0, Ink.dp(this@PrefsActivity, 8f), Ink.dp(this@PrefsActivity, 8f), Ink.dp(this@PrefsActivity, 8f))
            setOnClickListener {
                et.setText("")
            }
        })
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(Views.outlineButton(this, "取消") { dlg.dismiss() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = Ink.dp(this@PrefsActivity, 8f) })
        actions.addView(Views.primaryButton(this, "保 存") {
            val raw = et.text.toString().trim()
            val entries = DirectDns.parseEntries(raw)
            val bad = entries.firstOrNull { !DirectDns.isValidEntry(it) }
            if (bad != null) {
                Toast.makeText(this@PrefsActivity, "地址格式无效：$bad", Toast.LENGTH_SHORT).show()
                return@primaryButton
            }
            val prev = RouteStore.directDns(this@PrefsActivity)
            RouteStore.setDirectDns(this@PrefsActivity, raw)
            val next = RouteStore.directDns(this@PrefsActivity)
            directDnsState.text = directDnsLabel()
            if (prev != next) {
                VpnController.restartIfActive(this@PrefsActivity, "直连 DNS 已生效，正在重连")
                if (!VpnController.isRunning() && !VpnController.connecting) {
                    Toast.makeText(this@PrefsActivity, "已保存", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this@PrefsActivity, "已保存", Toast.LENGTH_SHORT).show()
            }
            dlg.dismiss()
        })
        col.addView(actions)
        Views.prepareDialog(this, dlg, col)
        dlg.show()
    }

    private fun realUrlState(): String =
        if (LatencyPrefs.realUrl(this) == LatencyTester.DEFAULT_REAL_URL) "默认" else "已自定义"

    private fun editRealUrl() {
        val dlg = Dialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(this@PrefsActivity, 22f), Ink.dp(this@PrefsActivity, 20f),
                Ink.dp(this@PrefsActivity, 22f), Ink.dp(this@PrefsActivity, 18f)
            )
        }
        col.addView(Views.text(this, "真连接测速网址", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.04f))
        col.addView(Views.space(this, 6f))
        col.addView(Views.text(
            this, "真连接会经节点请求这个网址，量每条连接的真实延迟；留空 = 默认地址",
            Ink.T_AUX, Ink.INK3, Ink.serif
        ).apply { setLineSpacing(Ink.dp(this@PrefsActivity, 2f).toFloat(), 1f) })
        col.addView(Views.space(this, 12f))
        val et = EditText(this).apply {
            setText(LatencyPrefs.realUrl(this@PrefsActivity))
            hint = "https://…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            setTextColor(Ink.INK)
            typeface = Ink.mono
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            setPadding(
                Ink.dp(this@PrefsActivity, 12f), Ink.dp(this@PrefsActivity, 11f),
                Ink.dp(this@PrefsActivity, 12f), Ink.dp(this@PrefsActivity, 11f)
            )
            background = Ink.roundRect(this@PrefsActivity, Ink.PAPER, 11f, Ink.LINE, 0.9f)
        }
        col.addView(et)
        col.addView(Views.space(this, 14f))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(Views.text(this, "恢复默认", Ink.T_AUX, Ink.INK3, Ink.serifBold).apply {
            setPadding(0, Ink.dp(this@PrefsActivity, 8f), Ink.dp(this@PrefsActivity, 8f), Ink.dp(this@PrefsActivity, 8f))
            setOnClickListener {
                et.setText(LatencyTester.DEFAULT_REAL_URL)
                et.setSelection(et.text.length)
            }
        })
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(Views.outlineButton(this, "取消") { dlg.dismiss() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = Ink.dp(this@PrefsActivity, 8f) })
        actions.addView(Views.primaryButton(this, "保 存") {
            val v = et.text.toString().trim()
            LatencyPrefs.setRealUrl(this@PrefsActivity, v)
            urlState.text = realUrlState()
            Toast.makeText(this@PrefsActivity, "已保存", Toast.LENGTH_SHORT).show()
            dlg.dismiss()
        })
        col.addView(actions)
        Views.prepareDialog(this, dlg, col)
        dlg.show()
    }

    private fun recordHint(): String {
        val (rounds, bytes) = TestRecords.stats(this)
        return if (rounds > 0) "已记录 $rounds 轮 · ${TestRecords.fmtBytes(bytes)}" else ""
    }

    private fun switchRow(
        parent: LinearLayout,
        label: String,
        hint: String,
        get: () -> Boolean,
        set: (Boolean) -> Unit,
        last: Boolean = false,
        keepHintSlot: Boolean = false
    ): TextView? {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ink.dp(this@PrefsActivity, 10f), 0, Ink.dp(this@PrefsActivity, 10f))
        }
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(Views.text(this, label, Ink.T_BASE, Ink.INK, Ink.serif), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        val sw = android.widget.Switch(this).apply {
            isChecked = get()
            setOnCheckedChangeListener { _, v -> set(v) }
            Ink.tintSwitch(this)
        }
        line.addView(sw)
        row.addView(line)
        var hintTv: TextView? = null
        if (hint.isNotBlank() || keepHintSlot) {
            hintTv = Views.text(this, hint, Ink.T_AUX, Ink.INK3, Ink.serif).apply {
                setPadding(0, Ink.dp(this@PrefsActivity, 3f), 0, 0)
                if (hint.isBlank()) visibility = View.GONE
            }
            row.addView(hintTv)
        }
        parent.addView(row)
        if (!last) parent.addView(Views.hairline(this, Ink.LINE_SOFT))
        return hintTv
    }

    private fun field(
        parent: LinearLayout,
        key: String,
        label: String,
        value: String,
        hint: String,
        numeric: Boolean = true,
        last: Boolean = false
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ink.dp(this@PrefsActivity, 9f), 0, Ink.dp(this@PrefsActivity, 9f))
        }
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(Views.text(this, label, Ink.T_BASE, Ink.INK, Ink.serif), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        val et = EditText(this).apply {
            setText(value)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_BASE)
            setTextColor(Ink.SEAL)
            typeface = Ink.monoBold
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(
                Ink.dp(this@PrefsActivity, 10f), Ink.dp(this@PrefsActivity, 5f),
                Ink.dp(this@PrefsActivity, 10f), Ink.dp(this@PrefsActivity, 5f)
            )
            background = Ink.roundRect(this@PrefsActivity, Ink.PAPER, 10f, Ink.LINE, 0.8f)
            inputType = if (numeric) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            else InputType.TYPE_CLASS_TEXT
            if (!numeric) {
                setTextColor(Ink.INK)
                typeface = Ink.mono
                filters = arrayOf(android.text.InputFilter.AllCaps())
            }
        }
        line.addView(et, LinearLayout.LayoutParams(
            Ink.dp(this@PrefsActivity, 98f), ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        row.addView(line)
        row.addView(Views.text(this, hint, Ink.T_AUX, Ink.INK3, Ink.serif), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Ink.dp(this@PrefsActivity, 4f) })
        fields[key] = et
        et.addTextChangedListener(watcher())
        parent.addView(row)
        if (!last) parent.addView(Views.hairline(this, Ink.LINE_SOFT))
    }

    private fun action(
        parent: LinearLayout,
        label: String,
        actionText: String = "导出 ›",
        last: Boolean = false,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                0,
                Ink.dp(this@PrefsActivity, if (last) 14f else 12f),
                0,
                Ink.dp(this@PrefsActivity, if (last) 10f else 12f)
            )
            background = Ink.ripple(Ink.roundRect(this@PrefsActivity, 0x00FFFFFF, 8f))
            setOnClickListener { onClick() }
        }
        row.addView(Views.text(this, label, Ink.T_BASE, Ink.INK, Ink.serif), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        row.addView(Views.text(this, actionText, Ink.T_AUX, Ink.SEAL, Ink.serifBold))
        parent.addView(row)
        if (!last) parent.addView(Views.hairline(this, Ink.LINE_SOFT))
    }

    private fun row(label: String, action: String = "修改 ›"): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ink.dp(this@PrefsActivity, 12f), 0, Ink.dp(this@PrefsActivity, 12f))
            background = Ink.ripple(Ink.roundRect(this@PrefsActivity, 0x00FFFFFF, 8f))
        }
        row.addView(Views.text(this, label, Ink.T_BASE, Ink.INK, Ink.serif).apply {
            maxLines = 1
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val state = Views.text(this, "", Ink.T_AUX, Ink.INK2, Ink.mono).apply {
            maxLines = 1
            setPadding(
                Ink.dp(this@PrefsActivity, 8f), Ink.dp(this@PrefsActivity, 3f),
                Ink.dp(this@PrefsActivity, 8f), Ink.dp(this@PrefsActivity, 3f)
            )
            background = Ink.roundRect(this@PrefsActivity, Ink.PAPER_SUB, 8f)
        }
        row.addView(state)
        if (action.isNotBlank()) {
            row.addView(View(this), LinearLayout.LayoutParams(Ink.dp(this@PrefsActivity, 10f), 1))
            row.addView(Views.text(this, action, Ink.T_AUX, Ink.SEAL, Ink.serifBold).apply {
                maxLines = 1
            })
        }
        return row to state
    }

    private fun num(key: String): String = fields[key]?.text?.toString()?.trim().orEmpty()

    private fun watcher() = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            autosave()
        }
    }

    private fun autosave() {
        val c = cfg
        c.ratio = num("ratio").toDoubleOrNull()?.coerceIn(0.001, 100.0) ?: c.ratio
        c.attempts = num("attempts").toIntOrNull()?.coerceIn(1, 10) ?: c.attempts
        c.timeoutMs = num("timeoutMs").toIntOrNull()?.coerceIn(100, 10000) ?: c.timeoutMs
        c.port = num("port").toIntOrNull()?.coerceIn(1, 65535) ?: c.port
        c.concurrency = num("concurrency").toIntOrNull()?.coerceIn(1, 100) ?: c.concurrency
        c.tlMax = num("tlMax").toIntOrNull()?.coerceIn(1, 9999) ?: c.tlMax
        c.tlrMax = num("tlrMax").toDoubleOrNull()?.coerceIn(0.0, 1.0) ?: c.tlrMax
        c.speedMin = num("speedMin").toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: c.speedMin
        c.speedNormal = num("speedNormal").toIntOrNull()?.coerceIn(1, 100) ?: c.speedNormal
        c.speedQuick = num("speedQuick").toIntOrNull()?.coerceIn(1, 50) ?: c.speedQuick
        c.quickCount = num("quickCount").toIntOrNull()?.coerceIn(1, 100000) ?: c.quickCount
        c.speedSeconds = num("speedSeconds").toIntOrNull()?.coerceIn(1, 30) ?: c.speedSeconds
        c.colo = num("colo").uppercase()
        c.customPool = num("customPool")
        Config.save(this, c)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

/** 添加 / 编辑一条自定义路由规则。 */
class RuleDialog(
    private val act: Activity,
    private val old: RouteRule?,
    private val onSave: (RouteRule) -> Unit
) : Dialog(act) {

    private var outbound = old?.outbound ?: "proxy"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(context, 22f), Ink.dp(context, 20f),
                Ink.dp(context, 22f), Ink.dp(context, 18f)
            )
        }
        col.addView(Views.text(context, if (old == null) "添加规则" else "编辑规则", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.04f))
        col.addView(Views.space(context, 10f))

        col.addView(label("出站"))
        val outRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val btns = HashMap<String, TextView>()
        fun refreshOut() {
            for ((k, v) in btns) {
                val on = k == outbound
                v.setTextColor(if (on) Ink.PAPER_CARD else Ink.INK2)
                v.background = Ink.roundRect(
                    context,
                    if (on) Ink.SEAL else Ink.PAPER,
                    11f,
                    if (on) Ink.SEAL else Ink.LINE,
                    0.9f
                )
            }
        }
        for ((key, label) in listOf("proxy" to "代理", "direct" to "直连", "block" to "阻止")) {
            val b = Views.text(context, label, Ink.T_AUX, Ink.INK2, Ink.serifBold).apply {
                gravity = Gravity.CENTER
                setPadding(Ink.dp(context, 16f), Ink.dp(context, 7f), Ink.dp(context, 16f), Ink.dp(context, 7f))
                setOnClickListener { outbound = key; refreshOut() }
            }
            btns[key] = b
            outRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = Ink.dp(context, 8f) })
        }
        refreshOut()
        col.addView(outRow)

        col.addView(label("域名"))
        val domains = field(old?.domains ?: "", "每行一个，支持 geosite:cn / domain:xx / keyword:xx")
        col.addView(domains)

        col.addView(label("IP"))
        val ips = field(old?.ips ?: "", "每行一个，支持 geoip:cn / 1.2.3.0/24")
        col.addView(ips)

        col.addView(label("端口"))
        val ports = field(old?.ports ?: "", "如 80,443；留空表示不限", numeric = true)
        col.addView(ports)

        col.addView(Views.space(context, 14f))
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(Views.outlineButton(context, "取消") { dismiss() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = Ink.dp(context, 8f) })
        actions.addView(Views.primaryButton(context, "保 存") {
            val d = domains.text.toString().trim()
            val i = ips.text.toString().trim()
            if (d.isBlank() && i.isBlank() && ports.text.isBlank()) {
                Toast.makeText(context, "域名、IP、端口至少填一项", Toast.LENGTH_SHORT).show()
                return@primaryButton
            }
            onSave(RouteRule(outbound, d, i, ports.text.toString().trim()))
            dismiss()
        })
        col.addView(actions)

        Views.prepareDialog(act, this, col)
    }

    private fun label(s: String): TextView =
        Views.text(context, s, Ink.T_AUX, Ink.INK3, Ink.serifBold).apply {
            setPadding(0, Ink.dp(context, 10f), 0, Ink.dp(context, 4f))
        }

    private fun field(value: String, hint: String, numeric: Boolean = false): EditText =
        EditText(context).apply {
            setText(value)
            this.hint = hint
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            setTextColor(Ink.INK)
            setHintTextColor(Ink.INK3)
            typeface = Ink.mono
            inputType = if (numeric) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_CLASS_TEXT
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = if (numeric) 1 else 2
            gravity = Gravity.TOP or Gravity.START
            setPadding(Ink.dp(context, 12f), Ink.dp(context, 9f), Ink.dp(context, 12f), Ink.dp(context, 9f))
            background = Ink.roundRect(context, Ink.PAPER, 10f, Ink.LINE, 0.9f)
        }
}
