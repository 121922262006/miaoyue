import re, sys, subprocess, os, time

SER = os.environ.get("ADB_SERIAL", "2HMYD22331403589")

def sh(*a):
    return subprocess.run(["adb", "-s", SER, "shell"] + list(a),
                          capture_output=True, text=True, encoding="utf-8", errors="replace").stdout

def dump():
    sh("uiautomator", "dump", "/sdcard/ui.xml")
    x = sh("cat", "/sdcard/ui.xml")
    return x

# parse nodes: text, bounds, checked, class
NODE = re.compile(r'<node\b[^>]*>')
def attr(tag, name):
    m = re.search(r'\b%s="([^"]*)"' % name, tag)
    return m.group(1) if m else None

def parse(x):
    out = []
    for tag in NODE.findall(x):
        t = attr(tag, "text") or ""
        b = attr(tag, "bounds") or ""
        ck = attr(tag, "checked")
        cl = attr(tag, "class") or ""
        if ck is not None:
            m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', b)
            if not m: continue
            x1,y1,x2,y2 = map(int, m.groups())
            out.append({"text": t, "cx": (x1+x2)//2, "cy": (y1+y2)//2,
                        "checked": ck == "true", "cls": cl, "top": y1})
    return out

x = dump()
items = parse(x)
print("checkable items:", len(items))
for it in items:
    print(("V" if it["checked"] else " "), it["text"][:60], it["cy"])
