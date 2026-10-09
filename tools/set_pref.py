"""改一个 SharedPreferences 值（验证渲染效果用；仅测试脚本，不属于 App）。

用法: set_pref.py <prefs.xml> <key> <value> <boolean|int|long|string>
"""
import re
import sys
import pathlib

path, key, value, typ = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
p = pathlib.Path(path)
t = p.read_text(encoding="utf-8")
tag = {"boolean": "boolean", "int": "int", "long": "long", "string": "string"}[typ]
pat = re.compile(r'<%s name="%s"[^>]*/>' % (tag, re.escape(key)))
new = '<%s name="%s" value="%s" />' % (tag, key, value)
if pat.search(t):
    t = pat.sub(new, t)
else:
    t = t.replace("</map>", "    " + new + "\n</map>")
p.write_text(t, encoding="utf-8")
print("set", key, "=", value)
