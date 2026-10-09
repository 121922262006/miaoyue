# -*- coding: utf-8 -*-
"""1) 设置页加「扫描手机上的漫画」
   2) 排序改成弹窗选择（名称/最近阅读/文件大小）
   3) Prefs 增加 SORT_SIZE
"""
# ---------- Prefs ----------
p = r'app\src\main\java\com\dsh\comic\Prefs.kt'
t = open(p, encoding='utf-8').read()
old = '''    const val SORT_RECENT = 2'''
new = '''    const val SORT_RECENT = 2
    const val SORT_SIZE = 3'''
assert old in t
t = t.replace(old, new, 1)
open(p, 'w', encoding='utf-8', newline='').write(t)
print('Prefs ok')

# ---------- 设置页 ----------
p = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(p, encoding='utf-8').read()
old = '''        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "导入漫画文件",
            "整批收进喵阅") { a.importFolderPick() })'''
new = '''        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "导入漫画文件",
            "整批收进喵阅") { a.importFolderPick() })
        box.addView(UiKit.rowAction(a, R.drawable.ic_scan, "扫描手机上的漫画",
            "下载目录 / 存储卡") { a.scanDeviceForComics() })'''
assert old in t
t = t.replace(old, new, 1)
open(p, 'w', encoding='utf-8', newline='').write(t)
print('Pages ok')

# ---------- LibraryActivity：排序弹窗 ----------
p = r'app\src\main\java\com\dsh\comic\LibraryActivity.kt'
t = open(p, encoding='utf-8').read()

old = '''    private fun cycleSort() {
        val next = (Prefs.sortMode(this) + 1) % 3
        Prefs.setSortMode(this, next)
        subtitle.text = "排序：" + when (next) {
            Prefs.SORT_NAME_DESC -> "名称 ↓"
            Prefs.SORT_RECENT -> "最近打开"
            else -> "名称 ↑"
        }
        applyFilter()
    }'''
new = '''    /** 排序：给个弹窗选，别再用「点一下换一种」那种猜谜式交互 */
    private fun showSortDialog() {
        val labels = arrayOf("名称 ↑", "名称 ↓", "最近阅读", "文件大小")
        val modes = intArrayOf(
            Prefs.SORT_NAME_ASC, Prefs.SORT_NAME_DESC, Prefs.SORT_RECENT, Prefs.SORT_SIZE
        )
        val cur = modes.indexOf(Prefs.sortMode(this)).coerceAtLeast(0)
        android.app.AlertDialog.Builder(this)
            .setTitle("书架排序")
            .setSingleChoiceItems(labels, cur) { d, which ->
                Prefs.setSortMode(this, modes[which])
                d.dismiss()
                applyFilter()
                Feedback.bump(findViewById(R.id.btn_sort))
            }
            .setNegativeButton("取消", null)
            .show()
    }'''
assert old in t, 'cycleSort not found'
t = t.replace(old, new, 1)

# 排序按钮改弹窗
t = t.replace('''            Feedback.pressEffect(it); cycleSort()''',
              '''            Feedback.pressEffect(it); showSortDialog()''')

# 排序逻辑加 SORT_SIZE
old2 = '''                Prefs.SORT_RECENT -> Prefs.openedAt(this, b.key).compareTo(Prefs.openedAt(this, a.key))
                else -> NaturalOrder.compare(a.title, b.title)'''
new2 = '''                Prefs.SORT_RECENT -> Prefs.openedAt(this, b.key).compareTo(Prefs.openedAt(this, a.key))
                Prefs.SORT_SIZE -> b.sizeBytes.compareTo(a.sizeBytes)
                else -> NaturalOrder.compare(a.title, b.title)'''
assert old2 in t, 'sort branch not found'
t = t.replace(old2, new2, 1)

open(p, 'w', encoding='utf-8', newline='').write(t)
print('LibraryActivity ok')
