package com.dsh.comic

/**
 * 「这一页是不是生肉（日文原版）」的语言判定闸门（纯逻辑，可单测）。
 *
 * 为什么必须先有它（来自 `docs/research/09-超分与翻译-20261016.md` §3.2）：
 * 汉化页不需要翻译。**不做语言判定就每翻一页都"翻译"一次中文**，比没有翻译更烦。
 * 所以链路必须是：先识别一页文字 → 判日文 → **只有生肉才进翻译**。
 *
 * 判据一（主）：**中/日两个识别模型谁更自信**——见 [decide]。
 * 判据二（兜底）：**假名（平假名/片假名）占比**——见 [kanaRatio]。
 *
 * ★ 2026-10-17 T2 实测（`tools/ocr_models/raw_ratio_probe.py` + `lang_probe2.py`）推翻了
 *   "只看假名占比"这一条单独可用的假设，必须记在这里免得后人踩：
 *   用**日文模型**去识别**中文页**时，它会把中文硬译成一片**假名乱码**
 *   （实测：中文页 → `メモ一吉聖町井ホ十公公言宗古ヨ…`，假名占比 0.281）——
 *   于是"假名占比 ≥ 0.15"会把中文页判成生肉，正好是我们要避免的那种错误。
 *   反例同样存在：仓库里那批 `测试漫画` 是**英文+中文的测试卡**（`TEST COMIC`/`PANEL 1`/`页码 1`），
 *   它们也会被日文模型读成假名乱码 → 同样被误判生肉。
 *   所以**光有假名占比不够**：必须先用双模型置信把语言定下来（中文页 CH 模型置信明显更高），
 *   再在"确实是日文"的前提下用占比复核。
 */
object LangGate {

    /** 假名占"有效字符"的比例达到多少算生肉。日文页普遍 ≥0.3，中文页通常 <0.02。 */
    const val KANA_RATIO_THRESHOLD = 0.15

    /** 日文里成对出现的半角片假名区间（ﾊ-ﾟ），也跟着算假名。 */
    private fun isKana(c: Char): Boolean =
        (c in '\u3041'..'\u309F') ||   // 平假名
            (c in '\u30A0'..'\u30FF') ||   // 片假名
            (c in '\u31F0'..'\u31FF') ||   // 片假名扩展
            (c in '\uFF66'..'\uFF9D')      // 半角片假名

    /** 是否"有效字符"（参与比例计算）：日文/中文汉字、假名、拉丁字母、数字。 */
    private fun isMeaningful(c: Char): Boolean =
        isKana(c) ||
            (c in '\u4E00'..'\u9FFF') ||   // CJK 统一表意（中日共用汉字）
            (c in '\u3400'..'\u4DBF') ||   // CJK 扩展 A
            c.isLetterOrDigit()

    /**
     * 假名比例 = 假名数 / 有效字符数；没有有效字符时返回 0（空页不判生肉）。
     */
    fun kanaRatio(text: String): Double {
        var kana = 0
        var total = 0
        for (c in text) {
            if (!isMeaningful(c)) continue
            total++
            if (isKana(c)) kana++
        }
        return if (total == 0) 0.0 else kana.toDouble() / total
    }

    /** 是否应当被当作生肉（值得翻译）。**只对"已确认是日文"的文字使用**，见 [decide]。 */
    fun isRawJapanese(text: String): Boolean = kanaRatio(text) >= KANA_RATIO_THRESHOLD

    /**
     * 双模型置信差达到多少，才敢只凭置信就定语言（不再看假名占比）。
     *
     * 实测三例的置信差：中文页 +0.151（CH 胜）、测试卡 +0.318（CH 胜）、真日漫页 **仅 +0.008**（JA 胜）。
     * 真日漫的差极小 → 若取 0 会"险胜定音"，所以留一点余量 0.02：置信接近时**退回假名占比**兜底，
     * 那才是日文页真正稳定的信号。
     */
    const val CONF_MARGIN = 0.02

    /**
     * 语言判定闸门（**唯一对外入口**）：这一页该不该进翻译。
     *
     * 输入是**同一页同一批文字块**分别用中日两个识别模型跑出来的平均置信 [chConf]/[jaConf]，
     * 以及**日文模型的识别文本** [jaText]（用它算假名占比兜底）。
     *
     * 规则：
     *  1. `jaConf > chConf + CONF_MARGIN` → 生肉（日文模型明显更懂这页）；
     *  2. `chConf > jaConf + CONF_MARGIN` → 非生肉（中文模型明显更懂，中文/英文页都落这里）；
     *  3. 两者接近 → 退回 [isRawJapanese]（真日漫页正是这种情况）。
     *
     * 为什么不能只看第 3 条：见类注释里 T2 实测——日文模型会把中文硬读成假名乱码，
     * 单看占比会把中文页误判生肉。第 1、2 条把"语言"先钉死，第 3 条只做补充。
     */
    fun decide(chConf: Double, jaConf: Double, jaText: String): Boolean = when {
        jaConf > chConf + CONF_MARGIN -> true
        chConf > jaConf + CONF_MARGIN -> false
        else -> isRawJapanese(jaText)
    }
}
