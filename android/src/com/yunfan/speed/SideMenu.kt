package com.yunfan.speed

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** 全站平级切页转场：柔和淡入淡出，与宣纸底色连贯过渡，避免原生突兀跳切。 */
object NavTransition {
    @Suppress("DEPRECATION")
    fun open(act: Activity) {
        act.overridePendingTransition(R.anim.page_fade_in, R.anim.page_hold)
    }

    @Suppress("DEPRECATION")
    fun close(act: Activity) {
        act.overridePendingTransition(R.anim.page_hold, R.anim.page_fade_out)
    }
}

/**
 * 全站统一的侧边栏：圆角宣纸浮层、顶部品牌区 + 图标化胶囊导航 + 底部版本签。
 */
class SideMenu(private val act: Activity, private val current: String) {

    companion object {
        const val KEY_MAIN = "main"
        const val KEY_QR = "qr"
        const val KEY_SPEED = "speed"
        const val KEY_APPS = "apps"
        const val KEY_NOTICE = "notice"
        const val KEY_PREFS = "prefs"
    }

    private lateinit var panel: LinearLayout
    private lateinit var scrim: View
    private var isOpen = false
    private var navigating = false
    private var widthPx = 0

    fun attach(root: FrameLayout) {
        scrim = View(act).apply {
            setBackgroundColor(0x661C1A16)
            alpha = 0f
            visibility = View.GONE
            setOnClickListener { toggle(false) }
        }
        root.addView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        panel = buildPanel()
        val screen = act.resources.displayMetrics.widthPixels
        widthPx = minOf((screen * 0.78f).toInt(), Ink.dp(act, 316f))
        root.addView(panel, FrameLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.MATCH_PARENT))
        panel.translationX = -widthPx.toFloat()
    }

    fun toggle(open: Boolean) {
        if (!::panel.isInitialized) return
        if (open) navigating = false
        isOpen = open
        panel.animate().cancel()
        scrim.animate().cancel()
        val decel = DecelerateInterpolator(1.8f)
        if (open) {
            scrim.visibility = View.VISIBLE
            panel.animate().translationX(0f).setDuration(220).setInterpolator(decel).withLayer().start()
            scrim.animate().alpha(1f).setDuration(220).start()
        } else {
            panel.animate().translationX(-widthPx.toFloat()).setDuration(180).setInterpolator(decel).withLayer().start()
            scrim.animate().alpha(0f).setDuration(180).withEndAction {
                if (!isOpen) scrim.visibility = View.GONE
            }.start()
        }
    }

    fun isOpen(): Boolean = isOpen

    private fun buildPanel(): LinearLayout {
        val r = Ink.dpf(act, 24f)
        val panel = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Ink.PAPER_CARD)
                cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            }
            Ink.elevate(this, 10f)
            setOnClickListener { }
        }

        // 顶部品牌卡片：LOGO / 云帆 / 标语，居中三行
        val head = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Ink.dp(act, 16f), Ink.dp(act, 18f), Ink.dp(act, 16f), Ink.dp(act, 18f))
            background = Ink.roundRect(act, Ink.PAPER, 16f, Ink.LINE_SOFT, 0.8f)
        }
        head.addView(Logo(act, 64f))
        head.addView(Views.space(act, 12f))
        head.addView(Views.text(act, "云帆", Ink.T_BASE, Ink.INK, Ink.serifBold, 0.14f).apply {
            gravity = Gravity.CENTER
        })
        head.addView(Views.space(act, 3f))
        head.addView(Views.text(act, "优选 · 测速 · 一键连接", Ink.T_AUX, Ink.INK3, Ink.serif, 0.04f).apply {
            gravity = Gravity.CENTER
        })
        panel.addView(head, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = Ink.dp(act, 14f) })

        item(panel, "添加订阅", KEY_QR) { go(KEY_QR, QrActivity::class.java) }
        item(panel, "首页", KEY_MAIN) { go(KEY_MAIN, MainActivity::class.java) }
        item(panel, "CF优选IP", KEY_SPEED) { go(KEY_SPEED, SpeedTestActivity::class.java) }
        item(panel, "分应用代理", KEY_APPS) { go(KEY_APPS, AppListActivity::class.java) }
        item(panel, "服务通告", KEY_NOTICE, external = true) { openServiceNotice() }
        item(panel, "设置", KEY_PREFS) { go(KEY_PREFS, PrefsActivity::class.java) }

        panel.addView(View(act), LinearLayout.LayoutParams(1, 0, 1f))

        // 底部版本签
        val ver = try {
            act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        val foot = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ink.dp(act, 6f), Ink.dp(act, 10f), Ink.dp(act, 6f), 0)
        }
        foot.addView(Views.text(act, "云帆客户端", Ink.T_AUX, Ink.INK3, Ink.serif),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (ver.isNotBlank()) {
            foot.addView(Views.text(act, "v$ver", Ink.T_AUX, Ink.INK3, Ink.mono).apply {
                setPadding(Ink.dp(act, 8f), Ink.dp(act, 2f), Ink.dp(act, 8f), Ink.dp(act, 2f))
                background = Ink.roundRect(act, Ink.PAPER_SUB, 8f)
            })
        }
        panel.addView(Views.hairline(act, Ink.LINE_SOFT))
        panel.addView(foot)

        Ink.insetPadding(panel, Ink.dp(act, 18f), Ink.dp(act, 16f), Ink.dp(act, 20f))
        return panel
    }

    private fun item(
        parent: LinearLayout,
        label: String,
        key: String,
        external: Boolean = false,
        action: () -> Unit
    ) {
        val active = key == current
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ink.dp(act, 12f), Ink.dp(act, 12f), Ink.dp(act, 14f), Ink.dp(act, 12f))
            background = Ink.ripple(
                Ink.roundRect(
                    act,
                    if (active) Ink.SEAL_SOFT else 0x00FFFFFF,
                    12f,
                    if (active) 0x33B0372B else 0,
                    0.8f
                )
            )
            setOnClickListener {
                if (active) toggle(false) else action()
            }
        }
        if (active) {
            val bar = View(act).apply { background = Ink.roundRect(act, Ink.SEAL, 2f) }
            row.addView(bar, LinearLayout.LayoutParams(Ink.dp(act, 3f), Ink.dp(act, 18f)).apply {
                rightMargin = Ink.dp(act, 10f)
            })
        } else {
            row.addView(View(act), LinearLayout.LayoutParams(Ink.dp(act, 3f), 1).apply {
                rightMargin = Ink.dp(act, 10f)
            })
        }
        row.addView(NavIcon(act, key, active), LinearLayout.LayoutParams(
            Ink.dp(act, 20f), Ink.dp(act, 20f)
        ).apply { rightMargin = Ink.dp(act, 12f) })
        row.addView(Views.text(
            act, label, Ink.T_BASE,
            if (active) Ink.SEAL else Ink.INK,
            if (active) Ink.serifBold else Ink.serif, 0.03f
        ), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (external) {
            row.addView(Views.text(act, "↗", Ink.T_AUX, Ink.INK3, Ink.serif))
        }

        parent.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = Ink.dp(act, 4f) })
    }

    private fun openServiceNotice() {
        toggle(false)
        val url = ProxyStore.subSite(act).trim()
        if (url.isBlank() || !url.startsWith("https://", true)) {
            Toast.makeText(act, "当前订阅未提供服务通告网址", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            act.startActivity(i)
        } catch (_: Throwable) {
            Toast.makeText(act, "无法打开系统浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun go(key: String, cls: Class<*>) {
        if (navigating || !::panel.isInitialized) return
        navigating = true
        isOpen = false
        panel.animate().cancel()
        scrim.animate().cancel()
        val decel = DecelerateInterpolator(1.8f)
        panel.animate()
            .translationX(-widthPx.toFloat())
            .setDuration(130)
            .setInterpolator(decel)
            .withLayer()
            .withEndAction {
                scrim.visibility = View.GONE
                navigating = false
                if (act.isFinishing || act.isDestroyed) return@withEndAction
                if (cls == MainActivity::class.java) {
                    val intent = Intent(act, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    act.startActivity(intent)
                    if (act !is MainActivity) act.finish()
                    NavTransition.close(act)
                } else {
                    act.startActivity(Intent(act, cls))
                    if (act !is MainActivity) act.finish()
                    NavTransition.open(act)
                }
            }
            .start()
        scrim.animate().alpha(0f).setDuration(130).start()
    }
}

/** 二级页页眉：三横杠 + 纯中文页名，与首页标题起点逐像素对齐。 */
object PageBar {
    fun build(
        act: Activity,
        menu: SideMenu,
        title: String,
        right: String? = null,
        onRight: (() -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tap = FrameLayout(act).apply {
            isClickable = true
            background = Ink.ripple(Ink.roundRect(act, 0x00FFFFFF, 12f))
            setOnClickListener { menu.toggle(true) }
        }
        tap.addView(MenuGlyph(act, 22f), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL
        ))
        row.addView(tap, LinearLayout.LayoutParams(
            Ink.dp(act, 44f), Ink.dp(act, 44f)
        ).apply { rightMargin = Ink.dp(act, 2f) })

        val t = Views.text(act, title, Ink.T_TITLE, Ink.INK, Ink.serifBold, 0.05f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = Ink.dp(act, 8f)
        })

        if (right != null && onRight != null) {
            val r: TextView = Views.text(act, right, Ink.T_AUX, Ink.SEAL, Ink.serifBold, 0.04f).apply {
                setPadding(Ink.dp(act, 10f), Ink.dp(act, 6f), Ink.dp(act, 10f), Ink.dp(act, 6f))
                background = Ink.ripple(Ink.roundRect(act, Ink.PAPER_CARD, 12f, Ink.LINE, 0.8f))
                setOnClickListener { onRight() }
            }
            row.addView(r)
        }
        return row
    }
}
