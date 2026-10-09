package com.dsh.comic.source

/**
 * URL 模板渲染：`{{key}}` 占位符替换（searchUrl 的 `{{key}}`/`{{page}}`/`{{pageSize}}`）。
 *
 * 移植自 comic-forge `engine/lib/src/analyzer/rule_analyzer.dart` 的 `renderUrlTemplate`。
 *
 * 兼容 ppcat 的裸 `searchKey` 占位与 `{page}` 单括号写法；
 * 数值变量支持 ppcat 算术偏移：`searchPage-1` / `{page+1}`；
 * `{{48*(searchPage-1)}}` 形式的纯算术表达式可求值。
 */
object UrlTemplate {

    fun render(template: String, vars: Map<String, String>): String {
        var out = Regex("""\{\{\s*([^{}]+?)\s*\}\}""").replace(template) { m ->
            val expr = m.groupValues[1].trim()
            val direct = vars[expr]
            if (direct != null) {
                direct
            } else {
                // 算术表达式：变量代入后若为纯数字运算则求值（如 48*(searchPage-1)）
                var e = expr
                vars.forEach { (k, v) ->
                    e = Regex("""\b${Regex.escape(k)}\b""").replace(e, Regex.escapeReplacement(v))
                }
                Arithmetic.eval(e) ?: ""
            }
        }

        // 算术偏移：仅数值变量（page/searchPage 等页码），避免误伤搜索词。
        // 括号只在成对时剥离；单侧的 { 或 } 属于外围文本（如 JSON 体），原样保留。
        vars.forEach { (name, value) ->
            val n = value.toIntOrNull() ?: return@forEach
            val re = Regex("""(\{)?\b${Regex.escape(name)}\b\s*([+-])\s*(\d+)(\})?""")
            out = re.replace(out) { m ->
                val open = m.groupValues[1]
                val close = m.groupValues[4]
                val delta = m.groupValues[3].toInt()
                val v = if (m.groupValues[2] == "+") n + delta else n - delta
                // 成对括号 = 占位符本身的包裹（{page+1}），剥离；单侧 = 外围文本（JSON 体），保留
                if (open.isNotEmpty() && close.isNotEmpty()) "$v" else "$open$v$close"
            }
        }

        out = Regex("""\{\s*(\w+)\s*\}""").replace(out) { m ->
            vars[m.groupValues[1]] ?: m.value
        }

        vars["key"]?.let { sk -> if (sk.isNotEmpty()) out = out.replaceFirst("searchKey", sk) }
        vars["searchPage"]?.let { sp -> if (sp.isNotEmpty()) out = out.replaceFirst("searchPage", sp) }
        return out
    }
}
