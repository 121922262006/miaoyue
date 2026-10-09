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

# 两种形态都要匹配（踩过两次坑，务必写成这样）：
#   自闭合：<string name="k" value="v" />     ← 注意 value 在中间，不能写死成 name 后紧跟 />
#   开闭：  <string name="k"></string>        ← Android 写「空串」用的就是这种
pat = re.compile(r'<%s name="%s"(?:\s[^>]*)?(?:/>|>.*?</%s>)' % (tag, re.escape(key), tag), re.S)

matches = pat.findall(t)
if matches:
    # ⚠ 不能"先替换第一条、再循环删剩下的"：替换出来的新条目**本身也匹配模式**，
    #    循环会把它一起删掉（实测踩到：改完值条目直接消失）。
    #    正确做法：全部删掉，再插一条。
    t = pat.sub("", t)
    t = t.replace("</map>", "    " + new + "\n</map>")
    print("replace %s = %s（清理了 %d 处重复）" % (key, value, len(matches) - 1))
else:
    t = t.replace("</map>", "    " + new + "\n</map>")
    print("insert %s = %s" % (key, value))

p.write_text(t, encoding="utf-8")
