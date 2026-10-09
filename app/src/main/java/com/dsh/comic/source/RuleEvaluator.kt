package com.dsh.comic.source

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/**
 * 在 [root] 上评估规则，返回提取到的全部字符串。
 *
 * 移植自 comic-forge `engine/lib/src/analyzer/rule_evaluator.dart`（MIT）。
 *
 * [root] 可为：
 * - Jsoup `Document` / `Element`（HTML）
 * - `Map` / `List` / 标量（JSON，经 [Json.decode]）
 * - `String`（纯文本，仅可被 regex/常量规则消费）
 */
class RuleEvaluator {

    /** 返回全部命中（字符串化）。 */
    fun eval(root: Any?, rule: Rule): List<String> {
        val raw = evalBranches(root, rule)
            .map { stringify(it) }
            .filter { it.isNotEmpty() }
        return applyPost(rule.lastRegex, rule.lastReplacement, raw)
    }

    /** 返回第一个非空命中（无则 null）。 */
    fun evalFirst(root: Any?, rule: Rule): String? {
        for (v in eval(root, rule)) {
            if (v.trim().isNotEmpty()) return v
        }
        return null
    }

    /** 列表规则专用：返回原始节点（Element/Map/...），供子规则继续求值。 */
    fun evalNodes(root: Any?, rule: Rule): List<Any?> = evalBranches(root, rule)

    private fun evalBranches(root: Any?, rule: Rule): List<Any?> {
        for (group in rule.branches) {
            val out = mutableListOf<Any?>()
            for (pipe in group) out.addAll(evalPipeline(root, pipe))
            if (out.any { stringify(it).trim().isNotEmpty() }) return out
        }
        return emptyList()
    }

    private fun evalPipeline(node: Any?, pipe: List<Seg>): List<Any?> {
        var cur: List<Any?> = listOf(node)
        for (seg in pipe) {
            val next = mutableListOf<Any?>()
            for (n in cur) next.addAll(evalSeg(n, seg))
            cur = next
            if (cur.isEmpty()) return emptyList()
        }
        // json 路径末段命中数组（如 `$.data.hit`，无 [*]）时摊平为逐项节点，
        // 列表规则的 ppcat/legado 语义是迭代数组元素。
        if (cur.size == 1 && cur[0] is List<*>) {
            return (cur[0] as List<*>).toList()
        }
        return cur
    }

    private fun evalSeg(node: Any?, seg: Seg): List<Any?> = when (seg.type) {
        "json" -> evalJsonPath(node, seg.value)
        "xpath" -> evalXPath(node, seg.value, seg.attr)
        "css", "shorthand", "self" -> evalCssOrJson(node, seg)
        "jstemplate" -> evalJsTemplate(node, seg)
        else -> emptyList()
    }

    /**
     * CSS 段的入口：**节点是 JSON（Map/List）时，裸键按 JSON 属性读**。
     *
     * ★ 2026-10-10（钉子）：legado 系的书源里，JSON 源的常见写法是
     *   `ruleSearchName = name`、`ruleSearchAuthor = author`（裸字段名，靠"节点是什么类型"决定语义）。
     *   之前裸键一律走 CSS，而 CSS 遇到 Map/List 只会返回空 ——
     *   于是这类源**静默搜不到任何结果**：HTTP 200、返回的 JSON 完全正确，界面上却是"没有结果"，
     *   用户只会以为"这个源坏了"。
     *
     * CSS 选择器对 Map/List 本来就没有意义，所以这个回退是安全的（HTML 侧行为完全不变）。
     */
    private fun evalCssOrJson(node: Any?, seg: Seg): List<Any?> {
        if (node is Map<*, *> || node is List<*>) {
            val v = seg.value.trim()
            if (v.isNotEmpty()) {
                val byJson = evalJsonPath(node, v)
                if (byJson.isNotEmpty()) return byJson
            }
            return emptyList()
        }
        return evalCss(node, seg)
    }

    /**
     * `前缀@js:...'+result+'...'`：先取前缀值为 result，再用 js_lite 拼接；
     * js 不可解析（如依赖 java.ajax）时优雅回退为前缀值。
     */
    private fun evalJsTemplate(node: Any?, seg: Seg): List<Any?> {
        val prefixRule = RuleAnalyzer(seg.value).parse()
        val vals = evalBranches(node, prefixRule)
        val result = if (vals.isEmpty()) "" else stringify(vals[0])
        val ev = JsLite.eval(seg.param ?: "", result)
        if (ev.isNullOrEmpty()) {
            return if (result.isEmpty()) emptyList() else listOf(result)
        }
        return listOf(ev)
    }

    // ---------- HTML / CSS ----------

    private fun evalCss(node: Any?, seg: Seg): List<Any?> {
        if (node is String) return emptyList()
        // Jsoup 里 Document 本身也是 Element，直接当作用域即可
        // （Dart 侧取的是 documentElement，对 CSS 选择结果等价）
        val scope: Element = node as? Element ?: return emptyList()
        val attr = seg.attr
        if (seg.type == "self" || seg.value.isEmpty()) {
            return listOf(if (attr != null) extract(scope, attr) else scope)
        }

        val selected: List<Element> = if (seg.type == "shorthand") {
            evalShorthand(scope, seg.value)
        } else {
            try {
                scope.descendantsMatching(seg.value)
            } catch (_: Throwable) {
                return emptyList()
            }
        }
        if (attr == null) return selected.toList()
        return selected.map { extract(it, attr) }
    }

    /**
     * legado 简写：`id.x` `class.x`（多类匹配）`tag.x`，支持尾部数字下标
     * （`tag.span.0` = 第 0 个 span）。
     */
    private fun evalShorthand(scope: Element, shorthand: String): List<Element> {
        val dot = shorthand.indexOf('.')
        if (dot < 0) return emptyList()
        val kind = shorthand.substring(0, dot)
        val rest = shorthand.substring(dot + 1)
        val parts = rest.split('.').toMutableList()
        // 尾部数字 = 下标
        var index: Int? = null
        if (parts.isNotEmpty()) {
            val last = parts.last().toIntOrNull()
            if (last != null) {
                index = last
                parts.removeAt(parts.size - 1)
            }
        }
        if (parts.isEmpty()) return emptyList()
        val first = parts.first()
        val tail = if (parts.size > 1) "." + parts.drop(1).joinToString(".") else ""
        val selected: List<Element> = when (kind) {
            "id" -> scope.descendantsMatching("#$first$tail")
            "class" -> {
                val classes = parts.filter { it.isNotEmpty() }
                scope.descendantsMatching("*").filter { e ->
                    val cl = e.classNames()
                    classes.all { cl.contains(it) }
                }
            }
            "tag" -> scope.descendantsMatching(parts.joinToString("."))
            else -> return emptyList()
        }
        if (index != null) {
            return if (index < selected.size) listOf(selected[index]) else emptyList()
        }
        return selected
    }

    private fun extract(e: Element, fn: String): String = when (fn) {
        "text" -> e.text().trim()
        "textNodes" -> {
            val sb = StringBuilder()
            for (n in e.childNodes()) {
                if (n is TextNode) sb.append(n.text().trim())
            }
            sb.toString().trim()
        }
        "html" -> e.html()
        "all" -> e.outerHtml()
        "href", "src", "content", "alt", "title", "value" -> e.attr(fn)
        else -> if (fn.startsWith("attr:")) e.attr(fn.substring(5)) else e.attr(fn)
    }

    // ---------- XPath（子集） ----------

    /**
     * 支持子集：`//tag` `/tag` `.//tag` `*` `[n]` `[@attr='v']` `[@attr]`
     * `[@class~='v']` `contains(@attr,'v')`，尾部 `/@attr` 提取属性；
     * `text()` 取文本。
     */
    private fun evalXPath(node: Any?, expr: String, attr: String?): List<Any?> {
        val scope: Element = node as? Element ?: return emptyList()

        var path = expr.trim()
        // 尾部属性/文本提取
        var extract: String? = null
        val tailRe = Regex("""/(@[\w:-]+|text\(\))$""")
        val m = tailRe.find(path)
        if (m != null) {
            extract = m.groupValues[1]
            path = path.substring(0, m.range.first)
        }
        if (!attr.isNullOrEmpty() && extract == null) {
            extract = "@$attr"
        }

        val steps = xpathSteps(path)
        if (steps.isEmpty()) return emptyList()

        var cur: List<Element> = listOf(scope)
        for (step in steps) {
            val out = mutableListOf<Element>()
            for (e in cur) {
                val children: List<Element> = if (step.isDescendant) {
                    e.descendantsMatching(step.tag)
                } else {
                    // Elements 自带一个已废弃的 filter(NodeFilter) 成员方法，会遮蔽
                    // Kotlin 的 Iterable.filter，所以先 toList()
                    // Jsoup 无 localName()，normalName() 即小写标签名
                    e.children().toList().filter { step.tag == "*" || it.normalName() == step.tag }
                }
                for (c in children) {
                    if (matchPredicates(c, step.predicates)) out.add(c)
                }
            }
            cur = out
        }

        if (extract == null) return cur
        val ex = extract
        return cur.map { xpathExtract(it, ex) }
    }

    private fun xpathExtract(e: Element, extract: String): String {
        if (extract == "text()") return e.text().trim()
        val name = extract.substring(1)
        if (name == "text") return e.text().trim()
        return e.attr(name)
    }

    private fun xpathSteps(path: String): List<XPathStep> {
        // 先剥掉谓词再按 / 分割，避免 // 被谓词内的 // 干扰（v1 假定谓词内无斜杠）
        val steps = mutableListOf<XPathStep>()
        var i = 0
        val n = path.length
        while (i < n) {
            var desc = false
            if (path.startsWith("//", i)) {
                desc = true
                i += 2
            } else if (path.startsWith("/", i)) {
                i += 1
            } else if (i == 0 && path.startsWith("./", i)) {
                i += 2
            }
            if (i >= n) break
            // 读 tag
            var j = i
            while (j < n && path[j] != '/' && path[j] != '[') j++
            val tag = path.substring(i, j).trim()
            if (tag == ".") {
                i = j
                continue
            }
            // 读谓词
            val predicates = mutableListOf<XPred>()
            while (j < n && path[j] == '[') {
                var depth = 0
                var k = j
                while (k < n) {
                    if (path[k] == '[') depth++
                    if (path[k] == ']') {
                        depth--
                        if (depth == 0) break
                    }
                    k++
                }
                if (k >= n) break
                val pred = path.substring(j + 1, k)
                parsePredicate(pred.trim())?.let { predicates.add(it) }
                j = k + 1
            }
            steps.add(XPathStep(tag, desc, predicates))
            i = j
            // 跳过重复斜杠
            while (i < n && path[i] == '/') {
                if (path.startsWith("//", i)) break // 下一步循环处理为 descendant
                i++
            }
        }
        return steps
    }

    private fun parsePredicate(pred: String): XPred? {
        // [n]
        pred.toIntOrNull()?.let { return XPred(index = it) }
        // [@attr='v'] / [@attr="v"] / [@attr]
        Regex("""^@([\w:-]+)(?:\s*=\s*["']([^"']*)["'])?$""").find(pred)?.let { m ->
            return XPred(attr = m.groupValues[1], value = m.groupValues[2].takeIf { it.isNotEmpty() || m.value.contains("=") })
        }
        // [@class~='v'] contains-class
        Regex("""^@([\w:-]+)\s*~=\s*["']([^"']*)["']$""").find(pred)?.let { m ->
            return XPred(attr = m.groupValues[1], contains = m.groupValues[2])
        }
        // contains(@attr,'v')
        Regex("""^contains\(\s*@([\w:-]+)\s*,\s*["']([^"']*)["']\s*\)$""").find(pred)?.let { m ->
            return XPred(attr = m.groupValues[1], contains = m.groupValues[2])
        }
        return null
    }

    private fun matchPredicates(e: Element, preds: List<XPred>): Boolean {
        for (p in preds) {
            val a = p.attr ?: continue
            val v = e.attr(a)
            if (p.contains != null) {
                if (a == "class") {
                    if (!v.split(Regex("""\s+""")).contains(p.contains)) return false
                } else if (!v.contains(p.contains)) {
                    return false
                }
            } else if (p.value != null) {
                if (v != p.value) return false
            } else if (v.isEmpty()) {
                return false
            }
        }
        return true
    }

    // ---------- JSONPath（子集） ----------

    /** 支持 `a.b.c` `.a[0]` `a[*].b` `a.b|c`（键备选，单 `|` 逐支尝试）。 */
    private fun evalJsonPath(value: Any?, path: String): List<Any?> {
        // 键备选：`$.id|$.season_id` / `a.b|c` —— 依序尝试首个非空分支
        val alts = path.split('|').map { it.trim() }.filter { it.isNotEmpty() }
        if (alts.size > 1) {
            for (alt in alts) {
                var p = alt
                if (p.startsWith("$")) p = p.substring(1)
                val r = evalJsonPathSingle(value, p)
                if (r.isNotEmpty()) return r
            }
            return emptyList()
        }
        return evalJsonPathSingle(value, if (path.startsWith("$")) path.substring(1) else path)
    }

    private fun evalJsonPathSingle(value: Any?, path: String): List<Any?> {
        var cur: List<Any?> = listOf(value)
        for (t in jsonTokens(path)) {
            val next = mutableListOf<Any?>()
            for (v in cur) {
                when {
                    t.deep -> next.addAll(jsonDeep(v, t.key))
                    t.all -> next.addAll(jsonAll(v))
                    else -> jsonGet(v, t)?.let { next.add(it) }
                }
            }
            cur = next
        }
        return cur
    }

    private fun jsonTokens(path: String): List<JTok> {
        val out = mutableListOf<JTok>()
        val re = Regex("""\.\.([A-Za-z_][\w-]*)\.([A-Za-z_][\w-]*)|\.\.([A-Za-z_][\w-]*)|\.([A-Za-z_][\w-]*)|\[(\*|-?\d+)]""")
        var i = 0
        // 首段裸键（无前导点）：如 data.list[*]
        Regex("""^([A-Za-z_][\w-]*)""").find(path)?.let { bare ->
            out.add(JTok(bare.groupValues[1]))
            i = bare.range.last + 1
        }
        while (i < path.length) {
            val m = re.find(path, i) ?: break
            if (m.range.first != i) break
            val g1 = m.groupValues[1]   // `..a.b` 的 a
            val g2 = m.groupValues[2]   // `..a.b` 的 b
            val g3 = m.groupValues[3]   // `..a`
            val g4 = m.groupValues[4]   // `.a`
            val g5 = m.groupValues[5]   // `[*]` / `[3]`
            when {
                // ★ `..a.b`：先递归找 a，再在结果里取 b（真实源里 `$.data.author..name` 这种写法很多）
                g1.isNotEmpty() -> {
                    out.add(JTok(g1, deep = true))
                    out.add(JTok(g2))
                }
                g3.isNotEmpty() -> out.add(JTok(g3, deep = true))
                g4.isNotEmpty() -> out.add(JTok(g4))
                g5 == "*" -> out.add(JTok("", all = true))
                else -> g5.toIntOrNull()?.let { out.add(JTok("", index = it)) }
            }
            i = m.range.last + 1
        }
        return out
    }

    /**
     * 递归查找第一个叫 [key] 的字段（深度优先，含当前层）。
     *
     * ★ 2026-10-10（钉子）：真实源里 `..`（递归下降）写法出现在 **43 个源**里，
     *   例如 `$.data.author..name`、`$..image_list.*`。
     *   之前的 token 解析只认 `.key`，遇到 `..key` 会**在那一处停下**，
     *   于是整条路径静默少了一段（取到的是中间节点而不是目标值）。
     *   语义取"深度优先找到的第一个" —— 与源作者的意图一致（作者也不知道确切层级才写 `..`）。
     */
    private fun jsonDeep(v: Any?, key: String): List<Any?> {
        if (v is Map<*, *>) {
            v[key]?.let { return listOf(it) }
            for (x in v.values) {
                val r = jsonDeep(x, key)
                if (r.isNotEmpty()) return r
            }
        } else if (v is List<*>) {
            for (x in v) {
                val r = jsonDeep(x, key)
                if (r.isNotEmpty()) return r
            }
        }
        return emptyList()
    }

    private fun jsonGet(v: Any?, t: JTok): Any? {
        // ⚠ 必须用局部变量做智能转换：`t.index` 是 data class 的属性，
        // 直接写 `t.index < 0` 在可空类型上编不过。
        val ti = t.index
        if (ti != null) {
            if (v is List<*>) {
                val idx = if (ti < 0) v.size + ti else ti
                return if (idx in v.indices) v[idx] else null
            }
            return null
        }
        if (v is Map<*, *>) return v[t.key]
        return null
    }

    private fun jsonAll(v: Any?): List<Any?> = when (v) {
        is List<*> -> v.toList()
        is Map<*, *> -> v.values.toList()
        else -> emptyList()
    }

    // ---------- 字符串化与后处理 ----------

    fun stringify(v: Any?): String = when (v) {
        null -> ""
        is String -> v
        is Document -> v.text().trim()
        is Element -> v.text().trim()
        is Number, is Boolean -> Json.numToString(v as Number)
        is List<*>, is Map<*, *> -> Json.encode(v)
        else -> v.toString()
    }

    /** H-Viewer 语义正则后处理：对每个值做 regex 匹配，replacement 支持 $1..$9。 */
    private fun applyPost(regex: String?, replacement: String?, values: List<String>): List<String> {
        if (regex.isNullOrEmpty()) return values
        val re = try {
            Regex(regex, RegexOption.MULTILINE)
        } catch (_: Throwable) {
            return values
        }
        val rep = replacement ?: ""
        return values.map { v ->
            val m = re.find(v) ?: return@map v
            var out = Regex("""\$(\d)""").replace(rep) { g ->
                val idx = g.groupValues[1].toInt()
                if (idx <= m.groupValues.size - 1) m.groupValues[idx] else ""
            }
            out = out.replace("\$0", m.value)
            out
        }
    }

    private data class XPathStep(val tag: String, val isDescendant: Boolean, val predicates: List<XPred>)
    private data class XPred(val index: Int? = null, val attr: String? = null, val value: String? = null, val contains: String? = null)
    /**
     * JSONPath token：`key` 与 `index` **互斥**。
     *
     * ⚠ 移植坑（2026-10-09 修复）：Dart 侧 `_JTok.index` 是 `int?`，键 token 为 null；
     * 起初写成 `val index: Int = 0`，于是每个键 token 都被 [jsonGet] 当成「下标 0」
     * 处理，`$.data.list[0].name` 之类**全部读空**（5 个单测同时红）。
     */
    private data class JTok(
        val key: String,
        val index: Int? = null,
        val all: Boolean = false,
        /** `..key`：在当前节点以下**递归找**第一个同名字段 */
        val deep: Boolean = false,
    )
}

/**
 * Jsoup 的 `select()` **会把自身也算进匹配结果**，而 Dart 的 `querySelectorAll`
 * 只返回后代。这里补一层过滤，保证与 Dart 语义一致。
 */
internal fun Element.descendantsMatching(css: String): List<Element> =
    // Elements 自带一个已废弃的 filter(NodeFilter) 成员方法，会遮蔽 Kotlin 的
    // Iterable.filter，所以先 toList()
    select(css).toList().filter { it !== this }
