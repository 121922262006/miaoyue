# -*- coding: utf-8 -*-
"""1) Prefs 加「导入后清理皮皮猫缓存」开关
   2) 设置页加对应行
   3) LibraryActivity 的导入改用增量 Result + 支持清理
   4) 皮皮猫选择框显示已导入章节数
"""
import re

# ---------- 1) Prefs ----------
p = r'app\src\main\java\com\dsh\comic\Prefs.kt'
t = open(p, encoding='utf-8').read()
old = '''    /** 是否看过首启引导 */'''
new = '''    /** 从皮皮猫导入后，是否顺手清掉那边的源缓存（省一半空间） */
    fun ppcatClean(c: Context): Boolean = sp(c).getBoolean(K_PPCAT_CLEAN, false)
    fun setPpcatClean(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_PPCAT_CLEAN, v).apply() }

    /** 是否看过首启引导 */'''
assert old in t
t = t.replace(old, new, 1)
t = t.replace('    private const val K_ONBOARD = "onboarded"',
              '    private const val K_ONBOARD = "onboarded"\n    private const val K_PPCAT_CLEAN = "ppcat_clean_after_import"')
open(p, 'w', encoding='utf-8', newline='').write(t)
print('Prefs ok')

# ---------- 2) 设置页 ----------
p = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(p, encoding='utf-8').read()
old = '''        box.addView(UiKit.rowChevron(a, R.drawable.ic_shelf, "从皮皮猫导入",
            if (PpcatImporter.available()) "已就绪" else "未设置") { a.importFromPpcat() })'''
new = '''        box.addView(UiKit.rowChevron(a, R.drawable.ic_shelf, "从皮皮猫导入",
            if (PpcatImporter.available()) "已就绪" else "未设置") { a.importFromPpcat() })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_cache, "导入后清理源缓存",
            Prefs.ppcatClean(a)) { on ->
            Prefs.setPpcatClean(a, on)
            a.toastOk(if (on) "导入成功后会清掉皮皮猫那边的源文件，省一半空间" else "不再自动清理皮皮猫缓存")
        })'''
assert old in t
t = t.replace(old, new, 1)
open(p, 'w', encoding='utf-8', newline='').write(t)
print('Pages ok')
