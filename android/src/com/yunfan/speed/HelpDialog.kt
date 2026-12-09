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
            "一 · 这个工具在做什么",
            "从 Cloudflare 公开的 IP 段里，挑出对你这台手机、当前网络最快最稳的 IP。" +
                    "同一个域名在 Cloudflare 的成千上万个 IP 上都能访问，但不同 IP 落在不同机房、走不同线路，" +
                    "延迟和速度能差好几倍。测一次、挑最好的填进代理软件，体验就是两个世界。"
        ),
        Sec(
            "二 · 工作原理（三步）",
            "① 延迟筛选：对每个候选 IP 的 443 端口发起 TCP 握手，记录握手耗时；重复若干次取平均，超时算丢包。" +
                    "丢包率或平均延迟超过上限的直接淘汰。\n" +
                    "② 地区码：对通过的 IP 请求 /cdn-cgi/trace，读取 colo 字段（IATA 机场码），用于按机房筛选。\n" +
                    "③ 下载测速：对延迟最好的前 N 个 IP 直连 443，从 speed.cloudflare.com 下载一段数据，" +
                    "按“实际字节 ÷ 实际耗时”算 MB/s。延迟决定“点开快不快”，速度决定“下载卡不卡”，两个都要看。"
        ),
        Sec(
            "三 · 为什么第一次要全量测试",
            "可连通列表是后面所有测试的基础。第一次没有列表，只能从整个 IP 池里按比例抽样扫一遍" +
                    "（默认 1%，约 1.5 万个），把能连上的存下来。以后普通 / 快速测试都只在这个列表里跑，" +
                    "几十秒就能出结果，不必再扫全池。"
        ),
        Sec(
            "四 · 内置预置结果（本版本新增）",
            "这一版第一次启动时，已经内置了 6,200 多个真机实测、且都验证过地区码的可连通 IP。" +
                    "所以你可以立刻点「开始测试」跑一次普通测试，不用先干等十几分钟。\n" +
                    "（另有约 650 个 IP 虽然 TCP 能握手、但不响应 HTTP 探测，属于“假可用”，已经提前剔掉了。）\n" +
                    "但预置数据只是“起点”：它的延迟和速度属于别人当时的网络，和你的 WiFi、运营商不一定一致。" +
                    "建议找一次空闲时间点「全量测试」，用你自己网络测出的结果覆盖它。" +
                    "此后每次测试都会自动更新列表，新结果永远优先于预置数据。"
        ),
        Sec(
            "五 · 什么时候需要重新测",
            "· 换了 WiFi / 路由器 / 宽带：要重测，出口线路完全变了。\n" +
                    "· 换了手机卡、或从 WiFi 切到流量：要重测，运营商路由和 QoS 都不同。\n" +
                    "· 换了手机 / 平板：可连通 IP 可以继续用（公网地址与设备无关），但延迟和速度会变，建议重测。\n" +
                    "· 换了城市 / 出差回家：建议重测。\n" +
                    "· 同一网络隔了几天：跑普通测试就够，它会顺带把失效 IP 剔除。\n" +
                    "· 晚高峰 / 深夜：速度差别很大，最好在你常用的时段测。\n" +
                    "· 代理突然变慢但 IP 还显示可用：先跑快速测试换一批试试。"
        ),
        Sec(
            "六 · 结果会保存吗",
            "会。每轮结果的 IP、延迟、丢包、地区码、速度都写在应用私有目录里，退出应用、重启手机都不会丢，" +
                    "下次打开直接沿用。新结果覆盖同一 IP 的旧记录；普通 / 快速测试中连不上的 IP 会被自动移除。\n" +
                    "如果一整轮几乎全部失败（比如 WiFi 掉线、需要网页认证），应用会判定为网络异常，" +
                    "这一轮不删任何旧 IP，避免把好数据误删。\n" +
                    "设置里有「清除可连通 IP 列表」，清空后需要重新做一次全量测试。"
        ),
        Sec(
            "七 · 三个测试的区别",
            "全量测试：从 IP 池按比例抽样，几分钟，产出可连通列表。设置里的比例决定抽多少（默认 1%）。\n" +
                    "普通测试：测整个可连通列表 + 延迟前 20 名下载测速，几十秒到几分钟。\n" +
                    "快速测试：从列表里随机抽 1000 个（不足则全用）+ 延迟前 5 名测速，通常半分钟以内。\n" +
                    "每次点「全量测试」都会重新随机抽样，样本和上一轮不一样；测到的新 IP 会并进列表，" +
                    "旧记录不会被清空，所以列表会越攒越全（普通 / 快速测试里发现某 IP 已经连不上，才会把它移出）。\n" +
                    "本版首次进入因为已有预置列表，默认就是普通测试；等你手动跑过一次全量后，以后也都默认普通测试。"
        ),
        Sec(
            "八 · 设置改完就生效",
            "设置里的每一项改完立刻保存，没有「保存」按钮，返回主页下一轮就生效。" +
                    "数值框留空或填了非法值时会沿用上一次的合法值，不会把配置写坏。"
        ),
        Sec(
            "九 · 并发与耗时",
            "延迟测试并发默认 100（上限 100）。并发越高越快，但太高容易被运营商或路由器当成异常流量，" +
                    "反而丢包、更耗电。50 是保守值，100 是实测下来速度与稳定性的平衡点。\n" +
                    "上方的耗时预估按“约一半 IP 会等到超时”估算，实际会因网络状况上下浮动 30% 左右。" +
                    "1% 全量在 100 并发下大约 5~8 分钟，50 并发要翻倍。"
        ),
        Sec(
            "十 · 地区码 colo 是什么",
            "colo 是 Cloudflare 边缘机房所在的 IATA 机场码：HKG 香港、NRT 东京、KIX 大阪、SIN 新加坡、" +
                    "LAX 洛杉矶、SJC 圣何塞、SEA 西雅图、FRA 法兰克福、AMS 阿姆斯特丹、CDG 巴黎等等。\n" +
                    "同一个 IP 在不同时间可能由不同机房响应，所以 colo 只是“这次测出来的归属”。" +
                    "想只用某个地区的节点，在设置里填 colo（如 HKG），普通 / 快速测试就只测那批 IP；" +
                    "结果页也能按 colo 筛选查看。全量测试不受 colo 限制——它负责先把可连通列表建起来。\n" +
                    "填了列表里没有的机房（例如 STL 圣路易斯），普通 / 快速测试会当场提示、不会再白跑一轮报“全部失败”。" +
                    "扫不到某个机房不是故障：IP 落到哪个机房由 Cloudflare 按你的线路实时决定。" +
                    "需要那个方向时，挑地理相邻的机房替代：圣路易斯 → ORD 芝加哥 / IAD 阿什本 / DFW 达拉斯；" +
                    "也可以把抽样比例调大后重跑全量，样本越多越可能覆盖到。"
        ),
        Sec(
            "十一 · 为什么延迟低速度却慢",
            "延迟只测「你 → Cloudflare 边缘」这一段握手；真正的下载还受边缘 → 源站、运营商 QoS、晚高峰拥塞影响。" +
                    "有些 IP 延迟 60 ms 却被限速到几十 KB/s，这就是“假快”。所以本工具对延迟最好的前 N 名一定做下载测速，" +
                    "速度差的会排在后面；也可以在设置里填「速度下限」，低于它的 IP 不参与优选。\n" +
                    "移动宽带尤其容易出现“低延迟、低速度”，建议把速度下限设在 5 MB/s 左右。"
        ),
        Sec(
            "十二 · 流量与耗电",
            "延迟筛选只做 TCP 握手和几百字节的 trace 请求，流量可以忽略；下载测速每个 IP 有上限（受测速时长限制），" +
                    "默认只测前 20 名。一整轮 1% 全量大约几十到几百 MB，建议在 WiFi 下做。\n" +
                    "测试期间网络满载、屏幕常亮，耗电会比平时快，属正常现象。"
        ),
        Sec(
            "十三 · 测出来全是 N/A 或全部不可用",
            "· 连了需要认证的公共 WiFi（校园网、酒店网）：强制门户会把所有连接劫持成 302，症状是" +
                    "“99% 可用、延迟只有几毫秒、colo 全是 N/A”，这时测什么都是假的，先完成认证再测。\n" +
                    "· 开着全局代理 / VPN：部分代理会拦截直连，先关掉再测。\n" +
                    "· 把延迟上限调大、丢包上限调到 1.0，端口在 443 / 80 之间换一下再试。\n" +
                    "· 公司 / 校园网可能有出站限制，换个网络对比一下。"
        ),
        Sec(
            "十四 · 测出来的 IP 怎么用",
            "点首页的「本轮最优」卡片，会把最优 IP 复制到剪贴板（提示已复制），直接粘到代理软件的节点地址里；" +
                    "端口一般 443，TLS / WebSocket 按你原来的配置。点卡片右上角「全部结果 ›」可以看完整列表，" +
                    "按延迟或速度排序、按 colo 筛选，挑一个你喜欢的。\n" +
                    "注意：「优选 IP」只优化你到边缘这一段，源站回源链路改不了。"
        ),
        Sec(
            "十五 · 速度数字怎么理解",
            "这里测的是单线程、短时下载，只代表“这个 IP 此刻这条路的单连接吞吐”，不等于你多线程下载的满速。" +
                    "10 MB/s 以上很流畅，5 MB/s 能看 4K，1 MB/s 以下基本没法看视频。数值随时间段波动是正常的。"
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
            "云帆 v$ver · 延迟筛选 + 端到端校验，全部在本机完成，不上传任何数据",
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
