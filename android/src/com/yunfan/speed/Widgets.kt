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
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import kotlin.math.sin

/** 圆形主按钮（CF优选IP页）：朱砂印章质感，忙碌时外圈流动进度弧与轻呼吸光晕。 */
class StartButton(ctx: Context) : View(ctx) {
    var busy = false
        set(v) {
            if (field != v) {
                field = v
                syncPulse()
                invalidate()
            }
        }

    private var shown = 0f
    private var target = 0f
    private var pulse = 0f
    private var pulseAnim: ValueAnimator? = null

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

    var progress: Float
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

    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.2f)
        color = Ink.SEAL
        alpha = 64
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 3.4f)
        color = Ink.SEAL
        strokeCap = Paint.Cap.ROUND
    }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 0.9f)
        color = 0x44FFFCF4
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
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

    private fun syncPulse() {
        pulseAnim?.cancel()
        pulseAnim = null
        if (busy) {
            pulseAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 2000
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    pulse = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            pulse = 0f
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pulseAnim?.cancel()
        removeCallbacks(tick)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = Ink.dp(context, 178f)
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val maxR = minOf(w, h) / 2f
        val r = maxR - Ink.dpf(context, 10f)
        val inner = r - Ink.dpf(context, 10f)

        // 柔和底影光晕（纯硬件加速径向渐变）
        val breath = if (busy) 0.5f + 0.5f * sin(pulse * Math.PI * 2.0).toFloat() else 0f
        val haloR = inner + Ink.dpf(context, 16f + breath * 5f)
        halo.shader = RadialGradient(
            cx, cy + Ink.dpf(context, 3f), haloR,
            intArrayOf(if (busy) 0x3CB0372B else 0x2CB0372B, 0x00B0372B),
            floatArrayOf(0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy + Ink.dpf(context, 3f), haloR, halo)
        halo.shader = null

        // 外细环
        canvas.drawCircle(cx, cy, r, ring)

        // 忙碌进度弧
        if (busy) {
            oval.set(cx - r, cy - r, cx + r, cy + r)
            val sweep = (360f * shown).coerceAtLeast(10f)
            canvas.drawArc(oval, -90f, sweep, false, arc)
        }

        // 朱砂立体渐变核心
        val coreR = inner - (if (isPressed) Ink.dpf(context, 1.5f) else 0f)
        fill.shader = RadialGradient(
            cx - coreR * 0.25f, cy - coreR * 0.30f, coreR * 1.45f,
            if (busy) intArrayOf(Ink.SEAL, Ink.SEAL_DEEP) else intArrayOf(Ink.SEAL_LIGHT, Ink.SEAL, Ink.SEAL_DEEP),
            if (busy) floatArrayOf(0f, 1f) else floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, fill)
        fill.shader = null

        // 内圈极细高光边
        canvas.drawCircle(cx, cy, coreR - Ink.dpf(context, 3f), rim)

        // 主标题（22sp）
        txt.typeface = Ink.serifBold
        txt.color = Ink.PAPER_CARD
        txt.textSize = Ink.sp(context, Ink.T_BASE)
        txt.letterSpacing = 0.10f
        val label = if (busy) "停 止" else "普通测试"
        val fm = txt.fontMetrics
        val mainY = cy - Ink.dpf(context, 7f) - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, cx, mainY, txt)

        // 副文案（13sp）
        txt.typeface = Ink.serif
        txt.textSize = Ink.sp(context, Ink.T_AUX)
        txt.color = 0xD8FFFDF8.toInt()
        txt.letterSpacing = 0.08f
        val sub = if (busy) "点击中断本轮" else "延迟 + 端到端校验"
        canvas.drawText(sub, cx, cy + Ink.dpf(context, 24f), txt)
        txt.letterSpacing = 0f
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                invalidate()
                animate().scaleX(0.955f).scaleY(0.955f).setDuration(90).start()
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

/** 印章长方形按钮：象牙浮卡 + 朱砂描边，按下朱砂反白。 */
class SealButton(ctx: Context, private val chars: String) : View(ctx) {
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.PAPER_CARD }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.25f)
        color = Ink.SEAL
    }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
        color = Ink.SEAL
    }
    private val oval = RectF()

    init {
        isClickable = true
        isFocusable = true
        Ink.elevate(this, 2f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, Ink.dp(context, 48f))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = Ink.dpf(context, 14f)
        val pad = Ink.dpf(context, 1f)
        oval.set(pad, pad, w - pad, h - pad)
        if (isPressed) {
            bg.shader = LinearGradient(0f, 0f, w, h, Ink.SEAL_LIGHT, Ink.SEAL, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(oval, r, r, bg)
            bg.shader = null
            txt.color = Ink.PAPER_CARD
        } else {
            canvas.drawRoundRect(oval, r, r, cardPaint)
            canvas.drawRoundRect(oval, r, r, stroke)
            txt.color = Ink.SEAL
        }

        txt.textSize = Ink.sp(context, Ink.T_BASE)
        txt.letterSpacing = 0.10f
        val fm = txt.fontMetrics
        canvas.drawText(chars, w / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, txt)
        txt.letterSpacing = 0f
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animate().scaleX(0.965f).scaleY(0.965f).setDuration(90).start()
                isPressed = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                isPressed = false
                invalidate()
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                isPressed = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * 首页「CF优选 / 撤销优选」进度胶囊按钮：
 * 优选过程中从左到右填充朱砂渐变当作进度，文字随进度边缘逐像素同步反白；已有优选时带浅朱砂底纹提示。
 */
class FillPill(ctx: Context) : View(ctx) {

    var label: String = "CF优选"
        set(v) {
            if (field != v) {
                field = v
                requestLayout()
                invalidate()
            }
        }

    var active: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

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

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pitch = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
    }
    private val oval = RectF()
    private val textSize = Ink.sp(ctx, Ink.T_AUX)
    private var fillShader: Shader? = null

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fillShader = if (w > 0) {
            LinearGradient(0f, 0f, w.toFloat(), 0f, Ink.SEAL_LIGHT, Ink.SEAL, Shader.TileMode.CLAMP)
        } else null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(tick)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        txt.textSize = textSize
        txt.letterSpacing = 0f
        val tw = txt.measureText(label)
        val fh = txt.fontMetrics.descent - txt.fontMetrics.ascent
        val w = (tw + Ink.dp(context, 22f)).toInt()
        val h = (fh + Ink.dp(context, 10f)).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        val inset = Ink.dpf(context, 0.75f)
        oval.set(inset, inset, w - inset, h - inset)

        basePaint.color = if (active) Ink.SEAL_SOFT else Ink.PAPER_CARD
        canvas.drawRoundRect(oval, r, r, basePaint)

        val edge = w * shown
        if (edge > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, edge, h)
            pitch.shader = fillShader
            canvas.drawRoundRect(oval, r, r, pitch)
            pitch.shader = null
            canvas.restore()
        }

        stroke.color = Ink.SEAL
        stroke.alpha = if (active) 0x88 else 0x55
        stroke.strokeWidth = Ink.dpf(context, 0.9f)
        canvas.drawRoundRect(oval, r, r, stroke)

        txt.textSize = textSize
        val fm = txt.fontMetrics
        val by = h / 2f - (fm.ascent + fm.descent) / 2f
        if (edge < w) {
            canvas.save()
            canvas.clipRect(edge, 0f, w, h)
            txt.color = Ink.SEAL
            canvas.drawText(label, w / 2f, by, txt)
            canvas.restore()
        }
        if (edge > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, edge, h)
            txt.color = Ink.PAPER_CARD
            canvas.drawText(label, w / 2f, by, txt)
            canvas.restore()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> alpha = 0.72f
            MotionEvent.ACTION_UP -> {
                alpha = 1f
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> alpha = 1f
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * 首页顶部右侧「资源更新提醒 / 后台更新进度」双态按钮：
 * - 待更新态：朱砂渐变按钮「⚠️更新提示⚠️」，两侧 ⚠️ emoji 保持低频柔和闪烁；
 * - 后台更新态：带左→右实时进度填充的「更新中 XX%」，随时点击可回到更新弹窗。
 */
class NoticeButton(ctx: Context) : View(ctx) {
    var updating: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                syncBlink()
                requestLayout()
                invalidate()
            }
        }

    var progress: Float = 0f
        set(v) {
            val c = v.coerceIn(0f, 1f)
            if (kotlin.math.abs(field - c) > 0.004f) {
                field = c
                invalidate()
            }
        }

    var label: String = "⚠️更新提示⚠️"
        set(v) {
            if (field != v) {
                field = v
                requestLayout()
                invalidate()
            }
        }

    private var blinkPhase = 0f
    private var blinkAnim: ValueAnimator? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1f)
        color = 0x77B0372B
    }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.CENTER
        textSize = Ink.sp(ctx, Ink.T_AUX)
    }
    private val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ink.serifBold
        textAlign = Paint.Align.LEFT
        textSize = Ink.sp(ctx, Ink.T_AUX)
    }
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        Ink.elevate(this, 2.5f, 0x44B0372B)
    }

    private fun shouldBlink(): Boolean =
        isAttachedToWindow && visibility == View.VISIBLE && !updating

    private fun syncBlink() {
        if (shouldBlink()) {
            if (blinkAnim == null) {
                blinkAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1600
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        blinkPhase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            blinkAnim?.cancel()
            blinkAnim = null
            blinkPhase = 0f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncBlink()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        blinkAnim?.cancel()
        blinkAnim = null
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncBlink()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val sample = if (!updating) "⚠️更新提示⚠️" else label
        val tw = txtPaint.measureText(sample)
        val w = maxOf(Ink.dp(context, 118f), (tw + Ink.dp(context, 22f)).toInt())
        val h = Ink.dp(context, 34f)
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = Ink.dpf(context, 13f)
        val inset = Ink.dpf(context, 0.8f)
        rect.set(inset, inset, w - inset, h - inset)

        val fm = txtPaint.fontMetrics
        val by = h / 2f - (fm.ascent + fm.descent) / 2f
        if (!updating) {
            bgPaint.shader = LinearGradient(0f, 0f, w, h, Ink.SEAL_LIGHT, Ink.SEAL, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, bgPaint)
            bgPaint.shader = null

            val emoji = "⚠️"
            val core = "更新提示"
            val ew = emojiPaint.measureText(emoji)
            val cw = txtPaint.measureText(core)
            val gap = Ink.dpf(context, 1.5f)
            val totalW = ew + gap + cw + gap + ew
            val startX = (w - totalW) / 2f

            // 低频闪烁（约 0.625 Hz 正弦波，透明度在 15% ~ 100% 间平滑起伏）
            val wave = 0.5f + 0.5f * sin(blinkPhase * Math.PI * 2.0).toFloat()
            val emojiAlpha = ((0.15f + 0.85f * wave) * 255f).toInt().coerceIn(0, 255)

            emojiPaint.color = Ink.PAPER_CARD
            emojiPaint.alpha = emojiAlpha
            canvas.drawText(emoji, startX, by, emojiPaint)
            canvas.drawText(emoji, startX + ew + gap + cw + gap, by, emojiPaint)

            txtPaint.color = Ink.PAPER_CARD
            txtPaint.alpha = 255
            canvas.drawText(core, w / 2f, by, txtPaint)
        } else {
            // 后台更新态：浅底 + 实时填充进度，文字按进度边缘逐像素同步反白
            bgPaint.shader = null
            bgPaint.color = Ink.SEAL_SOFT
            canvas.drawRoundRect(rect, r, r, bgPaint)

            val edge = (w * progress).coerceAtLeast(if (progress > 0f) h * 0.5f else 0f).coerceAtMost(w)
            if (edge > 0f) {
                canvas.save()
                canvas.clipRect(0f, 0f, edge, h)
                bgPaint.shader = LinearGradient(0f, 0f, w, 0f, Ink.SEAL_LIGHT, Ink.SEAL, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, r, r, bgPaint)
                bgPaint.shader = null
                canvas.restore()
            }
            canvas.drawRoundRect(rect, r, r, strokePaint)

            txtPaint.alpha = 255
            if (edge < w) {
                canvas.save()
                canvas.clipRect(edge, 0f, w, h)
                txtPaint.color = Ink.SEAL
                canvas.drawText(label, w / 2f, by, txtPaint)
                canvas.restore()
            }
            if (edge > 0f) {
                canvas.save()
                canvas.clipRect(0f, 0f, edge, h)
                txtPaint.color = Ink.PAPER_CARD
                canvas.drawText(label, w / 2f, by, txtPaint)
                canvas.restore()
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.965f).scaleY(0.965f).setDuration(80).start()
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(130).start()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> animate().scaleX(1f).scaleY(1f).setDuration(130).start()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/** 宣纸氛围背景：柔和径向水墨晕染 + 极轻远山底影（尺寸变更时预建着色器，零逐帧开销且切页不闪烁）。 */
class PaperBackdrop(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hillPath = Path()
    private var mist1: Shader? = null
    private var mist2: Shader? = null
    private var hillShader: Shader? = null
    private var cx1 = 0f
    private var cy1 = 0f
    private var r1 = 0f
    private var cx2 = 0f
    private var cy2 = 0f
    private var r2 = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()

        // 右上角极淡朱砂暖雾
        cx1 = wf * 0.94f
        cy1 = Ink.dpf(context, 48f)
        r1 = wf * 0.68f
        mist1 = RadialGradient(
            cx1, cy1, r1,
            intArrayOf((20 shl 24) or 0x00C94B3D, 0x00C94B3D),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )

        // 左下角极淡翡翠水汽
        cx2 = wf * 0.04f
        cy2 = hf * 0.84f
        r2 = wf * 0.62f
        mist2 = RadialGradient(
            cx2, cy2, r2,
            intArrayOf((16 shl 24) or 0x002F6F55, 0x002F6F55),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )

        // 底部柔和远山剪影（极低透明度渐变填色，压在最底缘，不穿插正文）
        hillPath.reset()
        val base = hf * 0.965f
        hillPath.moveTo(0f, hf)
        hillPath.lineTo(0f, base)
        hillPath.cubicTo(
            wf * 0.22f, base - Ink.dpf(context, 22f),
            wf * 0.44f, base + Ink.dpf(context, 6f),
            wf * 0.62f, base - Ink.dpf(context, 10f)
        )
        hillPath.cubicTo(
            wf * 0.78f, base - Ink.dpf(context, 22f),
            wf * 0.90f, base - Ink.dpf(context, 8f),
            wf, base - Ink.dpf(context, 14f)
        )
        hillPath.lineTo(wf, hf)
        hillPath.close()

        hillShader = LinearGradient(
            0f, base - Ink.dpf(context, 24f), 0f, hf,
            (18 shl 24) or 0x008F887A, 0x048F887A, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Ink.PAPER)
        if (width <= 0 || height <= 0) return
        mist1?.let {
            p.shader = it
            canvas.drawCircle(cx1, cy1, r1, p)
        }
        mist2?.let {
            p.shader = it
            canvas.drawCircle(cx2, cy2, r2, p)
        }
        hillShader?.let {
            p.shader = it
            canvas.drawPath(hillPath, p)
        }
        p.shader = null
    }
}

/** 应用图标同款：朱砂渐变圆角方块 + 白云 + 黄色闪电。 */
class Logo(ctx: Context, sizeDp: Float = 30f) : View(ctx) {
    private val tile = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Ink.SEAL_LIGHT, Ink.SEAL)
    )
    private val mark = ctx.getDrawable(R.drawable.ic_cloud_bolt)
    private val side = Ink.dp(ctx, sizeDp)

    init {
        tile.cornerRadius = Ink.dpf(ctx, sizeDp * 0.24f)
        layoutParams = LinearLayout.LayoutParams(side, side)
        Ink.elevate(this, 3.5f, 0x44B0372B)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        tile.setBounds(0, 0, width, height)
        tile.draw(canvas)
        val d = mark ?: return
        val s = width / 72f
        val vw = (108f * s).toInt()
        val l = (width - vw) / 2
        val t = (height - vw) / 2
        d.setBounds(l, t, l + vw, t + vw)
        d.draw(canvas)
    }
}

/** 三横杠（错落收尾，左缘与正文严格对齐）：侧边栏入口。 */
class MenuGlyph(ctx: Context, sizeDp: Float = 22f) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ink.INK
        strokeWidth = Ink.dpf(ctx, 2.0f)
        strokeCap = Paint.Cap.ROUND
    }
    private val side = Ink.dp(ctx, sizeDp)

    init {
        layoutParams = LinearLayout.LayoutParams(side, side)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        val x1 = width * 0.04f
        val spans = floatArrayOf(0.96f, 0.80f, 0.64f)
        val ys = floatArrayOf(0.25f, 0.50f, 0.75f)
        for (i in 0..2) {
            canvas.drawLine(x1, height * ys[i], width * spans[i], height * ys[i], p)
        }
    }
}

/** 抽屉导航极简矢量图标（纯 Canvas 绘线，零外部资源依赖）。 */
class NavIcon(ctx: Context, private val key: String, active: Boolean) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ink.dpf(ctx, 1.75f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = if (active) Ink.SEAL else Ink.INK2
    }
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (active) Ink.SEAL else Ink.INK2
    }
    private val side = Ink.dp(ctx, 20f)
    private val rect = RectF()
    private val path = Path()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val m = w * 0.14f
        when (key) {
            SideMenu.KEY_QR -> {
                val c = w * 0.24f
                // 四角扫码框
                canvas.drawLine(m, m + c, m, m, p); canvas.drawLine(m, m, m + c, m, p)
                canvas.drawLine(w - m - c, m, w - m, m, p); canvas.drawLine(w - m, m, w - m, m + c, p)
                canvas.drawLine(m, h - m - c, m, h - m, p); canvas.drawLine(m, h - m, m + c, h - m, p)
                canvas.drawLine(w - m - c, h - m, w - m, h - m, p); canvas.drawLine(w - m, h - m - c, w - m, h - m, p)
                // 中线
                canvas.drawLine(m + w * 0.10f, h * 0.5f, w - m - w * 0.10f, h * 0.5f, p)
            }
            SideMenu.KEY_MAIN -> {
                path.reset()
                path.moveTo(m, h * 0.48f)
                path.lineTo(w * 0.5f, m)
                path.lineTo(w - m, h * 0.48f)
                canvas.drawPath(path, p)
                path.reset()
                path.moveTo(w * 0.24f, h * 0.44f)
                path.lineTo(w * 0.24f, h - m)
                path.lineTo(w * 0.76f, h - m)
                path.lineTo(w * 0.76f, h * 0.44f)
                canvas.drawPath(path, p)
            }
            SideMenu.KEY_SPEED -> {
                // 极简闪电
                path.reset()
                path.moveTo(w * 0.56f, m)
                path.lineTo(w * 0.22f, h * 0.54f)
                path.lineTo(w * 0.50f, h * 0.54f)
                path.lineTo(w * 0.44f, h - m)
                path.lineTo(w * 0.78f, h * 0.44f)
                path.lineTo(w * 0.50f, h * 0.44f)
                path.close()
                canvas.drawPath(path, p)
            }
            SideMenu.KEY_APPS -> {
                val r = Ink.dpf(context, 2.5f)
                val gap = w * 0.08f
                val cell = (w - m * 2 - gap) / 2f
                rect.set(m, m, m + cell, m + cell); canvas.drawRoundRect(rect, r, r, p)
                rect.set(m + cell + gap, m, w - m, m + cell); canvas.drawRoundRect(rect, r, r, p)
                rect.set(m, m + cell + gap, m + cell, h - m); canvas.drawRoundRect(rect, r, r, p)
                rect.set(m + cell + gap, m + cell + gap, w - m, h - m); canvas.drawRoundRect(rect, r, r, p)
            }
            SideMenu.KEY_NOTICE -> {
                // 极简通告铃铛
                path.reset()
                path.moveTo(w * 0.24f, h * 0.68f)
                path.lineTo(w * 0.24f, h * 0.44f)
                rect.set(w * 0.24f, h * 0.18f, w * 0.76f, h * 0.70f)
                path.arcTo(rect, 180f, 180f, false)
                path.lineTo(w * 0.76f, h * 0.68f)
                path.lineTo(w - m, h * 0.76f)
                path.lineTo(m, h * 0.76f)
                path.close()
                canvas.drawPath(path, p)
                canvas.drawLine(w * 0.42f, h * 0.87f, w * 0.58f, h * 0.87f, p)
            }
            else -> {
                // 三条拨杆滑块
                val ys = floatArrayOf(0.28f, 0.50f, 0.72f)
                val xs = floatArrayOf(0.35f, 0.68f, 0.44f)
                val dr = Ink.dpf(context, 2.2f)
                for (i in 0..2) {
                    val y = h * ys[i]
                    canvas.drawLine(m, y, w - m, y, p)
                    canvas.drawCircle(w * xs[i], y, dr, fillP)
                }
            }
        }
    }
}

/** hysteria2 的 Hysteria 2 小标签：文字流动彩字，底色为淡紫 + 柔和细描边。 */
class RainbowChip(ctx: Context, text: String) : android.widget.TextView(ctx) {
    private val anim: ValueAnimator? = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 3600
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val h = (it.animatedValue as Float) % 360f
            setTextColor(Color.HSVToColor(floatArrayOf(h, 0.64f, 0.80f)))
        }
        start()
    }

    init {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
        typeface = Ink.monoBold
        letterSpacing = 0f
        includeFontPadding = false
        gravity = Gravity.CENTER
        setPadding(Ink.dp(ctx, 7f), Ink.dp(ctx, 2.5f), Ink.dp(ctx, 7f), Ink.dp(ctx, 3f))
        background = Ink.roundRect(ctx, 0x1A7C5CBF, 6f, 0x387C5CBF, 0.6f)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        anim?.cancel()
    }
}
