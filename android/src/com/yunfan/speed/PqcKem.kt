package com.yunfan.speed

import java.math.BigInteger
import java.security.SecureRandom

/**
 * 零依赖纯 Kotlin 后量子混合密钥封装（FIPS 203 ML-KEM-768 + RFC 7748 X25519 + FIPS 202 SHA-3/SHAKE）。
 *
 * 仅包含移动端加密端所需的封装逻辑（Encaps / X25519 标量乘），私钥与解封逻辑仅保留在本地电脑端。
 * 兼容 Android API 26+，不引入任何第三方密码库。
 */
internal object PqcKem {

    data class HybridEncap(
        val mlkemCt: ByteArray,   // 1088 字节 FIPS 203 ML-KEM-768 密文
        val x25519Eph: ByteArray, // 32 字节临时 X25519 公钥
        val aesKey: ByteArray     // 32 字节混合派生 AES-256 密钥
    )

    private val DOMAIN_HYBRID = "YFLOG2-MLKEM768-X25519".toByteArray(Charsets.US_ASCII)

    /**
     * 混合后量子封装：ML-KEM-768(ek) + X25519(peerPk)，经 SHA3-256 绑定双方共享密钥与密文/公钥派生 AES-256 密钥。
     */
    fun hybridEncaps(ek: ByteArray, peerX25519: ByteArray, rng: SecureRandom = SecureRandom()): HybridEncap {
        require(ek.size == 1184) { "Invalid ML-KEM-768 ek size: ${ek.size}" }
        require(peerX25519.size == 32) { "Invalid X25519 pk size: ${peerX25519.size}" }

        val (ssPq, ctPq) = mlkem768Encaps(ek, rng)

        val ephPriv = ByteArray(32).also { rng.nextBytes(it) }
        val ephPub = x25519Base(ephPriv)
        val ssX = x25519(ephPriv, peerX25519)
        ephPriv.fill(0)
        require(ssX.any { it != 0.toByte() }) { "Invalid X25519 shared secret" }

        val kdfInput = ByteArray(
            DOMAIN_HYBRID.size + ssPq.size + ssX.size + ctPq.size + ephPub.size + peerX25519.size
        )
        var off = 0
        fun put(b: ByteArray) {
            System.arraycopy(b, 0, kdfInput, off, b.size)
            off += b.size
        }
        put(DOMAIN_HYBRID)
        put(ssPq)
        put(ssX)
        put(ctPq)
        put(ephPub)
        put(peerX25519)
        val aesKey = sha3_256(kdfInput)
        ssPq.fill(0)
        ssX.fill(0)
        kdfInput.fill(0)
        return HybridEncap(ctPq, ephPub, aesKey)
    }

    // ───────────────────────── FIPS 202: Keccak-f[1600] / SHA-3 / SHAKE ─────────────────────────
    private val RC = longArrayOf(
        0x0000000000000001L, 0x0000000000008082L, -0x7fffffffffff7f76L, -0x7fffffff7fff8000L,
        0x000000000000808BL, 0x0000000080000001L, -0x7fffffff7fff7f7FL, -0x7fffffffffff7ff7L,
        0x000000000000008AL, 0x0000000000000088L, 0x0000000080008009L, 0x000000008000000AL,
        0x000000008000808BL, -0x7fffffffffffff75L, -0x7fffffffffff7f77L, -0x7fffffffffff7ffdL,
        -0x7fffffffffff7ffeL, -0x7fffffffffffff80L, 0x000000000000800AL, -0x7fffffff7ffffff6L,
        -0x7fffffff7fff7f7FL, -0x7fffffffffff7f80L, 0x0000000080000001L, -0x7fffffff7fff7ff8L
    )

    private val RHO = intArrayOf(
        0, 1, 62, 28, 27, 36, 44, 6, 55, 20, 3, 10, 43,
        25, 39, 41, 45, 15, 21, 8, 18, 2, 61, 56, 14
    )

    private val PI = intArrayOf(
        0, 10, 20, 5, 15, 16, 1, 11, 21, 6, 7, 17, 2,
        12, 22, 23, 8, 18, 3, 13, 14, 24, 9, 19, 4
    )

    private fun keccakF1600(st: LongArray) {
        val c = LongArray(5)
        val b = LongArray(25)
        for (round in 0 until 24) {
            for (x in 0 until 5) {
                c[x] = st[x] xor st[x + 5] xor st[x + 10] xor st[x + 15] xor st[x + 20]
            }
            for (x in 0 until 5) {
                val d = c[(x + 4) % 5] xor java.lang.Long.rotateLeft(c[(x + 1) % 5], 1)
                for (y in 0 until 25 step 5) st[x + y] = st[x + y] xor d
            }
            for (i in 0 until 25) {
                b[PI[i]] = java.lang.Long.rotateLeft(st[i], RHO[i])
            }
            for (y in 0 until 25 step 5) {
                for (x in 0 until 5) {
                    st[y + x] = b[y + x] xor (b[y + (x + 1) % 5].inv() and b[y + (x + 2) % 5])
                }
            }
            st[0] = st[0] xor RC[round]
        }
    }

    private fun sponge(input: ByteArray, rate: Int, domain: Int, outLen: Int): ByteArray {
        val st = LongArray(25)
        var pos = 0
        while (pos + rate <= input.size) {
            xorBlock(st, input, pos, rate)
            keccakF1600(st)
            pos += rate
        }
        val block = ByteArray(rate)
        val rem = input.size - pos
        if (rem > 0) System.arraycopy(input, pos, block, 0, rem)
        block[rem] = (block[rem].toInt() xor domain).toByte()
        block[rate - 1] = (block[rate - 1].toInt() xor 0x80).toByte()
        xorBlock(st, block, 0, rate)
        keccakF1600(st)

        val out = ByteArray(outLen)
        var outOff = 0
        while (outOff < outLen) {
            val take = minOf(rate, outLen - outOff)
            for (i in 0 until take) {
                out[outOff + i] = ((st[i ushr 3] ushr ((i and 7) shl 3)) and 0xFFL).toByte()
            }
            outOff += take
            if (outOff < outLen) keccakF1600(st)
        }
        return out
    }

    private fun xorBlock(st: LongArray, data: ByteArray, off: Int, len: Int) {
        for (i in 0 until len) {
            st[i ushr 3] = st[i ushr 3] xor ((data[off + i].toLong() and 0xFFL) shl ((i and 7) shl 3))
        }
    }

    fun sha3_256(data: ByteArray): ByteArray = sponge(data, 136, 0x06, 32)
    fun sha3_512(data: ByteArray): ByteArray = sponge(data, 72, 0x06, 64)
    private fun shake128(data: ByteArray, outLen: Int): ByteArray = sponge(data, 168, 0x1F, outLen)
    private fun shake256(data: ByteArray, outLen: Int): ByteArray = sponge(data, 136, 0x1F, outLen)

    // ───────────────────────── FIPS 203: ML-KEM-768 Encapsulation ─────────────────────────
    private const val Q = 3329
    private const val K = 3
    private const val INV_128 = 3303 // 128^-1 mod 3329

    private val ZETAS = IntArray(128) { i -> powMod(17, bitRev7(i), Q) }
    private val GAMMAS = IntArray(128) { i -> powMod(17, 2 * bitRev7(i) + 1, Q) }

    private fun bitRev7(x: Int): Int {
        var r = 0
        var v = x
        for (i in 0 until 7) {
            r = (r shl 1) or (v and 1)
            v = v ushr 1
        }
        return r
    }

    private fun powMod(base: Int, exp: Int, mod: Int): Int {
        var r = 1
        var b = base % mod
        var e = exp
        while (e > 0) {
            if ((e and 1) != 0) r = (r * b) % mod
            b = (b * b) % mod
            e = e ushr 1
        }
        return r
    }

    /** FIPS 203 Algorithm 17 + 20: ML-KEM.Encaps(ek) -> (sharedSecret[32], ciphertext[1088]). */
    fun mlkem768Encaps(ek: ByteArray, rng: SecureRandom = SecureRandom()): Pair<ByteArray, ByteArray> {
        val m = ByteArray(32).also { rng.nextBytes(it) }
        return mlkem768EncapsInternal(ek, m)
    }

    /** 确定性内部封装（便于直接用 FIPS 203 测试向量验证）。 */
    fun mlkem768EncapsInternal(ek: ByteArray, m: ByteArray): Pair<ByteArray, ByteArray> {
        require(ek.size == 1184 && m.size == 32)
        // 解码并校验封装公钥（FIPS 203 Section 7.2 modulus check）
        val tHat = Array(K) { i -> byteDecode12(ek, i * 384) }
        val rho = ek.copyOfRange(1152, 1184)

        val hEk = sha3_256(ek)
        val gIn = ByteArray(64)
        System.arraycopy(m, 0, gIn, 0, 32)
        System.arraycopy(hEk, 0, gIn, 32, 32)
        val kr = sha3_512(gIn)
        val sharedKey = kr.copyOfRange(0, 32)
        val r = kr.copyOfRange(32, 64)

        val ct = kpkeEncrypt(tHat, rho, m, r)
        r.fill(0)
        return sharedKey to ct
    }

    /** FIPS 203 Algorithm 14: K-PKE.Encrypt (k=3, eta1=2, eta2=2, du=10, dv=4). */
    private fun kpkeEncrypt(tHat: Array<IntArray>, rho: ByteArray, m: ByteArray, r: ByteArray): ByteArray {
        val yHat = Array(K) { n -> ntt(samplePolyCbd2(prf2(r, n))) }
        val e1 = Array(K) { n -> samplePolyCbd2(prf2(r, K + n)) }
        val e2 = samplePolyCbd2(prf2(r, 2 * K))

        // u = NTT^-1(A_hat^T * y_hat) + e1，其中 A_hat^T[i][j] = A_hat[j][i] = SampleNTT(rho || i || j)
        val u = Array(K) { i ->
            val acc = IntArray(256)
            for (j in 0 until K) {
                val aij = sampleNtt(rho, i, j)
                val prod = multiplyNtts(aij, yHat[j])
                for (c in 0 until 256) {
                    var s = acc[c] + prod[c]
                    if (s >= Q) s -= Q
                    acc[c] = s
                }
            }
            val poly = invNtt(acc)
            for (c in 0 until 256) {
                var s = poly[c] + e1[i][c]
                if (s >= Q) s -= Q
                poly[c] = s
            }
            poly
        }

        // v = NTT^-1(t_hat^T * y_hat) + e2 + Decompress_1(m)
        val vAcc = IntArray(256)
        for (j in 0 until K) {
            val prod = multiplyNtts(tHat[j], yHat[j])
            for (c in 0 until 256) {
                var s = vAcc[c] + prod[c]
                if (s >= Q) s -= Q
                vAcc[c] = s
            }
        }
        val v = invNtt(vAcc)
        for (c in 0 until 256) {
            val mBit = (m[c ushr 3].toInt() ushr (c and 7)) and 1
            val mu = if (mBit != 0) 1665 else 0
            v[c] = (v[c] + e2[c] + mu) % Q
        }

        val ct = ByteArray(1088)
        for (i in 0 until K) {
            byteEncode(u[i], 10, ct, i * 320)
        }
        byteEncode(v, 4, ct, 960)
        return ct
    }

    private fun ntt(src: IntArray): IntArray {
        val f = src.copyOf()
        var k = 1
        var len = 128
        while (len >= 2) {
            var start = 0
            while (start < 256) {
                val zeta = ZETAS[k++]
                for (j in start until start + len) {
                    val t = (zeta * f[j + len]) % Q
                    var sub = f[j] - t
                    if (sub < 0) sub += Q
                    var add = f[j] + t
                    if (add >= Q) add -= Q
                    f[j + len] = sub
                    f[j] = add
                }
                start += 2 * len
            }
            len = len ushr 1
        }
        return f
    }

    private fun invNtt(src: IntArray): IntArray {
        val f = src.copyOf()
        var k = 127
        var len = 2
        while (len <= 128) {
            var start = 0
            while (start < 256) {
                val zeta = ZETAS[k--]
                for (j in start until start + len) {
                    val t = f[j]
                    var add = t + f[j + len]
                    if (add >= Q) add -= Q
                    var diff = f[j + len] - t
                    if (diff < 0) diff += Q
                    f[j] = add
                    f[j + len] = (zeta * diff) % Q
                }
                start += 2 * len
            }
            len = len shl 1
        }
        for (i in 0 until 256) f[i] = (f[i] * INV_128) % Q
        return f
    }

    private fun multiplyNtts(a: IntArray, b: IntArray): IntArray {
        val c = IntArray(256)
        for (i in 0 until 128) {
            val a0 = a[2 * i]
            val a1 = a[2 * i + 1]
            val b0 = b[2 * i]
            val b1 = b[2 * i + 1]
            val g = GAMMAS[i]
            c[2 * i] = (a0 * b0 + ((a1 * b1) % Q) * g) % Q
            c[2 * i + 1] = (a0 * b1 + a1 * b0) % Q
        }
        return c
    }

    private fun sampleNtt(rho: ByteArray, b1: Int, b2: Int): IntArray {
        val seed = ByteArray(34)
        System.arraycopy(rho, 0, seed, 0, 32)
        seed[32] = b1.toByte()
        seed[33] = b2.toByte()
        // 256 个系数平均需要 ~480 字节，取 840 字节（5 个 SHAKE128 块）极高概率一次采满，不足时扩容重采
        var bufLen = 840
        while (true) {
            val xof = shake128(seed, bufLen)
            val a = IntArray(256)
            var j = 0
            var pos = 0
            while (j < 256 && pos + 2 < xof.size) {
                val x0 = xof[pos].toInt() and 0xFF
                val x1 = xof[pos + 1].toInt() and 0xFF
                val x2 = xof[pos + 2].toInt() and 0xFF
                pos += 3
                val d1 = x0 or ((x1 and 0x0F) shl 8)
                val d2 = (x1 ushr 4) or (x2 shl 4)
                if (d1 < Q) a[j++] = d1
                if (d2 < Q && j < 256) a[j++] = d2
            }
            if (j == 256) return a
            bufLen += 504
        }
    }

    private fun prf2(r: ByteArray, nonce: Int): ByteArray {
        val seed = ByteArray(33)
        System.arraycopy(r, 0, seed, 0, 32)
        seed[32] = nonce.toByte()
        return shake256(seed, 128) // 64 * eta2 = 128 bytes
    }

    private fun samplePolyCbd2(buf: ByteArray): IntArray {
        val f = IntArray(256)
        for (i in 0 until 256) {
            val nib = (buf[i ushr 1].toInt() ushr ((i and 1) shl 2)) and 0x0F
            val x = (nib and 1) + ((nib ushr 1) and 1)
            val y = ((nib ushr 2) and 1) + ((nib ushr 3) and 1)
            var d = x - y
            if (d < 0) d += Q
            f[i] = d
        }
        return f
    }

    private fun byteDecode12(data: ByteArray, off: Int): IntArray {
        val f = IntArray(256)
        for (i in 0 until 128) {
            val b0 = data[off + 3 * i].toInt() and 0xFF
            val b1 = data[off + 3 * i + 1].toInt() and 0xFF
            val b2 = data[off + 3 * i + 2].toInt() and 0xFF
            val c0 = b0 or ((b1 and 0x0F) shl 8)
            val c1 = (b1 ushr 4) or (b2 shl 4)
            require(c0 < Q && c1 < Q) { "Invalid ML-KEM-768 ek coefficient" }
            f[2 * i] = c0
            f[2 * i + 1] = c1
        }
        return f
    }

    private fun compress(x: Int, d: Int): Int =
        ((((x.toLong() shl (d + 1)) + Q) / (2L * Q)).toInt()) and ((1 shl d) - 1)

    private fun byteEncode(poly: IntArray, d: Int, out: ByteArray, off: Int) {
        var bitPos = 0
        for (i in 0 until 256) {
            val v = compress(poly[i], d)
            for (b in 0 until d) {
                if (((v ushr b) and 1) != 0) {
                    val idx = off + (bitPos ushr 3)
                    out[idx] = (out[idx].toInt() or (1 shl (bitPos and 7))).toByte()
                }
                bitPos++
            }
        }
    }

    // ───────────────────────── RFC 7748: X25519 ─────────────────────────
    private val P25519 = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val P25519_M2 = P25519.subtract(BigInteger.TWO)
    private val A24 = BigInteger.valueOf(121665)
    private val BASE_U = ByteArray(32).apply { this[0] = 9 }

    fun x25519Base(scalar: ByteArray): ByteArray = x25519(scalar, BASE_U)

    fun x25519(scalar: ByteArray, uCoord: ByteArray): ByteArray {
        val k = scalar.copyOf(32)
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = ((k[31].toInt() and 127) or 64).toByte()

        val uBytes = uCoord.copyOf(32)
        uBytes[31] = (uBytes[31].toInt() and 127).toByte()
        val x1 = decodeLE(uBytes).mod(P25519)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = (k[t ushr 3].toInt() ushr (t and 7)) and 1
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P25519)
            val aa = a.multiply(a).mod(P25519)
            val b = x2.subtract(z2).mod(P25519)
            val bb = b.multiply(b).mod(P25519)
            val e = aa.subtract(bb).mod(P25519)
            val c = x3.add(z3).mod(P25519)
            val d = x3.subtract(z3).mod(P25519)
            val da = d.multiply(a).mod(P25519)
            val cb = c.multiply(b).mod(P25519)
            val sum = da.add(cb).mod(P25519)
            val diff = da.subtract(cb).mod(P25519)
            x3 = sum.multiply(sum).mod(P25519)
            z3 = x1.multiply(diff.multiply(diff).mod(P25519)).mod(P25519)
            x2 = aa.multiply(bb).mod(P25519)
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P25519)).mod(P25519)
        }
        if (swap != 0) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }
        val res = x2.multiply(z2.modPow(P25519_M2, P25519)).mod(P25519)
        return encodeLE(res)
    }

    private fun decodeLE(b: ByteArray): BigInteger {
        val be = ByteArray(b.size)
        for (i in b.indices) be[i] = b[b.size - 1 - i]
        return BigInteger(1, be)
    }

    private fun encodeLE(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        var j = 0
        for (i in be.size - 1 downTo 0) {
            if (j >= 32) break
            out[j++] = be[i]
        }
        return out
    }
}
