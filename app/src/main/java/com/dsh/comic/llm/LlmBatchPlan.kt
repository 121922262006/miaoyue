package com.dsh.comic.llm

/**
 * 本地 LLM 翻译的**小批切分**策略（纯函数，单测可直接跑）。
 *
 * ## 为什么要拆小批
 * 2026-12-21 评测（30 场景 × 20 句 = 600 行，App 同款 prompt/参数）：
 * - `minicpm5-2b` 10 行整页一次给时 29 次撞 320-token 截断、19 次行数错位；
 * - `qwen2.5-3b-q4` / `qwen3-1.7b-q4` 整批漂移（同页 10 行一起照抄）；
 * - 小模型的输出质量随批大小下降，单句反而更稳。
 *
 * 端侧内置的 GGUF（1.5B / 1.7B / 3B / Sakura 1.5B）都是小模型，统一按
 * [LOCAL_MAX_LINES] 行一批切；比"检测到照抄再拆"少一次浪费——坏行已经生成了，
 * 拆小批是事前规避。批内仍有行数不符/坏行时，由 `PageTranslator` 单句重问一次。
 *
 * 电脑端云 LLM 通道不走这里：7B/8B 在 10 行批上次过率 100%，拆批只会多付 prefill。
 */
object LlmBatchPlan {

    /** 本地 LLM 单次请求的最大行数（3–5 行的折中：小批稳定 + 少付几次 prefill）。 */
    const val LOCAL_MAX_LINES = 4

    /**
     * 大模型批（4B 强机档 / 7B / 8B 旗舰档）的单次最大行数：整页 10 行一批。
     * 4B 离线对照（627 句）：10 行批坏行 2、chrF 16.76，优于 4 行批 22、16.13（exp_batch_size_4b.json）。
     * 小模型 10 行整页容易照抄/截断/漂移（见类注释）；大模型容量足够，
     * 按整页一批可少付两次 prefill（数据见 `translate-eval\exp_batch_size.json`）。
     */
    const val LARGE_MODEL_MAX_LINES = 10

    /** 按模型档位选批上限：旗舰档 = [LARGE_MODEL_MAX_LINES]，其余一律 [LOCAL_MAX_LINES]。 */
    fun maxLinesFor(largeModel: Boolean): Int =
        if (largeModel) LARGE_MODEL_MAX_LINES else LOCAL_MAX_LINES

    /**
     * 把 [total] 行切成若干连续下标区间（半开区间 `start until end`）。
     *
     * @param maxLines 每批上限，≤0 时按 1 处理（防呆，不抛异常）
     */
    fun partitions(total: Int, maxLines: Int = LOCAL_MAX_LINES): List<IntRange> {
        if (total <= 0) return emptyList()
        val step = if (maxLines <= 0) 1 else maxLines
        val out = ArrayList<IntRange>((total + step - 1) / step)
        var i = 0
        while (i < total) {
            val end = minOf(i + step, total)
            out += i until end
            i = end
        }
        return out
    }
}