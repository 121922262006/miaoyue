# -*- coding: utf-8 -*-
"""把残留的 Prefs.subscribed 用法换成 enabledSources，并补 ImageView 导入。"""
P = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(P, encoding='utf-8').read()

old = '${Prefs.subscribed(a).size} 个'
new = '${Prefs.enabledSources(a).size} 个'
n = t.count(old)
t = t.replace(old, new)

if 'import android.widget.ImageView' not in t:
    t = t.replace('import android.widget.LinearLayout',
                  'import android.widget.ImageView\nimport android.widget.LinearLayout')

open(P, 'w', encoding='utf-8', newline='').write(t)
print('replaced subscribed refs:', n)
