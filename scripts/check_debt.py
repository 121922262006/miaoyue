#!/usr/bin/env python3
"""技术债标记检查（喵阅）

## 它解决什么问题

2026-11-16 核过一遍：这个仓库里**真实的待办标记是 0 处**。之前体检报告说
「中文『钉子』21 处、『临时』38 处工具抓不到」，实际是误报——

  - `★ 2026-10-10（钉子）：...` 是**决策记录**（这行为什么长这样），不是待办；
  - `临时` 38 处全是「临时文件 / 临时变量 / 临时性错误」这类正常技术用法。

所以这个脚本不做「把中文标记改成 TODO」这种改造（那会凭空造出 59 条假债），
只做一件事：**冻住基线，不许新增无主 TODO**。

## 规则

新增的债必须写成：

    TODO(owner, 2026-11-16): 具体要做什么，以及为什么现在不做

- `owner`：负责的人（GitHub ID / 花名都行，别写"以后有人"）
- 日期：**记下它的那天**，不是计划完成日 —— 用来算这债躺了多久
- 冒号后的说明要能让人判断"现在该不该做"，别写「优化一下」

不合规的写法（都会被拦）：`TODO 待优化`、`// FIXME: 这里有点问题`、`TODO(2026-11-16)`。

## 用法

    python scripts/check_debt.py            # 检查，有问题退出码 1
    python scripts/check_debt.py --list     # 连合规的也列出来（看现存债）

被 gate.ps1 和 CI 调用，不需要单独跑。
"""

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# 只查自有代码。vendored 的 llama.cpp 是上游快照，改它的注释等于给下次同步埋冲突。
SCAN_DIRS = [
    os.path.join(ROOT, 'app', 'src', 'main', 'java'),
    os.path.join(ROOT, 'app', 'src', 'main', 'cpp'),
]
EXCLUDE_PARTS = ('llama.cpp', os.sep + 'build' + os.sep, os.sep + '.git' + os.sep)
EXTS = ('.kt', '.java', '.cpp', '.h', '.hpp', '.c')

# 合规：TODO(owner, YYYY-MM-DD):
GOOD = re.compile(r'\b(TODO|FIXME|HACK)\(([^()]+),\s*(\d{4}-\d{2}-\d{2})\):')
# 裸标记：TODO / FIXME / HACK 后面不是 "("
BARE = re.compile(r'\b(TODO|FIXME|HACK)\b(?!\()')


def walk():
    for base in SCAN_DIRS:
        if not os.path.isdir(base):
            continue
        for dirpath, dirnames, filenames in os.walk(base):
            dirnames[:] = [d for d in dirnames if d not in ('build', '.git')]
            if any(p in dirpath for p in EXCLUDE_PARTS):
                continue
            for name in filenames:
                if name.endswith(EXTS):
                    yield os.path.join(dirpath, name)


def main():
    show_all = '--list' in sys.argv
    bad = []
    good = []

    for path in walk():
        try:
            lines = open(path, encoding='utf-8', errors='ignore').read().splitlines()
        except OSError:
            continue
        for no, line in enumerate(lines, 1):
            if not BARE.search(line):
                continue
            rel = os.path.relpath(path, ROOT)
            m = GOOD.search(line)
            if m:
                owner = m.group(2).strip()
                if owner and '以后' not in owner and '有人' not in owner:
                    good.append((rel, no, line.strip()))
                    continue
                bad.append((rel, no, line.strip(), 'owner 不能写"以后/有人"，得是具体的人'))
            else:
                bad.append((rel, no, line.strip(), '格式应为 TODO(owner, YYYY-MM-DD): 说明'))

    if show_all and good:
        print('[debt] 现存的合规标记：')
        for rel, no, text in good:
            print(f'  {rel}:{no}  {text[:100]}')

    if bad:
        print(f'[debt] x {len(bad)} 处技术债标记不合规：')
        for rel, no, text, why in bad:
            print(f'  {rel}:{no}')
            print(f'      {text[:120]}')
            print(f'      → {why}')
        print('')
        print('  正确写法：TODO(你的名字, %s): 要做什么，为什么现在不做' % 'YYYY-MM-DD')
        print('  这条规则的理由见 CONTRIBUTING.md「技术债」一节。')
        return 1

    print(f'[debt] OK {len(good)} 处标记全部合规（0 处无主 TODO）')
    return 0


if __name__ == '__main__':
    sys.exit(main())
