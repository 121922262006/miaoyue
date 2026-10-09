# -*- coding: utf-8 -*-
"""在设置页「更多」组里加「网络来源」入口，并把书架空状态的引导补上网络来源。"""
p = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(p, encoding='utf-8').read()

old = '''        box.addView(UiKit.rowChevron(a, R.drawable.ic_cache, "缓存管理") {
            a.switchTab(LibraryActivity.TAB_CACHE)
        })'''
new = '''        box.addView(UiKit.rowChevron(a, R.drawable.ic_cache, "缓存管理") {
            a.switchTab(LibraryActivity.TAB_CACHE)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_discover, "网络来源",
            "${Prefs.remoteSources(a).size} 个") {
            a.startActivity(android.content.Intent(a, RemoteActivity::class.java))
        })'''
assert old in t, 'settings anchor not found'
t = t.replace(old, new, 1)

open(p, 'w', encoding='utf-8', newline='').write(t)
print('settings entry added')
