package com.yunfan.speed

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * 悬浮播放器栏左侧大号圆形连接按钮（直径 104dp，半径 52dp，与 114dp 胶囊悬浮栏左缘同心贴合）：
 * - 仅两种文本态：「连接」/「断开」；
 * - IDLE：朱砂立体圆印「连接」；
 * - CONNECTING：深翡翠/朱砂过渡 + 外圈旋扫光弧「连接」；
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
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator?.cancel()
        animator = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = Ink.dp(context, 104f)
        setMeasuredDimension(resolveSize(s, widthMeasureSpec), resolveSize(s, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val coreR = maxR - Ink.dpf(context, if (isPressed) 3.4f else 1.8f)
        val breath = if (mode == Mode.CONNECTED) 0.5f + 0.5f * sin(phase * Math.PI * 2.0).toFloat() else 0f

        // 立体径向渐变圆印核心
        val colors = when (mode) {
            Mode.CONNECTED -> intArrayOf(0xFF4BA580.toInt(), Ink.JADE, Ink.JADE_DEEP)
            Mode.CONNECTING -> intArrayOf(Ink.JADE_LIGHT, Ink.JADE)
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
            ring.color = 0xFF56B88D.toInt()
            ring.alpha = (90 + (breath * 120).toInt()).coerceIn(0, 255)
            canvas.drawCircle(cx, cy, maxR - Ink.dpf(context, 1.0f), ring)
        }

        // 连接中旋扫光弧
        if (mode == Mode.CONNECTING) {
            val arcR = coreR - Ink.dpf(context, 3.6f)
            oval.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            canvas.drawArc(oval, phase - 90f, 115f, false, sweepPaint)
        }

        // 双态文字：连接 / 断开（同比放大至 25sp）
        val label = if (mode == Mode.CONNECTED) "断开" else "连接"
        txt.textSize = Ink.sp(context, 25f)
        txt.letterSpacing = 0.08f
        val fm = txt.fontMetrics
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, txt)
        txt.letterSpacing = 0f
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
 * 首页底部悬浮播放器栏（高 114dp，胶囊圆角 57dp，与左侧 104dp 圆形连接按钮同心贴合）：
 * - 左侧：大号圆形「连接 / 断开」按钮；
 * - 右侧双行排布：上行展示当前选中节点名称，下行放置三枚同比放大的功能图标（CF优选、TCPing、真连接）；
 * - 点击连接时自按钮中心向右扩散翡翠水波，连接中及已连接态持续发放湖面涟漪，整栏呈清透翡翠偏绿质感；
 * - IP 优选进行中整栏从左到右覆盖填充「正在进行IP优选」，填满即表示完成。
 */
class FloatingPlayerBar(ctx: Context) : FrameLayout(ctx) {

    val connectBtn: ConnectButton
    val nodeName: TextView
    val cfBtn: CfOptIcon
    val tcpBtn: ActionCircleIcon
    val realBtn: ActionCircleIcon
    private val optOverlay: OptProgressOverlay
    private var lastState = 0

    // ───────── 湖面翡翠水波与整栏偏绿动效状态 ─────────
    private var greenTint = 0f          // 0 = 宣纸象牙底，1 = 清透翡翠绿氛围
    private var clickWave = -1f         // 0..1 点击触发的初始向右扩散主波，-1 表示未激活
    private var ripplePhase = 0f        // 0..1 已连接/连接中持续循环的湖面水波相位
    private var tintAnim: ValueAnimator? = null
    private var clickWaveAnim: ValueAnimator? = null
    private var rippleAnim: ValueAnimator? = null

    private val clipPath = Path()
    private val barRect = RectF()
    private val baseBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val greenBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val waveBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val waveCrestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val waveInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.15f)
    }
    private var greenBgShader: Shader? = null
    private val barHeightPx = Ink.dp(ctx, 114f)
    private val padStartPx = Ink.dpf(ctx, 5f)
    private val btnDiaPx = Ink.dpf(ctx, 104f)

    init {
        setWillNotDraw(false)
        // 实底圆角胶囊供系统生成完整阴影轮廓，偏绿渐变与湖面水波在 onDraw 内裁剪叠绘
        background = Ink.roundRect(ctx, Ink.PAPER_CARD, 57f)
        Ink.elevate(this, 10f, 0x3A5C4528)
        clipChildren = true
        clipToPadding = false

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ink.dp(ctx, 5f), Ink.dp(ctx, 5f),
                Ink.dp(ctx, 16f), Ink.dp(ctx, 5f)
            )
        }

        connectBtn = ConnectButton(ctx)
        row.addView(connectBtn, LinearLayout.LayoutParams(Ink.dp(ctx, 104f), Ink.dp(ctx, 104f)))

        val rightCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }

        nodeName = Views.text(ctx, "尚未选择节点", 20f, Ink.INK, Ink.serifBold, 0.02f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        rightCol.addView(nodeName, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconSize = Ink.dp(ctx, 44f)
        val iconGap = Ink.dp(ctx, 12f)
        cfBtn = CfOptIcon(ctx)
        tcpBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.TCP)
        realBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.REAL)

        actionsRow.addView(cfBtn, LinearLayout.LayoutParams(iconSize, iconSize))
        actionsRow.addView(tcpBtn, LinearLayout.LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })
        actionsRow.addView(realBtn, LinearLayout.LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })

        rightCol.addView(actionsRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Ink.dp(ctx, 10f) })

        row.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            leftMargin = Ink.dp(ctx, 14f)
        })

        addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, barHeightPx))

        optOverlay = OptProgressOverlay(ctx).apply {
            visibility = View.GONE
        }
        addView(optOverlay, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, barHeightPx))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val r = h / 2f
        barRect.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(barRect, r, r, Path.Direction.CW)
        greenBgShader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(0xFFD6F0E4.toInt(), 0xFFE6F6EE.toInt(), 0xFFF0FAF5.toInt()),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (lastState == 1 || lastState == 2) startContinuousRipples()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        tintAnim?.cancel()
        clickWaveAnim?.cancel()
        rippleAnim?.cancel()
        rippleAnim = null
    }

    /** 点击连接按钮时立即触发一道自按钮中心向右扩散的翡翠绿色主波，并与后续连接动效无缝衔接。 */
    fun triggerConnectWave() {
        clickWaveAnim?.cancel()
        clickWave = 0f
        clickWaveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 950L
            interpolator = DecelerateInterpolator(1.35f)
            addUpdateListener {
                clickWave = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    clickWave = -1f
                    invalidate()
                }
            })
            start()
        }
        animateGreenTint(1f, durationMs = 420L)
        startContinuousRipples()
    }

    private fun animateGreenTint(target: Float, durationMs: Long = 380L) {
        tintAnim?.cancel()
        if (kotlin.math.abs(greenTint - target) < 0.01f) {
            greenTint = target
            invalidate()
            return
        }
        tintAnim = ValueAnimator.ofFloat(greenTint, target).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                greenTint = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun startContinuousRipples() {
        if (rippleAnim != null && rippleAnim!!.isRunning) return
        rippleAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                ripplePhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopContinuousRipples() {
        rippleAnim?.cancel()
        rippleAnim = null
        ripplePhase = 0f
    }

    fun setConnectionState(stateCode: Int) {
        if (stateCode == lastState) return
        lastState = stateCode
        when (stateCode) {
            2 -> {
                connectBtn.mode = ConnectButton.Mode.CONNECTED
                animateGreenTint(1f, durationMs = 420L)
                startContinuousRipples()
                Ink.elevate(this, 10f, 0x3C2F6F55)
                nodeName.setTextColor(0xFF163D2D.toInt())
                tcpBtn.setConnectedTone(true)
                realBtn.setConnectedTone(true)
            }
            1 -> {
                connectBtn.mode = ConnectButton.Mode.CONNECTING
                animateGreenTint(0.85f, durationMs = 360L)
                startContinuousRipples()
                Ink.elevate(this, 10f, 0x382F6F55)
                nodeName.setTextColor(0xFF1B4534.toInt())
                tcpBtn.setConnectedTone(true)
                realBtn.setConnectedTone(true)
            }
            else -> {
                connectBtn.mode = ConnectButton.Mode.IDLE
                animateGreenTint(0f, durationMs = 360L)
                stopContinuousRipples()
                Ink.elevate(this, 10f, 0x3A5C4528)
                nodeName.setTextColor(Ink.INK)
                tcpBtn.setConnectedTone(false)
                realBtn.setConnectedTone(false)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        canvas.save()
        canvas.clipPath(clipPath)

        // 1. 宣纸底色
        baseBgPaint.color = Ink.PAPER_CARD
        canvas.drawRect(0f, 0f, w, h, baseBgPaint)

        // 2. 翡翠偏绿氛围层（随 greenTint 平滑浮现）
        if (greenTint > 0.005f) {
            greenBgPaint.shader = greenBgShader
            greenBgPaint.alpha = (greenTint * 255f).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, w, h, greenBgPaint)
            greenBgPaint.shader = null
        }

        val originX = padStartPx + btnDiaPx / 2f
        val originY = h / 2f
        val startR = btnDiaPx * 0.44f
        val maxR = (w - originX) + Ink.dpf(context, 36f)

        // 3. 已连接 / 连接中：湖面连续水波（三道错落同心翡翠涟漪，自左侧圆形按钮持续向右扩散）
        if ((lastState == 1 || lastState == 2 || greenTint > 0.05f) && rippleAnim != null) {
            val strength = greenTint.coerceAtLeast(0.45f)
            for (i in 0..2) {
                val p = (ripplePhase + i / 3f) % 1f
                // 轻微减速曲线，模拟真实湖面水波向外扩散的舒缓阻尼感
                val eased = 1f - (1f - p).pow(1.45f)
                val radius = startR + eased * (maxR - startR)
                // 起伏包络：自按钮边缘柔和涌出，远端自然消散
                val fadeIn = (p / 0.14f).coerceIn(0f, 1f)
                val fadeOut = (1f - p).pow(1.25f)
                val alpha = fadeIn * fadeOut * strength
                if (alpha > 0.01f) {
                    drawLakeRipple(canvas, originX, originY, radius, alpha, isClickPulse = false)
                }
            }
        }

        // 4. 点击瞬间触发的明亮翡翠主波（向右扫过整条悬浮栏）
        if (clickWave in 0f..1f) {
            val radius = startR + clickWave * (maxR - startR)
            val alpha = (1f - clickWave).pow(0.85f)
            if (alpha > 0.01f) {
                drawLakeRipple(canvas, originX, originY, radius, alpha, isClickPulse = true)
            }
        }

        canvas.restore()

        // 5. 胶囊外描边（随状态平滑过渡至翡翠色）
        val inset = Ink.dpf(context, 0.7f)
        borderPaint.color = blendColor(Ink.LINE, 0x882F6F55.toInt(), greenTint)
        canvas.drawRoundRect(inset, inset, w - inset, h - inset, r, r, borderPaint)
    }

    /** 绘制单道湖面翡翠涟漪：柔和尾迹水晕 + 细腻高光波峰 + 次级折射细纹。 */
    private fun drawLakeRipple(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        alpha: Float,
        isClickPulse: Boolean
    ) {
        if (radius <= 2f) return
        val bandWidth = Ink.dpf(context, if (isClickPulse) 46f else 34f)
        val innerStop = ((radius - bandWidth) / radius).coerceIn(0f, 0.92f)
        val midStop = ((radius - bandWidth * 0.28f) / radius).coerceIn(innerStop, 0.98f)
        val peakAlpha = ((if (isClickPulse) 0x58 else 0x36) * alpha).toInt().coerceIn(0, 255)
        val trailAlpha = ((if (isClickPulse) 0x22 else 0x14) * alpha).toInt().coerceIn(0, 255)

        // 柔和翡翠水晕拖尾
        waveBandPaint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(
                0x002F6F55,
                (trailAlpha shl 24) or 0x003E8C6D,
                (peakAlpha shl 24) or 0x004BB584,
                0x004BB584
            ),
            floatArrayOf(innerStop, (innerStop + midStop) * 0.5f, midStop, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, waveBandPaint)
        waveBandPaint.shader = null

        // 主波峰亮线
        waveCrestPaint.strokeWidth = Ink.dpf(context, if (isClickPulse) 2.2f else 1.45f)
        waveCrestPaint.color = 0xFF3E9E75.toInt()
        waveCrestPaint.alpha = ((if (isClickPulse) 195 else 135) * alpha).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, radius, waveCrestPaint)

        // 内侧轻柔高光水纹（湖面次级折射感）
        val innerR = radius - Ink.dpf(context, if (isClickPulse) 7.5f else 5.5f)
        if (innerR > 4f) {
            waveInnerPaint.strokeWidth = Ink.dpf(context, if (isClickPulse) 1.2f else 0.9f)
            waveInnerPaint.color = 0xFFECFBF3.toInt()
            waveInnerPaint.alpha = ((if (isClickPulse) 170 else 115) * alpha).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, innerR, waveInnerPaint)
        }
    }

    private fun blendColor(c1: Int, c2: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val a = (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * f).toInt()
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * f).toInt()
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * f).toInt()
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * f).toInt()
        return Color.argb(a, r, g, b)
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
        val r = minOf(w, h) / 2f - Ink.dpf(context, 1.2f)

        // 柔和白底托衬 + 暖橙底圆，在翡翠偏绿水波底上依旧通透明亮
        bgPaint.color = if (active) 0xEEFFF4E5.toInt() else 0xE6FFF9F0.toInt()
        canvas.drawCircle(cx, cy, r, bgPaint)
        strokePaint.color = if (active) 0xFFF6821F.toInt() else 0x66F6821F
        strokePaint.strokeWidth = Ink.dpf(context, if (active) 1.5f else 1.0f)
        canvas.drawCircle(cx, cy, r, strokePaint)

        // 右上角 CF 朝阳短光线（橙黄色）
        rayPaint.strokeWidth = Ink.dpf(context, 1.6f)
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
        rect.set(w * 0.64f, h * 0.48f, w * 0.85f, baseY)
        cloudPath.arcTo(rect, 90f, -185f, false)
        rect.set(w * 0.34f, h * 0.32f, w * 0.70f, h * 0.68f)
        cloudPath.arcTo(rect, -10f, -165f, false)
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
            canvas.drawCircle(dx, dy, Ink.dpf(context, 4.8f), dotRingPaint)
            canvas.drawCircle(dx, dy, Ink.dpf(context, 3.2f), dotPaint)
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

    private var connectedTone = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ink.PAPER_SUB
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.0f)
        color = Ink.LINE
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.95f)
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

    fun setConnectedTone(connected: Boolean) {
        if (connectedTone == connected) return
        connectedTone = connected
        bgPaint.color = if (connected) 0xCCFFFFFF.toInt() else Ink.PAPER_SUB
        borderPaint.color = if (connected) 0x552F6F55 else Ink.LINE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f - Ink.dpf(context, 1.2f)

        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        when (kind) {
            Kind.TCP -> {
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
        strokeWidth = Ink.dpf(ctx, 1.3f)
        color = 0x99F6821F.toInt()
    }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
        textSize = Ink.sp(ctx, 20f)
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
