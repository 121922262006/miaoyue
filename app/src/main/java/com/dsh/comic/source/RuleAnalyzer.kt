package com.dsh.comic.source

import org.json.JSONObject

/**
 * 规则字符串分析器。
 *
 * 移植自 comic-forge `engine/lib/src/analyzer/rule_analyzer.dart`（MIT）。
 *
 * 支持（v1 子集，对照 H-Viewer-RuleParser / legado 默认语法）：
 * - `@css:selector@attr`   显式 CSS
 * - `selector@attr`        默认按 CSS 处理
 * - `//a/@href`            XPath（以 `//` 或 `.` 开头）
 * - `$.data.list[*]`       JSONPath（以 `$.` 开头）
 * - `id.main@class.content@tag.a@text`  legado 简写
 * - `@text` `@html` `@href` `@src` `@attr:xxx` 提取函数
 * - `||` 备选，`&&` 合并
 * - ppcat：`{{js}}` / `@js:` 静态子集（js_lite）、`@put:{}` 剥离
 */
class RuleAnalyzer(private val source: String) {

    fun parse(): Rule {
        val branches = mutableListOf<List<List<Seg>>>()
        for (alt in splitTop(source, "||")) {
            val groups = mutableListOf<List<Seg>>()
            for (part in splitTop(alt, "&&")) {
                val segs = parsePipeline(part.trim())
                if (segs.isNotEmpty()) groups.add(segs)
            }
            if (groups.isNotEmpty()) branches.add(groups)
        }
        return Rule(branches)
    }

    /**
     * 解析单条管道（不含 `||` 和 `&&`）。支持多级 `@`：
     * `div.item@tag.a@text` = 选中 div.item → 在其中选 tag.a → 提取 text。
     * 支持 legado 风格正则后处理后缀：`规则##正则##替换`。
     * ppcat 扩展：`@put:{...}` 剥离；`{{...js...}}` 块静态求值；
     * `前缀@js:...'+result+'...'` → jstemplate 段（求值期以 result 拼接）。
     */
    private fun parsePipeline(rule0: String): List<Seg> {
        if (rule0.isEmpty()) return emptyList()

        // @put:{...} 变量存储暂不支持——剥离
        var rule = stripPutBlocks(rule0)

        // {{...js...}} 块：js_lite 静态求值出一个规则串后重解析
        val block = Regex("""\{\{([\s\S]*?)\}\}""").find(rule)
        if (block != null) {
            val evaluated = JsLite.eval(block.groupValues[1])
            if (evaluated.isNullOrEmpty()) return emptyList()
            var lit = evaluated
            if (lit.startsWith("$.")) lit = JsLite.normalizeJsonPathLiteral(lit)
            return parsePipeline(rule.replaceRange(block.range, lit))
        }

        // @js: 后缀
        val jsIdx = rule.indexOf("@js:")
        if (jsIdx >= 0) {
            val prefix = rule.substring(0, jsIdx).trim()
            val js = rule.substring(jsIdx + 4)
            if (prefix.isEmpty()) {
                // 纯 js 生成规则串（静态部分）
                val ev = JsLite.eval(js)
                if (ev.isNullOrEmpty()) return emptyList()
                var lit = ev
                if (lit.startsWith("$.")) lit = JsLite.normalizeJsonPathLiteral(lit)
                return parsePipeline(lit)
            }
            if (js.trim().isEmpty()) return parsePipeline(prefix)
            return listOf(Seg(type = "jstemplate", value = prefix, param = js))
        }

        // ## 正则后处理后缀（legado/H-Viewer 语义：对 **所有** 规则形态生效）。
        // ⚠ 移植坑（2026-10-09 修复）：原 Dart 实现外面套了
        //   `if (!body.startsWith('//') && !body.startsWith('$.'))`，
        //   与本行注释「先剥离再判断类型」自相矛盾，导致 legado 源里最常见的
        //   `//a/@href##/comic/(\d)##$1` 完全不生效（求值返回空）。
        //   `splitTop` 已忽略引号/括号内的 `##`，所以对所有形态先剥是安全的。
        var postRegex: String? = null
        var postReplacement: String? = null
        var body = rule
        val parts = splitTop(body, "##")
        if (parts.size >= 2) {
            body = parts[0]
            postRegex = parts[1].trim()
            if (parts.size >= 3) postReplacement = parts[2]
        }

        // JSONPath
        //
        // ★ 2026-10-10（钉子）：原来只认 `$.`，于是 **`$..data[*]` 这类"根开始递归下降"的写法
        //   会掉进 CSS 分支静默取空** —— 真实语料里有 **43 个源**这么写
        //   （例：动漫之家 `$..data[*]`、有妖气 `@JSon:$..image_list.*`）。
        //   另外 `@json:`/`@JSon:` 前缀（4 个源）也是"这是 JSON 路径"的显式写法。
        val jsonBody = when {
            body.startsWith("$") -> body
            body.startsWith("@json:", ignoreCase = true) -> body.substring(6).trim()
            else -> null
        }
        if (jsonBody != null) {
            // 形状要和历史一致（既有单测 pin 住了）：`$.a.b` → `a.b`；
            // `$..a` 必须**保留** `..`（那是递归下降的语义，不能当普通点号吞掉）。
            val path = when {
                jsonBody.startsWith("$..") -> jsonBody.substring(1)
                jsonBody.startsWith("$.") -> jsonBody.substring(2)
                jsonBody == "$" -> ""
                jsonBody.startsWith("$") -> jsonBody.substring(1)
                else -> jsonBody
            }
            return listOf(
                Seg(
                    type = "json",
                    value = path,
                    regex = postRegex,
                    replacement = postReplacement,
                )
            )
        }
        // XPath
        if (body.startsWith("//") || body.startsWith("./") || body.startsWith("(")) {
            return listOf(
                Seg(
                    type = "xpath",
                    value = body,
                    regex = postRegex,
                    replacement = postReplacement,
                )
            )
        }

        // ★ 2026-10-10（钉子）：`url@NoFetch` 这类**修饰符**只是"这已经是完整地址，别再拼/请求"的提示，
        //   不参与取值。之前它会被当成 CSS 属性名（`@NoFetch`），整条规则取到空 —— 11 个源受影响。
        body = stripModifiers(body)

        var rest = body
        var type: String? = null
        if (rest.startsWith("@css:")) {
            type = "css"
            rest = rest.substring(5)
        } else if (rest.startsWith("@XPath:")) {
            // ★ 2026-10-11：这里**必须**把 ## 后处理一起带上。
            //   原来只传 value，`regex`/`replacement` 全丢 —— 于是
            //   `@XPath://a/@href##/\\d+/##N` 这类「显式 XPath + 正则替换」的规则
            //   会把后处理**静默吞掉**，直接返回未替换的原始值。
            //   对照：上面的裸 XPath 分支（第 122 行）和 json 分支都是带上后处理的，
            //   只有这个显式前缀分支漏了；而它恰恰是最需要后处理的形式
            //   （用户写 @XPath: 就是明确要用 XPath，再配 ## 做清洗）。
            return listOf(
                Seg(
                    type = "xpath",
                    value = rest.substring(7),
                    regex = postRegex,
                    replacement = postReplacement,
                )
            )
        }

        // 按 @ 拆步骤；末段若为提取函数则作为 attr 挂到最后一个选择步骤上。
        val tokens = splitTop(rest, "@").toMutableList()
        var attr: String? = null
        if (tokens.isNotEmpty() && tokens.last().isNotEmpty()) {
            val tail = tokens.last().trim()
            if (isExtractFn(tail)) {
                attr = tail
                tokens.removeAt(tokens.size - 1)
            } else if (tail.startsWith("attr:")) {
                attr = tail.substring(5)
                tokens.removeAt(tokens.size - 1)
            }
        }

        val segs = mutableListOf<Seg>()
        for (t in tokens) {
            val sel = t.trim()
            if (sel.isEmpty()) continue
            segs.add(Seg(type = type ?: detect(sel), value = sel))
            type = null // @css: 前缀只作用于第一段
        }
        if (segs.isEmpty()) {
            return if (attr != null) {
                listOf(Seg(type = "self", value = "", attr = attr, regex = postRegex, replacement = postReplacement))
            } else {
                emptyList()
            }
        }
        val last = segs.removeAt(segs.size - 1)
        segs.add(
            Seg(
                type = last.type,
                value = last.value,
                attr = attr ?: last.attr,
                regex = postRegex ?: last.regex,
                replacement = postReplacement ?: last.replacement,
            )
        )
        return segs
    }

    companion object {
        /** 取值无关的修饰符（结尾出现即剥离） */
        private val MODIFIERS = listOf("NoFetch", "noFetch")

        fun isExtractFn(s: String): Boolean = when (s) {
            "text", "textNodes", "html", "all",
            "href", "src", "content", "alt", "title", "value" -> true
            else -> false
        }

        /**
     * 剥离**取值无关的修饰符**（大小写不敏感）：`@NoFetch` 等。
     *
     * 这些是 legado 家族的"元信息"后缀，含义是"这个值已经是最终地址了，别再拼接/请求"，
     * 引擎本来就不做二次请求，所以直接去掉即可；留着会被当成 CSS 属性名而取到空值。
     */
    private fun stripModifiers(rule: String): String {
        var out = rule
        for (m in MODIFIERS) {
            // 只在**结尾**去掉，避免误伤规则中间的同名文本
            val re = Regex("""(?i)@${Regex.escape(m)}\s*$""")
            out = re.replace(out, "")
        }
        return out.trim()
    }

    /** 剥离 `@put:{...}`（花括号配对扫描）。 */
        fun stripPutBlocks(rule0: String): String {
            var out = rule0
            while (true) {
                val i = out.indexOf("@put:")
                if (i < 0) return out
                val b = out.indexOf('{', i)
                if (b < 0) return out.substring(0, i)
                var depth = 0
                var e = b
                while (e < out.length) {
                    if (out[e] == '{') depth++
                    else if (out[e] == '}') {
                        depth--
                        if (depth == 0) break
                    }
                    e++
                }
                if (e >= out.length) return out.substring(0, i)
                out = out.substring(0, i) + out.substring(e + 1)
            }
        }

        /** 宽容 JSON 对象解析（公开给 Header 语义使用）。 */
        fun lenientJsonMap(raw: String): Map<String, String> {
            if (raw.isEmpty()) return emptyMap()
            val cleaned = raw.trim()
            parseMapOrNull(cleaned)?.let { return it }
            var s = cleaned.replace('\'', '"')
            s = Regex("""([{,]\s*)([A-Za-z0-9_\-]+)\s*:""").replace(s) { m ->
                "${m.groupValues[1]}\"${m.groupValues[2]}\":"
            }
            parseMapOrNull(s)?.let { return it }
            // 兜底：手工按 , 与 : / = 拆
            val out = LinkedHashMap<String, String>()
            val inner = cleaned.replace(Regex("""^\{|\}$"""), "")
            for (kv in inner.split(',')) {
                val i = kv.indexOfFirst { it == ':' || it == '=' }
                if (i <= 0) continue
                val k = kv.substring(0, i).trim().replace("\"", "").replace("'", "")
                val v = kv.substring(i + 1).trim().replace("\"", "").replace("'", "")
                if (k.isNotEmpty()) out[k] = v
            }
            return out
        }

        private fun parseMapOrNull(s: String): Map<String, String>? = try {
            val j = JSONObject(s)
            val m = LinkedHashMap<String, String>()
            j.keys().forEach { k -> m[k] = j.get(k).toString() }
            m
        } catch (_: Throwable) {
            null
        }

        fun detect(selector: String): String {
            // legado 简写：id.xxx class.xxx tag.xxx
            if (selector.startsWith("id.") || selector.startsWith("class.") ||
                selector.startsWith("tag.")
            ) {
                return "shorthand"
            }
            return "css"
        }

        /** 顶层拆分（忽略引号与括号内的分隔符）。 */
        fun splitTop(input: String, sep: String): List<String> {
            if (input.isEmpty()) return listOf("")
            val out = mutableListOf<String>()
            val buf = StringBuilder()
            var depth = 0
            var quote: Char? = null
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (quote != null) {
                    buf.append(c)
                    if (c == quote && !input.substring(0, i).endsWith("\\")) quote = null
                    i++
                    continue
                }
                if (c == '\'' || c == '"') {
                    quote = c
                    buf.append(c)
                    i++
                    continue
                }
                if (c == '(' || c == '[') depth++
                if (c == ')' || c == ']') depth--
                if (depth == 0 && input.startsWith(sep, i)) {
                    out.add(buf.toString())
                    buf.clear()
                    i += sep.length
                    continue
                }
                buf.append(c)
                i++
            }
            out.add(buf.toString())
            return out
        }
    }
}

/** 规则字符串工具入口。 */
fun analyzer(rule: String): RuleAnalyzer = RuleAnalyzer(rule)

/** 便捷判定：规则是否指向 JSON 数据（用于 evaluator 选择解析器）。 */
fun looksLikeJsonRule(rule: String): Boolean = rule.trim().startsWith("$.")
