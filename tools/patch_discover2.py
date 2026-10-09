# -*- coding: utf-8 -*-
"""发现页 v2（修正版）：容器先声明 -> 函数声明 -> 再创建视图，避免"先用后声明"。"""
P = r'app\src\main\java\com\dsh\comic\Pages.kt'
src = open(P, encoding='utf-8').read()

START = "    // ==================================================================\n    //  发现页（订阅源管理"
END = "    // ==================================================================\n    //  缓存页"
i = src.index(START)
j = src.index(END)

NEW = r'''    // ==================================================================
    //  发现页（订阅源管理：搜索 / 添加 / 导入 OPML / 多选批量 / 禁用 / 删除）
    // ==================================================================
    fun buildDiscover(a: LibraryActivity, box: LinearLayout) {
        box.removeAllViews()

        // ---------- 顶部操作条 ----------
        val bar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 12), UiKit.dp(a, 12), UiKit.dp(a, 4))
        }
        bar.addView(MaterialButton(a).apply {
            text = "+ 添加订阅源"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0; minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(0, UiKit.dp(a, 40), 1f)
            setOnClickListener { showAddSourceDialog(a) { a.rebuildDiscover() } }
        })
        bar.addView(MaterialButton(a, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "导入 OPML"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0; minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(a, 40)
            ).apply { marginStart = UiKit.dp(a, 8) }
            setOnClickListener { a.importOpml() }
        })
        bar.addView(MaterialButton(a, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "恢复内置"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0; minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(a, 40)
            ).apply { marginStart = UiKit.dp(a, 8) }
            setOnClickListener {
                val n = Prefs.restoreBuiltins(a)
                a.flash(if (n > 0) "已恢复 $n 个内置源" else "内置源都还在")
                a.rebuildDiscover()
            }
        })

        // ---------- 搜索框 ----------
        val search = android.widget.EditText(a).apply {
            hint = "搜索名称 / 网址 / 描述"
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiKit.cTitle(a))
            setHintTextColor(UiKit.cValue(a))
            setText(a.discQuery)
            setPadding(UiKit.dp(a, 14), UiKit.dp(a, 8), UiKit.dp(a, 14), UiKit.dp(a, 8))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = UiKit.dp(a, 10).toFloat()
                setColor(ContextCompat.getColor(a, R.color.bg_row))
                setStroke(UiKit.dp(a, 1), 0xFFDDDDDD.toInt())
            }
        }
        val searchWrap = LinearLayout(a).apply {
            setPadding(UiKit.dp(a, 12), 0, UiKit.dp(a, 12), UiKit.dp(a, 4))
        }
        searchWrap.addView(search, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(a, 42)
        ))

        // ---------- 先建容器与函数，再创建视图 ----------
        val all = Prefs.sources(a)
        val cats = ArrayList<String>()
        cats.add("全部")
        all.map { it.category }.distinct().sorted().forEach { cats.add(it) }

        val chips = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val chipViews = ArrayList<TextView>()
        val listBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        fun styleChips() {
            for (tv in chipViews) {
                val on = tv.text.toString() == a.discCat
                tv.setTextColor(if (on) Color.WHITE else ContextCompat.getColor(a, R.color.text_title))
                tv.background = chipBg(a, on)
            }
        }

        fun rebuildList() {
            listBox.removeAllViews()
            val list = a.discoverList()
            val sum = UiKit.text(
                a,
                "共 ${all.size} 个 · 启用 ${all.count { it.enabled }} · 显示 ${list.size}" +
                    if (a.selectMode) " ｜ 多选：点条目勾选" else " ｜ 长按可多选",
                12f, UiKit.cValue(a)
            )
            sum.setPadding(UiKit.dp(a, 16), UiKit.dp(a, 4), UiKit.dp(a, 16), UiKit.dp(a, 6))
            listBox.addView(sum)

            if (list.isEmpty()) {
                val t = UiKit.text(a, "没有匹配的来源。换个关键词，或点「+ 添加订阅源」。", 13f, UiKit.cValue(a))
                t.setPadding(UiKit.dp(a, 18), UiKit.dp(a, 10), UiKit.dp(a, 18), UiKit.dp(a, 10))
                listBox.addView(t)
                return
            }
            for (s in list) listBox.addView(sourceCard(a, s) { rebuildList() })
        }

        // ---------- 按顺序装配 ----------
        box.addView(bar)
        box.addView(searchWrap)

        val hsv = android.widget.HorizontalScrollView(a).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(UiKit.dp(a, 12), 0, UiKit.dp(a, 12), UiKit.dp(a, 6))
            addView(chips)
        }
        box.addView(hsv)
        for (c in cats) {
            val tv = TextView(a).apply {
                text = c
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(UiKit.dp(a, 14), UiKit.dp(a, 6), UiKit.dp(a, 14), UiKit.dp(a, 6))
                setOnClickListener {
                    a.discCat = c
                    styleChips()
                    rebuildList()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiKit.dp(a, 8) }
            }
            chipViews.add(tv)
            chips.addView(tv)
        }

        box.addView(listBox)
        styleChips()
        rebuildList()

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                a.discQuery = s?.toString() ?: ""
                rebuildList()
            }
        })

        // ---------- 说明 ----------
        box.addView(UiKit.gap(a))
        val tip = UiKit.text(
            a,
            "OPML 是各家 RSS 阅读器通用的订阅清单格式——一个文件一次导入一批源。\n" +
            "批量操作：长按任意条目进入多选，再用底部「全选 / 启用 / 禁用 / 删除」。\n" +
            "这些都是站点自己公开发布的 RSS/Atom 地址，不含抓取规则，也不指向盗版站点。",
            12f, UiKit.cValue(a)
        )
        tip.setPadding(UiKit.dp(a, 18), UiKit.dp(a, 6), UiKit.dp(a, 18), UiKit.dp(a, 12))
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

    /** 单个来源卡片：多选时显示勾选框；否则显示启用开关 + 删除 */
    private fun sourceCard(a: LibraryActivity, s: RssSource, onChange: () -> Unit): View {
        val card = UiKit.card(a)
        val picked = a.selected.contains(s.url)
        card.alpha = when {
            a.selectMode -> if (picked) 1f else 0.65f
            s.enabled -> 1f
            else -> 0.45f
        }

        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (a.selectMode) {
            head.addView(android.widget.CheckBox(a).apply {
                isChecked = picked
                isClickable = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(a, 6) }
            })
        }
        head.addView(
            UiKit.text(a, s.name, 16f, UiKit.cTitle(a), true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (!a.selectMode) {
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
        }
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
            if (a.selectMode) a.toggleSelect(s.url)
            else if (s.enabled) a.openFeed(s)
            else a.flash("「${s.name}」已禁用，先打开开关")
        }
        card.setOnLongClickListener {
            if (a.selectMode) a.exitSelect() else a.enterSelect(s.url)
            true
        }
        return card
    }

    private fun confirmDelete(a: LibraryActivity, s: RssSource, onChange: () -> Unit) {
        android.app.AlertDialog.Builder(a)
            .setTitle("删除来源")
            .setMessage("确定删除「${s.name}」吗？\n${s.url}")
            .setPositiveButton("删除") { _, _ ->
                Prefs.deleteSource(a, s.url)
                a.flash("已删除「${s.name}」")
                onChange()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 添加订阅源对话框：名称 + RSS/Atom 地址 + 分类 */
    private fun showAddSourceDialog(a: LibraryActivity, onDone: () -> Unit) {
        val pad = UiKit.dp(a, 20)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, UiKit.dp(a, 8), pad, 0)
        }
        val etName = android.widget.EditText(a).apply { hint = "名称（例如：某某博客）"; setSingleLine() }
        val etUrl = android.widget.EditText(a).apply {
            hint = "RSS / Atom 地址（https://…）"
            setSingleLine()
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val etCat = android.widget.EditText(a).apply { hint = "分类（可留空，默认「自定义」）"; setSingleLine() }
        box.addView(etName); box.addView(etUrl); box.addView(etCat)

        val dlg = android.app.AlertDialog.Builder(a)
            .setTitle("添加订阅源")
            .setView(box)
            .setPositiveButton("添加", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = etName.text.toString().trim()
            var url = etUrl.text.toString().trim()
            val cat = etCat.text.toString().trim().ifEmpty { "自定义" }
            if (url.isEmpty()) { a.flash("请填写 RSS 地址"); return@setOnClickListener }
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
            val finalName = name.ifEmpty {
                runCatching { java.net.URI(url).host ?: url }.getOrDefault(url)
            }
            val ok = Prefs.addSource(a, RssSource(finalName, url, cat, "自定义添加"))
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
for imp in ['import android.widget.CheckBox', 'import android.widget.EditText',
            'import android.text.TextWatcher', 'import android.text.Editable']:
    if imp not in out:
        out = out.replace('import android.widget.ImageView',
                          imp + '\nimport android.widget.ImageView', 1)

open(P, 'w', encoding='utf-8', newline='').write(out)
print('replaced %d -> %d chars' % (j - i, len(NEW)))
