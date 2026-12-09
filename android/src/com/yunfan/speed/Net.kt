package com.yunfan.speed

import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** 纯 Socket 实现的 TCP 延迟与地区码探测，HTTPS 严格走系统 CA 与主机名校验。 */
object Net {
    private const val TRACE_HOST = "speed.cloudflare.com"
    private const val UA = "Mozilla/5.0 (Linux; Android) YF-Speed/2.0"

    fun tcpPing(ip: String, port: Int, timeoutMs: Int): Double? {
        val s = Socket()
        return try {
            val t0 = System.nanoTime()
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            (System.nanoTime() - t0) / 1_000_000.0
        } catch (_: Exception) {
            null
        } finally {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
    }

    /** 多次探测：返回平均延迟与丢包率，全丢返回 (null, 1.0)。 */
    fun measure(ip: String, cfg: Config): Pair<Double?, Double> {
        var ok = 0
        var sum = 0.0
        val times = cfg.attempts.coerceIn(1, 10)
        for (i in 0 until times) {
            val ms = tcpPing(ip, cfg.port, cfg.timeoutMs) ?: continue
            ok++
            sum += ms
        }
        if (ok == 0) return null to 1.0
        return (sum / ok) to (1.0 - ok.toDouble() / times)
    }

    /** 读取 /cdn-cgi/trace 中的 colo，失败返回 N/A。 */
    fun fetchColo(ip: String, timeoutMs: Int = 3000): String {
        try {
            val s = Socket()
            s.connect(InetSocketAddress(ip, 80), timeoutMs)
            s.soTimeout = timeoutMs
            s.getOutputStream().write(
                ("GET /cdn-cgi/trace HTTP/1.1\r\nHost: $TRACE_HOST\r\nUser-Agent: $UA\r\n" +
                        "Accept: */*\r\nConnection: close\r\n\r\n").toByteArray()
            )
            val text = readText(s.getInputStream(), 4096, timeoutMs)
            s.close()
            for (line in text.split('\n')) {
                if (line.startsWith("colo=")) return line.trim().substring(5).ifBlank { "N/A" }
            }
        } catch (_: Exception) {
        }
        // 443 兜底（严格校验系统证书与主机名）
        try {
            val s = sslSocket(ip, 443, timeoutMs)
            s.getOutputStream().write(
                ("GET /cdn-cgi/trace HTTP/1.1\r\nHost: $TRACE_HOST\r\nUser-Agent: $UA\r\n" +
                        "Accept: */*\r\nConnection: close\r\n\r\n").toByteArray()
            )
            val text = readText(s.getInputStream(), 4096, timeoutMs)
            s.close()
            for (line in text.split('\n')) {
                if (line.startsWith("colo=")) return line.trim().substring(5).ifBlank { "N/A" }
            }
        } catch (_: Exception) {
        }
        return "N/A"
    }

    private fun sslSocket(ip: String, port: Int, timeoutMs: Int): SSLSocket {
        val raw = Socket()
        raw.connect(InetSocketAddress(ip, port), timeoutMs)
        raw.soTimeout = timeoutMs
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val s = factory.createSocket(raw, TRACE_HOST, port, true) as SSLSocket
        val params = s.sslParameters
        params.serverNames = listOf(SNIHostName(TRACE_HOST))
        params.endpointIdentificationAlgorithm = "HTTPS"
        s.sslParameters = params
        s.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(TRACE_HOST, s.session)) {
            s.close()
            throw IOException("TLS 主机名校验失败")
        }
        return s
    }

    private fun readText(input: InputStream, max: Int, timeoutMs: Int): String {
        val buf = ByteArray(max)
        var len = 0
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (len < max && System.currentTimeMillis() < deadline) {
                val n = input.read(buf, len, max - len)
                if (n <= 0) break
                len += n
            }
        } catch (_: Exception) {
        }
        return String(buf, 0, len)
    }
}
