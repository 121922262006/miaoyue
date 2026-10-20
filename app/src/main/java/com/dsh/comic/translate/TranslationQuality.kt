package com.dsh.comic.translate

/**
 * 译文「明显不可用」的判定（纯函数，单测可直接跑）。
 *
 * ## 为什么必须有
 * 翻译链路是三级降级：本地 LLM → 彩云 → Google。前一级**返回了结果**不等于结果能用：
 * - 本地模型没吃下 system prompt 时会把日文原样吐回来；
 * - 上下文被 prompt 顶爆时会输出半截，占位符 `__T0__` 被丢掉/改写；
 * - 模型语言漂移时整段仍是假名。
 *
 * 这些结果一旦进缓存，就变成"永久错译"（缓存键只看原句与术语表版本），
 * 用户重翻同一页也永远拿到坏译文。所以**写缓存之前**就要判掉：
 * 坏行不进缓存（下次自然重试），坏行过半则整个通道判失败，交给下一级。
 *
 * ## 判定口径（宁严勿宽，误杀只是重翻一次）
 * - 空串；
 * - 与原句完全相同（回声）；
 * - 残留占位符（`__T0__`、`T12` 这类掩码残骸）；
 * - 非空白字符里**假名占一半以上**（日语没译成中文）。
 *
 * 不判"没有汉字"：`NTR`、`H`、数字这类合法译文本来就可能没有汉字。
 */
object TranslationQuality {

    /** 掩码占位符残骸：`__T0__`、`_T3_`、独立的 `T12`。 */
    private val PLACEHOLDER =
        Regex("_{1,3}\\s*T\\d{1,3}\\s*_{0,3}|(?<![A-Za-z0-9])T\\d{1,3}(?![0-9])")

    private fun Char.isKana(): Boolean =
        this in '\u3041'..'\u309F' || this in '\u30A1'..'\u30FF'

    /** 单行是否明显没译好。 */
    fun broken(ja: String, zh: String): Boolean {
        val t = zh.trim()
        if (t.isEmpty()) return true
        if (t == ja.trim()) return true
        if (PLACEHOLDER.containsMatchIn(t)) return true
        val body = t.count { !it.isWhitespace() }
        if (body == 0) return true
        val kana = t.count { it.isKana() }
        return kana * 2 >= body
    }

    /**
     * 整批是否不可用：坏行过半就整批判失败。
     *
     * 为什么不是"有一行坏就整批丢"：长页里偶尔一句模型没处理，没必要把整页退回在线
     * （在线还要联网、译法也会变）；只有系统性坏掉（模型没就绪、语言漂移）才值得换通道。
     */
    fun mostlyBroken(pairs: Collection<Pair<String, String>>): Boolean {
        if (pairs.isEmpty()) return false
        val bad = pairs.count { (ja, zh) -> broken(ja, zh) }
        return bad * 2 > pairs.size
    }
}
