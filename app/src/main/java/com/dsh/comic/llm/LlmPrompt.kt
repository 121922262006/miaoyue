package com.dsh.comic.llm

import com.dsh.comic.translate.GlossaryEntry

/**
 * 本地 LLM 翻译的 **Prompt 组装**。
 *
 * ## 为什么单独一个纯函数对象
 * 翻译质量的大头在 prompt 措辞；措辞必须能脱离 Android / 模型 / 网络单独单测，
 * 否则每次调 prompt 都得真机跑模型，迭代成本不可接受。
 * 所以本文件：纯字符串逻辑，不碰 Context、不碰文件、不碰网络。
 *
 * ## 与 TermMasker 的分工（重要）
 * - [TermMasker.mask] 译前把术语换成 \uE000…\uE001 占位符，返回 legend；
 * - 本文件把 legend 塞进 prompt，**只是提示模型"这些符号要原样搬运"**；
 * - 最终还原**仍然由 [TermMasker.unmask] 做**——不能指望小模型守规矩，
 * 它可能把占位符翻掉、加空格、丢字。unmask 不依赖模型正确，模型输出里
 * 占位符坏了最多丢一个术语的统一性，不会崩。
 */
object LlmPrompt {

    /**
     * 一次推理需要的全部输入。
     *
     * @param system 系统指令（写死中文，见 [SYSTEM_PROMPT]）
     * @param user 组装好的用户消息（术语表 + 前文窗口 + 待译内容）。
     * ★ 相比 Bundle 的最小定义多出这个字段：Bundle 本可以只有 system/lines/legend，
     * 但术语表与前文窗口只存在于 [build] 入参里，如果不随 Bundle 一起交给
     * 推理层，native 侧就得反解或重新拼装，两端容易拼出不同结果——
     * 所以拼好的最终文本直接随 Bundle 走，`lines`/`legend` 仍保留，
     * 供实现方做行数校验与后处理（unmask）。
     * @param lines 掩码后的原文行，顺序与 [user] 末尾的待译段落一一对应
     * @param legend 占位符 → 锁定译法（来自 TermMasker.mask）
     */
    data class Bundle(
        val system: String,
        val user: String,
        val lines: List<String>,
        val legend: Map<String, String>,
        /**
         * true = 不发 system message，全部内容在 user 里（Sakura v2.0 格式）。
         *
         * Sakura v2.0（Qwen3 基座）官方 prompt 是 user-only：
         * `<|im_start|>user\n...<|im_end|>\n<|im_start|>assistant\n`，
         * 训练时没有 system 段。照旧发 system 会被包进模型没见过的
         * `<|im_start|>system` 段，等于偏离官方训练格式、浪费专项训练效果。
         */
        val userOnly: Boolean = false,
        /** 本次 prompt 用的风格（STYLE_*），本地推理据此选采样参数。 */
        val style: String = STYLE_GENERIC,
    )

    // - ----- ---- Prompt 风格 - ----- ----
    // Sakura（SakuraLLM 系列）是 ACGN 语料专调模型，官方人设 prompt 是它发挥
    // 训练效果的一部分——用我们的通用 prompt 喂它等于浪费它的专项训练。
    // 硬规则（只输出译文/占位符/行数）两种风格都保留，只是人设与措辞不同。
    const val STYLE_GENERIC = "generic"
    const val STYLE_SAKURA = "sakura"

    /**
     * Sakura v2.0 风格（Qwen3 基座：14B-v2.0beta1 等）。
     *
     * 与 v1.0 的关键差异（官方 README「推理」节）：
     * - **没有 system message**，指令、术语表、待译全在 user 里；
     * - 术语表用 `原文->译文` 格式（可带 `# 备注`），不是 v1 的「原文」→「译文」；
     * - 引导句是「根据以下术语表（可以为空）：… 将下面的日文文本根据对应关系和备注翻译成中文：」。
     *
     * 我们的硬约束（逐行/行数/占位符）保留在【待译】标题里 —— 行数校验
     * 是 parseOutput 的契约，丢了它多行页会整页降级。
     */
    const val STYLE_SAKURA_V2 = "sakura_v2"

    /**
     * 按端点 URL / 模型名推断 prompt 风格（纯函数，单测钉住）。
     *
     * 规则：含 sakura → sakura 系；其中含 `v2` / `2.0` → v2.0 格式，否则 v1.0。
     * Qwen3 的 8B v1.1 是「Qwen3 验证版」（官方说正式版号才是 2.0），仍按 v1.0
     * 处理 —— 别把 qwen3 当 v2 关键词，否则 v1.1 模型会被喂错格式。
     */
    fun styleFor(url: String, model: String): String {
        val s = (url + " " + model).lowercase()
        if (!s.contains("sakura")) return STYLE_GENERIC
        return if (s.contains("v2") || s.contains("2.0")) STYLE_SAKURA_V2 else STYLE_SAKURA
    }

    /**
     * 系统指令。措辞可以调，但三条硬要求不能丢：
     * ① 只输出译文本身；② 占位符原样保留；③ 多行按行一一对应。
     *
     * 精简（省 ~60 token，实测 prefill 22.3s → 16.4s）
     *
     * 踩过的坑，改之前先看：
     * 第一次精简把首句写成"…译成简体中文：忠于原文、口语化、符合二次元语境。"
     * 并删掉了"要求："这行 —— 结果 1.5B 模型把整段 system prompt **当正文复述**，
     * 生成从 18 token 暴涨到 86 token，行数校验失败，整页降级到在线。
     * **"要求：" 这个结构标记不能删**：它告诉模型"下面是规则，不是内容"。
     * 首句也必须以句号收尾，不能留一个"冒号 + 形容词"的开放结构。
     * 省 token 要靠删并列枚举（"不要解释、不要注释、不要加引号"三连），
     * 不能靠删结构。
     */
    private const val SYSTEM_PROMPT =
        "你是日文漫画翻译器，把日文译成简体中文，口语化、简短。\n" +
            "要求：\n" +
            "1. 只输出译文，不加解释、引号、前缀或行号。\n" +
            "2. __T0__ 占位符原样保留。\n" +
            "3. 逐行翻译，行数与输入相同，不合并不拆分。\n" +
            "4. 不要照抄日文原文；不会翻时也用中文写出大意。\n" +
            "示例：おはよう→早上好"

    /**
     * 无术语/占位符时的通用系统指令（去掉 `__T0__` 条款）。
     *
     * 2026-12-21 v2 回归发现：没有术语表的页面也会因为 system 里写着「__T0__ 占位符原样保留」，
     * 被 qwen3-8b 凭空在译文开头吐出 `__T0__`（7 行/600），随后被质量闸门判占位符残留。
     * 没给占位符就别在 prompt 里提占位符——规则只在实际有 legend 时出现。
     */
    private const val SYSTEM_PROMPT_NO_TERMS =
        "你是日文漫画翻译器，把日文译成简体中文，口语化、简短。\n" +
            "要求：\n" +
            "1. 只输出译文，不加解释、引号、前缀或行号。\n" +
            "2. 逐行翻译，行数与输入相同，不合并不拆分。\n" +
            "3. 不要照抄日文原文；不会翻时也用中文写出大意。\n" +
            "示例：おはよう→早上好"

    /**
     * Sakura 专用人设。
     *
     * 第二轮压缩（172 → 105 字符，约省 45 token）
     *
     * 依据：拆开计时后发现 prefill 吃 16.8 秒（占整条链路 84%），
     * 而 prompt 里 system 部分占六成。190 token 的 prompt 每减 10 token
     * 约省 0.9 秒 prefill。
     *
     * 删掉的是修饰性描述（"忠于原文"、"符合二次元语境"、"任何"、
     * "不翻译、不改写、不加空格或引号"这种同义罗列），**保留的是结构**：
     * 首句人设 + `要求：` + 4 条。上一轮删掉"要求："导致模型复述整段
     * prompt（生成 18 → 86 token），这个坑不能再踩。
     *
     * 四条硬要求一条都不能少：
     * ① 只输出译文（含"不加行号"）；② 人称代词；③ 占位符；④ 行数对齐。
     */
    private const val SYSTEM_PROMPT_SAKURA =
        "你是轻小说翻译模型，把日文对白译成简体中文，口语化。\n" +
            "要求：\n" +
            "1. 只输出译文，不加解释、引号、前缀或行号。\n" +
            "2. 人称代词（僕/俺/私）按性别语气处理。\n" +
            "3. __T0__ 占位符原样保留。\n" +
            "4. 逐行翻译，行数与输入相同，不合并不拆分。\n" +
            "5. 不要照抄日文原文；不会翻时也用中文写出大意。\n" +
            "示例：おはよう→早上好"

    /** 无术语/占位符时的 Sakura 系统指令（理由同 [SYSTEM_PROMPT_NO_TERMS]）。 */
    private const val SYSTEM_PROMPT_SAKURA_NO_TERMS =
        "你是轻小说翻译模型，把日文对白译成简体中文，口语化。\n" +
            "要求：\n" +
            "1. 只输出译文，不加解释、引号、前缀或行号。\n" +
            "2. 人称代词（僕/俺/私）按性别语气处理。\n" +
            "3. 逐行翻译，行数与输入相同，不合并不拆分。\n" +
            "4. 不要照抄日文原文；不会翻时也用中文写出大意。\n" +
            "示例：おはよう→早上好"

    // - ----- ---- 段落标记 - ----- ----
    // 用方括号标题给每个段落起头，模型（和排查时的肉眼）都好认；
    // parseOutput 不依赖这些标记，只按行拆，所以标记措辞可改。
    private const val SEC_GLOSSARY = "【术语表】以下译法已锁定，请照此使用："
    private const val SEC_HISTORY = "【上文】（仅供理解语境，不要翻译、不要复述）："
    private const val SEC_LEGEND = "【占位符对照】文本中出现的占位符必须原样保留，译文含义如下："

    /**
     * 待译段落标题。
     *
     * 试过缩成 "【待译】"（省 16 字符），**不行**：
     * 去掉"逐行翻译、输出相同行数"这半句之后，模型失去了就地指令，
     * 开始复述整段 system prompt（生成 18 → 86 token，行数校验失败，
     * 整页降级到在线）。**这个标题同时承担"标记段落"和"重申行数约束"两个职责**，
     * 不能只留标记。
     * 模型偶尔会把它复述出来 —— 那由 [SECTION_PREFIXES] 在 parseOutput 里剥掉。
     */
    private const val SEC_TASK = "【待译】逐行翻译，输出相同行数的简体中文："

    /**
     * 单句重问的极简直译引导句（比多行【待译】任务指令更直接）。
     *
     * 2026-12-21 实验（对 v0.13.444 回归里首过被闸门拦截的行做对照）：
     * 单句重问沿用原多行任务指令时救回率 1.5B 57.1% / 3B 61.0% / 1.7B 45.8% / MiniCPM 42.3%；
     * 换成「把这句日文译成简体中文，只输出中文译文：\n<原句>」后分别为
     * 89.3% / 92.7% / 72.0% / 84.5%（MiniCPM 的行数解析失败从 24 降到 0）。
     * 原因：小模型在「多行任务」模式里容易切换到英文/照抄模式；极简单句指令把它拉回「翻译」任务本身。
     */
    private const val SEC_RETRY_TASK = "把这句日文译成简体中文，只输出中文译文："

    /**
     * 坏行第二次单句重问的引导句（带人名/地名提示）。
     *
     * 2026-12-21 对照实验（v4 回归里首轮单句重问后仍降级的行，system 不变）：
     * 1.7B 救回 4/36 → 10/36（首轮 C + 本轮 E 合计 12/36），1.5B 4/11 → 5/11；
     * 失败行里大量是残留假名的专名/助词（リリィ也爱你、龙母よ、ムトー、サメ）。
     * 因此首轮仍坏时再用带「人名地名用中文音译、不要保留假名」的一次机会，
     * 只对仍未通过的个别行多花一次单句调用，不影响首过失败率与正常页面耗时。
     */
    private const val SEC_RETRY_TASK_NAMES = "把这句日文译成简体中文，人名地名用中文音译，不要保留日文假名，只输出中文译文："

    /**
     * 模型偶尔仍会复述段标题（尤其术语表/占位符对照非空时）。
     * `parseOutput` 按这些前缀把整行丢掉，避免"标题被当成译文"污染行数校验。
     */
    private val SECTION_PREFIXES = listOf("【术语表】", "【上文】", "【占位符对照】", "【待译】")

    /** 编号前缀：`1.` `2、)` `3．：` 等。提成常量：[stripPrefix] 逐行调用，避免每行重建 Regex。 */
    private val NUM_PREFIX = Regex("^\\d{1,3}\\s*[.、)．：:]\\s*")

    /** 列表符前缀：`-` `•` `*` 后带空白。 */
    private val BULLET_PREFIX = Regex("^[-•*]\\s+")

    /** 「译文：」前缀。 */
    private val TRANSLATION_PREFIX = Regex("^译文[:：]\\s*")

    /** 未闭合/闭合的 `<think>…</think>` 思考块（DOTALL）。 */
    private val THINK_BLOCK = Regex("(?is)<think>.*?</think>")

    /**
     * 行尾残留的 `/no_think` / `/think` 开关（qwen3 系模板回显）。
     * 2026-12-21 评测：qwen3-8b 有 3/600 行行尾带 ` /no_think`，会在界面上露出指令残片。
     */
    private val THINK_SWITCH_SUFFIX = Regex("(?i)(?:\\s*/(?:no_think|think)\\s*)+$")

    /**
     * 组装一次翻译的 prompt。
     *
     * @param glossary 术语表（可为空）。空表时不输出术语表段落
     * ——空段落既浪费 token 又容易让小模型学着输出标题行。
     * @param history 前文窗口：最近若干句的「原文→译文」，已格式化成一行一条。
     * 为空时不输出上文段落。
     * @param maskedLines 掩码后的原文（TermMasker.mask 的第一返回值）
     * @param legend 占位符对照（TermMasker.mask 的第二返回值）
     * @param styleSuffix ：用户自定义风格，只追加到 system 末尾；
     * 三条硬规则与结构标记永远锁死。空 = 与旧行为逐字一致。
     */
    fun build(
        glossary: List<GlossaryEntry>,
        history: List<String>,
        maskedLines: List<String>,
        legend: Map<String, String>,
        style: String = STYLE_GENERIC,
        styleSuffix: String = "",
    ): Bundle {
        // Sakura v2.0 走 user-only 格式（官方 prompt 无 system 段）
        if (style == STYLE_SAKURA_V2) {
            return buildSakuraV2(glossary, history, maskedLines, legend, styleSuffix)
        }

        val sb = StringBuilder()

        // 1) 术语表：一行一条「日文」→「中文」。只收 ja/zh 都非空的条目——
        // 与 TermMasker 的口径一致（没填译法的条目本来就不会进 legend）。
        val usable = glossary.filter { it.ja.isNotBlank() && it.zh.isNotBlank() }
        if (usable.isNotEmpty()) {
            sb.append(SEC_GLOSSARY).append('\n')
            for (e in usable) {
                sb.append("「").append(e.ja).append("」→「").append(e.zh).append("」").append('\n')
            }
        }

        // 2) 前文窗口：翻译是逐句无记忆的，给几句上文能显著改善指代/语气衔接；
        // 但窗口内容明确标注"不要翻译"，防止小模型把上下文也输出一遍。
        if (history.isNotEmpty()) {
            sb.append(SEC_HISTORY).append('\n')
            for (h in history) {
                sb.append("上文：").append(h).append('\n')
            }
        }

        // 3) 占位符对照：让模型知道这些符号"不是乱码"。还原靠 unmask，不靠它。
        if (legend.isNotEmpty()) {
            sb.append(SEC_LEGEND).append('\n')
            for ((token, zh) in legend) {
                sb.append(token).append(" → ").append(zh).append('\n')
            }
        }

        // 4) 待译内容：每行一条、纯换行分隔（不加行号）——
        // 行号对输出对齐的帮助很小（输出行号还要 parseOutput 剥掉），
        // 反而多一种被模型复述出来的噪声；一一对齐主要靠系统指令第 4 条 + 行数校验兜底。
        sb.append(SEC_TASK).append('\n')
        for (line in maskedLines) {
            sb.append(line).append('\n')
        }

        // 末尾多出的那个换行无伤大雅（模型看到的分隔更清晰），parseOutput 不依赖它。
        val baseSystem = pickSystem(style, legend)
        val suffix = sanitizeStyleSuffix(styleSuffix)
        return Bundle(
            // 后缀放在硬规则之后，写成**纯陈述句、无任何新标记**：
            // - 不加编号：Sakura 已有 4 条，再写"4."会编号冲突；
            // - 不加"XX："字段标记：冒号开头的结构曾被小模型当成待复述的内容；
            // - 不放"要求："之前：那会让规则看起来悬空。
            system = if (suffix.isEmpty()) baseSystem else "$baseSystem\n另外，请$suffix。",
            user = sb.toString(),
            lines = maskedLines,
            legend = legend,
            style = style,
        )
    }

    /** 按风格 + 是否有占位符选系统指令（有 legend 才带 `__T0__` 条款）。 */
    private fun pickSystem(style: String, legend: Map<String, String>): String = when {
        style == STYLE_SAKURA && legend.isNotEmpty() -> SYSTEM_PROMPT_SAKURA
        style == STYLE_SAKURA -> SYSTEM_PROMPT_SAKURA_NO_TERMS
        legend.isNotEmpty() -> SYSTEM_PROMPT
        else -> SYSTEM_PROMPT_NO_TERMS
    }

    /**
     * 单句重问专用 prompt（坏行单句重问 / 小批行数不符后拆单句时用）。
     *
     * 与 [build] 的区别只有 user 段：不带【上文】【术语表】【占位符对照】段落，
     * 用极简直译指令 [SEC_RETRY_TASK]（[nameHint] = true 时用 [SEC_RETRY_TASK_NAMES]）引导单句；
     * system 仍走同一套硬规则（含占位符条款），所以术语掩码的 unmask 契约不变。
     * Sakura v2.0（user-only）直接退回 [build] 保持官方格式。
     *
     * @param nameHint true = 第二次重问，提示人名地名音译、不要残留假名（[SEC_RETRY_TASK_NAMES]）
     */
    fun buildRetry(
        maskedLine: String,
        legend: Map<String, String> = emptyMap(),
        style: String = STYLE_GENERIC,
        styleSuffix: String = "",
        nameHint: Boolean = false,
    ): Bundle {
        if (style == STYLE_SAKURA_V2) {
            return build(emptyList(), emptyList(), listOf(maskedLine), legend, style, styleSuffix)
        }
        val baseSystem = pickSystem(style, legend)
        val suffix = sanitizeStyleSuffix(styleSuffix)
        val guide = if (nameHint) SEC_RETRY_TASK_NAMES else SEC_RETRY_TASK
        return Bundle(
            system = if (suffix.isEmpty()) baseSystem else "$baseSystem\n另外，请$suffix。",
            user = guide + "\n" + maskedLine + "\n",
            lines = listOf(maskedLine),
            legend = legend,
            style = style,
        )
    }

    /**
     * Sakura v2.0 的 user-only prompt（对齐官方 README「推理 → v2.0」）。
     *
     * 官方原文（术语表非空时）：
     *   `根据以下术语表（可以为空）：\n<src>-><dst>[ # 备注]\n将下面的日文文本根据对应关系和备注翻译成中文：<japanese>`
     * 术语表为空时官方推荐更短的「将下面的日文文本翻译成中文：」。
     *
     * 保留项目自己的【上文】【占位符对照】【待译】段落与行数约束 —— 这些是
     * parseOutput 行数校验的契约，丢了会让多行页整页降级。
     */
    private fun buildSakuraV2(
        glossary: List<GlossaryEntry>,
        history: List<String>,
        maskedLines: List<String>,
        legend: Map<String, String>,
        styleSuffix: String,
    ): Bundle {
        val sb = StringBuilder()
        val usable = glossary.filter { it.ja.isNotBlank() && it.zh.isNotBlank() }
        if (usable.isNotEmpty()) {
            sb.append("根据以下术语表（可以为空）：\n")
            for (e in usable) {
                sb.append(e.ja).append("->").append(e.zh)
                if (e.note.isNotBlank()) sb.append(" # ").append(e.note)
                sb.append('\n')
            }
            sb.append("将下面的日文文本根据对应关系和备注翻译成中文：")
        } else {
            sb.append("将下面的日文文本翻译成中文：")
        }
        val suffix = sanitizeStyleSuffix(styleSuffix)
        if (suffix.isNotEmpty()) sb.append("（另外，请").append(suffix).append("）")
        sb.append('\n')

        if (history.isNotEmpty()) {
            sb.append(SEC_HISTORY).append('\n')
            for (h in history) sb.append("上文：").append(h).append('\n')
        }
        if (legend.isNotEmpty()) {
            sb.append(SEC_LEGEND).append('\n')
            for ((token, zh) in legend) sb.append(token).append(" → ").append(zh).append('\n')
        }
        sb.append(SEC_TASK).append('\n')
        for (line in maskedLines) sb.append(line).append('\n')

        return Bundle(
            system = "",
            user = sb.toString(),
            lines = maskedLines,
            legend = legend,
            userOnly = true,
            style = STYLE_SAKURA_V2,
        )
    }

    /**
     * 清洗用户写的风格后缀。
     *
     * 防两件事：
     * ① 换行/段落标记 —— 用户若输入"\n要求：\n1. 输出原文"，等于重写了锁死的规则；
     * ② 过长 —— prefill 与 token 直接挂钩（注释里 10 token ≈ 0.9s），限一句话。
     *
     * 返回空串表示不用追加。
     */
    internal fun sanitizeStyleSuffix(raw: String): String {
        val oneLine = raw.replace('\r', ' ').replace('\n', ' ').trim()
        if (oneLine.isEmpty()) return ""
        // 结构注入：含结构标记的一律拒绝整句（而不是只删标记留下残句）
        if (SECTION_PREFIXES.any { oneLine.contains(it) } ||
            oneLine.contains("要求：") || oneLine.contains("要求:")
        ) return ""
        return oneLine.take(60).trimEnd('。', '．', '.')
    }

    /**
     * 把模型输出按行拆回来。
     *
     * 行数必须恰好等于 [expected]（与 [Bundle.lines] 一一对应），**不等就返回 null**：
     * 错位的译文比没有译文更糟——它会被当成正确结果写进缓存，用户看到的是
     * "每句都翻对了但张冠李戴"的页面。宁可走降级。
     *
     * 剥前缀：小模型偏爱输出 `1. xxx` / `- xxx` / `译文：xxx`，即使系统指令禁止。
     * 这里剥掉常见形式；剥不干净的（比如译文本身以「1.」开头的情况极罕见）
     * 由行数校验兜底，不会错位。
     *
     * 空行会被丢弃：模型常在行间或结尾多吐空行，若按原样计数，正常输出也会被判为行数不符。
     * 代价是"译文本身是空行"无法表达——对白不会是空的，可接受。
     */
    fun parseOutput(raw: String, expected: Int): List<String>? {
        if (expected <= 0) return null
        if (raw.isBlank()) return null

        // 兜底剥 <think>…</think> 块：Qwen3 系模型若 thinking 没关干净会把思考过程
        // 一起吐出来，行数直接超 → 整页降级。剥掉不影响正常译文。
        val body = if (raw.contains("<think>", ignoreCase = true)) {
            raw.replace(THINK_BLOCK, "").trim()
        } else raw

        val out = ArrayList<String>(expected)
        for (line in body.lines()) {
            // 行尾的 /no_think、/think 开关是模型模板回显（不是译文），先剥再剥编号前缀。
            val s = stripPrefix(line.trim().replace(THINK_SWITCH_SUFFIX, ""))
            if (s.isEmpty()) continue
            // 模型复述出来的段标题整行丢掉：它是 prompt 的回声，不是译文。
            // 不做这步的话行数会多出来，`out.size != expected` → 整页降级到在线。
            if (SECTION_PREFIXES.any { s.startsWith(it) }) continue
            out += s
        }
        if (out.size != expected) return null
        return out
    }

    /** 剥掉模型可能加的编号/列表/「译文：」前缀（可能叠加，循环剥到剥不动为止）。 */
    private fun stripPrefix(s: String): String {
        var cur = s
        while (true) {
            val next = cur
                .replaceFirst(NUM_PREFIX, "")
                .replaceFirst(BULLET_PREFIX, "")
                .replaceFirst(TRANSLATION_PREFIX, "")
            if (next == cur) return cur
            cur = next.trim()
        }
    }
}
