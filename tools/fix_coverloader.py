# -*- coding: utf-8 -*-
"""CoverLoader 加了磁盘缓存后，调用点要带上 Context。"""
import io

# Pages.kt：变量名是 a
p = r'app\src\main\java\com\dsh\comic\Pages.kt'
t = open(p, encoding='utf-8').read()
t = t.replace('${CoverLoader.count()} 张 · ${fmt(CoverLoader.bytes())}',
              '${CoverLoader.diskCount(a)} 张 · ${fmt(CoverLoader.bytes(a))}')
t = t.replace('CoverLoader.clear(); buildSettings(a, box)',
              'CoverLoader.clear(a); buildSettings(a, box)')
t = t.replace('CoverLoader.clear(); buildCache(a, box)',
              'CoverLoader.clear(a); buildCache(a, box)')
t = t.replace('封面 ${fmt(CoverLoader.bytes())}', '封面 ${fmt(CoverLoader.bytes(a))}')
open(p, 'w', encoding='utf-8', newline='').write(t)

# LibraryActivity.kt
p2 = r'app\src\main\java\com\dsh\comic\LibraryActivity.kt'
t2 = open(p2, encoding='utf-8').read()
t2 = t2.replace('CoverLoader.clear()', 'CoverLoader.clear(this)')
open(p2, 'w', encoding='utf-8', newline='').write(t2)

print('done')
