package com.yunfan.speed

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.sin

/**
 * 悬浮播放器栏左侧圆形连接按钮：
 * - 贴合胶囊悬浮栏左侧圆弧（与外框同心）；
 * - 仅两种文本态：「连接」/「断开」；
 * - IDLE：朱砂立体圆印「连接」；
 * - CONNECTING：深朱砂 + 外圈旋扫光弧「连接」；
 * - CONNECTED：翡翠绿立体圆印 + 轻柔呼吸环「断开」。
 */
class ConnectButton(ctx: Context) : View(ctx) {

    enum class Mode { IDLE, CONNECTING, CONNECTED }

    var mode: Mode = Mode.IDLE
        set(v) {
            if (field != v) {
                field = v
                syncAnim()
                invalidate()
            }
        }

    private var phase = 0f
    private var animator: ValueAnimator? = null

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.4f)
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 2.4f)
        strokeCap = Paint.Cap.ROUND
        color = 0xE8FFFDF8.toInt()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 0.85f)
        color = 0x48FFFDF8
    }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
        color = Ink.PAPER_CARD
    }
    private val oval = RectF()

    init {
        isClickable = true
        isFocusable = true
    }

    private fun syncAnim() {
        animator?.cancel()
        animator = null
        when (mode) {
            Mode.CONNECTING -> {
                animator = ValueAnimator.ofFloat(0f, 360f).apply {
                    duration = 1050
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
            Mode.CONNECTED -> {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 2600
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
            Mode.IDLE -> phase = 0f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animator == null && mode != Mode.IDLE) syncAnim()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator?.cancel()
        animator = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = Ink.dp(context, 52f)
        setMeasuredDimension(resolveSize(s, widthMeasureSpec), resolveSize(s, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val coreR = maxR - Ink.dpf(context, if (isPressed) 2.2f else 1.2f)
        val breath = if (mode == Mode.CONNECTED) 0.5f + 0.5f * sin(phase * Math.PI * 2.0).toFloat() else 0f

        // 立体径向渐变圆印核心
        val colors = when (mode) {
            Mode.CONNECTED -> intArrayOf(Ink.JADE_LIGHT, Ink.JADE, Ink.JADE_DEEP)
            Mode.CONNECTING -> intArrayOf(Ink.SEAL, Ink.SEAL_DEEP)
            Mode.IDLE -> intArrayOf(Ink.SEAL_LIGHT, Ink.SEAL, Ink.SEAL_DEEP)
        }
        val stops = if (colors.size == 3) floatArrayOf(0f, 0.58f, 1f) else floatArrayOf(0f, 1f)
        fill.shader = RadialGradient(
            cx - coreR * 0.25f, cy - coreR * 0.30f, coreR * 1.45f,
            colors, stops, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, fill)
        fill.shader = null

        // 内圈极细高光
        canvas.drawCircle(cx, cy, coreR - Ink.dpf(context, 2.0f), rim)

        // 已连接轻呼吸外细环
        if (mode == Mode.CONNECTED) {
            ring.color = Ink.JADE_LIGHT
            ring.alpha = (80 + (breath * 110).toInt()).coerceIn(0, 255)
            canvas.drawCircle(cx, cy, maxR - Ink.dpf(context, 0.8f), ring)
        }

        // 连接中旋扫光弧
        if (mode == Mode.CONNECTING) {
            val arcR = coreR - Ink.dpf(context, 2.2f)
            oval.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            canvas.drawArc(oval, phase - 90f, 110f, false, sweepPaint)
        }

        // 双态文字：连接 / 断开
        val label = if (mode == Mode.CONNECTED) "断开" else "连接"
        txt.textSize = Ink.sp(context, 14f)
        txt.letterSpacing = 0.06f
        val fm = txt.fontMetrics
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, txt)
        txt.letterSpacing = 0f
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                invalidate()
                animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).start()
            }
            MotionEvent.ACTION_UP -> {
                isPressed = false
                invalidate()
                animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                invalidate()
                animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * 首页底部悬浮播放器栏：
 * - 胶囊圆角浮卡，左侧贴合边缘的圆形「连接/断开」按钮；
 * - 中部仅展示当前选中节点名称；
 * - 右侧三枚圆形图标：CF 优选（Cloudflare 橙黄云朵）、TCPing、真连接延迟；
 * - IP 优选进行中整栏从左到右覆盖填充「正在进行IP优选」，填满即表示完成。
 */
class FloatingPlayerBar(ctx: Context) : FrameLayout(ctx) {

    val connectBtn: ConnectButton
    val nodeName: TextView
    val cfBtn: CfOptIcon
    val tcpBtn: ActionCircleIcon
    val realBtn: ActionCircleIcon
    private val optOverlay: OptProgressOverlay
    private var lastState = -1

    init {
        background = Ink.roundRect(ctx, Ink.PAPER_CARD, 30f, Ink.LINE, 0.95f)
        Ink.elevate(this, 8f, 0x3A5C4528)
        clipChildren = true
        clipToPadding = false

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ink.dp(ctx, 4f), Ink.dp(ctx, 4f),
                Ink.dp(ctx, 10f), Ink.dp(ctx, 4f)
            )
        }

        connectBtn = ConnectButton(ctx)
        row.addView(connectBtn, LinearLayout.LayoutParams(Ink.dp(ctx, 52f), Ink.dp(ctx, 52f)))

        nodeName = Views.text(ctx, "尚未选择节点", 16f, Ink.INK, Ink.serifBold, 0.02f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(nodeName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = Ink.dp(ctx, 10f)
            rightMargin = Ink.dp(ctx, 6f)
        })

        val iconSize = Ink.dp(ctx, 36f)
        val iconGap = Ink.dp(ctx, 5f)
        cfBtn = CfOptIcon(ctx)
        tcpBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.TCP)
        realBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.REAL)

        row.addView(cfBtn, LinearLayout.LayoutParams(iconSize, iconSize))
        row.addView(tcpBtn, LinearLayout.LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })
        row.addView(realBtn, LinearLayout.LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })

        addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ink.dp(ctx, 60f)))

        optOverlay = OptProgressOverlay(ctx).apply {
            visibility = View.GONE
        }
        addView(optOverlay, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ink.dp(ctx, 60f)))
    }

    fun setConnectionState(stateCode: Int) {
        if (stateCode == lastState) return
        lastState = stateCode
        when (stateCode) {
            2 -> {
                connectBtn.mode = ConnectButton.Mode.CONNECTED
                background = Ink.roundRect(context, Ink.PAPER_CARD, 30f, 0x662F6F55, 1.05f)
            }
            1 -> {
                connectBtn.mode = ConnectButton.Mode.CONNECTING
                background = Ink.roundRect(context, Ink.PAPER_CARD, 30f, 0x66B0372B, 1.05f)
            }
            else -> {
                connectBtn.mode = ConnectButton.Mode.IDLE
                background = Ink.roundRect(context, Ink.PAPER_CARD, 30f, Ink.LINE, 0.95f)
            }
        }
    }

    fun setLatencyBusy(busy: Boolean) {
        tcpBtn.alpha = if (busy) 0.42f else 1f
        realBtn.alpha = if (busy) 0.42f else 1f
    }

    fun setCfActive(active: Boolean) {
        cfBtn.active = active
    }

    fun setOnOptOverlayClickListener(l: OnClickListener) {
        optOverlay.setOnClickListener(l)
    }

    fun showOptProgress(fraction: Float) {
        if (optOverlay.visibility != View.VISIBLE) {
            optOverlay.visibility = View.VISIBLE
        }
        optOverlay.fraction = fraction
    }

    fun hideOptProgress() {
        optOverlay.fraction = 0f
        optOverlay.visibility = View.GONE
    }
}

/** Cloudflare 橙黄主题优选图标：经典橙黄云朵 + 朝阳光线，已优选态带边框高亮与角标。 */
class CfOptIcon(ctx: Context) : View(ctx) {

    var active: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFBAD41.toInt()
    }
    private val cloudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ink.PAPER_CARD
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFF6821F.toInt()
    }
    private val cloudPath = Path()
    private val rect = RectF()
    private var cloudShader: Shader? = null

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "CF优选"
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        cloudShader = LinearGradient(
            w * 0.18f, h * 0.28f, w * 0.84f, h * 0.76f,
            0xFFFBAD41.toInt(), 0xFFF38020.toInt(),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f - Ink.dpf(context, 1f)

        // 暖橙底圆 + 细边
        bgPaint.color = if (active) 0x34F6821F else 0x1AF6821F
        canvas.drawCircle(cx, cy, r, bgPaint)
        strokePaint.color = if (active) 0xFFF6821F.toInt() else 0x58F6821F
        strokePaint.strokeWidth = Ink.dpf(context, if (active) 1.35f else 0.9f)
        canvas.drawCircle(cx, cy, r, strokePaint)

        // 右上角 CF 朝阳短光线（橙黄色）
        rayPaint.strokeWidth = Ink.dpf(context, 1.35f)
        val sunCx = w * 0.68f
        val sunCy = h * 0.42f
        val angles = doubleArrayOf(-75.0, -38.0, -5.0)
        for (deg in angles) {
            val rad = Math.toRadians(deg)
            val r1 = w * 0.11f
            val r2 = w * 0.19f
            canvas.drawLine(
                sunCx + (cos(rad) * r1).toFloat(),
                sunCy + (sin(rad) * r1).toFloat(),
                sunCx + (cos(rad) * r2).toFloat(),
                sunCy + (sin(rad) * r2).toFloat(),
                rayPaint
            )
        }

        // Cloudflare 风格不对称云朵剪影
        cloudPath.reset()
        val baseY = h * 0.70f
        cloudPath.moveTo(w * 0.25f, baseY)
        cloudPath.lineTo(w * 0.76f, baseY)
        // 右侧小云弧
        rect.set(w * 0.64f, h * 0.48f, w * 0.85f, baseY)
        cloudPath.arcTo(rect, 90f, -185f, false)
        // 中部高云弧
        rect.set(w * 0.34f, h * 0.32f, w * 0.70f, h * 0.68f)
        cloudPath.arcTo(rect, -10f, -165f, false)
        // 左侧低云弧
        rect.set(w * 0.17f, h * 0.48f, w * 0.42f, baseY)
        cloudPath.arcTo(rect, -110f, -160f, false)
        cloudPath.close()

        cloudPaint.shader = cloudShader
        canvas.drawPath(cloudPath, cloudPaint)
        cloudPaint.shader = null

        // 已优选角标圆点
        if (active) {
            val dx = w * 0.81f
            val dy = h * 0.21f
            canvas.drawCircle(dx, dy, Ink.dpf(context, 4.1f), dotRingPaint)
            canvas.drawCircle(dx, dy, Ink.dpf(context, 2.7f), dotPaint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.90f).scaleY(0.90f).setDuration(75).start()
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/** 悬浮栏右侧延迟测速圆形图标（TCPing 脉冲波 / 真连接地球仪）。 */
class ActionCircleIcon(ctx: Context, private val kind: Kind) : View(ctx) {

    enum class Kind { TCP, REAL }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ink.PAPER_SUB
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 0.85f)
        color = Ink.LINE
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.65f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = if (kind == Kind.TCP) Ink.SEAL else Ink.JADE
    }
    private val path = Path()
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        contentDescription = if (kind == Kind.TCP) "TCPing" else "真连接延迟"
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f - Ink.dpf(context, 1f)

        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        when (kind) {
            Kind.TCP -> {
                // 脉冲心跳波（TCP Ping）
                path.reset()
                path.moveTo(w * 0.21f, cy + h * 0.02f)
                path.lineTo(w * 0.34f, cy + h * 0.02f)
                path.lineTo(w * 0.43f, cy - h * 0.20f)
                path.lineTo(w * 0.54f, cy + h * 0.21f)
                path.lineTo(w * 0.64f, cy - h * 0.08f)
                path.lineTo(w * 0.70f, cy + h * 0.02f)
                path.lineTo(w * 0.79f, cy + h * 0.02f)
                canvas.drawPath(path, iconPaint)
            }
            Kind.REAL -> {
                // 地球经纬线（真连接端到端延迟）
                val gr = minOf(w, h) * 0.26f
                canvas.drawCircle(cx, cy, gr, iconPaint)
                rect.set(cx - gr * 0.46f, cy - gr, cx + gr * 0.46f, cy + gr)
                canvas.drawOval(rect, iconPaint)
                canvas.drawLine(cx - gr, cy, cx + gr, cy, iconPaint)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.90f).scaleY(0.90f).setDuration(75).start()
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * 覆盖整个悬浮播放器栏的 IP 优选进度条：
 * 从左到右以 Cloudflare 橙黄渐变填充，「正在进行IP优选」文字随进度边缘逐像素同步反白。
 */
class OptProgressOverlay(ctx: Context) : View(ctx) {

    private var shown = 0f
    private var target = 0f

    private val tick = object : Runnable {
        override fun run() {
            val d = target - shown
            if (d <= 0.002f) {
                shown = target
                invalidate()
                return
            }
            shown += d * 0.22f
            if (shown > target) shown = target
            invalidate()
            if (shown < target - 0.002f) postOnAnimation(this)
        }
    }

    var fraction: Float
        get() = target
        set(v) {
            val t = v.coerceIn(0f, 1f)
            if (t <= shown) {
                shown = t
                target = t
                invalidate()
                return
            }
            target = t
            removeCallbacks(tick)
            postOnAnimation(tick)
        }

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFF7EB.toInt()
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.15f)
        color = 0x99F6821F.toInt()
    }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
        textSize = Ink.sp(ctx, 15f)
        letterSpacing = 0.08f
    }
    private val rect = RectF()
    private var fillShader: Shader? = null

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fillShader = if (w > 0) {
            LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                0xFFFBAD41.toInt(), 0xFFF38020.toInt(),
                Shader.TileMode.CLAMP
            )
        } else null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(tick)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        val inset = Ink.dpf(context, 0.7f)
        rect.set(inset, inset, w - inset, h - inset)

        canvas.drawRoundRect(rect, r, r, basePaint)

        val edge = w * shown
        if (edge > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, edge, h)
            fillPaint.shader = fillShader
            canvas.drawRoundRect(rect, r, r, fillPaint)
            fillPaint.shader = null
            canvas.restore()
        }

        canvas.drawRoundRect(rect, r, r, strokePaint)

        val text = "正在进行IP优选"
        val fm = txtPaint.fontMetrics
        val by = h / 2f - (fm.ascent + fm.descent) / 2f
        if (edge < w) {
            canvas.save()
            canvas.clipRect(edge, 0f, w, h)
            txtPaint.color = 0xFFC95F08.toInt()
            canvas.drawText(text, w / 2f, by, txtPaint)
            canvas.restore()
        }
        if (edge > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, edge, h)
            txtPaint.color = Ink.PAPER_CARD
            canvas.drawText(text, w / 2f, by, txtPaint)
            canvas.restore()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
