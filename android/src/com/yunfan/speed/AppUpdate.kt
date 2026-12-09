package com.yunfan.speed

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 客户端版本检查：
 * - 严格仅在 VPN 已连接时通过本机隔离代理（LocalProxy, viaNode=true）访问 GitHub Releases；
 * - 纳入 7 天（168h）常态化更新周期：既作为「资源更新」的内置步骤执行，也在 VPN 连接且满 7 天时自动静默核验；
 * - 界面仅提示版本信息，不展示仓库链接。
 */
object AppUpdate {

    private const val PREFS = "app_update"
    private const val K_LAST_CHECK = "last_check"
    private const val K_LATEST_VER = "latest_ver"
    private const val K_PROMPTED_VER = "prompted_ver"

    private const val REPO = "thegeminisky/YunFanSpeed"
    private const val LATEST_PAGE = "https://github.com/$REPO/releases/latest"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"

    /** 7 天（168 小时）常态化检查周期，与资源更新保持一致。 */
    private const val CHECK_INTERVAL = ProxyStore.NOTICE_INTERVAL

    /** 失败后的最小重试退避（10 分钟），避免网络波动时反复发请求。 */
    private const val RETRY_COOLDOWN = 10L * 60 * 1000

    private val TAG_RE = Regex("/releases/tag/v?(\\d+(?:\\.\\d+)*)", RegexOption.IGNORE_CASE)
    private val VER_RE = Regex("(\\d+(?:\\.\\d+)*)")

    private val inFlight = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var lastAttemptAt = 0L

    data class Result(
        val ok: Boolean,
        val current: String,
        val latest: String = "",
        val hasUpdate: Boolean = false,
        val needVpn: Boolean = false,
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
     * 严格经当前 VPN 节点检查 GitHub 最新 Release 版本号。
     * 未连接 VPN 时直接返回 needVpn=true，绝不回退明文直连。
     */
    fun checkViaVpn(ctx: Context): Result {
        val app = ctx.applicationContext
        val cur = normalizeVersion(currentVersion(app)).ifBlank { "0.0.0" }
        if (!VpnController.isRunning() || !LocalProxy.isReady(app)) {
            return Result(ok = false, current = cur, needVpn = true, message = "需开启连接后检查")
        }

        var latest = ""
        var lastErr = "网络不可达"

        // ① 优先 HEAD /releases/latest 读取 302 Location（无 GitHub API 速率限制）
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
                TAG_RE.find(loc)?.groupValues?.getOrNull(1)?.let { latest = normalizeVersion(it) }
            } else {
                lastErr = "HTTP $code"
            }
        } catch (e: Exception) {
            lastErr = e.message?.take(48) ?: e.javaClass.simpleName
        }

        // ② 兜底 GitHub Releases JSON API
        if (latest.isBlank() && VpnController.isRunning()) {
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
                    val tag = JSONObject(body).optString("tag_name")
                    latest = normalizeVersion(tag)
                    if (latest.isBlank()) lastErr = "未解析到版本号"
                } else {
                    conn.disconnect()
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
            .apply()

        RunLog.add(
            if (hasUpdate) "客户端版本检查：发现新版本 v$latest（当前 v$cur）"
            else "客户端版本检查：已是最新 v$cur"
        )
        val msg = if (hasUpdate) "发现新版本 v$latest（当前 v$cur）" else "已是最新 v$cur"
        return Result(ok = true, current = cur, latest = latest, hasUpdate = hasUpdate, message = msg)
    }

    /**
     * 7 天常态化自动检查入口：仅在 VPN 已连接、未处于手动更新流程且满 7 天时静默触发一次。
     * 若发现新版本，在主页面弹出简洁升级提醒（不展示仓库链接）。
     */
    fun maybeAutoCheck(act: Activity) {
        val app = act.applicationContext
        if (!VpnController.isRunning() || !LocalProxy.isReady(app)) return
        if (UpdateFlow.isRunning()) return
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

    /** 简洁版本更新提示弹窗：仅展示版本号与升级说明，不展示仓库链接。 */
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
            "当前版本 v$current，已发布新版本 v$latest。\n\n获取新版安装包覆盖安装即可升级，订阅与节点配置将自动保留。",
            Ink.T_AUX, Ink.INK2, Ink.serif
        ).apply {
            setLineSpacing(Ink.dp(act, 3.5f).toFloat(), 1f)
        })
        col.addView(Views.space(act, 16f))
        val actions = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(Views.primaryButton(act, "知 道 了") { dlg.dismiss() })
        col.addView(actions)
        Views.prepareDialog(act, dlg, col)
        runCatching { dlg.show() }
    }
}
