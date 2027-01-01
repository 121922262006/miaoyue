package com.dsh.comic

import java.util.Locale

/**
 * 导出命名模板（R105）。
 *
 * 参考开源项目 lanyeeee/copymanga-downloader（MIT，只借「导出命名模板」的功能思路，
 * 独立实现，不复制代码、不引依赖）：允许用户用少量占位符组合导出文件名。
 *
 * - 占位符：`{title}` 书名、`{author}` 作者、`{date}` 日期（由调用方传入，如 `20270102`）；
 *   大小写不敏感，未知占位符原样保留。
 * - 模板为空（或规范化后等于默认 `{title}`）时按 `{title}` 处理，与旧版导出命名完全一致。
 * - 展开后统一做跨平台安全清洗：非法字符/控制字符换 `_`、折叠空白、去首尾空白与尾部
 *   `_ / . / 空格`、Windows 保留设备名追加 `_`、按码点安全截断；清洗后为空回退「漫画」。
 *
 * 纯 JVM：不碰 Android SDK，可直接单测。
 */
object ExportNameTemplate {

    const val DEFAULT = "{title}"
    const val MAX_TEMPLATE_LEN = 80

    data class Context(
        val title: String,
        val author: String = "",
        val date: String = "",
    )

    private val TOKEN = Regex("""\{(title|author|date)\}""", RegexOption.IGNORE_CASE)

    private val WINDOWS_RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /** 规范化模板文本：控制字符/换行折叠为空格、压连续空白、去首尾空白、截断 80 字；空/默认返回空串表示默认。 */
    fun normalizeTemplate(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder()
        var lastSpace = false
        for (ch in raw) {
            val c = if (ch.code < 0x20 || ch.code == 0x7F) ' ' else ch
            if (c.isWhitespace()) {
                if (sb.isNotEmpty() && !lastSpace) sb.append(' ')
                lastSpace = true
            } else {
                sb.append(c)
                lastSpace = false
            }
        }
        val s = sb.toString().trim()
        if (s.isEmpty() || s == DEFAULT) return ""
        return if (s.length > MAX_TEMPLATE_LEN) s.substring(0, MAX_TEMPLATE_LEN).trim() else s
    }

    /**
     * 按模板生成文件名基名（不含扩展名）。
     * @param maxBase 基名最大字符数（与 [CbzExport.TITLE_SAFE_MAX] 对齐，至少 2）
     */
    fun render(template: String?, ctx: Context, maxBase: Int = CbzExport.TITLE_SAFE_MAX): String {
        val tpl = normalizeTemplate(template).ifEmpty { DEFAULT }
        val expanded = TOKEN.replace(tpl) { m ->
            when (m.groupValues[1].lowercase(Locale.ROOT)) {
                "title" -> ctx.title
                "author" -> ctx.author
                "date" -> ctx.date
                else -> m.value
            }
        }
        return sanitize(expanded, maxBase)
    }

    /** 展开后的跨平台安全清洗（纯函数，内部与单测共用）。 */
    internal fun sanitize(raw: String, maxBase: Int = CbzExport.TITLE_SAFE_MAX): String {
        val limit = maxBase.coerceAtLeast(2)
        val sb = StringBuilder()
        var prevSpace = false
        for (ch in raw) {
            val code = ch.code
            when {
                code < 0x20 || code == 0x7F -> {
                    // 控制字符（含 \n \r \t）按旧口径换 "_"，不参与空白折叠
                    sb.append('_')
                    prevSpace = false
                }
                ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' ||
                    ch == '"' || ch == '<' || ch == '>' || ch == '|' -> {
                    sb.append('_')
                    prevSpace = false
                }
                ch.isWhitespace() -> {
                    if (sb.isNotEmpty() && !prevSpace) sb.append(' ')
                    prevSpace = true
                }
                else -> {
                    sb.append(ch)
                    prevSpace = false
                }
            }
        }
        var s = sb.toString().trim().trimEnd('_', ' ', '.')
        if (s.isEmpty()) return FALLBACK
        if (s.length > limit) {
            s = truncateByCodePoint(s, limit).trimEnd('_', ' ', '.')
            if (s.isEmpty()) return FALLBACK
        }
        // Windows 保留设备名（含带扩展名写法如 `CON.v2` 的第一段）追加 `_` 规避
        val dot = s.indexOf('.')
        val head = (if (dot >= 0) s.substring(0, dot) else s).uppercase(Locale.ROOT)
        if (head in WINDOWS_RESERVED) {
            s = if (dot >= 0) s.substring(0, dot) + "_" + s.substring(dot) else s + "_"
            if (s.length > limit) s = truncateByCodePoint(s, limit).trimEnd(' ', '.')
        }
        return s.ifEmpty { FALLBACK }
    }

    private const val FALLBACK = "漫画"

    /** 按 Unicode 码点截断，避免把代理对切成半个字符；结果 UTF-16 长度不超过 [max]。 */
    private fun truncateByCodePoint(s: String, max: Int): String {
        if (s.length <= max) return s
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = Character.charCount(cp)
            if (out.length + n > max) break
            out.appendCodePoint(cp)
            i += n
        }
        return out.toString()
    }
}
