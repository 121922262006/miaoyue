package com.dsh.comic.translate

/**
 * 判断一段 OCR 文本「像不像日文」。
 *
 * ## 为什么需要它（而不是简单的 hasJapanese）
 * 双语漫画页上通常有两层文字：上层是中文译文、下层是日文原文。
 * 中文块一旦被送去「日→中」翻译，输出就是不可读的音译乱码。
 *
 * 最初只判「含不含假名」，**实测失败**：中文短句里的字被 OCR 误识成
 * 「さん」之类的假名，含假名判定就漏过去了（真机输出：
 * 「省略：可恶的远神坡……」，典型的把中文当假名硬翻）。
 *
 * ## 改用的判据：假名占比
 * 日语对白里假名（助词、活用词尾）通常占相当比例；中文里几乎不会出现假名。
 * 汉字为主、假名占比低于 [KANA_RATIO_FLOOR] 的，按中文处理。
 */
object JapaneseText {

    /**
     * 低于这个假名占比就判为「不是日文」。
     *
     * 取值依据（都是实测）：
     * - 真实日语对白：假名占比普遍 **40%–60%**（助词 + 活用词尾），
     * 例「よく来たな勇者よ」= 5/8 ≈ 63%；
     * - 中文被误识出假名：通常是 1–2 个字符的孤例，
     * 例「偏小樱休述在费用方面さん」= 2/12 ≈ **16.7%**；
     * - 取 **20%** 落在两者之间：既不误杀日文，又能拦住中文噪声。
     *
     * 最初取 10% 时这条中文样本（16.7%）照样漏过 —— 由
     * `JapaneseTextTest.中文里混入一个误识假名_仍判为非日文` 钉死。
     */
    private const val KANA_RATIO_FLOOR = 0.20f

    /** 短句（字符太少）时占比不可靠，只要含假名即认。 */
    private const val SHORT_TEXT = 8

    /**
     * 平假名 / 片假名（含长音符 ー U+30FC）。
     *
     * v0.13.483（R18-2）：排除间隔号 ・（U+30FB）与片假名重复符号 ゠（U+30A0）。
     * 中文译名里极常见「艾达伍德・斯塔克」这类写法，旧口径把 ・ 算作假名，
     * 短句（总字数 < SHORT_TEXT）直接因「含假名」被误判成日文送去再翻一遍。
     * 与 TranslationQuality.isKana 的口径保持一致。
     */
    fun kanaCount(s: String): Int {
        var n = 0
        for (c in s) {
            val code = c.code
            if (code in 0x3041..0x309F || code in 0x30A1..0x30FA || code == 0x30FC) n++
        }
        return n
    }

    /** 汉字（CJK 统一表意文字，中日共用同一码位段）。 */
    fun hanCount(s: String): Int {
        var n = 0
        for (c in s) if (c.code in 0x4E00..0x9FFF) n++
        return n
    }

    /**
     * 这段文字是否应当按日文处理。
     *
     * @return true = 送去日→中翻译；false = 跳过（多半是中文译文层或噪声）
     */
    fun looksJapanese(s: String): Boolean {
        val kana = kanaCount(s)
        if (kana == 0) return false
        val han = hanCount(s)
        val total = kana + han
        // 字符太少时占比不稳定，含假名就算日文
        if (total < SHORT_TEXT) return true
        return kana.toFloat() / total >= KANA_RATIO_FLOOR
    }
}
