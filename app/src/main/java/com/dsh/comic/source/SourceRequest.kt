package com.dsh.comic.source

/**
 * 从规则 URL 解析出的完整请求（ppcat / H-Viewer `@` 约定）。
 *
 * 移植自 comic-forge `engine/lib/src/net/request.dart`（MIT）。
 */
class SourceRequest(
    val url: String,
    val method: String = "GET",
    val body: String = "",
    val headers: Map<String, String> = emptyMap(),
) {
    val isPost: Boolean get() = method.uppercase() == "POST"

    companion object {
        /**
         * 解析 ppcat / H-Viewer 风格的规则 URL：
         * - `url`                                → GET
         * - `url@k=v&k2=v2`                      → POST form
         * - `url@{json}` 或 `url@{json}@PostJson` → POST JSON
         * - `url@…@Header:{...}`                 → 附加请求头（键可不带引号，宽容解析）
         * - `url@PostJson@{json}` / `url@Post@表单体` 也接受（标记位置不限）
         */
        fun parse(raw: String, headers: Map<String, String>? = null): SourceRequest {
            val parts = splitTopAt(raw.trim())
            val url = if (parts.isNotEmpty()) parts[0].trim() else ""
            val h = LinkedHashMap<String, String>()
            if (headers != null) h.putAll(headers)

            var jsonBody: String? = null
            var formBody: String? = null

            for (i in 1 until parts.size) {
                val part = parts[i].trim()
                if (part.isEmpty()) continue
                when {
                    part.startsWith("Header:") || part.startsWith("header:") ->
                        h.putAll(RuleAnalyzer.lenientJsonMap(part.substring(7).trim()))

                    part.lowercase() == "postjson" ->
                        h.putIfAbsent("Content-Type", "application/json")

                    part.lowercase() == "post" || part.lowercase() == "postform" -> {
                        // 标记 POST form；体在其余部分
                    }

                    part.startsWith("{") || part.startsWith("[") -> jsonBody = part

                    part.contains('=') -> formBody = part

                    part.lowercase() == "nofetch" -> {
                        // ppcat: 占位入口，不发起请求（保留 URL，交由调用方决定）
                    }
                }
            }

            if (jsonBody != null) {
                h.putIfAbsent("Content-Type", "application/json;charset=UTF-8")
                return SourceRequest(url, "POST", jsonBody, h)
            }
            if (formBody != null) {
                h.putIfAbsent("Content-Type", "application/x-www-form-urlencoded")
                return SourceRequest(url, "POST", formBody, h)
            }
            return SourceRequest(url, "GET", "", h)
        }

        /** 顶层 `@` 拆分（忽略引号与 JSON 花括号内的 @）。 */
        fun splitTopAt(input: String): List<String> {
            val out = mutableListOf<String>()
            val buf = StringBuilder()
            var braceDepth = 0
            var quote: Char? = null
            for (c in input) {
                if (quote != null) {
                    buf.append(c)
                    if (c == quote) quote = null
                    continue
                }
                if (c == '"' || c == '\'') {
                    quote = c
                    buf.append(c)
                    continue
                }
                if (c == '{' || c == '[') braceDepth++
                if (c == '}' || c == ']') braceDepth--
                if (c == '@' && braceDepth == 0) {
                    out.add(buf.toString())
                    buf.clear()
                    continue
                }
                buf.append(c)
            }
            out.add(buf.toString())
            return out
        }
    }
}
