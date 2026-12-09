package com.yunfan.speed

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 运行日志：写 files/logs/yunfan.log，单文件超过 1 MB 自动滚到 yunfan.log.1。
 * 界面上不再提供查看入口，只保留「导出日志」。
 */
object RunLog {
    private const val MAX_BYTES = 1024 * 1024
    private const val DIR = "logs"
    private const val NAME = "yunfan.log"

    private var app: Context? = null
    private val exec = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    fun bind(ctx: Context) {
        app = ctx.applicationContext
    }

    fun logFile(ctx: Context): File = File(File(ctx.filesDir, DIR), NAME)
    fun rotatedFile(ctx: Context): File = File(File(ctx.filesDir, DIR), "$NAME.1")

    fun add(s: String) {
        val ctx = app ?: return
        val line = stamp.format(Date()) + "  " + s
        exec.execute {
            try {
                synchronized(lock) {
                    val dir = File(ctx.filesDir, DIR)
                    if (!dir.exists()) dir.mkdirs()
                    val f = File(dir, NAME)
                    if (f.length() >= MAX_BYTES) {
                        val old = File(dir, "$NAME.1")
                        if (old.exists()) old.delete()
                        f.renameTo(old)
                    }
                    f.appendText(line + "\n")
                }
            } catch (_: Exception) {
            }
        }
    }

    /** 导出前把队列里积压的日志刷完。 */
    fun flush() {
        try {
            exec.submit { }.get(3, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }

    fun readAll(ctx: Context): String {
        flush()
        val sb = StringBuilder()
        synchronized(lock) {
            val old = rotatedFile(ctx)
            if (old.exists()) sb.append(old.readText())
            val cur = logFile(ctx)
            if (cur.exists()) sb.append(cur.readText())
        }
        return sb.toString()
    }

    fun clear(ctx: Context) {
        synchronized(lock) {
            logFile(ctx).delete()
            rotatedFile(ctx).delete()
        }
    }
}

/**
 * 日志后量子混合加密（YFLOG2）：
 * - 密钥封装：FIPS 203 ML-KEM-768（1184B 公钥 / 1088B 密文）+ RFC 7748 X25519（32B）混合 KEM
 * - 密钥派生：SHA3-256("YFLOG2-MLKEM768-X25519" || ss_pq || ss_x || ct_pq || eph_x || pk_x)
 * - 正文加密：AES-256-GCM（12B 随机 nonce，AAD 绑定整个容器头，16B 认证标签）
 * 私钥只在本地 keys/yunfan-log-private.pem 中，APK 内仅含公钥；轮换公钥指纹 SHA-256:
 * 58d14a7f9bba04da0516135313f742c29c2fb81304f3aa893d59e291f0e99fc7
 *
 * 容器格式：
 *   "YFLOG2"(6) | ver(1)=2 | ct_pq(1088) | eph_x(32) | nonce(12) | ciphertext || tag(16)
 */
object LogCrypto {
    private val MLKEM768_EK_B64 = """
+QRw04ZvhJR/CzxA7bh5Z+CoacOLeop0QQOiniVi9WfACAmu9dGDTsCMfMOoLcSK
Zema2coQ0JB62OiYVYTKM6y0lxl/3GJvKsV5HvloRNvPZDKhIYd+HAkV1WiF0VGp
dvhB6UQVe1ek2bXMBYkq3fR8dqdRXJqia+IuuMYmX0GYkmnF2YysK6B5/2qfzsFt
NyCK/oYiQidelbpCULgQSEKgmUoNDeWhjItjpKeiEDm+UNIxROIsDBQnKzpO7IWW
9JMyl/hfpIi8RqYZEoeI3+t+CguVfawBJoGQcddgpZIEHjRBGMe1C7aerYFI/LlR
hheNrfszt1Zp6ii3fPoSOst3H8ZunTdi2kEuwhppbCxI9CgrTIuaBUwa+dspF/x9
gfJIGQRhLUAXdLFHjdarljMDPTDFAOO8NsI5aYzJz0HCgdJgO2WT/fwUh6ydCRdr
hSouNJaPnlpt/lYpH9Q10JekdUEsKgguhjPH9jPCNqpEeBWwQGUVthexbQdKYlGc
MqIUwSOsmoF+GfyA6JsDcXdgQnrD8Ep0boi+1Oh0+Yt5q8EF6SGcYOWm4ABQa5R3
Ybcr9vjK4XeXNswV/IDCo5wznhF5cSRkjYVsvwVjbEavYVkn/pqMEXWRIXZefsjO
t+JcJYcIBrhZE3G2QhPBXvh4T5ZWPuyFWyhSLzBBvxJvCBWiIVNibXq6tcZk5cKq
dgdW1xstejN0sVlFCWgJryVOACnD0xwkAjaTRWMKmCQu/5tLPglYwsCwVYck2NIW
PaBZOqZ6JdGPLVOan7tRd9MkevEQv3Ka2EFucaZLQhQEH7jPU2cQ30jLvso9cgu1
8vcIfkceGew+ORd2nIQrnwuFmFW7GjtVJvPFtvGBWyuuB5drFAIUmWHCvUFNWxiZ
TvQtZ+ArYFgiBhsKRBVzH/VVOTuNKKYD4DodoCOr90c9wfHL+wMbXhi1+JLCxIwa
QOAnQ8ILfIrNwiBe+ZxjD9AMKjqZpVbG82l9xCOejKK3y+a2gpbDdEG6K9sMCXuy
KVqPhjl+v4sbPlW72+S6iRUr/0hFpPlzC6IAbPV1wgWhlAhHEFYjSVElzVEcSach
vPVOXISmzVmVxtB5hCuT3UrKddct1/taYfMa0VAWyDs2PHLO2xhiDvqc8Twg0FIl
xKCNrGY3BoYMp1W1dVh+sVMqcgk6cbsl5AV7K+xhEEC3bdqLW9Z2saZ3kYE9sfgc
reWxxVcgnQBWnNa3ZEGThndwE7TNhRkDiQFWpQlbXbVqaXR4hBt1TAA7wim2F3G9
LFrI5fq59kDOPriNBoRMcfRTSuNjPoO8U2wD3RWZ7BB27pBA02QV9aWWv3FU/HFO
2rcf75rBgTCKqlYujiaK0hqCrYA9bkR2saoOGvWt8dkJxWmJ9axV9qehFxQvXYiU
XYpRpcREMjNfvFo3rFLO/mHBDcWP5mNmu+PJ6OZ/DUxiaERGjqSsu1EFNppbL7K9
OkuuYAknBNrA36RaJQXPQJmwRFUETkpQHzxMmVBZZic4GHJoefuLckSMfjQtDGiI
tZgOZuSiChfo5JYSpneFts/xce+Mzpvwnlj2zne6UQU=
""".replace("\n", "").replace("\r", "").trim()

    private const val X25519_PK_B64 = "JysWDZCutwG20VwthxUJwaFZWsjm5gjs0Cro4LG4iHQ="

    fun encrypt(plain: ByteArray): ByteArray {
        val rnd = SecureRandom()
        val ek = android.util.Base64.decode(MLKEM768_EK_B64, android.util.Base64.DEFAULT)
        val xPk = android.util.Base64.decode(X25519_PK_B64, android.util.Base64.DEFAULT)
        val encap = PqcKem.hybridEncaps(ek, xPk, rnd)

        val nonce = ByteArray(12).also { rnd.nextBytes(it) }
        val magic = "YFLOG2".toByteArray(Charsets.US_ASCII)
        val head = ByteArray(6 + 1 + encap.mlkemCt.size + encap.x25519Eph.size + nonce.size)
        var off = 0
        System.arraycopy(magic, 0, head, off, 6); off += 6
        head[off++] = 2
        System.arraycopy(encap.mlkemCt, 0, head, off, encap.mlkemCt.size); off += encap.mlkemCt.size
        System.arraycopy(encap.x25519Eph, 0, head, off, encap.x25519Eph.size); off += encap.x25519Eph.size
        System.arraycopy(nonce, 0, head, off, nonce.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encap.aesKey, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(head)
        val body = cipher.doFinal(plain)
        encap.aesKey.fill(0)

        val out = ByteArray(head.size + body.size)
        System.arraycopy(head, 0, out, 0, head.size)
        System.arraycopy(body, 0, out, head.size, body.size)
        return out
    }
}

/** 把日志加密后免权限落盘（Android 10+ 写 Download，Android 8–9 写应用专属 Download 目录）。 */
object LogExporter {

    fun exportWithToast(act: Activity) {
        toast(act, "正在加密导出…")
        Thread {
            val msg = try {
                export(act)
            } catch (e: Exception) {
                "导出失败：${e.message ?: e.javaClass.simpleName}"
            }
            RunLog.add(msg)
            act.runOnUiThread { toast(act, msg) }
        }.start()
    }

    private fun export(act: Activity): String {
        val text = buildString {
            appendLine("云帆 · 运行日志")
            appendLine("导出时间：" + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
            appendLine("设备：" + Build.MANUFACTURER + " " + Build.MODEL + " / Android " + Build.VERSION.RELEASE)
            appendLine("版本：" + version(act))
            appendLine("订阅：" + ProxyStore.subTitle(act).ifBlank { "—" })
            appendLine("节点：" + (ProxyStore.selected(act)?.name ?: "—"))
            appendLine("-------------------------------")
            append(RunLog.readAll(act).ifBlank { "（暂无日志）" })
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val logName = "yunfan-log-$stamp.yflog"
        val dirLabel = write(act, logName, LogCrypto.encrypt(text.toByteArray(Charsets.UTF_8)))

        // 测速记录：不设上限、界面不可查看，只随这次导出加密给出；纯 JSONL，解密后直接可用
        val records = TestRecords.readBytes(act)
        if (records.isNotEmpty()) {
            val recName = "yunfan-tests-$stamp.yflog"
            write(act, recName, LogCrypto.encrypt(records))
            return "已导出 $dirLabel/$logName 与 $recName（均已加密）"
        }
        return "已导出到 $dirLabel/$logName（已加密）"
    }

    private fun write(act: Activity, name: String, enc: ByteArray): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = act.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法创建文件")
            resolver.openOutputStream(uri)?.use { it.write(enc) }
                ?: throw IllegalStateException("无法写入")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Download"
        } else {
            val dir = act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(act.filesDir, "exports")
            if (!dir.exists()) dir.mkdirs()
            FileOutputStream(File(dir, name)).use { it.write(enc) }
            return "Android/data/${act.packageName}/files/Download"
        }
    }

    private fun version(act: Activity): String = try {
        val pi = act.packageManager.getPackageInfo(act.packageName, 0)
        "v" + pi.versionName
    } catch (_: Exception) {
        "v?"
    }

    private fun toast(act: Activity, s: String) =
        Toast.makeText(act, s, Toast.LENGTH_LONG).show()
}
