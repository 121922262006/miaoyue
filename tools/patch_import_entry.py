# -*- coding: utf-8 -*-
"""设置页「更多」组加「导入漫画文件」入口。"""
p = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(p, encoding='utf-8').read()

old = '''        box.addView(UiKit.rowChevron(a, R.drawable.ic_discover, "网络来源",
            "${Prefs.remoteSources(a).size} 个") {
            a.startActivity(android.content.Intent(a, RemoteActivity::class.java))
        })'''
new = '''        box.addView(UiKit.rowChevron(a, R.drawable.ic_discover, "网络来源",
            "${Prefs.remoteSources(a).size} 个") {
            a.startActivity(android.content.Intent(a, RemoteActivity::class.java))
        })
        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "导入漫画文件",
            "整批收进喵阅") { a.importFolderPick() })'''
assert old in t, 'anchor not found'
t = t.replace(old, new, 1)

open(p, 'w', encoding='utf-8', newline='').write(t)
print('import entry added')
