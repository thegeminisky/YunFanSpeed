package com.yunfan.speed

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.Result
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors

/**
 * 添加订阅（零隐私敏感权限）：
 * - 委托系统相机拍照返回二维码图片（ACTION_IMAGE_CAPTURE + 临时缓存 ContentProvider，无需 CAMERA 权限）；
 * - 委托系统相册选择器单图授权导入二维码图片（ACTION_PICK_IMAGES，无需存储权限）；
 * - 内置多尺度双线性滤波解码，拍屏摩尔纹二维码同样精准识别。
 */
class QrActivity : Activity() {

    companion object {
        private const val TAG = "YunFan"
        private const val REQ_PICK = 21
        private const val REQ_CAPTURE = 22
        private const val IDLE_HINT = "请选择拍照或从相册导入订阅二维码"
    }

    private lateinit var hint: TextView
    private lateinit var menu: SideMenu
    private var busy = false
    private val reader = QRCodeReader()
    private val decoder = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    override fun finish() {
        super.finish()
        NavTransition.close(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CaptureProvider.cleanup(this)
        setContentView(buildUi())
        Ink.edgeToEdge(this)
        intent.getStringExtra("url")?.let { onScanned(it) }
    }

    override fun onDestroy() {
        decoder.shutdownNow()
        CaptureProvider.cleanup(this)
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (::menu.isInitialized && menu.isOpen()) menu.toggle(false) else super.onBackPressed()
    }

    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.addView(PaperBackdrop(this))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(this@QrActivity, 20f), Ink.dp(this@QrActivity, 10f),
                Ink.dp(this@QrActivity, 20f), Ink.dp(this@QrActivity, 18f)
            )
            clipToPadding = false
        }
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        menu = SideMenu(this, SideMenu.KEY_QR)
        col.addView(PageBar.build(this, menu, "添加订阅"))
        col.addView(Views.space(this, 6f))
        col.addView(Views.text(this, "拍照或从相册选取订阅二维码，识别后会自动拉取并覆盖原订阅", Ink.T_AUX, Ink.INK3, Ink.serif))

        // 主操作卡片
        val mainCard = Views.card(this, padH = 20f, padV = 24f, cornerDp = 18f, topMarginDp = 16f)
        mainCard.gravity = Gravity.CENTER_HORIZONTAL

        val emblemWrap = FrameLayout(this).apply {
            background = Ink.roundRect(this@QrActivity, Ink.SEAL_SOFT, 20f, 0x33B0372B, 0.9f)
        }
        emblemWrap.addView(QrEmblem(this), FrameLayout.LayoutParams(
            Ink.dp(this, 42f), Ink.dp(this, 42f), Gravity.CENTER
        ))
        mainCard.addView(emblemWrap, LinearLayout.LayoutParams(
            Ink.dp(this, 76f), Ink.dp(this, 76f)
        ))

        mainCard.addView(Views.space(this, 16f))
        mainCard.addView(Views.text(this, "导入订阅二维码", Ink.T_ROW, Ink.INK, Ink.serifBold, 0.06f).apply {
            gravity = Gravity.CENTER
        })
        mainCard.addView(Views.space(this, 5f))
        mainCard.addView(Views.text(this, "无需授予相机或相册权限，识别全程在本机完成", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
            gravity = Gravity.CENTER
        })

        mainCard.addView(Views.space(this, 22f))

        val cameraBtn = Views.primaryButton(this, "拍照识别二维码") {
            if (!busy) captureWithSystemCamera()
        }.apply {
            setPadding(0, Ink.dp(this@QrActivity, 13f), 0, Ink.dp(this@QrActivity, 13f))
        }
        mainCard.addView(cameraBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        mainCard.addView(Views.space(this, 12f))

        val albumBtn = Views.outlineButton(this, "从相册选取二维码", Ink.SEAL, 0x66B0372B) {
            if (!busy) pickImage()
        }.apply {
            setPadding(0, Ink.dp(this@QrActivity, 12f), 0, Ink.dp(this@QrActivity, 12f))
            background = Ink.ripple(Ink.roundRect(this@QrActivity, Ink.PAPER, 14f, 0x66B0372B, 1.0f))
        }
        mainCard.addView(albumBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        mainCard.addView(Views.space(this, 16f))
        hint = Views.text(this, IDLE_HINT, Ink.T_AUX, Ink.INK2, Ink.serif).apply {
            gravity = Gravity.CENTER
            setPadding(Ink.dp(this@QrActivity, 12f), Ink.dp(this@QrActivity, 7f), Ink.dp(this@QrActivity, 12f), Ink.dp(this@QrActivity, 7f))
            background = Ink.roundRect(this@QrActivity, Ink.PAPER_SUB, 10f)
        }
        mainCard.addView(hint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        col.addView(mainCard)

        // 说明卡
        val tips = Views.card(this, padH = 16f, padV = 14f, cornerDp = 16f, topMarginDp = 14f)
        tips.addView(Views.sectionHeader(this, "导入说明"))
        tips.addView(Views.space(this, 8f))
        val tipBody = Views.text(
            this,
            "· 支持 HTTPS 订阅链接或 VLESS / Hysteria 2 节点二维码。\n" +
                    "· 「拍照识别」调用系统相机拍摄一张二维码照片并直接回传，识别后临时照片立即销毁，不留存在相册中。\n" +
                    "· 支持直接拍摄电脑或平板屏幕上的二维码，内置摩尔纹滤波优化。",
            Ink.T_AUX, Ink.INK2, Ink.serif
        ).apply {
            setLineSpacing(Ink.dp(this@QrActivity, 4f).toFloat(), 1f)
        }
        tips.addView(tipBody)
        col.addView(tips)

        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        Ink.insetPadding(col, Ink.dp(this, 20f), Ink.dp(this, 10f), Ink.dp(this, 20f))
        menu.attach(root)
        return root
    }

    // ─────────── 系统相机拍照（零 CAMERA 权限） ───────────
    private fun captureWithSystemCamera() {
        try {
            CaptureProvider.prepareFile(this)
            val uri = CaptureProvider.contentUri()
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("qr_capture", uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_CAPTURE)
        } catch (t: Throwable) {
            CaptureProvider.cleanup(this)
            toast("无法打开系统相机：${t.message ?: t.javaClass.simpleName}")
        }
    }

    // ─────────── 相册（系统选择器单图临时授权，免存储权限） ───────────
    private fun pickImage() {
        try {
            val i = if (Build.VERSION.SDK_INT >= 33) {
                Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
            } else {
                Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).setType("image/*")
            }
            startActivityForResult(i, REQ_PICK)
        } catch (_: Throwable) {
            try {
                val fallback = Intent(Intent.ACTION_GET_CONTENT)
                    .setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                startActivityForResult(fallback, REQ_PICK)
            } catch (t: Throwable) {
                toast("打不开相册：${t.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) {
            if (requestCode == REQ_CAPTURE) CaptureProvider.cleanup(this)
            return
        }
        when (requestCode) {
            REQ_PICK -> {
                val uri = data?.data ?: return
                decodeAsync("正在识别相册图片…", cleanupCapture = false) {
                    decodeFromUri(uri)
                }
            }
            REQ_CAPTURE -> {
                val fallbackThumb = data?.extras?.get("data") as? Bitmap
                val uri = CaptureProvider.contentUri()
                val file = CaptureProvider.targetFile(this)
                decodeAsync("正在识别拍照图片…", cleanupCapture = true) {
                    val fromFile = if (file.exists() && file.length() > 0L) decodeFromUri(uri) else null
                    fromFile ?: fallbackThumb?.let { decodeBitmapObject(it, recycleInput = false) }
                }
            }
        }
    }

    private fun decodeAsync(label: String, cleanupCapture: Boolean, work: () -> String?) {
        busy = true
        hint.text = label
        decoder.execute {
            val text = try {
                work()
            } catch (t: Throwable) {
                Log.w(TAG, "二维码解码异常", t)
                null
            } finally {
                if (cleanupCapture) CaptureProvider.cleanup(this)
            }
            ui.post {
                if (!isFinishing && !isDestroyed) {
                    if (text != null) {
                        onScanned(text)
                    } else {
                        busy = false
                        toast("图片里没有识别到二维码，请对准清晰重拍或换一张图片")
                        hint.text = IDLE_HINT
                    }
                }
            }
        }
    }

    private fun onScanned(text: String) {
        Toast.makeText(this, "已识别", Toast.LENGTH_SHORT).show()
        if (text.startsWith("vless://", true) || text.startsWith("hysteria2://", true) || text.startsWith("hy2://", true)) {
            val list = ProxyStore.parseVless(text)
            if (list.isEmpty()) {
                toast("链接解析失败")
                busy = false
                hint.text = IDLE_HINT
                return
            }
            ProxyStore.saveNodes(this, list)
            VpnController.restartIfNodeChanged(this, "节点已更新并重连")
            finish()
            return
        }
        if (!text.startsWith("https://", true)) {
            toast(if (text.startsWith("http://", true)) "仅支持 HTTPS 订阅链接以保障传输安全" else "这不是有效的订阅链接")
            busy = false
            hint.text = IDLE_HINT
            return
        }
        submit(text)
    }

    private fun submit(url: String) {
        busy = true
        hint.text = "正在拉取订阅…"
        Thread {
            ProxyStore.prefs(this).edit().putString("sub_url", url).apply()
            val r = ProxyStore.fetchSubscription(this, url, force = true)
            if (r.ok) VpnController.restartIfNodeChanged(this)
            ui.post {
                toast(if (r.ok) r.message else "${r.message}\n可重新拍照或从相册选取")
                if (r.ok) {
                    finish()
                } else {
                    busy = false
                    hint.text = IDLE_HINT
                }
            }
        }.start()
    }

    // ─────────── ZXing 多尺度摩尔纹滤波解码 ───────────
    private fun decodeSource(src: LuminanceSource): String? {
        val hints = HashMap<DecodeHintType, Any>()
        hints[DecodeHintType.TRY_HARDER] = true
        hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
        hints[DecodeHintType.ALSO_INVERTED] = true
        for (binarizer in listOf(HybridBinarizer(src), GlobalHistogramBinarizer(src))) {
            try {
                val r: Result = reader.decode(BinaryBitmap(binarizer), hints)
                if (r.text.isNotBlank()) return r.text
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun decodeFromUri(uri: Uri): String? {
        val cr = contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var scale = 1
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxDim / scale > 2048) scale *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = scale
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val base = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        return decodeBitmapObject(base, recycleInput = true)
    }

    private fun decodeBitmapObject(base: Bitmap, recycleInput: Boolean): String? {
        try {
            val baseMax = maxOf(base.width, base.height)
            // 多尺度双线性降采样：1024px 可平滑拍屏子像素摩尔纹，720px 处理高噪大图，1500px 兜底精细小码
            val targets = LinkedHashSet<Int>().apply {
                add(minOf(baseMax, 1024))
                add(minOf(baseMax, 720))
                add(minOf(baseMax, 1500))
            }
            for (target in targets) {
                val bmp = if (baseMax > target) {
                    val ratio = target.toFloat() / baseMax.toFloat()
                    val tw = (base.width * ratio).toInt().coerceAtLeast(1)
                    val th = (base.height * ratio).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(base, tw, th, true)
                } else {
                    base
                }
                try {
                    val w = bmp.width
                    val h = bmp.height
                    val px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, 0, 0, w, h)
                    for (rot in intArrayOf(0, 90, 270, 180)) {
                        val (data, nw, nh) = rotatePixels(px, w, h, rot)
                        val src = RGBLuminanceSource(nw, nh, data)
                        decodeSource(src)?.let { return it }
                        decodeSource(src.invert())?.let { return it }
                    }
                } finally {
                    if (bmp !== base) bmp.recycle()
                }
            }
            return null
        } finally {
            if (recycleInput) base.recycle()
        }
    }

    private fun rotatePixels(px: IntArray, w: Int, h: Int, deg: Int): Triple<IntArray, Int, Int> {
        if (deg == 0) return Triple(px, w, h)
        val nw = if (deg == 180) w else h
        val nh = if (deg == 180) h else w
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val v = px[y * w + x]
            when (deg) {
                90 -> out[x * nw + (h - 1 - y)] = v
                270 -> out[(w - 1 - x) * nw + y] = v
                else -> out[(h - 1 - y) * nw + (w - 1 - x)] = v
            }
        }
        return Triple(out, nw, nh)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}

/** 极简朱砂二维码徽标（用于添加订阅主卡顶部）。 */
private class QrEmblem(ctx: Context) : View(ctx) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 2.4f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Ink.SEAL
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ink.SEAL
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        val pad = s * 0.12f
        val l = pad
        val t = pad
        val r = s - pad
        val b = s - pad
        val c = s * 0.20f

        // 四角取景折线
        path.reset()
        path.moveTo(l, t + c); path.lineTo(l, t); path.lineTo(l + c, t)
        path.moveTo(r - c, t); path.lineTo(r, t); path.lineTo(r, t + c)
        path.moveTo(l, b - c); path.lineTo(l, b); path.lineTo(l + c, b)
        path.moveTo(r - c, b); path.lineTo(r, b); path.lineTo(r, b - c)
        canvas.drawPath(path, stroke)

        // 中间极简二维码块
        val u = (r - l) * 0.18f
        val cx = s * 0.5f
        val cy = s * 0.5f
        val g = u * 0.35f
        val rad = Ink.dpf(context, 2f)
        canvas.drawRoundRect(cx - u - g, cy - u - g, cx - g, cy - g, rad, rad, fill)
        canvas.drawRoundRect(cx + g, cy - u - g, cx + u + g, cy - g, rad, rad, fill)
        canvas.drawRoundRect(cx - u - g, cy + g, cx - g, cy + u + g, rad, rad, fill)
        canvas.drawRoundRect(cx + g, cy + g, cx + u * 0.55f + g, cy + u * 0.55f + g, rad, rad, fill)
        canvas.drawRoundRect(cx + u * 0.55f + g, cy + u * 0.55f + g, cx + u + g, cy + u + g, rad, rad, fill)
    }
}
