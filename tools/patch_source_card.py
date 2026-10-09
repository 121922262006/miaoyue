# -*- coding: utf-8 -*-
"""来源卡片：加锁定按钮 + 卡片底部的「筛选 / 搜索」入口。"""
p = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(p, encoding='utf-8').read()

def rep(a, b):
    global t
    assert a in t, 'NOT FOUND: ' + a[:80]
    t = t.replace(a, b, 1)

# ---------- 卡片头部：插入锁定按钮 ----------
rep('''        if (!a.selectMode) {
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
        }''','''        if (!a.selectMode) {
            // 锁定：防止批量删除时手滑删掉常用的源
            head.addView(ImageView(a).apply {
                setImageResource(if (s.locked) R.drawable.ic_lock else R.drawable.ic_lock_open)
                setColorFilter(
                    ContextCompat.getColor(a, if (s.locked) R.color.accent else R.color.text_value)
                )
                alpha = if (s.locked) 1f else 0.55f
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 20), UiKit.dp(a, 20))
                    .apply { marginEnd = UiKit.dp(a, 10) }
                setOnClickListener {
                    val now = Prefs.toggleLock(a, s.url)
                    a.flash(if (now) "已锁定「${s.name}」" else "已解锁「${s.name}」")
                    Feedback.bump(it)
                    onChange()
                }
            })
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
                alpha = if (s.locked) 0.3f else 1f
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 20), UiKit.dp(a, 20))
                    .apply { marginStart = UiKit.dp(a, 12) }
                setOnClickListener { confirmDelete(a, s, onChange) }
            })
        }''')

# ---------- 标签行加上锁定标记 ----------
rep('''        val tag = buildString {
            append(s.category)
            if (s.desc.isNotEmpty()) append(" · ").append(s.desc)
            if (!s.builtin) append("  [自定义]")
            if (!s.enabled) append("  [已禁用]")
        }
        card.addView(UiKit.text(a, tag, 12f, UiKit.cValue(a)).apply {
            setPadding(0, UiKit.dp(a, 4), 0, 0)
        })

        card.isClickable = true''','''        val tag = buildString {
            append(s.category)
            if (s.desc.isNotEmpty()) append(" · ").append(s.desc)
            if (!s.builtin) append("  [自定义]")
            if (!s.enabled) append("  [已禁用]")
            if (s.locked) append("  [已锁定]")
        }
        card.addView(UiKit.text(a, tag, 12f, UiKit.cValue(a)).apply {
            setPadding(0, UiKit.dp(a, 4), 0, 0)
        })

        // 底部两个小入口，对应皮皮猫卡片上的「筛选 / 搜索」
        if (!a.selectMode) {
            val actions = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, UiKit.dp(a, 10), 0, 0)
            }
            actions.addView(smallBtn(a, "筛选", R.drawable.ic_view) { showFilterDialog(a, s) })
            actions.addView(smallBtn(a, "搜索", R.drawable.ic_discover) {
                a.openFeed(s, FeedActivity.FILTER_ALL, focusSearch = true)
            })
            card.addView(actions)
        }

        card.isClickable = true''')

# ---------- 删除确认：锁定的直接拦住 ----------
rep('''    private fun confirmDelete(a: LibraryActivity, s: RssSource, onChange: () -> Unit) {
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
    }''','''    private fun confirmDelete(a: LibraryActivity, s: RssSource, onChange: () -> Unit) {
        if (s.locked) {
            Feedback.warn(a, "「${s.name}」已锁定，先解锁再删", bottomMarginDp = 78)
            return
        }
        android.app.AlertDialog.Builder(a)
            .setTitle("删除来源")
            .setMessage("确定删除「${s.name}」吗？\\n${s.url}")
            .setPositiveButton("删除") { _, _ ->
                if (Prefs.deleteSource(a, s.url)) {
                    a.toastOk("已删除「${s.name}」")
                    onChange()
                } else {
                    Feedback.warn(a, "「${s.name}」已锁定，没删", bottomMarginDp = 78)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 卡片底部的小圆角按钮 */
    private fun smallBtn(a: LibraryActivity, label: String, icon: Int, onClick: () -> Unit): View {
        val tv = TextView(a).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(ContextCompat.getColor(a, R.color.accent_deep))
            setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = UiKit.dp(a, 5)
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 6), UiKit.dp(a, 14), UiKit.dp(a, 6))
            background = chipBg(a, false)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiKit.dp(a, 8) }
        }
        tv.compoundDrawables.forEach { d ->
            d?.setTint(ContextCompat.getColor(a, R.color.accent_deep))
        }
        Feedback.pressEffect(tv)
        return tv
    }

    /** 单本来源的「筛选」：选好条件后带着条件打开文章列表 */
    private fun showFilterDialog(a: LibraryActivity, s: RssSource) {
        val items = arrayOf(
            "全部文章", "只看未读", "只看已读", "今天更新", "近 7 天更新"
        )
        android.app.AlertDialog.Builder(a)
            .setTitle("筛选「${s.name}」")
            .setItems(items) { _, which ->
                a.openFeed(s, which, focusSearch = false)
            }
            .setNegativeButton("取消", null)
            .show()
    }''')

open(p, 'w', encoding='utf-8', newline='').write(t)
print('Pages source card patched')
