# -*- coding: utf-8 -*-
"""设置页加「从皮皮猫导入」入口。"""
p = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(p, encoding='utf-8').read()

old = '''        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "导入漫画文件",
            "整批收进喵阅") { a.importFolderPick() })'''
new = '''        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "导入漫画文件",
            "整批收进喵阅") { a.importFolderPick() })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_shelf, "从皮皮猫导入",
            if (PpcatImporter.available()) "已就绪" else "未设置") { a.importFromPpcat() })'''
assert old in t, 'anchor not found'
t = t.replace(old, new, 1)
open(p, 'w', encoding='utf-8', newline='').write(t)
print('ppcat import entry added')
