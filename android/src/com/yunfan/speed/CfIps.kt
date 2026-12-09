package com.yunfan.speed

import android.content.Context
import java.io.File
import java.net.InetAddress

/**
 * Cloudflare 官方 IPv4 段：默认内置，资源更新时可从 cloudflare.com/ips-v4 刷新一份存到 filesDir。
 * 测速页优先用刷新过的列表，失败回退内置。
 */
object CfIps {
    private const val URL = "https://www.cloudflare.com/ips-v4"
    private const val PREFS = "cf_ips"

    fun file(ctx: Context) = File(ctx.filesDir, "cf_ips.txt")

    fun info(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val n = p.getInt("count", 0)
        val date = p.getString("date", "") ?: ""
        return if (n > 0) "$n 段 · $date" else "内置默认"
    }

    /** 拉取并校验后落盘；返回 (是否成功, 提示)。直连优先，失败再走节点。 */
    fun fetch(ctx: Context): Pair<Boolean, String> {
        var lastErr = ""
        for (viaNode in booleanArrayOf(false, true)) {
            if (viaNode && !VpnController.isRunning()) break
            val r = fetchOnce(ctx, viaNode)
            if (r.first) return r
            lastErr = r.second
        }
        return false to lastErr.ifBlank { "拉取失败" }
    }

    private fun fetchOnce(ctx: Context, viaNode: Boolean): Pair<Boolean, String> {
        return try {
            val conn = LocalProxy.open(ctx, URL, viaNode).apply {
                connectTimeout = 5000
                readTimeout = 8000
                setRequestProperty("User-Agent", "YunFan/2.1.2")
            }
            if (conn.responseCode !in 200..299) return false to "HTTP ${conn.responseCode}"
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val lines = text.split('\n', '\r')
                .map { it.trim() }
                .filter {
                    Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}/\\d{1,2}$").matches(it)
                }
            if (lines.size < 5) return false to "返回内容异常（只有 ${lines.size} 段）"
            file(ctx).writeText(lines.joinToString("\n"))
            val pool = Pool.parse(lines.joinToString("\n"))
            val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .format(java.util.Date())
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("count", lines.size)
                .putString("date", date)
                .apply()
            RunLog.add("CF IP 段已更新：${lines.size} 段 / ${pool.total} 个 IP")
            true to "已更新 ${lines.size} 段 / ${pool.total} 个 IP"
        } catch (e: Exception) {
            false to "拉取失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** 简单可达性预检（用于更新流程判断网络是否可用）。 */
    fun reachable(host: String = "1.1.1.1", port: Int = 443, timeout: Int = 3000): Boolean = try {
        Net.tcpPing(host, port, timeout) != null
    } catch (_: Exception) {
        false
    }

    fun resolve(host: String): InetAddress? = try {
        InetAddress.getByName(host)
    } catch (_: Exception) {
        null
    }
}
