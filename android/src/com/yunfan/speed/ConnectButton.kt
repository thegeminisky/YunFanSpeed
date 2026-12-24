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
 * 右侧独立圆形主按钮（64dp，比左侧 56dp 悬浮岛略大 8dp，符合 Material 3 Expressive 比例）：
 * - IDLE：朱砂立体圆印「连接」；
 * - CONNECTING：深朱砂 + 内圈旋扫光弧「连接」；
 * - CONNECTED：翡翠绿立体圆印 + 轻柔呼吸环「断开」；
 * - IP 优选进行中：双层正弦波液面（Cloudflare 橙黄）由底向上注满整个圆，实时反白百分比。
 */
class ConnectButton(ctx: Context) : View(ctx) {

    enum class Mode { IDLE, CONNECTING, CONNECTED }

    var mode: Mode = Mode.IDLE
        set(v) {
            if (field != v) {
                field = v
                syncAnim()
                updateShadow()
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
        strokeWidth = Ink.dpf(ctx, 1.5f)
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 2.5f)
        strokeCap = Paint.Cap.ROUND
        color = 0xECFFFDF8.toInt()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 0.95f)
        color = 0x4EFFFDF8
    }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
        color = Ink.PAPER_CARD
    }
    private val pctTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.monoBold
        textAlign = Paint.Align.CENTER
    }
    private val bucketBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFF7EB.toInt()
    }
    private val bucketBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.4f)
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
        updateShadow()
    }

    private fun updateShadow() {
        val shadow = when {
            optRunning -> 0x48F6821F
            mode == Mode.CONNECTED -> 0x482F6F55
            else -> 0x48B0372B
        }
        Ink.elevate(this, 8f, shadow)
    }

    fun showOptProgress(fraction: Float) {
        val t = fraction.coerceIn(0f, 1f)
        if (!optRunning) {
            optRunning = true
            shownOpt = t
            targetOpt = t
            startWaveAnim()
            updateShadow()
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
        updateShadow()
        invalidate()
    }

    private fun startWaveAnim() {
        if (waveAnim != null && waveAnim!!.isRunning) return
        waveAnim = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 1300L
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
        val s = Ink.dp(context, 72f)
        setMeasuredDimension(resolveSize(s, widthMeasureSpec), resolveSize(s, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val coreR = maxR - Ink.dpf(context, if (isPressed) 2.2f else 1.0f)

        if (optRunning) {
            drawBucketFill(canvas, cx, cy, coreR)
            return
        }

        val breath = if (mode == Mode.CONNECTED) 0.5f + 0.5f * sin(phase * Math.PI * 2.0).toFloat() else 0f

        val colors = when (mode) {
            Mode.CONNECTED -> intArrayOf(0xFF479E7A.toInt(), Ink.JADE, Ink.JADE_DEEP)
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

        canvas.drawCircle(cx, cy, coreR - Ink.dpf(context, 2.2f), rim)

        if (mode == Mode.CONNECTED) {
            ring.color = Ink.JADE_LIGHT
            ring.alpha = (85 + (breath * 115).toInt()).coerceIn(0, 255)
            canvas.drawCircle(cx, cy, maxR - Ink.dpf(context, 0.8f), ring)
        }

        if (mode == Mode.CONNECTING) {
            val arcR = coreR - Ink.dpf(context, 2.8f)
            oval.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            canvas.drawArc(oval, phase - 90f, 115f, false, sweepPaint)
        }

        val label = if (mode == Mode.CONNECTED) "断开" else "连接"
        txt.color = Ink.PAPER_CARD
        txt.textSize = Ink.sp(context, 18f)
        txt.letterSpacing = 0.08f
        val fm = txt.fontMetrics
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, txt)
        txt.letterSpacing = 0f
    }

    /** IP 优选水桶注水动效：双层正弦波液面上下波动，随进度从底部注满整个圆。 */
    private fun drawBucketFill(canvas: Canvas, cx: Float, cy: Float, coreR: Float) {
        val left = cx - coreR
        val right = cx + coreR
        val top = cy - coreR
        val bottom = cy + coreR
        val dia = coreR * 2f

        val edgeDamp = sin(shownOpt.coerceIn(0f, 1f) * PI).toFloat().coerceIn(0f, 1f)
        val amp = Ink.dpf(context, 4.2f) * (0.25f + 0.75f * edgeDamp)
        val effectiveAmp = if (shownOpt >= 0.995f || shownOpt <= 0.002f) 0f else amp
        val waterY = bottom - shownOpt * dia

        circleClip.reset()
        circleClip.addCircle(cx, cy, coreR, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(circleClip)

        canvas.drawCircle(cx, cy, coreR, bucketBgPaint)

        val steps = 32
        val dx = dia / steps
        val freq = (2.0 * PI / (dia * 0.95f)).toFloat()

        backWavePath.reset()
        backWavePath.moveTo(left, bottom + Ink.dpf(context, 3f))
        for (i in 0..steps) {
            val x = left + i * dx
            val y = waterY + sin(x * freq * 0.88f - wavePhase * 1.15f + 1.6f) * (effectiveAmp * 0.85f)
            backWavePath.lineTo(x, y)
        }
        backWavePath.lineTo(right, bottom + Ink.dpf(context, 3f))
        backWavePath.close()
        canvas.drawPath(backWavePath, backWavePaint)

        frontWavePath.reset()
        frontWavePath.moveTo(left, bottom + Ink.dpf(context, 3f))
        for (i in 0..steps) {
            val x = left + i * dx
            val y = waterY + sin(x * freq + wavePhase) * effectiveAmp
            frontWavePath.lineTo(x, y)
        }
        frontWavePath.lineTo(right, bottom + Ink.dpf(context, 3f))
        frontWavePath.close()

        frontWavePaint.shader = LinearGradient(
            cx, (waterY - effectiveAmp).coerceAtLeast(top), cx, bottom,
            0xFFFBAD41.toInt(), 0xFFF38020.toInt(),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(frontWavePath, frontWavePaint)
        frontWavePaint.shader = null

        val pct = "${(shownOpt * 100f).toInt().coerceIn(0, 100)}%"
        pctTxt.textSize = Ink.sp(context, 15f)
        val fm = pctTxt.fontMetrics
        val by = cy - (fm.ascent + fm.descent) / 2f

        pctTxt.color = 0xFFC95F08.toInt()
        canvas.drawText(pct, cx, by, pctTxt)

        canvas.save()
        canvas.clipPath(frontWavePath)
        pctTxt.color = Ink.PAPER_CARD
        canvas.drawText(pct, cx, by, pctTxt)
        canvas.restore()

        canvas.restore()

        canvas.drawCircle(cx, cy, coreR, bucketBorderPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                invalidate()
                animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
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
 * 现代双件式悬浮岛（Material 3 Expressive Floating Toolbar + Detached Action FAB）：
 * - 左侧主岛（高 56dp，全圆角胶囊）：状态指示点 + 选中节点名称 + 细竖线 + 三枚精巧图标（CF优选、TCPing、真连接）；
 *   优选进行中主岛左侧切换提示「正在优选 IP…」，底缘叠加流畅橙黄细进度条；
 * - 右侧独立主按钮（64dp 圆形，比左侧主岛略大 8dp，居中对齐）：朱砂「连接」/ 翡翠「断开」，
 *   优选时化作水桶注水液面实时展示百分比进度。
 */
class FloatingPlayerBar(ctx: Context) : LinearLayout(ctx) {

    val connectBtn: ConnectButton
    val nodeName: TextView
    val cfBtn: CfOptIcon
    val tcpBtn: ActionCircleIcon
    val realBtn: ActionCircleIcon

    private val dockCard: FrameLayout
    private val statusDot: View
    private val optLine: DockProgressLine
    private var savedNodeName = "尚未选择节点"
    private var optActive = false
    private var lastState = -1

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false

        val pillH = Ink.dp(ctx, 58f)
        val btnDia = Ink.dp(ctx, 72f)

        // 左侧独立 72dp 圆形主按钮（比右侧 58dp 悬浮岛略大且更顺手，配合 24dp 屏边距不贴边）
        connectBtn = ConnectButton(ctx)
        addView(connectBtn, LayoutParams(btnDia, btnDia).apply {
            rightMargin = Ink.dp(ctx, 12f)
        })

        // 右侧 58dp 悬浮胶囊岛
        dockCard = FrameLayout(ctx).apply {
            background = Ink.roundRect(ctx, 0xFAFFFDF8.toInt(), 29f, Ink.LINE, 0.9f)
            Ink.elevate(this, 6f, 0x2A5C4528)
            clipChildren = true
            clipToPadding = false
        }

        val inner = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ink.dp(ctx, 14f), 0, Ink.dp(ctx, 6f), 0)
        }

        statusDot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Ink.INK3)
            }
        }
        inner.addView(statusDot, LayoutParams(Ink.dp(ctx, 7f), Ink.dp(ctx, 7f)).apply {
            rightMargin = Ink.dp(ctx, 7f)
        })

        nodeName = Views.text(ctx, savedNodeName, 16f, Ink.INK, Ink.serifBold, 0.02f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        inner.addView(nodeName, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = Ink.dp(ctx, 6f)
        })

        // 极细竖向分隔线，区分信息区与操作图标区
        val divider = View(ctx).apply {
            setBackgroundColor(Ink.LINE_SOFT)
        }
        inner.addView(divider, LayoutParams(Ink.dp(ctx, 1f).coerceAtLeast(1), Ink.dp(ctx, 22f)).apply {
            rightMargin = Ink.dp(ctx, 5f)
        })

        val iconSize = Ink.dp(ctx, 36f)
        val iconGap = Ink.dp(ctx, 1f)
        cfBtn = CfOptIcon(ctx)
        tcpBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.TCP)
        realBtn = ActionCircleIcon(ctx, ActionCircleIcon.Kind.REAL)

        inner.addView(cfBtn, LayoutParams(iconSize, iconSize))
        inner.addView(tcpBtn, LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })
        inner.addView(realBtn, LayoutParams(iconSize, iconSize).apply { leftMargin = iconGap })

        dockCard.addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, pillH))

        optLine = DockProgressLine(ctx).apply {
            visibility = View.GONE
        }
        dockCard.addView(optLine, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ink.dp(ctx, 3f), Gravity.BOTTOM
        ).apply {
            leftMargin = Ink.dp(ctx, 24f)
            rightMargin = Ink.dp(ctx, 24f)
        })

        addView(dockCard, LayoutParams(0, pillH, 1f))
    }

    fun setNodeTitle(name: String) {
        savedNodeName = name
        if (!optActive && nodeName.text != name) {
            nodeName.text = name
            nodeName.setTextColor(Ink.INK)
        }
    }

    fun setConnectionState(stateCode: Int) {
        if (stateCode == lastState) return
        lastState = stateCode
        connectBtn.mode = when (stateCode) {
            2 -> ConnectButton.Mode.CONNECTED
            1 -> ConnectButton.Mode.CONNECTING
            else -> ConnectButton.Mode.IDLE
        }
        if (!optActive) applyDotColor(stateCode)
    }

    private fun applyDotColor(stateCode: Int) {
        val c = when (stateCode) {
            2 -> Ink.JADE
            1 -> Ink.SEAL
            else -> Ink.INK3
        }
        (statusDot.background as GradientDrawable).setColor(c)
    }

    fun setLatencyBusy(busy: Boolean) {
        tcpBtn.alpha = if (busy) 0.36f else 1f
        realBtn.alpha = if (busy) 0.36f else 1f
    }

    fun setCfActive(active: Boolean) {
        cfBtn.active = active
    }

    fun showOptProgress(fraction: Float) {
        if (!optActive) {
            optActive = true
            nodeName.text = "正在优选 IP…"
            nodeName.setTextColor(0xFFC95F08.toInt())
            (statusDot.background as GradientDrawable).setColor(0xFFF6821F.toInt())
            optLine.visibility = View.VISIBLE
        }
        optLine.fraction = fraction
        connectBtn.showOptProgress(fraction)
    }

    fun hideOptProgress() {
        if (optActive) {
            optActive = false
            nodeName.text = savedNodeName
            nodeName.setTextColor(Ink.INK)
            applyDotColor(lastState)
            optLine.fraction = 0f
            optLine.visibility = View.GONE
        }
        connectBtn.hideOptProgress()
    }
}

/** 悬浮岛底缘极细 Cloudflare 橙黄进度线（与圆形水桶注水同步推进）。 */
class DockProgressLine(ctx: Context) : View(ctx) {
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
            shown += d * 0.20f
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
            } else {
                target = t
                removeCallbacks(tick)
                postOnAnimation(tick)
            }
        }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26F6821F }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var barShader: Shader? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        barShader = if (w > 0) {
            LinearGradient(0f, 0f, w.toFloat(), 0f, 0xFFFBAD41.toInt(), 0xFFF38020.toInt(), Shader.TileMode.CLAMP)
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
        canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
        if (shown > 0f) {
            val fw = (w * shown).coerceAtLeast(h)
            barPaint.shader = barShader
            canvas.drawRoundRect(0f, 0f, minOf(fw, w), h, r, r, barPaint)
            barPaint.shader = null
        }
    }
}

/** Cloudflare 橙黄主题优选图标（无底框，与悬浮岛同色，细腻涟漪按压反馈）。 */
class CfOptIcon(ctx: Context) : View(ctx) {

    var active: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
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
        background = Ink.ripple(Ink.roundRect(ctx, 0x00FFFFFF, 19f), 0x24F6821F)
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

        // 右上角 CF 朝阳短光线（橙黄色）
        rayPaint.strokeWidth = Ink.dpf(context, 1.45f)
        val sunCx = w * 0.68f
        val sunCy = h * 0.41f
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
        cloudPath.moveTo(w * 0.24f, baseY)
        cloudPath.lineTo(w * 0.76f, baseY)
        rect.set(w * 0.63f, h * 0.47f, w * 0.85f, baseY)
        cloudPath.arcTo(rect, 90f, -185f, false)
        rect.set(w * 0.33f, h * 0.31f, w * 0.70f, h * 0.68f)
        cloudPath.arcTo(rect, -10f, -165f, false)
        rect.set(w * 0.16f, h * 0.47f, w * 0.41f, baseY)
        cloudPath.arcTo(rect, -110f, -160f, false)
        cloudPath.close()

        cloudPaint.shader = cloudShader
        canvas.drawPath(cloudPath, cloudPaint)
        cloudPaint.shader = null

        if (active) {
            val dx = w * 0.80f
            val dy = h * 0.24f
            canvas.drawCircle(dx, dy, Ink.dpf(context, 3.8f), dotRingPaint)
            canvas.drawCircle(dx, dy, Ink.dpf(context, 2.5f), dotPaint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.88f).scaleY(0.88f).setDuration(75).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/** 悬浮岛右侧延迟测速图标（克制墨灰线条，无底框，与悬浮岛风格高度统一）。 */
class ActionCircleIcon(ctx: Context, private val kind: Kind) : View(ctx) {

    enum class Kind { TCP, REAL }

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.75f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Ink.INK2
    }
    private val path = Path()
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        contentDescription = if (kind == Kind.TCP) "TCPing" else "真连接延迟"
        background = Ink.ripple(Ink.roundRect(ctx, 0x00FFFFFF, 19f), 0x1A1C1A16)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f

        when (kind) {
            Kind.TCP -> {
                path.reset()
                path.moveTo(w * 0.18f, cy + h * 0.02f)
                path.lineTo(w * 0.32f, cy + h * 0.02f)
                path.lineTo(w * 0.42f, cy - h * 0.21f)
                path.lineTo(w * 0.54f, cy + h * 0.22f)
                path.lineTo(w * 0.64f, cy - h * 0.08f)
                path.lineTo(w * 0.71f, cy + h * 0.02f)
                path.lineTo(w * 0.82f, cy + h * 0.02f)
                canvas.drawPath(path, iconPaint)
            }
            Kind.REAL -> {
                val gr = minOf(w, h) * 0.28f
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
