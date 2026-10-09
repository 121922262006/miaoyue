# -*- coding: utf-8 -*-
"""把布局里的硬编码颜色换成 @color 资源引用，以支持暗黑模式。"""
import io, os, re, sys

REPL = [
    ('android:background="#FFF2F2F2"', 'android:background="@color/bg_page"'),
    ('android:background="#FFFFFFFF"', 'android:background="@color/bg_row"'),
    ('android:background="#FF000000"', 'android:background="@color/bg_header"'),
    ('android:background="#FF1A1A1A"', 'android:background="@color/text_title"'),
    ('android:background="#FFEDEDED"', 'android:background="@color/bg_cover_ph"'),
    ('android:textColor="#FF1A1A1A"', 'android:textColor="@color/text_title"'),
    ('android:textColor="#FF8A8A8A"', 'android:textColor="@color/text_value"'),
    ('android:textColor="#FF9A9A9A"', 'android:textColor="@color/text_on_header_sub"'),
    ('android:textColor="#FFFFFFFF"', 'android:textColor="@color/text_header"'),
    ('app:cardBackgroundColor="#FFFFFFFF"', 'app:cardBackgroundColor="@color/bg_card"'),
]

files = sys.argv[1:]
for f in files:
    t = open(f, encoding='utf-8').read()
    before = t
    for a, b in REPL:
        t = t.replace(a, b)
    if t != before:
        open(f, 'w', encoding='utf-8', newline='').write(t)
        print('updated', os.path.basename(f))
    else:
        print('unchanged', os.path.basename(f))
