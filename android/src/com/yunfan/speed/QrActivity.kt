package com.yunfan.speed

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.hardware.Camera
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.Result
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 扫码：只接受订阅链接（或单个 vless 链接）。
 *
 * 相机预览按真实比例居中留黑边，叠加四角朱砂取景框，支持相册选图。
 */
class QrActivity : Activity(), SurfaceHolder.Callback, Camera.PreviewCallback {

    companion object {
        private const val TAG = "YunFan"
        private const val DUMP_FRAMES = false
    }

    @Volatile
    private var camera: Camera? = null
    private lateinit var preview: SurfaceView
    private lateinit var previewBox: AspectFrame
    private lateinit var hint: TextView
    private lateinit var menu: SideMenu
    private var handled = false
    @Volatile
    private var holderRef: SurfaceHolder? = null
    @Volatile
    private var surfaceAlive = false
    private val camGen = AtomicInteger(0)
    private val reader = QRCodeReader()
    private val camExec = Executors.newSingleThreadExecutor()
    private val decoder = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private val ui = Handler(Looper.getMainLooper())
    private var frames = 0
    @Volatile
    private var previewW = 0
    @Volatile
    private var previewH = 0
    private var focusTask: Runnable? = null

    override fun finish() {
        super.finish()
        NavTransition.close(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        Ink.edgeToEdge(this)
        intent.getStringExtra("url")?.let { onScanned(it) }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            // 等页面淡入转场稳定后再弹系统相机权限，避免与动画碰撞
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed &&
                    checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA), 7)
                }
            }, 180)
        }
    }

    override fun onDestroy() {
        surfaceAlive = false
        holderRef = null
        camGen.incrementAndGet()
        focusTask?.let { ui.removeCallbacks(it) }
        camExec.execute { releaseCameraNow() }
        camExec.shutdown()
        decoder.shutdownNow()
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
        col.addView(PageBar.build(this, menu, "扫码添加订阅"))
        col.addView(Views.space(this, 6f))
        col.addView(Views.text(this, "对准订阅二维码，识别后会自动拉取并覆盖原订阅", Ink.T_AUX, Ink.INK3, Ink.serif))
        col.addView(Views.space(this, 12f))

        val frame = FrameLayout(this).apply {
            background = Ink.roundRect(this@QrActivity, 0xFF15140F.toInt(), 18f, Ink.LINE, 0.9f)
            clipToOutline = true
            Ink.elevate(this, 3f)
        }
        previewBox = AspectFrame(this).apply { ratio = 9f / 16f }
        preview = SurfaceView(this)
        preview.holder.addCallback(this)
        previewBox.addView(preview, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        frame.addView(previewBox, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        // 四角朱砂取景框叠加层
        frame.addView(ScannerOverlay(this), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        col.addView(frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        col.addView(Views.space(this, 12f))
        hint = Views.text(this, "还没有开始取景…", Ink.T_AUX, Ink.INK2, Ink.serif).apply {
            gravity = Gravity.CENTER
        }
        col.addView(hint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        col.addView(Views.space(this, 12f))

        // 相册选图按钮：圆角浮卡式按钮，留高避开底部手势区
        val albumBtn = Views.outlineButton(this, "从相册选取二维码", Ink.SEAL, 0x66B0372B) {
            pickImage()
        }.apply {
            setPadding(0, Ink.dp(this@QrActivity, 12f), 0, Ink.dp(this@QrActivity, 12f))
            background = Ink.ripple(Ink.roundRect(this@QrActivity, Ink.PAPER_CARD, 14f, 0x66B0372B, 1.0f))
            Ink.elevate(this, 1.5f)
        }
        col.addView(albumBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        Ink.insetPadding(col, Ink.dp(this, 20f), Ink.dp(this, 10f), Ink.dp(this, 28f))
        menu.attach(root)
        return root
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                holderRef?.let { if (surfaceAlive) scheduleOpenCamera(it) }
            } else {
                hint.text = "没有相机权限，可点下方从相册选取二维码"
            }
        }
    }

    // ─────────── 相机（全后台线程启停，切页首帧零阻塞） ───────────
    override fun surfaceCreated(holder: SurfaceHolder) {
        holderRef = holder
        surfaceAlive = true
        scheduleOpenCamera(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        holderRef = holder
        surfaceAlive = true
        if (camera == null) scheduleOpenCamera(holder)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceAlive = false
        holderRef = null
        camGen.incrementAndGet()
        stopFocusLoop()
        camExec.execute { releaseCameraNow() }
    }

    private fun scheduleOpenCamera(holder: SurfaceHolder) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val token = camGen.incrementAndGet()
        camExec.execute {
            if (token != camGen.get() || !surfaceAlive || isFinishing || isDestroyed) return@execute
            if (camera != null) return@execute
            try {
                val cam = Camera.open()
                if (token != camGen.get() || !surfaceAlive || isFinishing || isDestroyed) {
                    runCatching { cam.release() }
                    return@execute
                }
                val p = cam.parameters
                val size = pickPreviewSize(p)
                if (size != null) {
                    p.setPreviewSize(size.width, size.height)
                    previewW = size.width
                    previewH = size.height
                } else {
                    p.previewSize?.let {
                        previewW = it.width
                        previewH = it.height
                    }
                }
                val modes = try {
                    p.supportedFocusModes ?: emptyList<String>()
                } catch (_: Throwable) {
                    emptyList()
                }
                p.focusMode = when {
                    modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) ->
                        Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                    modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO) ->
                        Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
                    modes.contains(Camera.Parameters.FOCUS_MODE_AUTO) ->
                        Camera.Parameters.FOCUS_MODE_AUTO
                    else -> p.focusMode
                }
                p.previewFormat = android.graphics.ImageFormat.NV21
                cam.parameters = p
                cam.setDisplayOrientation(90)
                if (token != camGen.get() || !surfaceAlive || isFinishing || isDestroyed) {
                    runCatching { cam.release() }
                    return@execute
                }
                cam.setPreviewDisplay(holder)
                cam.setPreviewCallback(this)
                cam.startPreview()
                camera = cam
                val supportsAutoFocus = modes.contains(Camera.Parameters.FOCUS_MODE_AUTO)
                Log.i(TAG, "camera ${previewW}x${previewH} focus=${p.focusMode}")
                ui.post {
                    if (!isFinishing && !isDestroyed && surfaceAlive) {
                        hint.text = "把二维码放进取景框内"
                        if (supportsAutoFocus) startFocusLoop()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "相机打开失败", t)
                ui.post {
                    if (!isFinishing && !isDestroyed) {
                        hint.text = "相机打开失败：${t.message}"
                    }
                }
            }
        }
    }

    private fun pickPreviewSize(p: Camera.Parameters): Camera.Size? {
        val sizes = try {
            p.supportedPreviewSizes ?: return null
        } catch (_: Throwable) {
            return null
        }
        if (sizes.isEmpty()) return null
        val ok = sizes.filter { it.width in 640..1440 }
        val wide = ok.filter { Math.abs(it.width.toFloat() / it.height - 16f / 9f) < 0.12f }
        return wide.maxByOrNull { it.width * it.height }
            ?: ok.maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }
    }

    private fun startFocusLoop() {
        stopFocusLoop()
        val task = object : Runnable {
            override fun run() {
                if (!surfaceAlive || isFinishing || isDestroyed) return
                camExec.execute {
                    try {
                        camera?.autoFocus { _, _ -> }
                    } catch (_: Throwable) {
                    }
                }
                ui.postDelayed(this, 2500)
            }
        }
        focusTask = task
        ui.postDelayed(task, 800)
    }

    private fun stopFocusLoop() {
        focusTask?.let { ui.removeCallbacks(it) }
        focusTask = null
    }

    private fun releaseCameraNow() {
        camera?.let {
            runCatching { it.setPreviewCallback(null) }
            runCatching { it.stopPreview() }
            runCatching { it.release() }
        }
        camera = null
    }

    override fun onPreviewFrame(data: ByteArray?, cam: Camera?) {
        if (handled || data == null) return
        frames++
        if (frames % 3 != 0) return
        if (!busy.compareAndSet(false, true)) return
        val w = previewW
        val h = previewH
        if (w <= 0 || h <= 0 || data.size < w * h) {
            busy.set(false)
            return
        }
        val copy = data.copyOf()
        val n = frames
        decoder.execute {
            try {
                if (DUMP_FRAMES && n <= 12) dump(copy, w, h, n)
                val text = decodeFrame(copy, w, h)
                if (text != null) {
                    Log.i(TAG, "QR 命中（第 $n 帧）")
                    handled = true
                    ui.post { onScanned(text) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "解码异常", t)
            } finally {
                busy.set(false)
            }
        }
    }

    private fun decodeFrame(data: ByteArray, w: Int, h: Int): String? {
        val stride = run {
            val s = (data.size * 2 / 3) / h
            if (s >= w && s - w < 64) s else w
        }
        for (rot in intArrayOf(0, 90, 270)) {
            val src = luminance(data, stride, w, h, rot) ?: continue
            decodeSource(src)?.let { return it }
            decodeSource(src.invert())?.let { return it }
        }
        return null
    }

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

    private fun luminance(data: ByteArray, stride: Int, w: Int, h: Int, rot: Int): LuminanceSource? {
        return try {
            when (rot) {
                0 -> PlanarYUVLuminanceSource(data, stride, h, 0, 0, w, h, false)
                90, 270 -> {
                    val out = ByteArray(w * h)
                    if (rot == 90) {
                        for (y in 0 until h) {
                            val row = y * stride
                            for (x in 0 until w) out[x * h + (h - 1 - y)] = data[row + x]
                        }
                    } else {
                        for (y in 0 until h) {
                            val row = y * stride
                            for (x in 0 until w) out[(w - 1 - x) * h + y] = data[row + x]
                        }
                    }
                    PlanarYUVLuminanceSource(out, h, w, 0, 0, h, w, false)
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun dump(data: ByteArray, w: Int, h: Int, n: Int) {
        try {
            val f = java.io.File(filesDir, "qrframes")
            f.mkdirs()
            java.io.File(f, "frame-$n-${w}x$h.y").writeBytes(data.copyOf(w * h))
        } catch (_: Throwable) {
        }
    }

    private fun onScanned(text: String) {
        Toast.makeText(this, "已识别", Toast.LENGTH_SHORT).show()
        if (text.startsWith("vless://", true) || text.startsWith("hysteria2://", true) || text.startsWith("hy2://", true)) {
            val list = ProxyStore.parseVless(text)
            if (list.isEmpty()) {
                toast("链接解析失败"); handled = false; return
            }
            ProxyStore.saveNodes(this, list)
            VpnController.restartIfNodeChanged(this, "节点已更新并重连")
            finish()
            return
        }
        if (!text.startsWith("https://", true)) {
            toast(if (text.startsWith("http://", true)) "仅支持 HTTPS 订阅链接以保障传输安全" else "这不是订阅链接")
            handled = false
            return
        }
        submit(text)
    }

    private fun submit(url: String) {
        hint.text = "正在拉取订阅…"
        Thread {
            ProxyStore.prefs(this).edit().putString("sub_url", url).apply()
            val r = ProxyStore.fetchSubscription(this, url, force = true)
            if (r.ok) VpnController.restartIfNodeChanged(this)
            ui.post {
                toast(if (r.ok) r.message else "${r.message}\n可重新扫码或从相册选取")
                if (r.ok) finish() else {
                    handled = false
                    hint.text = "把二维码放进取景框内"
                }
            }
        }.start()
    }

    // ─────────── 相册（系统选择器单图临时授权，免存储权限） ───────────
    private fun pickImage() {
        try {
            val i = if (android.os.Build.VERSION.SDK_INT >= 33) {
                Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
            } else {
                Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).setType("image/*")
            }
            startActivityForResult(i, 21)
        } catch (_: Throwable) {
            try {
                val fallback = Intent(Intent.ACTION_GET_CONTENT)
                    .setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                startActivityForResult(fallback, 21)
            } catch (t: Throwable) {
                toast("打不开相册：${t.message}")
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 21 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        hint.text = "正在识别相册图片…"
        decoder.execute {
            val text = try {
                decodeBitmap(uri)
            } catch (t: Throwable) {
                Log.w(TAG, "相册解码异常", t)
                null
            }
            ui.post {
                if (!isFinishing && !isDestroyed) {
                    if (text != null) {
                        handled = true
                        onScanned(text)
                    } else {
                        toast("这张图里没有识别到二维码，换一张试试")
                        hint.text = "把二维码放进取景框内"
                    }
                }
            }
        }
    }

    private fun decodeBitmap(uri: Uri): String? {
        val cr = contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var scale = 1
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        // 保留足够像素给双线性滤波平滑拍屏摩尔纹，同时控制内存占用
        while (maxDim / scale > 2048) scale *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = scale
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val base = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        try {
            val baseMax = maxOf(base.width, base.height)
            // 多尺度双线性降采样：1024px 可平滑拍屏子像素摩尔纹，720px 处理高噪大图，原图兜底精细小码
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
            base.recycle()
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

/** 按固定宽高比测量自己的容器：给相机预览留黑边，避免画面被拉伸。 */
class AspectFrame(ctx: Context) : FrameLayout(ctx) {
    var ratio = 9f / 16f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        val availH = MeasureSpec.getSize(heightMeasureSpec)
        var vw = availW
        var vh = (vw / ratio).toInt()
        if (vh > availH) {
            vh = availH
            vw = (vh * ratio).toInt()
        }
        setMeasuredDimension(vw, vh)
        for (i in 0 until childCount) {
            getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec(vw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(vh, MeasureSpec.EXACTLY)
            )
        }
    }
}

/** 扫码取景引导框：柔和遮罩 + 居中圆角四角朱砂角标。 */
class ScannerOverlay(ctx: Context) : View(ctx) {
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x52000000 }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1f)
        color = 0x44FFFDF8
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 3.2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Ink.SEAL_LIGHT
    }
    private val rect = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val side = minOf(w, h) * 0.64f
        val l = (w - side) / 2f
        val t = (h - side) / 2f
        val r = l + side
        val b = t + side
        val cr = Ink.dpf(context, 14f)

        // 四周柔暗遮罩
        canvas.drawRect(0f, 0f, w, t, maskPaint)
        canvas.drawRect(0f, b, w, h, maskPaint)
        canvas.drawRect(0f, t, l, b, maskPaint)
        canvas.drawRect(r, t, w, b, maskPaint)

        rect.set(l, t, r, b)
        canvas.drawRoundRect(rect, cr, cr, framePaint)

        // 四角圆润朱砂标线
        val len = Ink.dpf(context, 24f)
        fun drawCorner(x1: Float, y1: Float, mx: Float, my: Float, x2: Float, y2: Float) {
            path.reset()
            path.moveTo(x1, y1)
            path.quadTo(mx, my, x2, y2)
        }
        // 左上
        canvas.drawLine(l, t + len, l, t + cr, cornerPaint)
        drawCorner(l, t + cr, l, t, l + cr, t); canvas.drawPath(path, cornerPaint)
        canvas.drawLine(l + cr, t, l + len, t, cornerPaint)
        // 右上
        canvas.drawLine(r - len, t, r - cr, t, cornerPaint)
        drawCorner(r - cr, t, r, t, r, t + cr); canvas.drawPath(path, cornerPaint)
        canvas.drawLine(r, t + cr, r, t + len, cornerPaint)
        // 左下
        canvas.drawLine(l, b - len, l, b - cr, cornerPaint)
        drawCorner(l, b - cr, l, b, l + cr, b); canvas.drawPath(path, cornerPaint)
        canvas.drawLine(l + cr, b, l + len, b, cornerPaint)
        // 右下
        canvas.drawLine(r - len, b, r - cr, b, cornerPaint)
        drawCorner(r - cr, b, r, b, r, b - cr); canvas.drawPath(path, cornerPaint)
        canvas.drawLine(r, b - cr, r, b - len, cornerPaint)
    }
}
