#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
书源规则写法普查（对着真实快照跑，回答"用户的源里有多少注定搜不到"）。

数据来源：tools/online_smoke/ppcat_sources.json（ppcat 快照，{version, sources:[...]}）。

它**不做网络请求**，只看规则字符串的形状，用来发现"结构性坏掉"的源：
  * 没有搜索地址 / 没有列表规则 / 没有书名字段 —— 缺件
  * 列表规则是 JSON 路径、字段规则却是 CSS（或反过来）—— 大概率取不到值
  * 依赖本引擎没有的语法（XPath 函数、@css: 前缀、未支持的模板）

用法：
    python tools/source_rule_survey.py [快照路径]
"""

import collections
import json
import pathlib
import re
import sys

# 平铺键 → 语义键（与 App 里 RuleSet.ppcatFlatKeys 对齐）
FLAT = {
    "ruleSearchUrl": "searchUrl", "searchUrl": "searchUrl", "ruleFindUrl": "exploreUrl",
    "ruleSearchList": "searchList", "ruleSearchName": "searchName",
    "ruleSearchAuthor": "searchAuthor", "ruleSearchNoteUrl": "searchBookUrl",
    "ruleChapterList": "chapterList", "ruleChapterName": "chapterName",
    "ruleContentUrl": "chapterUrl", "ruleBookContent": "contentUrl",
    "ruleBookName": "bookName",
}
NESTED = {
    "searchUrl": "searchUrl", "exploreUrl": "exploreUrl", "searchList": "searchList",
    "searchName": "searchName", "searchAuthor": "searchAuthor", "searchBookUrl": "searchBookUrl",
    "chapterList": "chapterList", "chapterName": "chapterName", "chapterUrl": "chapterUrl",
    "contentUrl": "contentUrl", "bookName": "bookName",
}

BARE = re.compile(r"^[A-Za-z_][\w]*(?:\.[A-Za-z_][\w]*|\[\*?\]|\[\d+\])*$")
CSS_HINT = re.compile(r"[.#\[:]|@text|@href|@src|@html|class\.|id\.|tag\.")


def pick(src, semantic):
    """从嵌套 rules / 平铺键 / 顶层取一个语义键的规则串。"""
    for holder in (src.get("rules") if isinstance(src.get("rules"), dict) else {},
                   src.get("ruleSet") if isinstance(src.get("ruleSet"), dict) else {},
                   src):
        if not isinstance(holder, dict):
            continue
        for k, v in holder.items():
            if not isinstance(v, str) or not v.strip():
                continue
            if FLAT.get(k) == semantic or NESTED.get(k) == semantic or k == semantic:
                return v.strip()
    return ""


def kind(rule):
    if not rule:
        return "empty"
    if rule.startswith("@js:") or "${" in rule:
        return "js"
    if rule.startswith("@xpath") or rule.startswith("//") or rule.startswith("./"):
        return "xpath"
    if rule.startswith("$") or rule.startswith("json:"):
        return "jsonpath"
    if CSS_HINT.search(rule):
        return "css"
    if BARE.match(rule):
        return "bare"
    return "other"


def main():
    path = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else
                        "tools/online_smoke/ppcat_sources.json")
    data = json.loads(path.read_text(encoding="utf-8"))
    srcs = data["sources"] if isinstance(data, dict) else data
    print(f"源总数: {len(srcs)}  ({path})")

    stat = collections.Counter()
    ex = collections.defaultdict(list)

    for s in srcs:
        if not isinstance(s, dict):
            continue
        name = s.get("name") or s.get("bookSourceName") or "?"
        su = pick(s, "searchUrl")
        sl, sn = pick(s, "searchList"), pick(s, "searchName")
        sb = pick(s, "searchBookUrl")
        cl, cn = pick(s, "chapterList"), pick(s, "chapterName")
        cc = pick(s, "contentUrl")

        if not su:
            stat["① 没有搜索地址"] += 1
            ex["① 没有搜索地址"].append(name)
        if su and not sl:
            stat["② 有搜索但无列表规则"] += 1
            ex["② 有搜索但无列表规则"].append(name)
        if sl and not sn:
            stat["③ 有列表但无书名规则"] += 1
            ex["③ 有列表但无书名规则"].append(name)
        if cl and not cn:
            stat["④ 有章节列表但无章节名"] += 1
            ex["④ 有章节列表但无章节名"].append(name)
        if cl and not cc:
            stat["⑤ 有章节但无取图规则"] += 1
            ex["⑤ 有章节但无取图规则"].append(name)

        kl, kn = kind(sl), kind(sn)
        # 列表是 JSON（$. 或裸名，且请求多半是 API），字段却是 CSS → 取不到值
        if kl in ("jsonpath",) and kn == "css":
            stat["★ 列表=JSON 但字段=CSS"] += 1
            ex["★ 列表=JSON 但字段=CSS"].append(f"{name} | list={sl[:28]} name={sn[:28]}")
        if kl == "css" and kn in ("jsonpath", "bare"):
            stat["★ 列表=CSS 但字段=JSON/裸名"] += 1
            ex["★ 列表=CSS 但字段=JSON/裸名"].append(f"{name} | list={sl[:28]} name={sn[:28]}")
        # 我修好的那一类：列表是 JSON 路径，字段写裸名（legado 标准写法）
        if kl == "jsonpath" and kn == "bare":
            stat["✔ 列表=JSON + 字段裸名（本次修复救回）"] += 1
            ex["✔ 列表=JSON + 字段裸名（本次修复救回）"].append(f"{name} | list={sl[:24]} name={sn[:24]}")

        # 注意：searchUrl 本来就是 URL（相对地址也正常），不参与"规则写法"分类
        allkinds = {k for k in (kind(x) for x in (sl, sn, sb, cl, cn, cc)) if k != "empty"}
        if "js" in allkinds:
            stat["⑥ 用了 @js 规则"] += 1
        if "xpath" in allkinds:
            stat["⑦ 用了 XPath"] += 1
        if "other" in allkinds:
            stat["⑧ 含未归类写法"] += 1
            ex["⑧ 含未归类写法"].append(f"{name} | {[x[:26] for x in (sl, sn, cl, cc) if kind(x) == 'other']}")
        if not allkinds:
            stat["⑨ 一条规则都没有"] += 1

    print("\n=== 统计 ===")
    for k, v in stat.most_common():
        pct = 100.0 * v / max(1, len(srcs))
        print(f"  {k:38s} {v:4d}  ({pct:4.1f}%)")

    print("\n=== 示例 ===")
    for k in list(ex.keys()):
        if not ex[k]:
            continue
        print(f"\n【{k}】共 {len(ex[k])} 个，示例：")
        for e in ex[k][:8]:
            print("   ", e)


if __name__ == "__main__":
    main()
