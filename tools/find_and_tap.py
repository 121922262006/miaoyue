import re, subprocess, os, sys, time

SER = os.environ.get("ADB_SERIAL", "2HMYD22331403589")
def sh(*a):
    return subprocess.run(["adb", "-s", SER, "shell"] + list(a),
                          capture_output=True, text=True, encoding="utf-8", errors="replace").stdout
def swipe(x1,y1,x2,y2,ms=250):
    sh("input","swipe",str(x1),str(y1),str(x2),str(y2),str(ms))
NODE = re.compile(r'<node\b[^>]*>')
def attr(tag, name):
    m = re.search(r'\b%s="([^"]*)"' % name, tag)
    return m.group(1) if m else None

target = sys.argv[1] if len(sys.argv)>1 else "RarTest10"
seen = []
for round in range(40):
    sh("uiautomator","dump","/sdcard/ui.xml")
    x = sh("cat","/sdcard/ui.xml")
    found = None
    for tag in NODE.findall(x):
        t = attr(tag,"text") or ""
        b = attr(tag,"bounds") or ""
        if target in t:
            m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', b)
            if m:
                x1,y1,x2,y2 = map(int,m.groups())
                found = ((x1+x2)//2,(y1+y2)//2, t[:60])
    if found:
        print("FOUND:", found)
        sh("input","tap",str(found[0]),str(found[1]))
        sys.exit(0)
    swipe(540, 2000, 540, 700, 250)
    time.sleep(0.5)
print("NOT FOUND after scrolling")
