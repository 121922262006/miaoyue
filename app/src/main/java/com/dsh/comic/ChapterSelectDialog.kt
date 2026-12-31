package com.dsh.comic

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * R64：章节多选弹窗（Mihon 扩展与在线规则书源共用）。
 *
 * 顶部：已选 N/M 章 + 全选 / 全不选 / 反选 / 只选未下载 / 最新 50 章；
 * 列表：RecyclerView 滚动多选（默认展示前 [limit] 章，计数与全选覆盖全部章节）；
 * 底部：下载选中（N）—— 确认后把选中项交给调用方批量投递。
 */
object ChapterSelectDialog {

    fun show(
        activity: AppCompatActivity,
        title: String,
        items: List<ChapterSelect.Item>,
        limit: Int = 300,
        onConfirm: (List<ChapterSelect.Item>) -> Unit,
    ) {
        if (items.isEmpty()) {
            Feedback.info(activity, "没有可选章节", 20)
            return
        }
        val model = ChapterSelect.State(items)
        val win = ChapterSelect.window(items, limit)
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        val countView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiKit.cTitle(activity))
        }
        root.addView(countView)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun action(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(activity, R.color.accent_deep))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            isClickable = true
            setOnClickListener { onClick() }
        }
        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(btnRow)
        }
        root.addView(scroll)

        if (win.hidden > 0) {
            val note = TextView(activity).apply {
                text = "章节较多：仅展示前 ${win.shown.size} 章；全选 / 只选未下载 / 最新 50 章仍按全部 ${win.total} 章计算"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(UiKit.cValue(activity))
                setPadding(0, dp(2), 0, dp(4))
            }
            root.addView(note)
        }

        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.5f).toInt().coerceAtLeast(dp(220)),
            )
            setHasFixedSize(true)
        }
        root.addView(rv)

        var dialogRef: AlertDialog? = null
        fun refreshHeader() {
            countView.text = model.summary()
            dialogRef?.getButton(AlertDialog.BUTTON_POSITIVE)?.let { b ->
                b.text = "下载选中（${model.selectedCount}）"
                b.isEnabled = model.selectedCount > 0
            }
        }
        lateinit var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>
        fun refreshAll() {
            adapter.notifyDataSetChanged()
            refreshHeader()
        }
        btnRow.addView(action("全选") { model.selectAll(); refreshAll() })
        btnRow.addView(action("全不选") { model.clear(); refreshAll() })
        btnRow.addView(action("反选") { model.invert(); refreshAll() })
        btnRow.addView(action("只选未下载") { model.selectOnlyUnseen(); refreshAll() })
        btnRow.addView(action("最新 50 章") { model.selectFirst(50); refreshAll() })

        adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount(): Int = win.shown.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    isClickable = true
                }
                val cb = CheckBox(parent.context).apply {
                    isClickable = false
                    isFocusable = false
                }
                val col = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val t = TextView(parent.context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(UiKit.cTitle(parent.context))
                }
                val sub = TextView(parent.context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(UiKit.cValue(parent.context))
                }
                col.addView(t)
                col.addView(sub)
                row.addView(cb)
                row.addView(col)
                return object : RecyclerView.ViewHolder(row) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val row = holder.itemView as LinearLayout
                val cb = row.getChildAt(0) as CheckBox
                val col = row.getChildAt(1) as LinearLayout
                val t = col.getChildAt(0) as TextView
                val sub = col.getChildAt(1) as TextView
                val item = win.shown[position]
                t.text = item.title
                sub.text = item.subtitle
                sub.visibility = if (item.subtitle.isEmpty()) View.GONE else View.VISIBLE
                cb.isChecked = model.isSelected(position)
                row.setOnClickListener {
                    model.toggle(position)
                    cb.isChecked = model.isSelected(position)
                    refreshHeader()
                }
            }
        }
        rv.adapter = adapter

        val builder = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(root)
            .setPositiveButton("下载选中", null)
            .setNegativeButton("取消", null)
        val dialog = builder.create()
        dialogRef = dialog
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val chosen = ChapterSelect.dedupe(model.selectedItems())
                if (chosen.isEmpty()) return@setOnClickListener
                dialog.dismiss()
                onConfirm(chosen)
            }
            refreshHeader()
        }
        dialog.show()
    }
}
