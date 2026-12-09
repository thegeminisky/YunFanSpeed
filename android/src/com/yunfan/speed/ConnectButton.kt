package com.yunfan.speed

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * 首页圆形连接主按钮：
 * - IDLE：朱砂立体印章 + 柔和暖光晕；
 * - CONNECTING：深朱砂 + 外圈旋扫光弧；
 * - CONNECTED：翡翠绿立体印章 + 轻柔呼吸光环。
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

    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.25f)
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 2.8f)
        strokeCap = Paint.Cap.ROUND
        color = Ink.SEAL
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 0.9f)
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
                    duration = 1150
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

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator?.cancel()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = Ink.dp(context, 150f)
        setMeasuredDimension(resolveSize(s, widthMeasureSpec), resolveSize(s, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val r = maxR - Ink.dpf(context, 10f)
        val inner = r - Ink.dpf(context, 9.5f)

        val accentBase = if (mode == Mode.CONNECTED) 0x002F6F55 else 0x00B0372B
        val breath = if (mode == Mode.CONNECTED) 0.5f + 0.5f * sin(phase * Math.PI * 2.0).toFloat() else 0f

        // 柔和径向底影 / 呼吸光晕
        val haloR = inner + Ink.dpf(context, 15f + breath * 5.5f)
        val haloAlpha = if (mode == Mode.CONNECTED) (0x2A + (breath * 0x1E).toInt()) else 0x2C
        halo.shader = RadialGradient(
            cx, cy + Ink.dpf(context, 3f), haloR,
            intArrayOf((haloAlpha shl 24) or accentBase, accentBase),
            floatArrayOf(0.50f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy + Ink.dpf(context, 3f), haloR, halo)
        halo.shader = null

        // 外细环
        ring.color = if (mode == Mode.CONNECTED) Ink.JADE else Ink.SEAL
        ring.alpha = if (mode == Mode.CONNECTED) (64 + (breath * 36).toInt()) else 64
        canvas.drawCircle(cx, cy, r + breath * Ink.dpf(context, 1.5f), ring)

        // 连接中旋转光弧
        if (mode == Mode.CONNECTING) {
            oval.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(oval, phase - 90f, 105f, false, sweepPaint)
        }

        // 立体径向渐变核心
        val coreR = inner - (if (isPressed) Ink.dpf(context, 1.5f) else 0f)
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
        canvas.drawCircle(cx, cy, coreR - Ink.dpf(context, 2.8f), rim)

        // 单行主文字（20sp，严格守住首页 26/20/13 三档规则）
        val label = when (mode) {
            Mode.CONNECTED -> "断开连接"
            Mode.CONNECTING -> "连接中…"
            Mode.IDLE -> "启动连接"
        }
        txt.textSize = Ink.sp(context, Ink.T_ROW)
        txt.letterSpacing = if (label.length >= 4) 0.04f else 0.10f
        val fm = txt.fontMetrics
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, txt)
        txt.letterSpacing = 0f
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                invalidate()
                animate().scaleX(0.955f).scaleY(0.955f).setDuration(85).start()
            }
            MotionEvent.ACTION_UP -> {
                isPressed = false
                invalidate()
                animate().scaleX(1f).scaleY(1f).setDuration(145).start()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                invalidate()
                animate().scaleX(1f).scaleY(1f).setDuration(145).start()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
