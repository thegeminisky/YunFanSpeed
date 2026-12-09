package com.yunfan.speed

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/** 结果页：卡片化延迟榜单，点按任意条目一键复制 IP。 */
class ResultActivity : Activity() {

    override fun finish() {
        super.finish()
        NavTransition.close(this)
    }

    override fun onBackPressed() {
        if (::menu.isInitialized && menu.isOpen()) menu.toggle(false) else super.onBackPressed()
    }

    private lateinit var list: ListView
    private lateinit var adapter: RowAdapter
    private lateinit var countText: TextView
    private lateinit var emptyText: TextView
    private lateinit var menu: SideMenu
    private var rows: List<Rec> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        Ink.edgeToEdge(this)
        reload()
    }

    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.addView(PaperBackdrop(this))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ink.dp(this@ResultActivity, 20f), Ink.dp(this@ResultActivity, 10f),
                Ink.dp(this@ResultActivity, 20f), Ink.dp(this@ResultActivity, 10f)
            )
            clipToPadding = false
        }
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        menu = SideMenu(this, "results")
        col.addView(PageBar.build(this, menu, "测速结果"))

        col.addView(Views.space(this, 6f))
        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        countText = Views.text(this, "", Ink.T_AUX, Ink.INK2, Ink.serif).apply {
            setPadding(
                Ink.dp(this@ResultActivity, 10f), Ink.dp(this@ResultActivity, 4f),
                Ink.dp(this@ResultActivity, 10f), Ink.dp(this@ResultActivity, 4f)
            )
            background = Ink.roundRect(this@ResultActivity, Ink.PAPER_CARD, 10f, Ink.LINE_SOFT, 0.8f)
        }
        infoRow.addView(countText)
        infoRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        infoRow.addView(Views.text(this, "点按行可复制 IP", Ink.T_AUX, Ink.INK3, Ink.serif))
        col.addView(infoRow)
        col.addView(Views.space(this, 10f))

        val listWrap = FrameLayout(this)
        list = ListView(this).apply {
            divider = null
            dividerHeight = Ink.dp(this@ResultActivity, 7f)
            setSelector(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, Ink.dp(this@ResultActivity, 2f), 0, Ink.dp(this@ResultActivity, 8f))
        }
        adapter = RowAdapter()
        list.adapter = adapter
        listWrap.addView(list, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        emptyText = Views.text(this, "", Ink.T_AUX, Ink.INK3, Ink.serif).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        listWrap.addView(emptyText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        col.addView(listWrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        Ink.insetPadding(col, Ink.dp(this, 20f), Ink.dp(this, 10f), Ink.dp(this, 10f))
        menu.attach(root)
        return root
    }

    private fun reload() {
        rows = Store.all().sortedBy { it.latency }
        countText.text = "共 ${String.format(Locale.US, "%,d", rows.size)} 个可连通 IP"
        if (rows.isEmpty()) {
            emptyText.text = "还没有可查看的结果\n先跑一轮测速"
            emptyText.visibility = View.VISIBLE
        } else {
            emptyText.visibility = View.GONE
        }
        adapter.notifyDataSetChanged()
    }

    private fun copyIp(ip: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ip", ip))
        Toast.makeText(this, "已复制 $ip", Toast.LENGTH_SHORT).show()
    }

    private class RowHolder(
        val line: LinearLayout,
        val rank: TextView,
        val ip: TextView,
        val ms: TextView,
        val bgFirst: android.graphics.drawable.Drawable,
        val bgNormal: android.graphics.drawable.Drawable,
        val rankTop3: android.graphics.drawable.Drawable,
        val rankNormal: android.graphics.drawable.Drawable
    ) {
        var boundIp: String = ""
        var boundFirst: Boolean? = null
        var boundTop3: Boolean? = null
    }

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val h: RowHolder = if (convertView != null) {
                convertView.tag as RowHolder
            } else {
                val bgFirst = Ink.ripple(Ink.roundRect(this@ResultActivity, 0xFFFFF8F5.toInt(), 13f, 0x66B0372B, 1.0f))
                val bgNormal = Ink.ripple(Ink.roundRect(this@ResultActivity, Ink.PAPER_CARD, 13f, Ink.LINE_SOFT, 0.8f))
                val rankTop3 = Ink.roundRect(this@ResultActivity, Ink.SEAL_SOFT, 7f)
                val rankNormal = Ink.roundRect(this@ResultActivity, Ink.PAPER_SUB, 7f)

                val line = LinearLayout(this@ResultActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        Ink.dp(this@ResultActivity, 12f), Ink.dp(this@ResultActivity, 11f),
                        Ink.dp(this@ResultActivity, 14f), Ink.dp(this@ResultActivity, 11f)
                    )
                }
                val rank = Views.text(this@ResultActivity, "", Ink.T_AUX, Ink.INK3, Ink.monoBold).apply {
                    gravity = Gravity.CENTER
                    setPadding(
                        Ink.dp(this@ResultActivity, 6f), Ink.dp(this@ResultActivity, 3f),
                        Ink.dp(this@ResultActivity, 6f), Ink.dp(this@ResultActivity, 3f)
                    )
                }
                line.addView(rank, LinearLayout.LayoutParams(
                    Ink.dp(this@ResultActivity, 32f), ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = Ink.dp(this@ResultActivity, 10f) })

                val ip = Views.text(this@ResultActivity, "", Ink.T_BASE, Ink.INK, Ink.mono).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                line.addView(ip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                val ms = Views.text(this@ResultActivity, "", Ink.T_AUX, Ink.DELAY_OK, Ink.monoBold).apply {
                    setPadding(
                        Ink.dp(this@ResultActivity, 8f), Ink.dp(this@ResultActivity, 4f),
                        Ink.dp(this@ResultActivity, 8f), Ink.dp(this@ResultActivity, 4f)
                    )
                    background = Ink.roundRect(this@ResultActivity, 0x1634994B, 8f)
                }
                line.addView(ms)

                val created = RowHolder(line, rank, ip, ms, bgFirst, bgNormal, rankTop3, rankNormal)
                line.tag = created
                line.setOnClickListener {
                    if (created.boundIp.isNotEmpty()) copyIp(created.boundIp)
                }
                created
            }

            val r = rows[position]
            val first = position == 0
            val top3 = position < 3
            h.boundIp = r.ip
            if (h.boundFirst != first) {
                h.boundFirst = first
                h.line.background = if (first) h.bgFirst else h.bgNormal
                h.ip.setTextColor(if (first) Ink.SEAL else Ink.INK)
                h.ip.typeface = if (first) Ink.monoBold else Ink.mono
            }
            if (h.boundTop3 != top3) {
                h.boundTop3 = top3
                h.rank.setTextColor(if (top3) Ink.SEAL else Ink.INK3)
                h.rank.background = if (top3) h.rankTop3 else h.rankNormal
            }
            h.rank.text = String.format(Locale.US, "%02d", position + 1)
            h.ip.text = r.ip
            h.ms.text = String.format(Locale.US, "%.1f ms", r.latency)
            return h.line
        }
    }
}
