# -*- coding: utf-8 -*-
"""把批量操作条的按钮改成位置化 id，两种模式（来源 / 漫画）复用同一排，标签在代码里设。"""
p = r'app\src\main\res\layout\activity_library.xml'
t = open(p, encoding='utf-8').read()

t = t.replace('android:id="@+id/batch_on"', 'android:id="@+id/batch_a"')
t = t.replace('android:id="@+id/batch_off"', 'android:id="@+id/batch_b"')
t = t.replace('android:id="@+id/batch_del"', 'android:id="@+id/batch_d"')

anchor = '        <com.google.android.material.button.MaterialButton\n            android:id="@+id/batch_d"'
assert anchor in t, 'anchor not found'
new_btn = (
    '        <com.google.android.material.button.MaterialButton\n'
    '            android:id="@+id/batch_c"\n'
    '            style="@style/Widget.Material3.Button.TextButton"\n'
    '            android:layout_width="wrap_content"\n'
    '            android:layout_height="wrap_content"\n'
    '            android:minWidth="0dp"\n'
    '            android:text="锁定"\n'
    '            android:textColor="#FFFFFFFF" />\n\n'
)
t = t.replace(anchor, new_btn + anchor, 1)
open(p, 'w', encoding='utf-8', newline='').write(t)
print('batch bar re-ided ok')
