package com.yunfan.speed

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 客户端自动化版本检查与安全升级闭环：
 * - 版本核验与安装包下载均严格经本机隔离代理（LocalProxy, viaNode=true）走 VPN 节点，绝不明文直连暴露；
 * - 纳入 7 天（168h）常态化更新周期：既作为「资源更新」第 4 步执行，也在 VPN 连接且满 7 天时自动静默核验；
 * - 下载后强制校验体积、APK 头、SHA-256（若 Release 附带）及同源签名证书一致，随后通过私有缓存 ContentProvider 调起系统安装器覆盖升级；
 * - 全流程不向界面展示仓库链接。
 */
object AppUpdate {

    private const val PREFS = "app_update"
    private const val K_LAST_CHECK = "last_check"
    private const val K_LATEST_VER = "latest_ver"
    private const val K_LATEST_URL = "latest_url"
    private const val K_LATEST_SIZE = "latest_size"
    private const val K_LATEST_SHA256 = "latest_sha256"
    private const val K_PROMPTED_VER = "prompted_ver"

    private const val REPO = "thegeminisky/YunFanSpeed"
    private const val LATEST_PAGE = "https://github.com/$REPO/releases/latest"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DL_BASE = "https://github.com/$REPO/releases/download"

    /** 7 天（168 小时）常态化检查周期，与资源更新保持一致。 */
    private const val CHECK_INTERVAL = ProxyStore.NOTICE_INTERVAL

    /** 失败后的最小重试退避（10 分钟），避免网络波动时反复发请求。 */
    private const val RETRY_COOLDOWN = 10L * 60 * 1000

    private val TAG_RE = Regex("/releases/tag/([^/?#\\s]+)", RegexOption.IGNORE_CASE)
    private val VER_RE = Regex("(\\d+(?:\\.\\d+)*)")
    private val SHA256_RE = Regex("SHA-256[：:\\s`]*([0-9a-fA-F]{64})")

    private val inFlight = AtomicBoolean(false)
    private val downloading = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var lastAttemptAt = 0L

    data class Result(
        val ok: Boolean,
        val current: String,
        val latest: String = "",
        val hasUpdate: Boolean = false,
        val needVpn: Boolean = false,
        val downloadUrl: String = "",
        val assetSize: Long = -1L,
        val sha256: String = "",
        val message: String = ""
    )

    fun currentVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName?.trim().orEmpty()
    } catch (_: Exception) {
        ""
    }.ifBlank { "0.0.0" }

    fun lastCheckTime(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(K_LAST_CHECK, 0L)

    fun savedLatest(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_LATEST_VER, "") ?: ""

    fun isCheckDue(ctx: Context): Boolean =
        System.currentTimeMillis() - lastCheckTime(ctx) >= CHECK_INTERVAL

    /** 手动触发更新检查时重置 7 天自动检查倒计时。 */
    fun resetCheckTimer(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(K_LAST_CHECK, System.currentTimeMillis())
            .apply()
    }

    /** 升级完成后自动清理旧的缓存 update.apk。 */
    fun cleanupStaleApk(ctx: Context) {
        val f = CaptureProvider.updateFile(ctx)
        if (!f.exists()) return
        val cur = normalizeVersion(currentVersion(ctx))
        val saved = normalizeVersion(savedLatest(ctx))
        if (saved.isBlank() || compareVersions(cur, saved) >= 0) {
            CaptureProvider.cleanupUpdate(ctx)
        }
    }

    /** 规范化版本号（剥离前导 v/V 及后缀，保留点分数字核心）。 */
    fun normalizeVersion(raw: String): String {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        return VER_RE.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
    }

    /** 语义化版本比较：a > b 返回正数，相等返回 0，a < b 返回负数。 */
    fun compareVersions(a: String, b: String): Int {
        val pa = normalizeVersion(a).split('.').mapNotNull { it.toIntOrNull() }
        val pb = normalizeVersion(b).split('.').mapNotNull { it.toIntOrNull() }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    /**
     * 严格经当前 VPN 节点检查 GitHub 最新 Release 版本与 APK 下载元数据。
     * 未连接 VPN 时直接返回 needVpn=true，绝不回退明文直连。
     */
    fun checkViaVpn(ctx: Context): Result {
        val app = ctx.applicationContext
        val cur = normalizeVersion(currentVersion(app)).ifBlank { "0.0.0" }
        if (!VpnController.isRunning() || !LocalProxy.isReady(app)) {
            return Result(ok = false, current = cur, needVpn = true, message = "需开启连接后检查")
        }

        var latest = ""
        var dlUrl = ""
        var assetSize = -1L
        var sha256 = ""
        var lastErr = "网络不可达"

        // ① 优先读取 Releases JSON API（直接拿到 tag、精确 APK 资产地址、体积与 SHA-256 校验值）
        try {
            val conn = LocalProxy.open(app, API, viaNode = true).apply {
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "YunFan/$cur")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                conn.disconnect()
                val obj = JSONObject(body)
                val rawTag = obj.optString("tag_name").trim()
                latest = normalizeVersion(rawTag)
                val notes = obj.optString("body")
                sha256 = SHA256_RE.find(notes)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
                val assets = obj.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        val url = a.optString("browser_download_url")
                        if (name.endsWith(".apk", true) && url.startsWith("https://", true)) {
                            dlUrl = url
                            assetSize = a.optLong("size", -1L)
                            break
                        }
                    }
                }
                if (dlUrl.isBlank() && rawTag.isNotBlank() && latest.isNotBlank()) {
                    dlUrl = "$DL_BASE/$rawTag/YunFanSpeed-$latest.apk"
                }
                if (latest.isBlank()) lastErr = "未解析到版本号"
            } else {
                conn.disconnect()
                lastErr = "HTTP $code"
            }
        } catch (e: Exception) {
            lastErr = e.message?.take(48) ?: e.javaClass.simpleName
        }

        // ② 兜底 HEAD /releases/latest 读取 302 Location（规避共享出口 IP 的 GitHub API 60次/时限流）
        if (latest.isBlank() && VpnController.isRunning()) {
            try {
                val conn = LocalProxy.open(app, LATEST_PAGE, viaNode = true).apply {
                    requestMethod = "HEAD"
                    instanceFollowRedirects = false
                    connectTimeout = 6_000
                    readTimeout = 8_000
                    setRequestProperty("User-Agent", "YunFan/$cur")
                }
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (code in 300..399) {
                    val rawTag = TAG_RE.find(loc)?.groupValues?.getOrNull(1).orEmpty()
                    val v = normalizeVersion(rawTag)
                    if (v.isNotBlank()) {
                        latest = v
                        dlUrl = "$DL_BASE/$rawTag/YunFanSpeed-$v.apk"
                    }
                } else {
                    lastErr = "HTTP $code"
                }
            } catch (e: Exception) {
                lastErr = e.message?.take(48) ?: e.javaClass.simpleName
            }
        }

        if (latest.isBlank()) {
            RunLog.add("客户端版本检查失败：$lastErr")
            return Result(ok = false, current = cur, message = "检查失败（$lastErr）")
        }

        val hasUpdate = compareVersions(latest, cur) > 0
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit()
            .putLong(K_LAST_CHECK, System.currentTimeMillis())
            .putString(K_LATEST_VER, latest)
            .putString(K_LATEST_URL, dlUrl)
            .putLong(K_LATEST_SIZE, assetSize)
            .putString(K_LATEST_SHA256, sha256)
            .apply()

        if (!hasUpdate) CaptureProvider.cleanupUpdate(app)

        RunLog.add(
            if (hasUpdate) "客户端版本检查：发现新版本 v$latest（当前 v$cur）"
            else "客户端版本检查：已是最新 v$cur"
        )
        val msg = if (hasUpdate) "发现新版本 v$latest（当前 v$cur）" else "已是最新 v$cur"
        return Result(
            ok = true,
            current = cur,
            latest = latest,
            hasUpdate = hasUpdate,
            downloadUrl = dlUrl,
            assetSize = assetSize,
            sha256 = sha256,
            message = msg
        )
    }

    /**
     * 7 天常态化自动检查入口：仅在 VPN 已连接、未处于手动更新流程且满 7 天时静默触发一次。
     * 若发现新版本，在主页面弹出简洁升级弹窗（支持一键经 VPN 下载并安装，不展示仓库链接）。
     */
    fun maybeAutoCheck(act: Activity) {
        val app = act.applicationContext
        if (!VpnController.isRunning() || !LocalProxy.isReady(app)) return
        if (UpdateFlow.isRunning() || downloading.get()) return
        if (!isCheckDue(app)) return
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < RETRY_COOLDOWN) return
        if (!inFlight.compareAndSet(false, true)) return
        lastAttemptAt = now

        Thread {
            try {
                val res = checkViaVpn(app)
                if (res.ok && res.hasUpdate) {
                    val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val prompted = p.getString(K_PROMPTED_VER, "") ?: ""
                    if (prompted != res.latest) {
                        p.edit().putString(K_PROMPTED_VER, res.latest).apply()
                        main.post {
                            if (!act.isFinishing && !act.isDestroyed) {
                                showNewVersionDialog(act, res.current, res.latest)
                            }
                        }
                    }
                }
            } finally {
                inFlight.set(false)
            }
        }.start()
    }

    /** 发现新版本弹窗：不展示仓库链接，点「立即更新」经 VPN 下载并拉起系统安装器。 */
    fun showNewVersionDialog(act: Activity, current: String, latest: String) {
        if (act.isFinishing || act.isDestroyed) return
        val dlg = Dialog(act)
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(act, 22f), Ink.dp(act, 20f),
                Ink.dp(act, 22f), Ink.dp(act, 18f)
            )
        }
        col.addView(Views.text(act, "发现客户端新版本", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.04f))
        col.addView(Views.space(act, 8f))
        col.addView(Views.text(
            act,
            "当前版本 v$current，已发布新版本 v$latest。\n\n将经安全代理通道自动下载安装包并校验签名，覆盖升级后订阅、节点与分应用设置全部保留。",
            Ink.T_AUX, Ink.INK2, Ink.serif
        ).apply {
            setLineSpacing(Ink.dp(act, 3.5f).toFloat(), 1f)
        })
        col.addView(Views.space(act, 16f))
        val actions = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(Views.outlineButton(act, "稍后再说") { dlg.dismiss() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = Ink.dp(act, 8f) })
        actions.addView(Views.primaryButton(act, "立即更新") {
            dlg.dismiss()
            startDownloadAndInstall(act, latest)
        })
        col.addView(actions)
        Views.prepareDialog(act, dlg, col)
        runCatching { dlg.show() }
    }

    /** 完整应用内升级链路：严格经 VPN 下载 APK → 校验体积/SHA-256/签名 → 拉起系统安装器。 */
    fun startDownloadAndInstall(act: Activity, targetVer: String) {
        if (act.isFinishing || act.isDestroyed) return
        if (!downloading.compareAndSet(false, true)) {
            Toast.makeText(act, "正在下载更新中…", Toast.LENGTH_SHORT).show()
            return
        }
        val app = act.applicationContext
        val cancelled = AtomicBoolean(false)

        val dlg = Dialog(act)
        lateinit var statusBadge: TextView
        lateinit var pctText: TextView
        lateinit var bar: Views.LineBar
        lateinit var detailText: TextView
        lateinit var footer: LinearLayout

        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ink.dp(act, 20f), Ink.dp(act, 20f), Ink.dp(act, 20f), Ink.dp(act, 18f))
        }
        val head = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBox = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleBox.addView(View(act).apply { background = Ink.roundRect(act, Ink.SEAL, 2f) },
            LinearLayout.LayoutParams(Ink.dp(act, 4f), Ink.dp(act, 20f)).apply { rightMargin = Ink.dp(act, 10f) })
        titleBox.addView(Views.text(act, "下载更新 v$targetVer", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.04f))
        head.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        pctText = Views.text(act, "0%", Ink.T_AUX, Ink.SEAL, Ink.monoBold).apply {
            setPadding(Ink.dp(act, 9f), Ink.dp(act, 3f), Ink.dp(act, 9f), Ink.dp(act, 3f))
            background = Ink.roundRect(act, Ink.SEAL_SOFT, 10f)
        }
        head.addView(pctText)
        col.addView(head)

        col.addView(Views.space(act, 10f))
        statusBadge = Views.text(act, "准备通过节点下载…", Ink.T_AUX, Ink.INK2, Ink.serif).apply {
            setPadding(Ink.dp(act, 10f), Ink.dp(act, 5f), Ink.dp(act, 10f), Ink.dp(act, 5f))
            background = Ink.roundRect(act, Ink.PAPER_SUB, 8f)
        }
        col.addView(statusBadge, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        col.addView(Views.space(act, 14f))
        bar = Views.LineBar(act)
        col.addView(bar)
        col.addView(Views.space(act, 8f))
        detailText = Views.text(act, "正在连接安全通道…", Ink.T_AUX, Ink.INK3, Ink.mono).apply {
            maxLines = 2
        }
        col.addView(detailText)

        col.addView(Views.space(act, 16f))
        footer = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        footer.addView(Views.outlineButton(act, "取 消", Ink.SEAL, 0x55B0372B) {
            cancelled.set(true)
            dlg.dismiss()
        })
        col.addView(footer)

        Views.prepareDialog(act, dlg, col, widthFraction = 0.90f)
        dlg.setCanceledOnTouchOutside(false)
        dlg.setOnCancelListener { cancelled.set(true) }
        runCatching { dlg.show() }

        fun uiUpdate(badge: String, badgeColor: Int, frac: Float, detail: String) {
            main.post {
                if (act.isFinishing || act.isDestroyed || !dlg.isShowing) return@post
                statusBadge.text = badge
                statusBadge.setTextColor(badgeColor)
                val p = (frac.coerceIn(0f, 1f) * 100f).toInt()
                pctText.text = "$p%"
                bar.value = frac.coerceIn(0f, 1f)
                detailText.text = detail
            }
        }

        fun showResultButtons(readyToInstall: Boolean, msg: String) {
            main.post {
                if (act.isFinishing || act.isDestroyed || !dlg.isShowing) return@post
                footer.removeAllViews()
                if (readyToInstall) {
                    pctText.text = "100%"
                    pctText.setTextColor(Ink.JADE)
                    pctText.background = Ink.roundRect(act, Ink.JADE_SOFT, 10f)
                    statusBadge.text = "安装包校验通过（签名与完整性一致）"
                    statusBadge.setTextColor(Ink.JADE)
                    bar.value = 1f
                    detailText.text = msg

                    footer.addView(Views.outlineButton(act, "关 闭") { dlg.dismiss() },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { rightMargin = Ink.dp(act, 10f) })
                    footer.addView(Views.primaryButton(
                        act, "立即安装", startColor = Ink.JADE_LIGHT, endColor = Ink.JADE
                    ) {
                        requestOrLaunchInstaller(act) { needPerm ->
                            if (needPerm) {
                                detailText.text = "请开启「允许来自此来源的应用」，授权后返回再点「立即安装」"
                            }
                        }
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                    // 自动触发系统安装器（若首次未授未知来源权限则自动跳系统授权页）
                    requestOrLaunchInstaller(act) { needPerm ->
                        if (needPerm) {
                            detailText.text = "请开启「允许来自此来源的应用」，授权后返回再点「立即安装」"
                        }
                    }
                } else {
                    statusBadge.text = "下载未完成"
                    statusBadge.setTextColor(Ink.SEAL)
                    detailText.text = msg
                    footer.addView(Views.outlineButton(act, "关 闭") { dlg.dismiss() },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { rightMargin = Ink.dp(act, 10f) })
                    footer.addView(Views.primaryButton(act, "重 试") {
                        dlg.dismiss()
                        startDownloadAndInstall(act, targetVer)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
            }
        }

        Thread {
            var startedVpnHere = false
            val dlTmp = File(app.cacheDir, "update.apk.dl")
            try {
                // ① 确保 VPN 已连接（未连则按需借用节点，绝不走直连）
                if (!VpnController.isRunning()) {
                    if (ProxyStore.nodes(app).isEmpty()) {
                        throw IOException("尚未配置节点，无法经安全通道下载")
                    }
                    if (VpnService.prepare(app) != null) {
                        throw IOException("请先在首页开启连接后再点击更新")
                    }
                    uiUpdate("连接：正在按需连接节点…", Ink.SEAL, 0.02f, "等待安全代理就绪…")
                    VpnController.start(app)
                    val end = System.currentTimeMillis() + 10_000L
                    while (System.currentTimeMillis() < end && !cancelled.get()) {
                        if (VpnController.isRunning() && LocalProxy.isReady(app)) break
                        Thread.sleep(250)
                    }
                    if (!VpnController.isRunning() || !LocalProxy.isReady(app)) {
                        runCatching { VpnController.stop(app) }
                        throw IOException("节点连接超时，请先在首页手动连接后再试")
                    }
                    startedVpnHere = true
                }
                if (cancelled.get()) return@Thread

                // ② 获取精确下载地址与校验元数据
                uiUpdate("连接：复用安全节点通道", Ink.JADE, 0.04f, "正在解析安装包信息…")
                val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                var url = sp.getString(K_LATEST_URL, "").orEmpty()
                var expectedSize = sp.getLong(K_LATEST_SIZE, -1L)
                var expectedSha = sp.getString(K_LATEST_SHA256, "").orEmpty()
                val savedVer = sp.getString(K_LATEST_VER, "").orEmpty()
                if (url.isBlank() || normalizeVersion(savedVer) != normalizeVersion(targetVer)) {
                    val fresh = checkViaVpn(app)
                    if (!fresh.ok || fresh.downloadUrl.isBlank()) {
                        throw IOException(fresh.message.ifBlank { "未能获取安装包地址" })
                    }
                    url = fresh.downloadUrl
                    expectedSize = fresh.assetSize
                    expectedSha = fresh.sha256
                }
                if (!url.startsWith("https://", true)) {
                    throw IOException("仅允许通过 HTTPS 下载更新包")
                }

                // ③ 严格经 LocalProxy(viaNode=true) 跟随重定向并流式下载
                dlTmp.parentFile?.mkdirs()
                if (dlTmp.exists()) dlTmp.delete()

                val conn = openFollowingRedirectsViaVpn(app, url, currentVersion(app))
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) throw IOException("下载失败（HTTP $code）")
                    val contentLen = conn.contentLengthLong
                    val total = if (contentLen > 0) contentLen else expectedSize
                    val digest = MessageDigest.getInstance("SHA-256")
                    var done = 0L
                    val t0 = System.currentTimeMillis()
                    var lastEmit = 0L

                    conn.inputStream.use { input ->
                        FileOutputStream(dlTmp).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelled.get()) throw IOException("已取消下载")
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 120L) {
                                    lastEmit = now
                                    val elapsed = (now - t0).coerceAtLeast(1L)
                                    val kbps = (done * 1000L / 1024L) / elapsed
                                    val frac = if (total > 0) {
                                        0.05f + 0.90f * (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                    } else {
                                        0.05f + 0.85f * (done.toFloat() / 13_000_000f).coerceIn(0f, 0.95f)
                                    }
                                    val sizeStr = if (total > 0) {
                                        "${GeoAssets.sizeText(done)} / ${GeoAssets.sizeText(total)}"
                                    } else {
                                        GeoAssets.sizeText(done)
                                    }
                                    uiUpdate(
                                        "正在经安全节点下载…", Ink.JADE, frac,
                                        "$sizeStr · ${GeoAssets.speedText(kbps)}"
                                    )
                                }
                            }
                        }
                    }

                    // ④ 完整性与同源签名证书校验
                    uiUpdate("正在校验完整性与签名证书…", Ink.SEAL, 0.97f, "校验 SHA-256 与同源签名…")
                    if (dlTmp.length() < 1_000_000L || (total > 0 && dlTmp.length() != total)) {
                        throw IOException("安装包不完整（${dlTmp.length()} 字节）")
                    }
                    val magic = ByteArray(4)
                    dlTmp.inputStream().use { it.read(magic) }
                    if (magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte() ||
                        magic[2] != 3.toByte() || magic[3] != 4.toByte()
                    ) {
                        throw IOException("安装包格式异常")
                    }
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                    if (expectedSha.length == 64 && !actualSha.equals(expectedSha, true)) {
                        throw IOException("SHA-256 校验不匹配，已中止安装")
                    }
                    if (!verifySameSignature(app, dlTmp)) {
                        throw IOException("安装包签名证书与当前应用不一致，已拒绝安装")
                    }

                    val target = CaptureProvider.updateFile(app)
                    if (target.exists()) target.delete()
                    if (!dlTmp.renameTo(target)) {
                        dlTmp.copyTo(target, overwrite = true)
                        dlTmp.delete()
                    }
                    RunLog.add("客户端更新包下载并验签完成：v$targetVer（${GeoAssets.sizeText(target)}）")
                    showResultButtons(true, "已就绪（${GeoAssets.sizeText(target)}），正在调起系统安装器…")
                } finally {
                    runCatching { conn.disconnect() }
                }
            } catch (t: Throwable) {
                runCatching { dlTmp.delete() }
                if (!cancelled.get()) {
                    val err = t.message ?: t.javaClass.simpleName
                    RunLog.add("客户端更新下载失败：$err")
                    showResultButtons(false, err)
                }
            } finally {
                if (startedVpnHere) {
                    runCatching { VpnController.stop(app) }
                }
                downloading.set(false)
            }
        }.start()
    }

    private fun openFollowingRedirectsViaVpn(ctx: Context, startUrl: String, ver: String): HttpURLConnection {
        var cur = startUrl
        repeat(6) {
            if (!cur.startsWith("https://", true)) throw IOException("拒绝非 HTTPS 重定向")
            if (!VpnController.isRunning() || !LocalProxy.isReady(ctx)) {
                throw IOException("安全代理已断开")
            }
            val conn = LocalProxy.open(ctx, cur, viaNode = true).apply {
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "YunFan/$ver")
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("重定向缺少目标地址")
                cur = URL(URL(cur), loc).toString()
            } else {
                return conn
            }
        }
        throw IOException("重定向次数过多")
    }

    /** 校验下载的 APK 包名和签名证书 SHA-256 与当前已安装应用完全一致。 */
    @Suppress("DEPRECATION")
    private fun verifySameSignature(ctx: Context, apkFile: File): Boolean {
        return try {
            val pm = ctx.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val curInfo = pm.getPackageInfo(ctx.packageName, flags)
            val newInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
            if (newInfo.packageName != ctx.packageName) return false

            fun extractDigests(info: android.content.pm.PackageInfo): Set<String> {
                val sigs = if (Build.VERSION.SDK_INT >= 28) {
                    info.signingInfo?.apkContentsSigners
                } else {
                    info.signatures
                } ?: return emptySet()
                val md = MessageDigest.getInstance("SHA-256")
                return sigs.map { s ->
                    md.reset()
                    md.digest(s.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                }.toSet()
            }

            val curDigests = extractDigests(curInfo)
            val newDigests = extractDigests(newInfo)
            curDigests.isNotEmpty() && curDigests == newDigests
        } catch (_: Throwable) {
            false
        }
    }

    private fun requestOrLaunchInstaller(act: Activity, onPermState: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            onPermState(true)
            Toast.makeText(act, "请先允许「云帆」安装更新包", Toast.LENGTH_LONG).show()
            runCatching {
                val i = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${act.packageName}")
                )
                act.startActivity(i)
            }
            return
        }
        onPermState(false)
        try {
            val uri = CaptureProvider.updateUri()
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            act.startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(act, "无法拉起系统安装器：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }
}
