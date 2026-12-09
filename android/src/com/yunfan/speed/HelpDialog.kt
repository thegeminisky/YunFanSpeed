package com.yunfan.speed

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView

/** 使用说明：第一次等测试的时候可以慢慢看。 */
object HelpDialog {

    private data class Sec(val h: String, val b: String)

    private val SECS = listOf(
        Sec(
            "一 · 这个功能做什么",
            "为支持 Cloudflare 线路的节点，从 Cloudflare 公开 IP 池中挑出对你当前网络延迟最低、速度最稳的优选 IP，并自动写回对应节点。直连节点与 Hysteria 2 节点会自动跳过，不受影响。"
        ),
        Sec(
            "二 · 日常怎么用最省心",
            "平时直接在首页点击「CF 优选」即可——十几秒就能自动筛出当前网络下的最优 IP 并立即生效；想恢复原始地址时，点「撤销优选」即可一键还原。若当前已开启连接，优选或撤销后会自动重连应用新线路。"
        ),
        Sec(
            "三 · 三种测试模式的区别",
            "· 开始测试（普通测试）：从本地优质候选池中测速并做端到端筛选，通常十几秒到几十秒完成，日常最常用。\n" +
                    "· 快速测试：只复测历史表现最好的少量候选 IP，几秒即可刷新结果，适合刚切换网络后快速换线。\n" +
                    "· 全量测试：在更广范围的 IP 段内重新抽样探测，耗时稍长（约 1~3 分钟），适合首次使用、刚换宽带或更换城市时跑一次。之后软件会按当前网络自动记住高命中率网段，越用越快越准。"
        ),
        Sec(
            "四 · 什么时候需要重新优选",
            "· 切换了 Wi-Fi、更换手机卡，或在 Wi-Fi 与移动流量之间切换时；\n" +
                    "· 换了城市或宽带运营商，出口线路发生变化时；\n" +
                    "· 晚高峰或隔了几天感觉网页变慢、延迟升高时，点一次「CF 优选」或「快速测试」换批新 IP 即可。"
        ),
        Sec(
            "五 · 查看结果与自动应用",
            "测速完成后，最优 IP 会自动写入所有支持的 Cloudflare 节点（可在「设置 → 高级优选设置」中开关「自动优选所有 CF 节点」）。\n" +
                    "点击本页右上角「全部结果 ›」可查看全部可连通 IP 延迟榜，点按任意一行即可复制 IP。"
        ),
        Sec(
            "六 · 使用小贴士",
            "· 测速全部在手机本地完成，不上传任何数据；测试期间网络高负载、耗电略增属正常现象。\n" +
                    "· 连接需要网页认证的公共 Wi-Fi（如校园网、酒店网）时，请先完成登录后再测速。\n" +
                    "· 如需微调吞吐测试、探测次数、超时时间或并发数，可在「设置 → 高级优选设置」中修改，改动立即生效。"
        )
    )

    fun show(a: Activity) {
        val dlg = Dialog(a)
        val scroll = ScrollView(a).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ink.dp(a, 22f), Ink.dp(a, 20f), Ink.dp(a, 22f), Ink.dp(a, 22f))
        }
        scroll.addView(col)

        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Views.text(a, "使用说明", Ink.T_TITLE, Ink.INK, Ink.serifBold, 0.08f))
        head.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(Views.text(a, "关闭", Ink.T_AUX, Ink.SEAL, Ink.serifBold).apply {
            setPadding(Ink.dp(a, 12f), Ink.dp(a, 6f), Ink.dp(a, 12f), Ink.dp(a, 6f))
            background = Ink.ripple(Ink.roundRect(a, Ink.SEAL_SOFT, 10f))
            setOnClickListener { dlg.dismiss() }
        })
        col.addView(head)

        col.addView(Views.space(a, 6f))
        val ver = try {
            a.packageManager.getPackageInfo(a.packageName, 0).versionName
        } catch (_: Exception) {
            ""
        }
        col.addView(Views.text(a,
            "云帆 v$ver · 本地测速筛选，自动优选回填，不上传任何数据",
            Ink.T_AUX, Ink.INK3, Ink.serif, 0.02f))
        col.addView(Views.space(a, 12f))
        col.addView(Views.hairline(a))

        for (s in SECS) {
            col.addView(Views.space(a, 14f))
            val secCard = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ink.dp(a, 14f), Ink.dp(a, 12f), Ink.dp(a, 14f), Ink.dp(a, 12f))
                background = Ink.roundRect(a, Ink.PAPER, 14f, Ink.LINE_SOFT, 0.8f)
            }
            secCard.addView(Views.text(a, s.h, Ink.T_BASE, Ink.SEAL, Ink.serifBold, 0.04f))
            secCard.addView(Views.space(a, 6f))
            val body = Views.text(a, s.b, Ink.T_AUX, Ink.INK2, Ink.serif, 0.01f)
            body.setLineSpacing(Ink.dp(a, 4f).toFloat(), 1f)
            secCard.addView(body)
            col.addView(secCard)
        }

        col.addView(Views.space(a, 18f))
        val btn = Views.primaryButton(a, "知 道 了") { dlg.dismiss() }
        col.addView(btn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        Views.prepareDialog(a, dlg, scroll, widthFraction = 0.93f, heightFraction = 0.86f)
        dlg.show()
    }
}
