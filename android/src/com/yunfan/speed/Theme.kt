package com.yunfan.speed

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView

/** 宣纸 · 墨 · 朱砂 · 翡翠 —— 全局视觉令牌与动效工具。 */
object Ink {
    const val PAPER = 0xFFF6F2E8.toInt()
    const val PAPER_CARD = 0xFFFFFDF8.toInt()
    const val PAPER_SUB = 0xFFF0EAE0.toInt()
    const val PAPER_DEEP = 0xFFE6DEC9.toInt()

    const val INK = 0xFF1C1A16.toInt()
    const val INK2 = 0xFF5A5449.toInt()
    const val INK3 = 0xFF8F887A.toInt()

    const val SEAL = 0xFFB0372B.toInt()
    const val SEAL_LIGHT = 0xFFCC4D3F.toInt()
    const val SEAL_DEEP = 0xFF8A261C.toInt()
    const val SEAL_SOFT = 0x16B0372B

    const val JADE = 0xFF2F6F55.toInt()
    const val JADE_LIGHT = 0xFF3E8C6D.toInt()
    const val JADE_DEEP = 0xFF22543F.toInt()
    const val JADE_SOFT = 0x182F6F55

    const val LINE = 0xFFE2DAC8.toInt()
    const val LINE_SOFT = 0xFFEDE6D6.toInt()
    const val SHADOW_WARM = 0x305C4528

    // 字号阶梯：26 页面名 / 22 基准 / 20 首页节点行 / 13 辅助。
    // 硬规则：任一功能页同时只出现三档 —— 首页 26 / 20 / 13，其余页 26 / 22 / 13。
    const val T_TITLE = 26f
    const val T_BASE = 22f
    const val T_ROW = 20f
    const val T_AUX = 13f

    /** 延迟正常值的颜色，与宣纸暖底协调的青绿色。 */
    const val DELAY_OK = 0xFF34994B.toInt()

    fun dp(ctx: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    fun dpf(ctx: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    fun sp(ctx: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, ctx.resources.displayMetrics)

    /** 轻柔暖阴影：在宣纸底上呈现克制的浮起层次，避免原生冷灰脏影。 */
    fun elevate(v: View, dpElevation: Float, shadowColor: Int = SHADOW_WARM) {
        v.elevation = dpf(v.context, dpElevation)
        if (Build.VERSION.SDK_INT >= 28) {
            v.outlineAmbientShadowColor = shadowColor
            v.outlineSpotShadowColor = shadowColor
        }
    }

    fun roundRect(
        ctx: Context,
        fillColor: Int,
        cornerDp: Float,
        strokeColor: Int = 0,
        strokeDp: Float = 0.85f
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dpf(ctx, cornerDp)
        if (strokeColor != 0 && strokeDp > 0f) {
            setStroke(dp(ctx, strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    fun gradientRect(
        ctx: Context,
        startColor: Int,
        endColor: Int,
        cornerDp: Float,
        orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR,
        strokeColor: Int = 0,
        strokeDp: Float = 0f
    ): GradientDrawable = GradientDrawable(orientation, intArrayOf(startColor, endColor)).apply {
        cornerRadius = dpf(ctx, cornerDp)
        if (strokeColor != 0 && strokeDp > 0f) {
            setStroke(dp(ctx, strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    /** 给圆角控件包一层原生涟漪，提供细腻的按压反馈。 */
    fun ripple(content: Drawable, rippleColor: Int = 0x20B0372B): Drawable =
        RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)

    /** 开关跟随宣纸主题：轨道纸灰，开启朱砂。 */
    fun tintSwitch(sw: android.widget.Switch) {
        sw.thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(SEAL, PAPER_CARD)
        )
        sw.trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(0x5CB0372B, 0xFFD4CBB6.toInt())
        )
    }

    // 字体：全部跟随系统 / 用户手机字体，不内置任何字体文件。
    val serif: Typeface = Typeface.DEFAULT
    val serifBold: Typeface = Typeface.DEFAULT_BOLD
    val mono: Typeface = Typeface.DEFAULT
    val monoBold: Typeface = Typeface.DEFAULT_BOLD

    /** 全面屏：铺满屏幕，内容避开状态栏 / 挖孔 / 导航栏。 */
    fun edgeToEdge(activity: Activity) {
        val w = activity.window
        w.statusBarColor = Color.TRANSPARENT
        w.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false)
            w.insetsController?.let {
                it.setSystemBarsAppearance(
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            }
        } else {
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            w.isNavigationBarContrastEnforced = false
            w.isStatusBarContrastEnforced = false
        }
    }

    fun insetPadding(target: View, baseH: Int, baseTop: Int, baseBottom: Int) {
        target.setOnApplyWindowInsetsListener { v, insets ->
            var top = insets.systemWindowInsetTop
            var bottom = insets.systemWindowInsetBottom
            var left = insets.systemWindowInsetLeft
            var right = insets.systemWindowInsetRight
            if (Build.VERSION.SDK_INT >= 28) {
                insets.displayCutout?.let { c ->
                    top = maxOf(top, c.safeInsetTop)
                    bottom = maxOf(bottom, c.safeInsetBottom)
                    left = maxOf(left, c.safeInsetLeft)
                    right = maxOf(right, c.safeInsetRight)
                }
            }
            val pl = baseH + left
            val pt = baseTop + top
            val pr = baseH + right
            val pb = baseBottom + bottom
            if (v.paddingLeft != pl || v.paddingTop != pt || v.paddingRight != pr || v.paddingBottom != pb) {
                v.setPadding(pl, pt, pr, pb)
            }
            insets
        }
        if (target.isAttachedToWindow) {
            target.requestApplyInsets()
        } else {
            target.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    v.requestApplyInsets()
                }
                override fun onViewDetachedFromWindow(v: View) {}
            })
        }
    }
}

object Views {
    fun text(
        ctx: Context,
        s: CharSequence,
        sizeSp: Float,
        color: Int = Ink.INK,
        typeface: Typeface = Ink.serif,
        spacing: Float = 0f
    ): TextView = TextView(ctx).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        this.typeface = typeface
        letterSpacing = spacing
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
    }

    fun hairline(ctx: Context, color: Int = Ink.LINE_SOFT): View = View(ctx).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ink.dp(ctx, 0.8f).coerceAtLeast(1)
        )
    }

    /** 宣纸浮雕卡片：柔和象牙底 + 细边 + 克制暖影。 */
    fun card(
        ctx: Context,
        padH: Float = 16f,
        padV: Float = 14f,
        cornerDp: Float = 18f,
        topMarginDp: Float = 10f
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Ink.dp(ctx, padH), Ink.dp(ctx, padV), Ink.dp(ctx, padH), Ink.dp(ctx, padV))
        background = Ink.roundRect(ctx, Ink.PAPER_CARD, cornerDp, Ink.LINE, 0.85f)
        Ink.elevate(this, 2.5f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Ink.dp(ctx, topMarginDp) }
    }

    /** 兼容旧调用签名 card(ctx, padDp, cornerDp)。 */
    fun card(ctx: Context, padDp: Float = 16f, cornerDp: Float = 18f): LinearLayout =
        card(ctx, padH = padDp, padV = padDp - 2f, cornerDp = cornerDp, topMarginDp = 10f)

    /** 带朱砂竖标的分节标题行。 */
    fun sectionHeader(ctx: Context, title: String, accentColor: Int = Ink.SEAL): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val bar = View(ctx).apply {
                background = Ink.roundRect(ctx, accentColor, 2f)
            }
            addView(bar, LinearLayout.LayoutParams(Ink.dp(ctx, 3f), Ink.dp(ctx, 12f)).apply {
                rightMargin = Ink.dp(ctx, 7f)
            })
            addView(text(ctx, title, Ink.T_AUX, accentColor, Ink.serifBold, 0.14f))
        }

    /** 小标签：柔和圆角、淡底 + 细描边或实色。 */
    fun chip(ctx: Context, label: String, color: Int, solid: Boolean = false): TextView =
        TextView(ctx).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            typeface = if (solid) Ink.serifBold else Ink.mono
            letterSpacing = 0f
            includeFontPadding = false
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(if (solid) Ink.PAPER_CARD else color)
            setPadding(Ink.dp(ctx, 7f), Ink.dp(ctx, 2.5f), Ink.dp(ctx, 7f), Ink.dp(ctx, 3f))
            background = if (solid) {
                Ink.roundRect(ctx, color, 6f)
            } else {
                Ink.roundRect(
                    ctx,
                    (color and 0x00FFFFFF) or 0x1A000000,
                    6f,
                    (color and 0x00FFFFFF) or 0x33000000,
                    0.6f
                )
            }
        }

    /** 细边框胶囊小按钮（象牙浅底 + 柔和描边 + 按压涟漪）。 */
    fun pill(ctx: Context, label: String, color: Int, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            typeface = Ink.serifBold
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(color)
            setPadding(Ink.dp(ctx, 10f), Ink.dp(ctx, 4.5f), Ink.dp(ctx, 10f), Ink.dp(ctx, 5f))
            background = Ink.ripple(
                Ink.roundRect(
                    ctx,
                    Ink.PAPER_CARD,
                    14f,
                    (color and 0x00FFFFFF) or 0x55000000,
                    0.9f
                ),
                (color and 0x00FFFFFF) or 0x22000000
            )
            setOnClickListener { onClick() }
        }

    /** 朱砂渐变主按钮（弹窗确认/关闭/重试等）。 */
    fun primaryButton(
        ctx: Context,
        label: String,
        startColor: Int = Ink.SEAL_LIGHT,
        endColor: Int = Ink.SEAL,
        onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
        typeface = Ink.serifBold
        letterSpacing = 0.14f
        includeFontPadding = false
        gravity = Gravity.CENTER
        setTextColor(Ink.PAPER_CARD)
        setPadding(Ink.dp(ctx, 18f), Ink.dp(ctx, 11f), Ink.dp(ctx, 18f), Ink.dp(ctx, 11f))
        background = Ink.ripple(
            Ink.gradientRect(ctx, startColor, endColor, 12f),
            0x33FFFFFF
        )
        Ink.elevate(this, 2f, 0x3AB0372B)
        setOnClickListener { onClick() }
    }

    /** 宣纸描边次按钮（取消 / 后台运行等）。 */
    fun outlineButton(
        ctx: Context,
        label: String,
        color: Int = Ink.INK2,
        strokeColor: Int = Ink.LINE,
        onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
        typeface = Ink.serifBold
        letterSpacing = 0.04f
        includeFontPadding = false
        gravity = Gravity.CENTER
        setTextColor(color)
        setPadding(Ink.dp(ctx, 15f), Ink.dp(ctx, 9f), Ink.dp(ctx, 15f), Ink.dp(ctx, 9f))
        background = Ink.ripple(
            Ink.roundRect(ctx, Ink.PAPER_SUB, 11f, strokeColor, 0.9f),
            0x1FB0372B
        )
        setOnClickListener { onClick() }
    }

    /** 统一风格的宣纸圆角弹窗壳。 */
    fun prepareDialog(act: Activity, dlg: Dialog, content: View, widthFraction: Float = 0.90f, heightFraction: Float? = null) {
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(content)
        dlg.window?.let { w ->
            w.setBackgroundDrawable(Ink.roundRect(act, Ink.PAPER_CARD, 20f, Ink.LINE, 0.9f))
            w.setDimAmount(0.42f)
            val dm = act.resources.displayMetrics
            w.setLayout(
                (dm.widthPixels * widthFraction).toInt(),
                if (heightFraction != null) (dm.heightPixels * heightFraction).toInt()
                else ViewGroup.LayoutParams.WRAP_CONTENT
            )
            w.setGravity(Gravity.CENTER)
        }
    }

    /** 延迟读数：统一以 ms 为单位、辅助字号、清朗绿色，靠右显示（按文本自然宽度排版，不占冗余固定宽）。 */
    fun ms(ctx: Context, value: Long?, testing: Boolean = false): TextView =
        TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ink.T_AUX)
            typeface = Ink.monoBold
            includeFontPadding = false
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
            when {
                testing -> {
                    text = "…"
                    setTextColor(Ink.INK3)
                }
                value == null || value <= 0 -> {
                    text = "—"
                    setTextColor(Ink.INK3)
                }
                else -> {
                    text = "$value ms"
                    setTextColor(Ink.DELAY_OK)
                }
            }
        }

    /** 轻量流式标签容器：单行优先，极端字号或窄屏下自动换行，不拦截父级点击事件。 */
    class WrapRow(
        ctx: Context,
        private val hGapPx: Int,
        private val vGapPx: Int
    ) : ViewGroup(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val maxW = if (widthMode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
            else (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)

            var x = 0
            var y = 0
            var lineH = 0
            var usedW = 0
            val childWSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            } else {
                MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST)
            }
            val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                child.measure(childWSpec, childHSpec)
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > 0 && x + hGapPx + cw > maxW) {
                    y += lineH + vGapPx
                    x = 0
                    lineH = 0
                }
                if (x > 0) x += hGapPx
                x += cw
                if (x > usedW) usedW = x
                if (ch > lineH) lineH = ch
            }
            val totalW = if (widthMode == MeasureSpec.EXACTLY) MeasureSpec.getSize(widthMeasureSpec)
            else (usedW + paddingLeft + paddingRight)
            val totalH = y + lineH + paddingTop + paddingBottom
            setMeasuredDimension(
                resolveSize(totalW, widthMeasureSpec),
                resolveSize(totalH, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
            var x = 0
            var y = 0
            var lineH = 0
            val lineViews = ArrayList<View>()
            fun flushLine() {
                var cx = paddingLeft
                for (v in lineViews) {
                    val cw = v.measuredWidth
                    val ch = v.measuredHeight
                    val cy = paddingTop + y + (lineH - ch) / 2
                    v.layout(cx, cy, cx + cw, cy + ch)
                    cx += cw + hGapPx
                }
                lineViews.clear()
            }
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > 0 && x + hGapPx + cw > maxW) {
                    flushLine()
                    y += lineH + vGapPx
                    x = 0
                    lineH = 0
                }
                if (x > 0) x += hGapPx
                x += cw
                if (ch > lineH) lineH = ch
                lineViews.add(child)
            }
            if (lineViews.isNotEmpty()) flushLine()
        }
    }

    fun space(ctx: Context, dp: Float): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, Ink.dp(ctx, dp))
    }

    /** 圆角渐变细进度条：平滑追赶，视觉细腻不跳变。 */
    class LineBar(ctx: Context) : View(ctx) {
        private var shown = 0f
        private var target = 0f
        private val h = Ink.dp(ctx, 5f)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var shaderW = -1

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

        var value: Float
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

        init {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, h
            )
        }

        override fun onDraw(canvas: Canvas) {
            val r = h / 2f
            paint.shader = null
            paint.color = Ink.PAPER_DEEP
            canvas.drawRoundRect(0f, 0f, width.toFloat(), h.toFloat(), r, r, paint)
            if (shown > 0f) {
                val fillW = (width * shown).coerceAtLeast(h.toFloat())
                if (shaderW != width && width > 0) {
                    shaderW = width
                }
                paint.shader = LinearGradient(
                    0f, 0f, width.toFloat(), 0f,
                    Ink.SEAL_LIGHT, Ink.SEAL, Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(0f, 0f, minOf(fillW, width.toFloat()), h.toFloat(), r, r, paint)
                paint.shader = null
            }
        }
    }
}
