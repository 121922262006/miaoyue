# -*- coding: utf-8 -*-
"""把 Pages.kt 的「发现页」段落整块替换为可添加/禁用/删除来源的版本。"""
import io, os, sys

P = r'app\src\main\java\com\dsh\comic\Pages.kt'
src = open(P, encoding='utf-8').read()

START = "    // ==================================================================\n    //  发现页（订阅源仓库）"
END = "    // ==================================================================\n    //  缓存页"

i = src.index(START)
j = src.index(END)

NEW = '''    // ==================================================================
    //  发现页（订阅源管理：自由添加 / 禁用 / 删除）
    // ==================================================================
    fun buildDiscover(a: LibraryActivity, box: LinearLayout, sel: String = "全部") {
        box.removeAllViews()

        // ---- 顶部操作条 ----
        val bar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 12), UiKit.dp(a, 12), UiKit.dp(a, 6))
        }
        bar.addView(MaterialButton(a).apply {
            text = "+ 添加订阅源"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(0, UiKit.dp(a, 40), 1f)
            setOnClickListener { showAddSourceDialog(a) { buildDiscover(a, box, sel) } }
        })
        bar.addView(MaterialButton(a, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "恢复内置"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(a, 40)
            ).apply { marginStart = UiKit.dp(a, 8) }
            setOnClickListener {
                val n = Prefs.restoreBuiltins(a)
                a.flash(if (n > 0) "已恢复 $n 个内置源" else "内置源都还在")
                buildDiscover(a, box, sel)
            }
        })
        box.addView(bar)

        // ---- 分类 chips（按现有来源动态生成）----
        val all = Prefs.sources(a)
        val cats = ArrayList<String>()
        cats.add("全部")
        all.map { it.category }.distinct().sorted().forEach { cats.add(it) }
        if (all.any { !it.builtin } && !cats.contains("自定义")) cats.add("自定义")

        val chips = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val hsv = android.widget.HorizontalScrollView(a).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(UiKit.dp(a, 12), 0, UiKit.dp(a, 12), UiKit.dp(a, 8))
            addView(chips)
        }
        box.addView(hsv)
        for (c in cats) {
            val on = c == sel
            chips.addView(TextView(a).apply {
                text = c
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(if (on) Color.WHITE else ContextCompat.getColor(a, R.color.text_title))
                setPadding(UiKit.dp(a, 14), UiKit.dp(a, 6), UiKit.dp(a, 14), UiKit.dp(a, 6))
                background = chipBg(a, on)
                setOnClickListener { buildDiscover(a, box, c) }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiKit.dp(a, 8) }
            })
        }

        // ---- 来源卡片 ----
        val list = if (sel == "全部") all else all.filter { it.category == sel }
        if (list.isEmpty()) {
            box.addView(UiKit.gap(a))
            val t = UiKit.text(a, "这个分类下还没有来源，点上面「+ 添加订阅源」加一个。", 13f, UiKit.cValue(a))
            t.setPadding(UiKit.dp(a, 18), UiKit.dp(a, 10), UiKit.dp(a, 18), UiKit.dp(a, 10))
            box.addView(t)
        }
        for (s in list) box.addView(sourceCard(a, s) { buildDiscover(a, box, sel) })

        // ---- 说明 ----
        box.addView(UiKit.gap(a))
        val tip = UiKit.text(
            a,
            "共 ${all.size} 个来源（启用 ${all.count { it.enabled }}）· 内置 ${all.count { it.builtin }} \\u00b7 自定义 ${all.count { !it.builtin }}\\n" +
            "开关 = 启用/禁用（禁用的源不参与阅读）；垃圾桶 = 删除（内置源可用「恢复内置」找回）。\\n" +
            "这些都是站点自己公开发布的 RSS/Atom 地址，不含抓取规则，也不指向盗版站点。",
            12f, UiKit.cValue(a)
        )
        tip.setPadding(UiKit.dp(a, 18), UiKit.dp(a, 6), UiKit.dp(a, 18), UiKit.dp(a, 6))
        tip.setLineSpacing(UiKit.dp(a, 4).toFloat(), 1f)
        box.addView(tip)
    }

    private fun chipBg(a: LibraryActivity, on: Boolean) =
        android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = UiKit.dp(a, 14).toFloat()
            setColor(if (on) 0xFF1A1A1A.toInt() else ContextCompat.getColor(a, R.color.bg_row))
            if (on) setStroke(0, Color.TRANSPARENT)
            else setStroke(UiKit.dp(a, 1), 0xFFDDDDDD.toInt())
        }

    /** 单个来源卡片：标题 + 启用开关 + 删除；点卡片本体打开文章列表 */
    private fun sourceCard(a: LibraryActivity, s: RssSource, onChange: () -> Unit): View {
        val card = UiKit.card(a)
        card.alpha = if (s.enabled) 1f else 0.45f

        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            UiKit.text(a, s.name, 16f, UiKit.cTitle(a), true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        head.addView(androidx.appcompat.widget.SwitchCompat(a).apply {
            isChecked = s.enabled
            setOnCheckedChangeListener { _, v ->
                Prefs.toggleSource(a, s.url)
                a.flash(if (v) "已启用「${s.name}」" else "已禁用「${s.name}」")
                onChange()
            }
        })
        head.addView(ImageView(a).apply {
            setImageResource(R.drawable.ic_delete)
            setColorFilter(ContextCompat.getColor(a, R.color.text_value))
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 20), UiKit.dp(a, 20))
                .apply { marginStart = UiKit.dp(a, 12) }
            setOnClickListener { confirmDelete(a, s, onChange) }
        })
        card.addView(head)

        card.addView(UiKit.text(a, s.url, 11.5f, UiKit.cValue(a)).apply {
            setPadding(0, UiKit.dp(a, 6), 0, 0)
        })
        val tag = buildString {
            append(s.category)
            if (s.desc.isNotEmpty()) append(" · ").append(s.desc)
            if (!s.builtin) append("  [自定义]")
            if (!s.enabled) append("  [已禁用]")
        }
        card.addView(UiKit.text(a, tag, 12f, UiKit.cValue(a)).apply {
            setPadding(0, UiKit.dp(a, 4), 0, 0)
        })

        card.isClickable = true
        card.setOnClickListener {
            if (s.enabled) a.openFeed(s) else a.flash("「${s.name}」已禁用，先打开开关")
        }
        return card
    }

    private fun confirmDelete(a: LibraryActivity, s: RssSource, onChange: () -> Unit) {
        android.app.AlertDialog.Builder(a)
            .setTitle("删除来源")
            .setMessage("确定删除「${s.name}」吗？\\n${s.url}")
            .setPositiveButton("删除") { _, _ ->
                Prefs.deleteSource(a, s.url)
                a.flash("已删除「${s.name}」")
                onChange()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 添加订阅源对话框：名称 + RSS/Atom 地址 */
    private fun showAddSourceDialog(a: LibraryActivity, onDone: () -> Unit) {
        val pad = UiKit.dp(a, 20)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, UiKit.dp(a, 8), pad, 0)
        }
        val etName = android.widget.EditText(a).apply {
            hint = "名称（例如：某某博客）"
            setSingleLine()
        }
        val etUrl = android.widget.EditText(a).apply {
            hint = "RSS / Atom 地址（https://…）"
            setSingleLine()
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val etCat = android.widget.EditText(a).apply {
            hint = "分类（可留空，默认「自定义」）"
            setSingleLine()
        }
        box.addView(etName)
        box.addView(etUrl)
        box.addView(etCat)

        val dlg = android.app.AlertDialog.Builder(a)
            .setTitle("添加订阅源")
            .setView(box)
            .setPositiveButton("添加", null)      // 先不关，校验后再关
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = etName.text.toString().trim()
            var url = etUrl.text.toString().trim()
            val cat = etCat.text.toString().trim().ifEmpty { "自定义" }
            if (url.isEmpty()) { a.flash("请填写 RSS 地址"); return@setOnClickListener }
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
            val finalUrl = url
            val finalName = name.ifEmpty { runCatching { java.net.URI(finalUrl).host ?: finalUrl }.getOrDefault(finalUrl) }
            val ok = Prefs.addSource(a, RssSource(finalName, finalUrl, cat, "自定义添加"))
            if (ok) {
                a.flash("已添加「$finalName」")
                dlg.dismiss()
                onDone()
            } else {
                a.flash("这个地址已经存在了")
            }
        }
    }

'''

out = src[:i] + NEW + src[j:]
open(P, 'w', encoding='utf-8', newline='').write(out)
print('replaced %d chars with %d chars' % (j - i, len(NEW)))
