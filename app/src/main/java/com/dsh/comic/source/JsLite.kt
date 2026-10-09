package com.dsh.comic.source

/**
 * 极小 JS 子集求值器（js_lite）。
 *
 * 移植自 comic-forge `engine/lib/src/analyzer/js_lite.dart`（MIT）。
 *
 * ppcat 源里大量 `{{...js...}}` / `@js:` 片段其实只做两件事：
 * 1. 按条件挑选一个静态规则串（`var out='$.data.list.*'; ... out`）
 * 2. 用 `result`（前缀规则提取值）做字符串拼接生成 URL/规则
 *    （`'https://x/api@{"id":'+result+'}@PostJson'`）
 *
 * 本求值器覆盖这两类，**不求值任意 JS**：
 * - `var x='字面量';` 顺序赋值（单/双引号）
 * - `'a'+result+'b'` 拼接（result 为前缀提取值）
 * - `if(...){...}` 块整体跳过（仅保留静态默认值语义）
 * - 末尾裸标识符语句返回对应变量；无法解析返回 null
 */
object JsLite {

    fun eval(js: String, result: String? = null): String? {
        staticEval(js, result)?.let { return it }
        // 静态子集求不出来（含 JSON.parse / 正则 / 真函数调用）时，
        // 落到应用层注入的真 JS 引擎再试一次；没有引擎就维持原语义返回 null。
        return JsRuntime.eval(
            js,
            mapOf(
                "result" to (result ?: ""),
                "html" to (result ?: ""),
            )
        )
    }

    /** 原「js_lite」静态子集求值（不做任何 JS 执行）。 */
    private fun staticEval(js: String, result: String?): String? {
        val s = stripComments(js)
        val vars = LinkedHashMap<String, String>()
        // if 块移除（其内部的 var 不参与——静态默认值已在外层）
        val cleaned = removeIfBlocks(s)
        val varRe = Regex("""var\s+([A-Za-z_$][\w$]*)\s*=\s*([^;]+);""")
        for (m in varRe.findAll(cleaned)) {
            val v = evalConcatExpr(m.groupValues[2].trim(), result)
            // 不可求值的 var（如 JSON.parse(result)、java.ajax(...)）跳过，
            // 只要最终取到的静态默认值不依赖它们即可
            if (v == null) continue
            vars[m.groupValues[1]] = v
        }
        if (vars.isEmpty()) {
            // 无 var：整段可能是单个拼接表达式
            return evalConcatExpr(cleaned, result)
        }
        // 末尾裸标识符语句（`out;` / `out`）
        val stripped = stripVarStmts(cleaned)
        val trailing = Regex("""([A-Za-z_$][\w$]*)\s*;?\s*$""").find(stripped)
        if (trailing != null) {
            val name = trailing.groupValues[1]
            vars[name]?.let { return it }
        }
        // 否则取最后一个 var 的值（常见 `var out=...` 收尾）
        return vars.values.lastOrNull()
    }

    private fun stripComments(s: String): String =
        s.replace(Regex("""(?<!:)//[^\n]*"""), "")
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")

    /** 移除 `if(...){...}` 与 `else{...}` 块（花括号配对）。 */
    private fun removeIfBlocks(input: String): String {
        var out = input
        while (true) {
            val m = Regex("""\bif\s*\(""").find(out) ?: break
            val i = m.range.first
            // 找到 if 的配对小括号
            var depth = 0
            var k = out.indexOf('(', i)
            if (k < 0) return out.substring(0, i)
            while (k < out.length) {
                if (out[k] == '(') depth++
                else if (out[k] == ')') {
                    depth--
                    if (depth == 0) break
                }
                k++
            }
            if (k >= out.length) return out.substring(0, i)
            // 找配对花括号
            val b = out.indexOf('{', k)
            if (b < 0) {
                out = out.substring(0, i) + out.substring(k + 1)
                continue
            }
            depth = 0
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
            // 跳过紧随的 else{...}
            var end = e + 1
            val elseM = Regex("""^\s*else\s*\{""").find(out.substring(end))
            if (elseM != null) {
                val b2 = end + elseM.range.last
                depth = 0
                var e2 = b2
                while (e2 < out.length) {
                    if (out[e2] == '{') depth++
                    else if (out[e2] == '}') {
                        depth--
                        if (depth == 0) break
                    }
                    e2++
                }
                end = e2 + 1
            }
            out = out.substring(0, i) + out.substring(end)
        }
        return out
    }

    /** 表达式求值：字符串字面量与 result 的拼接；其他算术/函数调用不支持。 */
    private fun evalConcatExpr(expr: String, result: String?): String? {
        val parts = StringBuilder()
        var i = 0
        while (i < expr.length) {
            val c = expr[i]
            if (c.isWhitespace()) {
                i++
                continue
            }
            if (c == '+') {
                i++
                continue
            }
            if (c == '\'' || c == '"') {
                val quote = c
                val buf = StringBuilder()
                i++
                while (i < expr.length && expr[i] != quote) {
                    if (expr[i] == '\\' && i + 1 < expr.length) {
                        i++ // 简单转义
                    }
                    buf.append(expr[i])
                    i++
                }
                if (i >= expr.length) return null // 未闭合
                i++
                parts.append(buf)
                continue
            }
            // 标识符：仅支持 result（其余视为不可解析，除非是纯数字）
            val idm = Regex("""^[A-Za-z_$][\w$]*""").find(expr.substring(i))
            if (idm != null) {
                val name = idm.value
                if (name == "result") {
                    if (result == null) return null
                    parts.append(result)
                    i += name.length
                    continue
                }
                return null
            }
            val num0 = Regex("""^\d+""").find(expr.substring(i))
            if (num0 != null) {
                parts.append(num0.value)
                i += num0.value.length
                continue
            }
            return null // 未知记号（函数调用/算术等）→ 不支持
        }
        return parts.toString()
    }

    /** 去掉已收集的 var 语句，便于找末尾裸标识符。 */
    private fun stripVarStmts(s: String): String =
        s.replace(Regex("""var\s+([A-Za-z_$][\w$]*)\s*=\s*[^;]+;"""), "")

    /**
     * 把 ppcat 风格 jsonpath 规范化为引擎 jsonpath：
     * `$.a.b.*|$.c` → `$.a.b[*]||$.c[*]`（`.*`→`[*]`，单 `|`→`||`）。
     */
    fun normalizeJsonPathLiteral(literal: String): String {
        var v = literal.trim()
        if (!v.startsWith("$.")) return v
        val alts = v.split('|').map { p ->
            var t = p.trim()
            t = t.replace(".*", "[*]")
            if (!t.startsWith("$.")) t = ".$t"
            t
        }
        return alts.joinToString("||")
    }
}
