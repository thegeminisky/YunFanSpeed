package com.yunfan.speed

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 调度层：固定并发扫描、补全地区码、顺序测速。 */
class Engine(private val cfg: Config) {
    val stop = AtomicBoolean(false)

    fun scan(ips: List<String>, onTick: (done: Int, total: Int, alive: Int) -> Unit): List<Rec> {
        if (ips.isEmpty()) return emptyList()
        val threads = cfg.effectiveConcurrency
        val pool = Executors.newFixedThreadPool(threads)
        val out: MutableList<Rec> = Collections.synchronizedList(ArrayList())
        val done = AtomicInteger(0)
        val alive = AtomicInteger(0)
        val latch = CountDownLatch(ips.size)
        for (ip in ips) {
            pool.execute {
                try {
                    if (!stop.get()) {
                        val (ms, loss) = Net.measure(ip, cfg)
                        if (ms != null && ms <= cfg.tlMax && loss <= cfg.tlrMax) {
                            out.add(Rec(ip = ip, latency = round2(ms), loss = round2(loss)))
                            alive.incrementAndGet()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    val d = done.incrementAndGet()
                    onTick(d, ips.size, alive.get())
                    latch.countDown()
                }
            }
        }
        latch.await(60, TimeUnit.MINUTES)
        pool.shutdownNow()
        return out.toList()
    }

    fun fillColo(recs: List<Rec>, onTick: (done: Int) -> Unit) {
        if (recs.isEmpty()) return
        val pool = Executors.newFixedThreadPool(minOf(32, recs.size).coerceAtLeast(1))
        val done = AtomicInteger(0)
        val latch = CountDownLatch(recs.size)
        for (r in recs) {
            pool.execute {
                try {
                    if (!stop.get()) r.colo = Net.fetchColo(r.ip, 1500)
                } catch (_: Throwable) {
                } finally {
                    onTick(done.incrementAndGet())
                    latch.countDown()
                }
            }
        }
        latch.await(10, TimeUnit.MINUTES)
        pool.shutdownNow()
    }

    companion object {
        fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

        fun estimateSeconds(cfg: Config, count: Int): Int {
            // 实测口径：约一半 IP 会一直等到超时，单次探测平均耗时≈0.95×超时
            val per = (cfg.timeoutMs / 1000.0) * 0.95
            val scan = count * cfg.attempts * per / cfg.effectiveConcurrency
            // 地区码补全：约一半存活，32 线程、每个约 0.55 秒
            val colo = (count * 0.5) * 0.55 / 32
            return (scan + colo).toInt().coerceAtLeast(1)
        }

        fun fmtDuration(sec: Long): String {
            val m = sec / 60
            val s = sec % 60
            return if (m > 0) "${m} 分 ${s} 秒" else "${s} 秒"
        }

        fun pickBest(recs: List<Rec>): Rec? {
            if (recs.isEmpty()) return null
            val withSpeed = recs.filter { it.speed > 0 }
            return if (withSpeed.isNotEmpty()) withSpeed.maxWithOrNull(
                compareBy<Rec> { it.speed }.thenByDescending { it.latency })
            else recs.minByOrNull { it.latency }
        }
    }
}
