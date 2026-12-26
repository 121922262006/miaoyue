package com.dsh.comic.translate

/**
 * 译文「明显不可用」的判定与无损修复（纯函数，单测可直接跑）。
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
 * ## 第二轮：从「译没译」推进到「能不能读」
 * 闸门原本只管"是不是中文"，但真机截图里还有三类**能看懂却一眼假**的输出：
 * - 译文结尾挂一个 `>` / `|`（模型把 OCR 噪声当作标点学着输出）；
 * - 模型把 prompt 的段标题、指令行复述进正文（`要求：` / `【待译】`）；
 * - 原文里根本没有数字，译文却在中文标点后冒出一个孤立的 `5`
 * —— OCR 把顿号/浊点认成了数字，模型照单全收（截图「把我的，5 进去吧」）。
 *
 * 处理分两层，别混在一起：
 * - [repair] 只做**无损**修复（首尾装饰符、多余空格），修完照常放行；
 * - [broken] 判**修不掉的**（行内结构回声、私用区残骸、可疑噪声数字、加戏长句），
 * 坏行不落缓存、交给下一级通道。宁可让彩云重译一次，也不要把噪声固化。
 *
 * ## 判定口径（宁严勿宽，误杀只是重翻一次）
 * - 空串 / 纯标点；
 * - 与原句完全相同（回声）；
 * - 残留占位符（`__T0__`、`T12` 这类掩码残骸）或私用区字符；
 * - 译文含任意假名（2026-12-21 评测后收紧：以前只判"假名过半"，
 *   但 qwen3-1.7b-q4 有 20.7% 的行是「拿着魔法のリボン」这种半中半日，
 *   含一个假名就已说明模型没译完；误杀只是单句重翻一次）；
 * - 整句英文 / 拉丁字母占非空白字符 60% 以上且 ≥8 个字母
 *   （qwen2.5-1.5b-q4 的漂移形态，如 "FINISH is on the bridge's end…"）；
 * - `/no_think`、`/think` 开关残留（行尾形式由 [repair] 无损剥掉，句中出现即判坏）；
 * - prompt 结构回声、行内装饰符；
 * - 长度爆炸（模型复述整段 prompt 或自行加戏）；
 * - 原文无数字、译文却在中文标点后出现孤立 ASCII 数字。
 *
 * 不判"没有汉字"：`NTR`、`H`、数字、带间隔号「・」的西文译名（「艾达伍德・斯塔克」）都是合法译文。
 * 数字噪声判据刻意**只认"中文标点紧邻"**：`5岁`、`第5话`、`NTR 剧情` 都是合法译文，
 * 放宽到"两侧都是汉字"会误杀它们，比留着噪声更糟。
 */
object TranslationQuality {

    /** 掩码占位符残骸：`__T0__`、`_T3_`、独立的 `T12`。 */
    private val PLACEHOLDER =
        Regex("_{1,3}\\s*T\\d{1,3}\\s*_{0,3}|(?<![A-Za-z0-9])T\\d{1,3}(?![0-9])")

    /**
     * prompt 结构回声。本地小模型（1.5B Q4）在上下文被顶爆时会把 system/user
     * 里的标记当正文复述；`LlmPrompt.parseOutput` 只能剥掉**整行以标记开头**的情况，
     * 混在句子里的（「早上好【待译】」）会一路走到渲染。
     */
    private val PROMPT_ECHO = Regex(
        "要求[:：]|【(?:术语表|上文|占位符对照|待译)】|上文[:：]|译文[:：]|" +
            "只输出译文|逐行翻译|行数与输入相同|翻译如下|这句话的意思是|" +
            "译者注|注释[:：]|注解[:：]"
    )

    /** 首尾装饰/控制符：无损，[repair] 直接剥掉。 */
    private val EDGE_DECORATION = Regex("^[<>|~*^=#＃\\s]+|[<>|~*^=#＃\\s]+$")

    /** 行尾 `/no_think` / `/think` 开关残留（可重复）：无损剥掉；句中的数据判坏。 */
    private val TRAILING_THINK_SWITCH = Regex("(?i)(?:\\s*/(?:no_think|think)\\s*)+$")

    /**
     * 译文中残留的 think 开关（行尾已被 repair 剥掉，这里兜底句中/粘在标点后的）。
     *
     * v0.13.483（R18-6）：改用「后面不是 ASCII 单词字符」的负向前瞻，不用 `\b`。
     * Java 的 `\b` 把汉字也当单词字符，`译/no_think文` 这种粘着汉字的残留会被漏放；
     * 负向前瞻仍不误伤 `/no_thinker` 这类更长的英文词。
     */
    private val INNER_THINK_SWITCH = Regex("(?i)/(?:no_think|think)(?![A-Za-z0-9_])")

    /** 拉丁字母（A-Z a-z）：整句英文漂移判据用。 */
    private fun Char.isLatinLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

    /** 行内装饰符：剥不掉，出现即判坏（中文对白里不该有 `>` `|` `^` `#`）。 */
    private val INNER_DECORATION = Regex("[<>|^=#＃]")

    /** 含任意半角/全角数字（用来判断「译文里的数字是不是原文就有的」）。 */
    private val HAS_DIGIT = Regex("[0-9０-９]")

    /** 连续两个以上空白（repair 里反复用，提成常量避免每次重建 Regex）。 */
    private val MULTI_SPACE = Regex("[ \\t]{2,}")

    /**
     * 可疑的凭空数字：中文标点后紧跟一个孤立 ASCII 数字。
     *
     * 收窄到标点后是有意的 —— OCR 把「、」「゛」误识成 `5` 时，模型会连标点一起
     * 译出来，形态就是「，5 」。而「我今年5岁」「第5话」里数字紧邻的是汉字，不命中。
     */
    private val STRAY_DIGIT = Regex("[，、。！？；：]\\s*[0-9](?![0-9])")

    /**
     * 平假名 / 片假名（含长音符 ー，**排除间隔号 ・ U+30FB**）。
     *
     * ・ 是中文译名里极常见的西文名分隔符（Sakura 实测「艾达伍德・斯塔克公爵的长女」），
     * 曾因 30A1..30FF 整段范围被误判成假名残留，整句被拦截降级。
     */
    private fun Char.isKana(): Boolean =
        this in '\u3041'..'\u309F' || this in '\u30A1'..'\u30FA' || this in '\u30FC'..'\u30FF'

    /**
     * 写缓存前的**无损**修复。
     *
     * 只删首尾装饰符和多余空格，不改句子结构、不猜词。修不动的问题一律交给
     * [broken] 判坏，避免「为了修一个数字把整句改歪」。
     */
    fun repair(zh: String): String {
        // v0.13.483（R18-3）：先剥边界装饰，再剥行尾 /no_think 开关，再剥一次装饰。
        // 模型偶尔输出「译文 /no_think >」：开关不在行尾（后面还有 >），旧的
        // 「先剥开关后剥装饰」只能剥掉 >，留下 /no_think 被判坏行整句送去重翻。
        // 两轮都是无损操作（只删首尾装饰符与行尾开关），不猜词、不改句内结构。
        var s = zh.trim()
        repeat(2) {
            s = s.replace(EDGE_DECORATION, "")
                .replace(TRAILING_THINK_SWITCH, "")
                .trim()
        }
        return s.replace(MULTI_SPACE, " ").trim()
    }

    /**
     * 把一段译文（**可能是旧版本写进缓存的**）规范化；不可用返回 null。
     *
     * 写缓存前（`PageTranslator.sanitize`）与读缓存时都走这里，两边用同一个口径，
     * 否则升级后旧噪声仍会被命中、闸门形同虚设。
     */
    fun usable(ja: String, zh: String): String? {
        val fixed = repair(zh)
        return fixed.takeIf { !broken(ja, it) }
    }

    /** 单行是否明显没译好。传进来的应是 [repair] 之后仍无法挽救的文本。 */
    fun broken(ja: String, zh: String): Boolean {
        val t = zh.trim()
        if (t.isEmpty()) return true
        val src = ja.trim()
        if (t == src) return true
        if (PLACEHOLDER.containsMatchIn(t)) return true
        val body = t.count { !it.isWhitespace() }
        if (body == 0) return true
        // 2026-12-21：含任意假名即判坏（原口径"假名过半"漏掉半中半日的行）。
        if (t.any { it.isKana() }) return true
        if (INNER_THINK_SWITCH.containsMatchIn(t)) return true
        // 整句英文漂移：拉丁字母占非空白字符 60% 以上且至少 8 个字母。
        // 阈值留出「NTR 剧情」「去唱卡拉OK吧」「OK」这类合法混排。
        val latin = t.count { it.isLatinLetter() }
        if (latin >= 8 && latin * 10 >= body * 6) return true
        if (PROMPT_ECHO.containsMatchIn(t)) return true
        if (INNER_DECORATION.containsMatchIn(t)) return true
        // 私用区（U+E000…）是 TermMasker 的占位符；还留着说明 unmask 没还原干净。
        if (t.any { it.code in 0xE000..0xF8FF }) return true
        // 日文原句通常比中文译文还长；译文长到 3 倍以上基本是复述 prompt/自行加戏。
        if (t.length > src.length * 3 + 12) return true
        // 纯标点符号（「……」「!!!」）不是对白译文。
        if (t.none { it.isLetterOrDigit() }) return true
        if (!HAS_DIGIT.containsMatchIn(src) && STRAY_DIGIT.containsMatchIn(t)) return true
        return false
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
