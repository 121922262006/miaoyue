import re, subprocess, os, time, json
SER = os.environ.get("ADB_SERIAL", "2HMYD22331403589")
def sh(*a):
    return subprocess.run(["adb","-s",SER,"shell"]+list(a),
        capture_output=True,text=True,encoding="utf-8",errors="replace",timeout=25).stdout

SKIP = {"离线","全部","最近","未读","书架","喵阅","排序","视图","重新扫描","进度","阅读日期","上次读到","发现","我的","设置"}

def screen_names():
    sh("uiautomator","dump","/sdcard/ui.xml")
    x = sh("cat","/sdcard/ui.xml")
    out=[]
    for tag in re.findall(r'<node\b[^>]*>', x):
        t=re.search(r'\btext="([^"]*)"',tag)
        b=re.search(r'\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',tag)
        if not (t and b): continue
        txt=t.group(1).strip()
        if not txt or txt in SKIP: continue
        y1=int(b.group(2))
        if y1 < 1050: continue   # 只取网格区
        out.append(txt)
    return out

seen=[]
for step in range(30):
    cur = screen_names()
    added = [c for c in cur if c not in seen]
    for c in added: seen.append(c)
    sh("input","swipe","540","2100","540","1300","150")
    time.sleep(0.35)
    if step>=2 and not added:
        break

print(json.dumps(seen, ensure_ascii=False, indent=0))
print("TOTAL", len(seen))
print("RarTest10 in list:", any("RarTest10" in s for s in seen))
