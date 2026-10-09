"""解析 jacoco report.xml，把"值得关心"的覆盖率和"UI 天然测不到"的分开看。

用法: python coverage_report.py <report.xml> [--top N]

为什么不能只看总数：这个项目里 Activity/Adapter/View 占了绝大部分指令，
它们天然要靠真机验证（不是单测对象）。把它们混在一起，总数永远是 15~20%，
看上去"测试很差"，其实纯逻辑部分是另一个数量级。
"""
import sys
import xml.etree.ElementTree as ET

# 属于"UI / 平台集成"的类：这些靠真机验证，不计入纯逻辑统计
UI_HINTS = (
    "Activity", "Adapter", "Dialog", "View", "Worker", "Service", "Fragment",
    "Application", "App", "Layout", "Binding", "Prefs", "Pages", "UiKit",
    "Feedback", "Theme", "Widget", "Receiver", "Provider",
)


def is_ui(name: str) -> bool:
    simple = name.rsplit("/", 1)[-1]
    return simple.startswith("App") or any(h in simple for h in UI_HINTS)


def counter(node, kind: str) -> tuple:
    for c in node.findall("counter"):
        if c.get("type") == kind:
            return int(c.get("missed", 0)), int(c.get("covered", 0))
    return 0, 0


def main() -> None:
    path = sys.argv[1]
    top = 25
    if "--top" in sys.argv:
        top = int(sys.argv[sys.argv.index("--top") + 1])

    root = ET.parse(path).getroot()
    logic, ui = [], []
    for pkg in root.findall("package"):
        for cls in pkg.findall("class"):
            name = cls.get("name", "")
            m, c = counter(cls, "INSTRUCTION")
            if m + c == 0:
                continue
            row = (name, m, c, 100.0 * c / (m + c))
            (ui if is_ui(name) else logic).append(row)

    def totals(rows):
        m = sum(r[1] for r in rows)
        c = sum(r[2] for r in rows)
        return m, c, (100.0 * c / (m + c) if m + c else 0.0)

    print("=" * 74)
    print("纯逻辑（单测应当覆盖的部分）")
    m, c, pct = totals(logic)
    print("  类 %d 个 · 指令 %d/%d = %.1f%%" % (len(logic), c, m + c, pct))
    print("UI / 平台集成（靠真机验证，不计入上面的统计）")
    mu, cu, pctu = totals(ui)
    print("  类 %d 个 · 指令 %d/%d = %.1f%%" % (len(ui), cu, mu + cu, pctu))
    print("=" * 74)

    print("\n覆盖率最低的 %d 个纯逻辑类（缺口优先看这里）：" % top)
    print("  %-46s %6s  %s" % ("类", "覆盖", "未覆盖指令"))
    for name, mm, cc, p in sorted(logic, key=lambda r: (r[3], -r[1]))[:top]:
        simple = name.split(".")[-1].split("/")[-1]
        flag = "  <-- 完全没测" if cc == 0 else ""
        print("  %-46s %5.0f%%  %6d%s" % (simple, p, mm, flag))

    untested = [r for r in logic if r[2] == 0]
    print("\n完全没被执行的纯逻辑类：%d 个" % len(untested))
    for name, mm, cc, p in sorted(untested, key=lambda r: -r[1])[:12]:
        print("  %-46s %6d 指令" % (name.split(".")[-1].split("/")[-1], mm))


if __name__ == "__main__":
    main()
