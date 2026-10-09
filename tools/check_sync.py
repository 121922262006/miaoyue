"""检查模拟器上的进度同步结果（联调用小工具）。"""
import pathlib
import re
import sys

sys.stdout.reconfigure(encoding="utf-8")
path = pathlib.Path(sys.argv[1])
text = path.read_text(encoding="utf-8")


def show(key: str) -> None:
    m = re.search(r'name="%s" value="([^"]*)"' % re.escape(key), text)
    print("  %s = %s" % (key, m.group(1) if m else "(不存在)"))


print("① 另一台手机上读到的页数（期望 7）：")
show("last_page_primary:ComicsOld/test_12.pdf")
print("② 时间戳（期望 1791548618358，即远端那个更大的值）：")
show("opened_at_primary:ComicsOld/test_12.pdf")
print("③ 只有另一台读过的书（期望新增，值 3）：")
show("last_page_primary:Comics/只在另一台读过的书.cbz")
print()
print("远端快照：page=7  at=1791548618358；另一本 page=3")
