"""改一个 SharedPreferences 值（验证用；仅测试脚本，不属于 App）。

用法: set_pref.py <prefs.xml> <key> <value> <boolean|int|long|string>

⚠ 两个必须处理的形态（踩过坑）：
1. **空字符串**在 Android 里写成 `<string name="k"></string>`（开闭标签），
   而不是自闭合的 `<string name="k" value="" />`。只匹配自闭合标签的话，
   脚本会**追加出重复键**，而 SharedPreferences 解析时取**第一个** ——
   于是"我明明写了值，App 却读到空"，极难排查（实测在真机上卡了一轮）。
2. 文件里可能已经存在重复键（历史遗留），必须一并去重，否则改完还是不生效。
"""
import pathlib
import re
import sys

path, key, value, typ = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
p = pathlib.Path(path)
t = p.read_text(encoding="utf-8")
tag = {"boolean": "boolean", "int": "int", "long": "long", "string": "string"}[typ]
new = '<%s name="%s" value="%s" />' % (tag, key, value)

# 两种形态都匹配：自闭合 与 开闭标签
pat = re.compile(r'<%s name="%s"\s*(?:/>|>.*?</%s>)' % (tag, re.escape(key), tag), re.S)

matches = pat.findall(t)
if matches:
    # 第一处替换成新值，其余重复键删掉（否则 Android 读第一个，改动不生效）
    t = pat.sub(new, t, count=1)
    while pat.search(t):
        t = pat.sub("", t, count=1)
    print("replace %s = %s（并清理了 %d 处重复）" % (key, value, len(matches) - 1))
else:
    t = t.replace("</map>", "    " + new + "\n</map>")
    print("insert %s = %s" % (key, value))

p.write_text(t, encoding="utf-8")
