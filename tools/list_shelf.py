import re, subprocess, os, sys, time
SER = os.environ.get("ADB_SERIAL", "2HMYD22331403589")
def sh(*a):
    return subprocess.run(["adb","-s",SER,"shell"]+list(a),
        capture_output=True,text=True,encoding="utf-8",errors="replace",timeout=30).stdout

# go to top first
for _ in range(15):
    sh("input","swipe","540","1300","540","2100","120")

seen = []
for step in range(40):
    sh("uiautomator","dump","/sdcard/ui.xml")
    x = sh("cat","/sdcard/ui.xml")
    names=[]
    for tag in re.findall(r'<node\b[^>]*>', x):
        t=re.search(r'\btext="([^"]*)"',tag)
        b=re.search(r'\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',tag)
        rid=re.search(r'\bresource-id="([^"]*)"',tag)
        if not (t and b): continue
        txt=t.group(1)
        if not txt: continue
        if 'title' in (rid.group(1) if rid else ''):
            names.append((txt,int(b.group(2))))
    for n,y in names:
        if n not in [s[0] for s in seen]:
            seen.append((n,y))
    sh("input","swipe","540","2100","540","1300","150")
    time.sleep(0.35)

print("=== 共采集 %d 个书名 ===" % len(seen))
for n,y in seen:
    print(n)
