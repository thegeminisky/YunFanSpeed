package com.yunfan.speed

import java.util.Random

/** Cloudflare 官方 IPv4 段（与 ip.txt 一致），以及自定义段解析。 */
class Pool private constructor(private val segs: List<LongArray>) {
    val total: Int = segs.sumOf { it[1].toInt() }

    companion object {
        private val DEFAULT = listOf(
            "173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22",
            "141.101.64.0/18", "108.162.192.0/18", "190.93.240.0/20", "188.114.96.0/20",
            "197.234.240.0/22", "198.41.128.0/17", "162.158.0.0/15", "104.16.0.0/12",
            "172.64.0.0/17", "172.64.128.0/18", "172.64.192.0/19", "172.64.224.0/22",
            "172.64.229.0/24", "172.64.230.0/23", "172.64.232.0/21", "172.64.240.0/21",
            "172.64.248.0/21", "172.65.0.0/16", "172.66.0.0/16", "172.67.0.0/16",
            "131.0.72.0/22"
        )

        /** 内置段；若 filesDir 里有一份刷新过的 cf_ips.txt 则优先用它。 */
        fun default(ctx: android.content.Context? = null): Pool {
            if (ctx != null) {
                try {
                    val f = CfIps.file(ctx)
                    if (f.exists()) {
                        val t = f.readText()
                        if (t.isNotBlank()) return parse(t)
                    }
                } catch (_: Exception) {
                }
            }
            return parse(DEFAULT.joinToString("\n"))
        }

        /** 解析 CIDR 列表（每行一个，支持逗号/空格分隔），忽略非法行。 */
        fun parse(text: String): Pool {
            val list = ArrayList<LongArray>()
            val tokens = text.split('\n', ',', ' ', '\t', '\r')
            for (tk in tokens) {
                val s = tk.trim()
                if (s.isEmpty() || s.startsWith("#")) continue
                val p = parseCidr(s) ?: continue
                list.add(p)
            }
            val segs = if (list.isEmpty()) parse(DEFAULT.joinToString("\n")).segs else merge(list)
            return Pool(segs)
        }

        private fun parseCidr(s: String): LongArray? {
            val parts = s.split('/')
            val ipParts = parts[0].split('.')
            if (ipParts.size != 4) return null
            var v = 0L
            for (p in ipParts) {
                val n = p.toIntOrNull() ?: return null
                if (n < 0 || n > 255) return null
                v = (v shl 8) or n.toLong()
            }
            val prefix = if (parts.size > 1) parts[1].toIntOrNull() ?: 32 else 32
            if (prefix !in 0..32) return null
            val count = 1L shl (32 - prefix)
            val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
            return longArrayOf(v and mask, count)
        }

        private fun merge(list: List<LongArray>): List<LongArray> {
            val sorted = list.sortedBy { it[0] }
            val out = ArrayList<LongArray>()
            for (s in sorted) {
                if (out.isNotEmpty()) {
                    val last = out.last()
                    if (s[0] <= last[0] + last[1]) {
                        val end = maxOf(last[0] + last[1], s[0] + s[1])
                        last[1] = end - last[0]
                        continue
                    }
                }
                out.add(longArrayOf(s[0], s[1]))
            }
            return out
        }
    }

    private val cum = IntArray(segs.size)

    init {
        var acc = 0
        for (i in segs.indices) {
            cum[i] = acc
            acc += segs[i][1].toInt()
        }
    }

    fun ipAt(index: Int): String {
        var i = cum.binarySearch(index)
        if (i < 0) i = -i - 2
        if (i < 0) i = 0
        val base = segs[i][0] + (index - cum[i])
        return "${(base shr 24) and 0xFF}.${(base shr 16) and 0xFF}.${(base shr 8) and 0xFF}.${base and 0xFF}"
    }

    /** 无重复均匀抽样。 */
    fun sample(n: Int, rnd: Random = Random()): List<String> {
        val want = n.coerceIn(0, total)
        if (want == 0) return emptyList()
        if (want > total / 3) {
            val all = (0 until total).toMutableList()
            java.util.Collections.shuffle(all, rnd)
            return all.subList(0, want).map { ipAt(it) }
        }
        val set = HashSet<Int>(want * 2)
        while (set.size < want) set.add(rnd.nextInt(total))
        return set.map { ipAt(it) }
    }

    fun describe(): String = "${segs.size} 段 / ${total} 个 IP"

    /** 把池子切成 /bits 前缀（默认 /18），给前缀定向抽样用。 */
    fun prefixes(bits: Int = 18): List<String> {
        val size = 1L shl (32 - bits)
        val out = LinkedHashSet<String>()
        for (s in segs) {
            var start = (s[0] / size) * size
            val end = s[0] + s[1]
            while (start < end) {
                out.add(fmt(start) + "/" + bits)
                start += size
            }
        }
        return out.toList()
    }

    private fun fmt(v: Long): String =
        "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"
}
