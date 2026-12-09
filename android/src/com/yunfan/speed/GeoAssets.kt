package com.yunfan.speed

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * geoip.dat / geosite.dat 资源文件：随包预置一份，装到 filesDir 供 Xray 读取；
 * 资源更新时通过多 CDN / 镜像 / GitHub 容错链高速拉取最新版并原子替换。
 */
object GeoAssets {
    /** 随包内置的精简版（仅 CN + PRIVATE 分流规则），资源更新后会覆盖为完整最新版。 */
    const val BUILT_VERSION = "202612020000"

    private const val PREFS = "geo_assets"
    private const val K_VERSION = "version"

    private const val REPO = "Loyalsoldier/v2ray-rules-dat"
    private const val LATEST_PAGE = "https://github.com/$REPO/releases/latest"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DL = "https://github.com/$REPO/releases/download"

    private val TAG_RE = Regex("/releases/tag/(\\d{8,14})")

    /** 下载实时进度回调负载。 */
    data class Progress(
        val fileIndex: Int,
        val fileCount: Int,
        val fileName: String,
        val fileFrac: Float,
        val doneBytes: Long,
        val totalBytes: Long,
        val kbps: Long,
        val sourceName: String,
        val viaNode: Boolean
    )

    private data class Source(val name: String, val buildUrl: (tag: String, file: String) -> String)

    /**
     * 按国内实测速度与稳定性排序：
     * jsDelivr 的 @release 分支由 Loyalsoldier 官方同步，实测直连 1.6–4.3 MB/s；
     * ghfast.top 与 GitHub 原站兜底（支持直连与经节点）。
     */
    private val SOURCES = listOf(
        Source("jsDelivr-CF") { _, f -> "https://testingcf.jsdelivr.net/gh/$REPO@release/$f" },
        Source("jsDelivr-GCore") { _, f -> "https://gcore.jsdelivr.net/gh/$REPO@release/$f" },
        Source("jsDelivr-Fastly") { _, f -> "https://fastly.jsdelivr.net/gh/$REPO@release/$f" },
        Source("ghfast") { tag, f -> "https://ghfast.top/$DL/$tag/$f" },
        Source("GitHub") { tag, f -> "$DL/$tag/$f" }
    )

    fun geoip(ctx: Context) = File(ctx.filesDir, "geoip.dat")
    fun geosite(ctx: Context) = File(ctx.filesDir, "geosite.dat")

    fun available(ctx: Context): Boolean =
        geoip(ctx).let { it.exists() && it.length() > 10_000 } &&
                geosite(ctx).let { it.exists() && it.length() > 50_000 }

    fun version(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(K_VERSION, BUILT_VERSION) ?: BUILT_VERSION

    /** 首次启动（或升级 APK 后内置资源更新）时把 assets 里的文件铺到 filesDir。 */
    fun ensure(ctx: Context) {
        synchronized(this) {
            val local = version(ctx).toLongOrNull() ?: 0L
            val built = BUILT_VERSION.toLongOrNull() ?: 0L
            if (available(ctx) && local >= built) return
            try {
                copyAsset(ctx, "geoip.dat")
                copyAsset(ctx, "geosite.dat")
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(K_VERSION, BUILT_VERSION).apply()
                RunLog.add("geo 资源已内置到 filesDir · $BUILT_VERSION")
            } catch (e: Exception) {
                RunLog.add("geo 资源释放失败：${e.message}")
            }
        }
    }

    private fun copyAsset(ctx: Context, name: String) {
        val tmp = File(ctx.filesDir, "$name.tmp")
        ctx.assets.open(name).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output) }
        }
        val dst = File(ctx.filesDir, name)
        if (dst.exists()) dst.delete()
        if (!tmp.renameTo(dst)) {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * 查询最新 release tag。
     * 优先读 /releases/latest 的 302 Location（无 GitHub API 每小时 60 次限流），
     * 再兜底 GitHub JSON API；直连优先，若 VPN 已连接则自动回退经节点。
     */
    fun checkLatest(ctx: Context): String? {
        val routes = if (VpnController.isRunning()) booleanArrayOf(false, true) else booleanArrayOf(false)

        // ① 轻量 302 重定向取 tag（免 API 限流）
        val redirectUrls = listOf(LATEST_PAGE, "https://ghfast.top/$LATEST_PAGE")
        for (viaNode in routes) {
            for (u in redirectUrls) {
                // 经节点时直接请求 GitHub，不必再套镜像
                if (viaNode && u != LATEST_PAGE) continue
                try {
                    val conn = LocalProxy.open(ctx, u, viaNode).apply {
                        requestMethod = "HEAD"
                        instanceFollowRedirects = false
                        connectTimeout = 4000
                        readTimeout = 5000
                        setRequestProperty("User-Agent", "YunFan/2.1.1")
                    }
                    val code = conn.responseCode
                    val loc = conn.getHeaderField("Location").orEmpty()
                    conn.disconnect()
                    if (code in 300..399) {
                        TAG_RE.find(loc)?.groupValues?.getOrNull(1)?.let { return it }
                    }
                } catch (_: Exception) {
                }
            }
        }

        // ② 兜底 GitHub Releases JSON API
        val apiUrls = listOf(API, "https://ghfast.top/$API")
        for (viaNode in routes) {
            for (api in apiUrls) {
                if (viaNode && api != API) continue
                try {
                    val conn = LocalProxy.open(ctx, api, viaNode).apply {
                        connectTimeout = 4500
                        readTimeout = 6000
                        setRequestProperty("User-Agent", "YunFan/2.1.1")
                        setRequestProperty("Accept", "application/vnd.github+json")
                    }
                    if (conn.responseCode !in 200..299) {
                        conn.disconnect()
                        continue
                    }
                    val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    conn.disconnect()
                    val tag = JSONObject(text).optString("tag_name")
                    if (tag.isNotBlank()) return tag
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    /** 手动跟随最多 6 跳重定向（正确解析镜像返回的相对 Location 如 /https://...）。 */
    private fun openFollowingRedirects(
        ctx: Context,
        startUrl: String,
        viaNode: Boolean,
        connectMs: Int,
        readMs: Int
    ): HttpURLConnection {
        var cur = startUrl
        repeat(6) {
            val conn = LocalProxy.open(ctx, cur, viaNode).apply {
                instanceFollowRedirects = false
                connectTimeout = connectMs
                readTimeout = readMs
                setRequestProperty("User-Agent", "YunFan/2.1.1")
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("重定向缺少 Location")
                cur = URL(URL(cur), loc).toString()
            } else {
                return conn
            }
        }
        throw IOException("重定向次数过多")
    }

    /**
     * 下载并原子覆盖 geoip.dat 与 geosite.dat，成功后版本号写入 prefs。
     * - 记住首份文件命中的高速源，第二份直接复用，零无效等待；
     * - 低速熔断：6 秒后均速低于 40 KB/s 立即切源，不再傻等 45 秒；
     * - 校验 Content-Length 与最小体积，防止写入截断文件。
     */
    fun download(ctx: Context, tag: String, onProgress: (Progress) -> Unit): Pair<Boolean, String> {
        val targets = listOf(
            Triple("geoip.dat", geoip(ctx), 17_000_000L),
            Triple("geosite.dat", geosite(ctx), 12_000_000L)
        )
        val overallDeadline = System.currentTimeMillis() + 140_000L
        var preferredAttempt: Pair<Source, Boolean>? = null

        for ((i, item) in targets.withIndex()) {
            val (name, dst, estSize) = item
            val tmp = File(ctx.filesDir, "$name.dl")
            var doneOne = false
            var lastErr = ""

            val attempts = LinkedHashSet<Pair<Source, Boolean>>()
            preferredAttempt?.let { attempts.add(it) }
            // 先全部走直连（高速 CDN 优先）
            for (s in SOURCES) attempts.add(s to false)
            // 若 VPN 在运行，再补经节点兜底（GitHub 原站优先，其次 jsDelivr）
            if (VpnController.isRunning()) {
                SOURCES.lastOrNull()?.let { attempts.add(it to true) }
                for (s in SOURCES) attempts.add(s to true)
            }

            for ((src, viaNode) in attempts) {
                if (System.currentTimeMillis() > overallDeadline) {
                    lastErr = "超过总时间预算"
                    break
                }
                if (viaNode && !VpnController.isRunning()) continue

                onProgress(Progress(i, targets.size, name, 0f, 0L, -1L, 0L, src.name, viaNode))
                var conn: HttpURLConnection? = null
                try {
                    val url = src.buildUrl(tag, name)
                    conn = openFollowingRedirects(ctx, url, viaNode, 5500, 10_000)
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        lastErr = "${src.name} HTTP $code"
                        continue
                    }
                    val total = conn.contentLengthLong
                    var done = 0L
                    val t0 = System.currentTimeMillis()
                    var lastEmit = 0L
                    val attemptDeadline = minOf(overallDeadline, t0 + 40_000L)

                    conn.inputStream.use { input ->
                        FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(128 * 1024)
                            while (true) {
                                val now = System.currentTimeMillis()
                                if (now > attemptDeadline) throw IOException("单源超时")
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                done += n
                                val elapsed = (now - t0).coerceAtLeast(1L)
                                val kbps = (done * 1000L / 1024L) / elapsed
                                // 低速熔断：下载满 6 秒后均速 < 40 KB/s 直接切下一个源
                                if (elapsed >= 6_000L && kbps < 40L) {
                                    throw IOException("速度过慢（${kbps} KB/s）")
                                }
                                if (now - lastEmit >= 140L) {
                                    lastEmit = now
                                    val frac = if (total > 0) {
                                        (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                    } else {
                                        (done.toFloat() / estSize.toFloat()).coerceIn(0f, 0.98f)
                                    }
                                    onProgress(Progress(i, targets.size, name, frac, done, total, kbps, src.name, viaNode))
                                }
                            }
                        }
                    }

                    if (tmp.length() < 1_000_000L || (total > 0 && tmp.length() != total)) {
                        tmp.delete()
                        lastErr = "文件不完整"
                        continue
                    }

                    val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    val kbps = (tmp.length() * 1000L / 1024L) / elapsed
                    onProgress(Progress(i, targets.size, name, 1f, tmp.length(), tmp.length(), kbps, src.name, viaNode))
                    RunLog.add(
                        "geo $name 下载完成：${sizeText(tmp)} · ${speedText(kbps)}（${src.name}" +
                                (if (viaNode) "/经节点" else "/直连") + "）"
                    )

                    if (dst.exists()) dst.delete()
                    if (!tmp.renameTo(dst)) {
                        tmp.copyTo(dst, overwrite = true)
                        tmp.delete()
                    }
                    preferredAttempt = src to viaNode
                    doneOne = true
                    break
                } catch (e: Exception) {
                    tmp.delete()
                    lastErr = "${src.name}：${e.message ?: e.javaClass.simpleName}"
                } finally {
                    runCatching { conn?.disconnect() }
                }
            }
            if (!doneOne) return false to "下载 $name 失败（$lastErr）"
        }

        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_VERSION, tag).apply()
        RunLog.add("geo 资源已更新到 $tag")
        return true to "资源文件已更新到 $tag，重连后生效"
    }

    fun sizeText(file: File): String = sizeText(file.length())

    fun sizeText(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun speedText(kbps: Long): String =
        if (kbps >= 1024L) String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
        else "$kbps KB/s"
}
