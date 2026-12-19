#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""喵阅 · 译文 manifest 精修工具（PC 端）。

    python tools/manifest_refine.py list   manifest.json
    python tools/manifest_refine.py check  manifest.json
    python tools/manifest_refine.py replace manifest.json rules.tsv -o refined.json
    python tools/manifest_refine.py set    manifest.json "原文" "新译文" -o refined.json

## 为什么需要它

喵阅的翻译是「手机出初稿 → 导出 manifest → PC 精修 → 回传重渲染」。App 侧导出/导入
都有（`ManifestIo`），但 PC 侧一直缺一个批改脚本——用户只能拿文本编辑器手改 JSON，
既要懂 `zh` 字典的键是日文原文，又要保证不破坏 schemaVersion/坐标/转义，门槛很高。
这个脚本补上那一半：**只读标准 JSON，只写标准 JSON**，改的是 `pages[页].zh[日文原文]`。

## manifest 格式（与 app 端 ManifestIo / TranslateStore 严格一致）

    {
      "schemaVersion": 1,
      "bookKey": "...",
      "pages": {
        "0": {
          "bubbles": [{"l":10,"t":20,"r":100,"b":60,"v":false,"ja":"原文"}],
          "zh": {"原文": "译文"},
          "rendered": "...",
          "updatedAt": 1234567890
        }
      }
    }

**zh 字典的 key 就是日文原文（bubbles[].ja），value 是中文译文。**
改译文就是改这个 value；气泡位置/竖排在 `bubbles` 里，不在这里。

## 安全边界（对齐 Kotlin ManifestIo.parse 的从严校验）

- schemaVersion 必须是 1，否则整份拒绝（字段语义随版本变，读错会错位）
- bookKey 可用 --expect-book 校验，防「导错书」覆盖到别的书
- 页号/气泡数/文本长度/坐标上限与 App 侧一致（防畸形文件撑爆手机）
- **不改 bubbles / rendered / schemaVersion**：精修只碰译文；`rendered` 置空，
  让 App 回传后必然重渲（PC 改过译文，旧渲染图已经过期）
- 写盘原子替换 + 默认备份（`.bak`），改坏了能退回去

## 替换表格式（TSV，两列：原文<TAB>译文）

    # 注释行（# 开头）忽略
    お前	你
    俺	我
    ちゃん	酱

也支持 `--regex` 做正则替换（此时第一列是正则，第二列是替换模板，用 \\1 引用分组）。
"""
from __future__ import annotations

import argparse
import io
import json
import os
import re
import shutil
import sys
import tempfile
from pathlib import Path

SCHEMA = 1
MAX_PAGES = 2000
MAX_BUBBLES = 200
MAX_TEXT = 2000
MAX_COORD = 20_000
MAX_FILE = 40 * 1024 * 1024


class BadManifest(ValueError):
    """manifest 不合规，整份拒绝（不做「能读几条读几条」）。"""


# ---------------------------------------------------------------- 读 / 校验


def load(path: Path, expect_book: str | None = None) -> dict:
    if not path.is_file():
        raise BadManifest(f"文件不存在：{path}")
    if path.stat().st_size > MAX_FILE:
        raise BadManifest(f"文件过大（>{MAX_FILE // 1024 // 1024}MB）")
    try:
        root = json.loads(path.read_text(encoding="utf-8-sig"))
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise BadManifest(f"JSON 解析失败：{e}") from e
    validate(root, expect_book)
    return root


def validate(root: dict, expect_book: str | None = None) -> None:
    if not isinstance(root, dict):
        raise BadManifest("根节点不是对象")
    if root.get("schemaVersion") != SCHEMA:
        raise BadManifest(
            f"schemaVersion={root.get('schemaVersion')!r}，只接受 {SCHEMA}；"
            "版本不匹配时字段语义可能已变，继续会错位"
        )
    if expect_book and root.get("bookKey") != expect_book:
        raise BadManifest(
            f"bookKey 不匹配：文件是 {root.get('bookKey')!r}，期望 {expect_book!r}（导错书了？）"
        )
    pages = root.get("pages")
    if not isinstance(pages, dict) or not pages:
        raise BadManifest("pages 缺失或为空")
    if len(pages) > MAX_PAGES:
        raise BadManifest(f"页数 {len(pages)} 超过上限 {MAX_PAGES}")
    for k, page in pages.items():
        try:
            idx = int(k)
        except (TypeError, ValueError) as e:
            raise BadManifest(f"页号 {k!r} 不是整数") from e
        if idx < 0 or idx >= MAX_PAGES:
            raise BadManifest(f"页号 {idx} 越界")
        if not isinstance(page, dict):
            raise BadManifest(f"第 {idx} 页不是对象")
        bubbles = page.get("bubbles")
        if not isinstance(bubbles, list) or len(bubbles) > MAX_BUBBLES:
            raise BadManifest(f"第 {idx} 页气泡数异常")
        for b in bubbles:
            if not isinstance(b, dict):
                raise BadManifest(f"第 {idx} 页有非对象气泡")
            ja = b.get("ja", "")
            if not isinstance(ja, str) or not ja or len(ja) > MAX_TEXT:
                raise BadManifest(f"第 {idx} 页有非法 ja 文本")
            for key in ("l", "t", "r", "b"):
                v = b.get(key, -1)
                if not isinstance(v, int) or isinstance(v, bool) or v < 0 or v > MAX_COORD:
                    raise BadManifest(f"第 {idx} 页气泡坐标 {key}={v!r} 非法")
            if b["r"] <= b["l"] or b["b"] <= b["t"]:
                raise BadManifest(f"第 {idx} 页气泡宽高非正")
        zh = page.get("zh")
        if not isinstance(zh, dict) or len(zh) > MAX_BUBBLES:
            raise BadManifest(f"第 {idx} 页 zh 字典异常")
        for zk, zv in zh.items():
            if not isinstance(zk, str) or not isinstance(zv, str):
                raise BadManifest(f"第 {idx} 页 zh 有非字符串项")
            if len(zk) > MAX_TEXT or len(zv) > MAX_TEXT:
                raise BadManifest(f"第 {idx} 页 zh 文本超长")


# ---------------------------------------------------------------- 写


def save(root: dict, path: Path, backup: bool = True) -> None:
    """原子写；默认先备份原文件为 .bak。"""
    path = path.resolve()
    if backup and path.exists():
        shutil.copy2(path, path.with_suffix(path.suffix + ".bak"))
    data = json.dumps(root, ensure_ascii=False, indent=2).encode("utf-8")
    fd, tmp = tempfile.mkstemp(prefix=".refine-", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)


def invalidate_render(page: dict) -> None:
    """译文变了，旧渲染图必然过期——置空让 App 回传后重渲。"""
    page["rendered"] = ""
    page["updatedAt"] = __import__("time").time_ns() // 1_000_000


def iter_bubbles(root: dict):
    """产出 (页号, 气泡序号, ja, 当前译文)。"""
    for k in sorted(root["pages"], key=lambda s: int(s)):
        page = root["pages"][k]
        zh = page["zh"]
        for i, b in enumerate(page["bubbles"]):
            ja = b["ja"]
            yield int(k), i, ja, zh.get(ja, "")


# ---------------------------------------------------------------- 子命令


def cmd_list(a) -> None:
    root = load(a.manifest, a.expect_book)
    rows = list(iter_bubbles(root))
    if a.untranslated:
        rows = [r for r in rows if not r[3].strip()]
    if not rows:
        print("（无匹配气泡）")
        return
    for p, i, ja, zh in rows:
        if a.long:
            print(f"p{p} #{i}  ja={ja!r}\n        zh={zh!r}")
        else:
            j = ja.replace("\n", "⏎")
            z = zh.replace("\n", "⏎")
            print(f"p{p:<4} #{i:<3} {j}  →  {z}")
    print(f"\n共 {len(rows)} 条", file=sys.stderr)


def cmd_check(a) -> None:
    root = load(a.manifest, a.expect_book)   # validate 已做全部结构校验
    total = miss = dup = 0
    for k, page in root["pages"].items():
        zh = page["zh"]
        jas = [b["ja"] for b in page["bubbles"]]
        seen = set()
        for ja in jas:
            total += 1
            if ja in seen:
                dup += 1
            seen.add(ja)
            if not zh.get(ja, "").strip():
                miss += 1
        for zk in zh:
            if zk not in seen:
                print(f"[warn] p{k}: zh 有气泡里不存在的 key {zk!r}（导入时会被忽略）",
                      file=sys.stderr)
    print(f"schema={root.get('schemaVersion')} bookKey={root.get('bookKey')!r} "
          f"pages={len(root['pages'])} bubbles={total} "
          f"未译={miss} 重复原文={dup}")
    if miss and not a.allow_missing:
        raise SystemExit(1)


def load_rules(path: Path) -> list[tuple[str, str]]:
    rules = []
    for lineno, raw in enumerate(path.read_text(encoding="utf-8-sig").splitlines(), 1):
        line = raw.rstrip("\r")
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        if "\t" not in line:
            raise BadManifest(f"替换表第 {lineno} 行没有 TAB（格式：原文<TAB>译文）")
        src, dst = line.split("\t", 1)
        if not src:
            raise BadManifest(f"替换表第 {lineno} 行原文为空")
        rules.append((src, dst))
    if not rules:
        raise BadManifest("替换表为空")
    return rules


def cmd_replace(a) -> None:
    root = load(a.manifest, a.expect_book)
    rules = load_rules(a.rules)
    if a.regex:
        compiled = []
        for src, dst in rules:
            try:
                compiled.append((re.compile(src), dst))
            except re.error as e:
                raise BadManifest(f"非法正则 {src!r}: {e}") from e
    changed = 0
    touched_pages = set()
    for k, page in root["pages"].items():
        zh = page["zh"]
        for ja in list(zh):
            new = zh[ja]
            for src, dst in compiled if a.regex else rules:
                # 用 lambda 返回 dst：替换串里的 \1 等只在 --regex 下由 re 解释，
                # 字面替换下不能让反斜杠被当成转义（译文里写 \n 是字面字符）
                new = (src.sub(lambda m: m.expand(dst), new) if a.regex
                       else new.replace(src, dst))
            if new != zh[ja]:
                zh[ja] = new
                changed += 1
                touched_pages.add(k)
    for k in touched_pages:
        invalidate_render(root["pages"][k])
    _finish(root, a, changed, f"替换 {len(rules)} 条规则")


def cmd_set(a) -> None:
    root = load(a.manifest, a.expect_book)
    found = 0
    for k, page in root["pages"].items():
        if a.original in page["zh"]:
            page["zh"][a.original] = a.translation
            invalidate_render(page)
            found += 1
    if not found:
        raise SystemExit(f"没找到原文 {a.original!r}；用 list 子命令查实际 ja")
    _finish(root, a, found, "set")


def _finish(root: dict, a, changed: int, what: str) -> None:
    out = Path(a.output) if a.output else a.manifest
    if not a.dry_run:
        save(root, out, backup=not a.no_backup)
    print(f"{what}：改动 {changed} 条 → {out}" + ("（dry-run，未写）" if a.dry_run else ""))


# ---------------------------------------------------------------- CLI


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    def common(p):
        p.add_argument("manifest", type=Path)
        p.add_argument("--expect-book", help="校验 bookKey，防导错书")
        p.add_argument("-o", "--output", help="输出路径（默认原地改）")
        p.add_argument("--dry-run", action="store_true", help="只报告改动，不写盘")
        p.add_argument("--no-backup", action="store_true", help="不生成 .bak")

    p = sub.add_parser("list", help="列出 ja → zh")
    common(p)
    p.add_argument("--untranslated", action="store_true", help="只列未翻译的")
    p.add_argument("--long", action="store_true", help="完整显示（不截断换行）")
    p.set_defaults(fn=cmd_list)

    p = sub.add_parser("check", help="校验 manifest（不改）")
    p.add_argument("manifest", type=Path)
    p.add_argument("--expect-book")
    p.add_argument("--allow-missing", action="store_true", help="未译气泡不视为失败")
    p.set_defaults(fn=cmd_check)

    p = sub.add_parser("replace", help="按 TSV 替换表批量精修")
    common(p)
    p.add_argument("rules", type=Path, help="TSV 文件：原文<TAB>译文")
    p.add_argument("--regex", action="store_true", help="第一列按正则解析（替换列可用 \\1 引用分组）")
    p.set_defaults(fn=cmd_replace)

    p = sub.add_parser("set", help="改一条译文（按 ja 原文定位）")
    common(p)
    p.add_argument("original")
    p.add_argument("translation")
    p.set_defaults(fn=cmd_set)

    a = ap.parse_args()
    try:
        a.fn(a)
    except BadManifest as e:
        print(f"[error] {e}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
