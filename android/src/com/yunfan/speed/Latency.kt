package com.yunfan.speed

import android.content.Context
import libv2ray.Libv2ray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 节点延迟缓存：两种口径，统一用 ms。
 * - TCP：TCP 握手 3 次取平均
 * - 真连接：真正起一个只含该出站的 Xray 实例，向 generate_204 发一次请求，量端到端耗时
 */
object Latency {
    enum class Kind { TCP, REAL }

    private val data = mapOf(
        Kind.TCP to Collections.synchronizedMap(HashMap<String, Long>()),
        Kind.REAL to Collections.synchronizedMap(HashMap<String, Long>())
    )
    private val testing = Collections.synchronizedSet(HashSet<String>())

    private const val P = "latency_store"

    /** 当前节点列表右侧显示哪一种延迟：点哪个按钮就切到哪个口径。 */
    @Volatile
    var display: Kind = Kind.REAL
        private set

    fun setDisplay(kind: Kind) {
        display = kind
    }

    /** 首次进入时：有真连接数据就显示真连接，否则退回 TCP。 */
    fun autoPick() {
        val real = data[Kind.REAL]?.isEmpty() == false
        val tcp = data[Kind.TCP]?.isEmpty() == false
        display = if (!real && tcp) Kind.TCP else Kind.REAL
    }

    private fun tag(kind: Kind, key: String) = "${kind.name}|$key"

    fun get(kind: Kind, n: Node): Long? = data[kind]?.get(n.key)

    fun isTesting(kind: Kind, n: Node): Boolean = testing.contains(tag(kind, n.key))

    fun put(kind: Kind, n: Node, ms: Long?) {
        if (ms == null || ms <= 0) data[kind]?.remove(n.key) else data[kind]?.put(n.key, ms)
    }

    fun markTesting(kind: Kind, n: Node, on: Boolean) {
        val t = tag(kind, n.key)
        if (on) testing.add(t) else testing.remove(t)
    }

    fun load(ctx: Context) {
        val sp = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
        for (kind in Kind.values()) {
            val raw = sp.getString(kind.name, "") ?: continue
            if (raw.isBlank()) continue
            try {
                val o = JSONObject(raw)
                for (k in o.keys()) {
                    val v = o.optLong(k, 0L)
                    if (v > 0) data[kind]?.put(k, v)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun save(ctx: Context) {
        val sp = ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
        for (kind in Kind.values()) {
            val o = JSONObject()
            val m = data[kind] ?: continue
            synchronized(m) {
                for ((k, v) in m) o.put(k, v)
            }
            sp.putString(kind.name, o.toString())
        }
        sp.apply()
    }
}

object LatencyTester {
    const val DEFAULT_REAL_URL = "https://www.gstatic.com/generate_204"

    /** 对齐 v2rayNG：TCP 单次握手、1 秒超时；真连接先做 1 秒 TCP 预检再起内核。 */
    fun testTcp(ctx: Context, nodes: List<Node>, onEach: (Node) -> Unit, onDone: () -> Unit) {
        run(ctx, nodes, Latency.Kind.TCP, 6, onEach, onDone) { n ->
            Net.tcpPing(n.host, n.port, 1000)?.toLong()
        }
    }

    fun testReal(ctx: Context, nodes: List<Node>, onEach: (Node) -> Unit, onDone: () -> Unit) {
        CoreInit.ensure(ctx)
        val url = LatencyPrefs.realUrl(ctx)
        run(ctx, nodes, Latency.Kind.REAL, 4, onEach, onDone) { n ->
            // 非 hysteria2（UDP）节点先做 1 秒 TCP 预检，握手都不通的就不必起内核了
            if (n.net != "hysteria2" && Net.tcpPing(n.host, n.port, 1000) == null) return@run null
            val node = ProxyStore.applyOverride(ctx, n)
            val cfg = XrayConfig.build(ctx, node)
            try {
                val ms = Libv2ray.measureOutboundDelay(cfg, url)
                if (ms > 0) ms else null
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun run(
        ctx: Context,
        nodes: List<Node>,
        kind: Latency.Kind,
        workers: Int,
        onEach: (Node) -> Unit,
        onDone: () -> Unit,
        measure: (Node) -> Long?
    ) {
        if (nodes.isEmpty()) {
            onDone()
            return
        }
        val pool = Executors.newFixedThreadPool(minOf(workers, nodes.size).coerceAtLeast(1))
        val latch = CountDownLatch(nodes.size)
        for (n in nodes) {
            pool.execute {
                try {
                    val ms = measure(n)
                    Latency.put(kind, n, ms)
                } catch (_: Throwable) {
                    Latency.put(kind, n, null)
                } finally {
                    Latency.markTesting(kind, n, false)
                    onEach(n)
                    latch.countDown()
                }
            }
        }
        Thread {
            latch.await(10, TimeUnit.MINUTES)
            pool.shutdownNow()
            Latency.save(ctx)
            onDone()
        }.start()
    }
}

/** 延迟测试的偏好设置（设置页可改）。 */
object LatencyPrefs {
    private const val P = "latency_prefs"

    /** 真连接测试经节点请求的网址。 */
    fun realUrl(ctx: Context): String =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
            .getString("real_url", LatencyTester.DEFAULT_REAL_URL)
            ?.takeIf { it.isNotBlank() } ?: LatencyTester.DEFAULT_REAL_URL

    fun setRealUrl(ctx: Context, v: String) {
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
            .putString("real_url", v.trim()).apply()
    }
}
