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
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 悬浮栏左侧大号圆形连接按钮（直径 104dp，半径 52dp）：
 * - 常规态仅两种文本：「连接」/「断开」；
 * - IDLE：朱砂立体圆印「连接」；
 * - CONNECTING：深朱砂 + 外圈旋扫光弧「连接」；
 * - CONNECTED：翡翠绿立体圆印 + 轻柔呼吸环「断开」；
 * - IP 优选进行中：如水桶注水般由下至上以 Cloudflare 橙黄水波填满整个圆，水面持续上下波动。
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

    var optRunning: Boolean = false
        private set

    private var shownOpt = 0f
    private var targetOpt = 0f
    private var wavePhase = 0f
    private var waveAnim: ValueAnimator? = null

    private val optTick = object : Runnable {
        override fun run() {
            val d = targetOpt - shownOpt
            if (d <= 0.002f) {
                shownOpt = targetOpt
                invalidate()
                return
            }
            shownOpt += d * 0.20f
            if (shownOpt > targetOpt) shownOpt = targetOpt
            invalidate()
            if (shownOpt < targetOpt - 0.002f) postOnAnimation(this)
        }
    }

    private var phase = 0f
    private var animator: ValueAnimator? = null

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 2.0f)
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 3.2f)
        strokeCap = Paint.Cap.ROUND
        color = 0xECFFFDF8.toInt()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.15f)
        color = 0x52FFFDF8
    }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
        color = Ink.PAPER_CARD
    }
    private val subTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.monoBold
        textAlign = Paint.Align.CENTER
    }
    private val bucketBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFF7EB.toInt()
    }
    private val bucketBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.6f)
        color = 0xAAF6821F.toInt()
    }
    private val backWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x80FBAD41.toInt()
    }
    private val frontWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val oval = RectF()
    private val circleClip = Path()
    private val backWavePath = Path()
    private val frontWavePath = Path()

    init {
        isClickable = true
        isFocusable = true
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Ink.PAPER_CARD)
        }
        Ink.elevate(this, 8f, 0x385C4528)
    }

    fun showOptProgress(fraction: Float) {
        val t = fraction.coerceIn(0f, 1f)
        if (!optRunning) {
            optRunning = true
            shownOpt = t
            targetOpt = t
            startWaveAnim()
            invalidate()
            return
        }
        if (t <= shownOpt) {
            shownOpt = t
            targetOpt = t
            invalidate()
        } else {
            targetOpt = t
            removeCallbacks(optTick)
            postOnAnimation(optTick)
        }
    }

    fun hideOptProgress() {
        if (!optRunning) return
        optRunning = false
        shownOpt = 0f
        targetOpt = 0f
        removeCallbacks(optTick)
        waveAnim?.cancel()
        waveAnim = null
        invalidate()
    }

    private fun startWaveAnim() {
        if (waveAnim != null && waveAnim!!.isRunning) return
        waveAnim = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 1350L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                wavePhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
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
                    duration = 2800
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
        if (optRunning) startWaveAnim()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator?.cancel()
        animator = null
        waveAnim?.cancel()
        waveAnim = null
        removeCallbacks(optTick)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = Ink.dp(context, 104f)
        setMeasuredDimension(resolveSize(s, widthMeasureSpec), resolveSize(s, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val coreR = maxR - Ink.dpf(context, if (isPressed) 3.2f else 1.5f)

        if (optRunning) {
            drawBucketFill(canvas, cx, cy, coreR)
            return
        }

        val breath = if (mode == Mode.CONNECTED) 0.5f + 0.5f * sin(phase * Math.PI * 2.0).toFloat() else 0f

        // 立体径向渐变圆印核心
        val colors = when (mode) {
            Mode.CONNECTED -> intArrayOf(0xFF4BA580.toInt(), Ink.JADE, Ink.JADE_DEEP)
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
        canvas.drawCircle(cx, cy, coreR - Ink.dpf(context, 3.2f), rim)

        // 已连接轻呼吸外细环
        if (mode == Mode.CONNECTED) {
            ring.color = Ink.JADE_LIGHT
            ring.alpha = (85 + (breath * 115).toInt()).coerceIn(0, 255)
            canvas.drawCircle(cx, cy, maxR - Ink.dpf(context, 0.9f), ring)
        }

        // 连接中旋扫光弧
        if (mode == Mode.CONNECTING) {
            val arcR = coreR - Ink.dpf(context, 3.6f)
            oval.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            canvas.drawArc(oval, phase - 90f, 115f, false, sweepPaint)
        }

        // 双态文字：连接 / 断开
        val label = if (mode == Mode.CONNECTED) "断开" else "连接"
        txt.color = Ink.PAPER_CARD
        txt.textSize = Ink.sp(context, 25f)
        txt.letterSpacing = 0.08f
        val fm = txt.fontMetrics
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, txt)
        txt.letterSpacing = 0f
    }

    /** IP 优选水桶注水动效：双层正弦波液面上下波动，随进度从底部上升至完全填满整个圆。 */
    private fun drawBucketFill(canvas: Canvas, cx: Float, cy: Float, coreR: Float) {
        val left = cx - coreR
        val right = cx + coreR
        val top = cy - coreR
        val bottom = cy + coreR
        val dia = coreR * 2f

        // 接近 0% 或 100% 时平滑收拢波幅，确保起止贴合底缘与完全注满顶缘
        val edgeDamp = sin(shownOpt.coerceIn(0f, 1f) * PI).toFloat().coerceIn(0f, 1f)
        val amp = Ink.dpf(context, 5.8f) * (0.25f + 0.75f * edgeDamp)
        val effectiveAmp = if (shownOpt >= 0.995f || shownOpt <= 0.002f) 0f else amp
        val waterY = bottom - shownOpt * dia

        circleClip.reset()
        circleClip.addCircle(cx, cy, coreR, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(circleClip)

        // 空桶暖白底
        canvas.drawCircle(cx, cy, coreR, bucketBgPaint)

        // 构造前后两层水波路径
        val steps = 36
        val dx = dia / steps
        val freq = (2.0 * PI / (dia * 0.95f)).toFloat()

        backWavePath.reset()
        backWavePath.moveTo(left, bottom + Ink.dpf(context, 4f))
        for (i in 0..steps) {
            val x = left + i * dx
            val y = waterY + sin(x * freq * 0.88f - wavePhase * 1.15f + 1.6f) * (effectiveAmp * 0.85f)
            backWavePath.lineTo(x, y)
        }
        backWavePath.lineTo(right, bottom + Ink.dpf(context, 4f))
        backWavePath.close()
        canvas.drawPath(backWavePath, backWavePaint)

        frontWavePath.reset()
        frontWavePath.moveTo(left, bottom + Ink.dpf(context, 4f))
        for (i in 0..steps) {
            val x = left + i * dx
            val y = waterY + sin(x * freq + wavePhase) * effectiveAmp
            frontWavePath.lineTo(x, y)
        }
        frontWavePath.lineTo(right, bottom + Ink.dpf(context, 4f))
        frontWavePath.close()

        frontWavePaint.shader = LinearGradient(
            cx, (waterY - effectiveAmp).coerceAtLeast(top), cx, bottom,
            0xFFFBAD41.toInt(), 0xFFF38020.toInt(),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(frontWavePath, frontWavePaint)
        frontWavePaint.shader = null

        // 水面上下逐像素反白文字（「优选」+ 实时百分比）
        val pct = "${(shownOpt * 100f).toInt().coerceIn(0, 100)}%"
        txt.textSize = Ink.sp(context, 18f)
        txt.letterSpacing = 0.06f
        subTxt.textSize = Ink.sp(context, 14f)
        val mainY = cy - Ink.dpf(context, 3f)
        val subY = cy + Ink.dpf(context, 17f)

        // 未被水淹没部分：深橙字
        txt.color = 0xFFC95F08.toInt()
        subTxt.color = 0xFFC95F08.toInt()
        canvas.drawText("优选", cx, mainY, txt)
        canvas.drawText(pct, cx, subY, subTxt)

        // 被水淹没部分：按前景水波曲线裁剪为纯白字
        canvas.save()
        canvas.clipPath(frontWavePath)
        txt.color = Ink.PAPER_CARD
        subTxt.color = Ink.PAPER_CARD
        canvas.drawText("优选", cx, mainY, txt)
        canvas.drawText(pct, cx, subY, subTxt)
        canvas.restore()

        txt.letterSpacing = 0f
        canvas.restore()

        // 外圈橙色细描边
        canvas.drawCircle(cx, cy, coreR, bucketBorderPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                invalidate()
                animate().scaleX(0.94f).scaleY(0.94f).setDuration(85).start()
            }
            MotionEvent.ACTION_UP -> {
                isPressed = false
                invalidate()
                animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                invalidate()
                animate().scaleX(1f).scaleY(1f).setDuration(150).start()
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
 * 首页底部悬浮栏：
 * - 左侧：直径 104dp 大号圆形连接按钮，悬浮于右侧胶囊条之上；
 * - 右侧：高度为按钮一半（52dp）的宣纸胶囊条，底缘与圆形按钮底部外切对齐；
 * - 右侧单行排布：选中节点名称 + 三枚与悬浮栏同底色的功能图标（CF优选、TCPing、真连接）。
 */
class FloatingPlayerBar(ctx: Context) : FrameLayout(ctx) {

    val connectBtn: ConnectButton
    val nodeName: TextView
    val cfBtn: CfOptIcon
    val tcpBtn: ActionCircleIcon
    val realBtn: ActionCircleIcon

    private val barCard: LinearLayout
    private var lastState = -1

    init {
        clipChildren = false
        clipToPadding = false

        val btnDia = Ink.dp(ctx, 104f)
        val barH = Ink.dp(ctx, 52f)
        val barRadius = Ink.dpf(ctx, 26f)

        // 右侧半高胶囊条：左缘起于圆心 x=52dp（恰好于底部 (52dp, 104dp) 与圆外切，左侧完全藏入圆形按钮下方）
        barCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ink.dp(ctx, 58f), 0,
                Ink.dp(ctx, 8f), 0
            )
            background = GradientDrawable().apply {
                setColor(Ink.PAPER_CARD)
                cornerRadii = floatArrayOf(0f, 0f, barRadius, barRadius, barRadius, barRadius, 0f, 0f)
                setStroke(Ink.dp(ctx, 0.9f).coerceAtLeast(1), Ink.LINE)
            }
            Ink.elevate(this, 5f, 0x305C4528)
        }

        nodeName = Views.text(ctx, "尚未选择节点", 16f, Ink.INK, Ink.serifBold, 0.02f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        barCard.addView(nodeName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = Ink.dp(ctx, 4f)
        })

        val iconSize = Ink.dp(ctx, 36f)
        val iconGap = Ink.dp(ctx, 2f)
        cfBtn = CfOptIcon(ctx)
        tcpBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.TCP)
        realBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.REAL)

        barCard.addView(cfBtn, LinearLayout.LayoutParams(iconSize, iconSize))
        barCard.addView(tcpBtn, LinearLayout.LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })
        barCard.addView(realBtn, LinearLayout.LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })

        addView(barCard, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, barH, Gravity.BOTTOM).apply {
            leftMargin = btnDia / 2
        })

        // 左侧圆形连接按钮（更高 Z 轴层级，自然叠压于胶囊条左缘之上，底部与胶囊条底缘严格外切）
        connectBtn = ConnectButton(ctx)
        addView(connectBtn, LayoutParams(btnDia, btnDia, Gravity.START or Gravity.BOTTOM))
    }

    fun setConnectionState(stateCode: Int) {
        if (stateCode == lastState) return
        lastState = stateCode
        connectBtn.mode = when (stateCode) {
            2 -> ConnectButton.Mode.CONNECTED
            1 -> ConnectButton.Mode.CONNECTING
            else -> ConnectButton.Mode.IDLE
        }
    }

    fun setLatencyBusy(busy: Boolean) {
        tcpBtn.alpha = if (busy) 0.40f else 1f
        realBtn.alpha = if (busy) 0.40f else 1f
    }

    fun setCfActive(active: Boolean) {
        cfBtn.active = active
    }

    fun showOptProgress(fraction: Float) {
        connectBtn.showOptProgress(fraction)
    }

    fun hideOptProgress() {
        connectBtn.hideOptProgress()
    }
}

/** Cloudflare 橙黄主题优选图标（底色与悬浮窗一致为 PAPER_CARD）。 */
class CfOptIcon(ctx: Context) : View(ctx) {

    var active: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ink.PAPER_CARD
    }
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
            w * 0.16f, h * 0.26f, w * 0.86f, h * 0.78f,
            0xFFFBAD41.toInt(), 0xFFF38020.toInt(),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f

        // 底色与悬浮窗一致
        canvas.drawCircle(cx, cy, r, bgPaint)

        // 右上角 CF 朝阳短光线（橙黄色）
        rayPaint.strokeWidth = Ink.dpf(context, 1.5f)
        val sunCx = w * 0.69f
        val sunCy = h * 0.40f
        val angles = doubleArrayOf(-75.0, -38.0, -5.0)
        for (deg in angles) {
            val rad = Math.toRadians(deg)
            val r1 = w * 0.12f
            val r2 = w * 0.21f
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
        val baseY = h * 0.72f
        cloudPath.moveTo(w * 0.22f, baseY)
        cloudPath.lineTo(w * 0.78f, baseY)
        rect.set(w * 0.64f, h * 0.47f, w * 0.87f, baseY)
        cloudPath.arcTo(rect, 90f, -185f, false)
        rect.set(w * 0.32f, h * 0.30f, w * 0.71f, h * 0.69f)
        cloudPath.arcTo(rect, -10f, -165f, false)
        rect.set(w * 0.14f, h * 0.47f, w * 0.41f, baseY)
        cloudPath.arcTo(rect, -110f, -160f, false)
        cloudPath.close()

        cloudPaint.shader = cloudShader
        canvas.drawPath(cloudPath, cloudPaint)
        cloudPaint.shader = null

        // 已优选角标圆点
        if (active) {
            val dx = w * 0.82f
            val dy = h * 0.22f
            canvas.drawCircle(dx, dy, Ink.dpf(context, 4.0f), dotRingPaint)
            canvas.drawCircle(dx, dy, Ink.dpf(context, 2.6f), dotPaint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.88f).scaleY(0.88f).setDuration(75).start()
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

/** 悬浮栏右侧延迟测速图标（底色与悬浮窗一致为 PAPER_CARD：TCPing 脉冲波 / 真连接地球仪）。 */
class ActionCircleIcon(ctx: Context, private val kind: Kind) : View(ctx) {

    enum class Kind { TCP, REAL }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ink.PAPER_CARD
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.8f)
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
        val r = minOf(w, h) / 2f

        // 底色与悬浮窗一致
        canvas.drawCircle(cx, cy, r, bgPaint)

        when (kind) {
            Kind.TCP -> {
                path.reset()
                path.moveTo(w * 0.16f, cy + h * 0.02f)
                path.lineTo(w * 0.31f, cy + h * 0.02f)
                path.lineTo(w * 0.42f, cy - h * 0.23f)
                path.lineTo(w * 0.54f, cy + h * 0.24f)
                path.lineTo(w * 0.65f, cy - h * 0.09f)
                path.lineTo(w * 0.72f, cy + h * 0.02f)
                path.lineTo(w * 0.84f, cy + h * 0.02f)
                canvas.drawPath(path, iconPaint)
            }
            Kind.REAL -> {
                val gr = minOf(w, h) * 0.30f
                canvas.drawCircle(cx, cy, gr, iconPaint)
                rect.set(cx - gr * 0.46f, cy - gr, cx + gr * 0.46f, cy + gr)
                canvas.drawOval(rect, iconPaint)
                canvas.drawLine(cx - gr, cy, cx + gr, cy, iconPaint)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.88f).scaleY(0.88f).setDuration(75).start()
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
