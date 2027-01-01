package com.dsh.comic.tasks

import java.util.Locale

/**
 * 翻译流水线分步耗时统计（纯逻辑，无 Android 依赖，便于单测钉死口径）。
 *
 * 参考 zyddnys/manga-image-translator（GPL-3.0，只看流程口径、不复制代码）把一次翻译拆成
 * 可独立计时的阶段并记录分步耗时基线的做法：整章翻译原先只看到总进度，
 * 「为什么慢」只能猜；这里按页累计 取图 / 识别翻译 / 重绘 / 落盘 四段耗时，
 * 给出各段平均与单页均耗，直接显示在整章翻译进度框与完成提示里。
 */
class TranslateStepTiming {

    enum class Step(val label: String) {
        LOAD("取图"),
        OCR("识别翻译"),
        RENDER("重绘"),
        SAVE("落盘"),
    }

    private val sums = LongArray(Step.values().size)
    private val counts = IntArray(Step.values().size)

    /** 已计入的页数（每处理完一页调用一次 [finishPage]）。 */
    var pages: Int = 0
        private set

    /** 记一段耗时（毫秒）。负值按 0 计，避免时钟回拨 / 脏数据拉低均值。 */
    fun record(step: Step, ms: Long) {
        val v = ms.coerceAtLeast(0L)
        sums[step.ordinal] += v
        counts[step.ordinal]++
    }

    /** 本页处理收尾：页数 +1。 */
    fun finishPage() {
        pages++
    }

    /** 某段平均耗时（ms）；没记过该段返回 0。 */
    fun avgMs(step: Step): Long {
        val n = counts[step.ordinal]
        return if (n <= 0) 0L else sums[step.ordinal] / n
    }

    /** 单页总耗时均值（ms）：所有阶段累计之和 ÷ 页数；无页返回 0。 */
    fun avgPageMs(): Long {
        if (pages <= 0) return 0L
        return sums.sum() / pages
    }

    /** 总耗时（ms），各段累计之和。 */
    fun totalMs(): Long = sums.sum()

    fun reset() {
        sums.fill(0L)
        counts.fill(0)
        pages = 0
    }

    /**
     * 进度框里显示的一行摘要；还没有任何页数据时返回空串（调用方据此决定不显示）。
     * 例：`分步均耗：取图 150ms · 识别翻译 2.2s · 重绘 450ms · 落盘 100ms（共 2 页 · 单页均耗 2.9s）`
     */
    fun summary(): String {
        if (pages <= 0) return ""
        val parts = Step.values().joinToString(" · ") { "${it.label} ${fmt(avgMs(it))}" }
        return "分步均耗：$parts（共 $pages 页 · 单页均耗 ${fmt(avgPageMs())}）"
    }

    companion object {
        /** 毫秒 → 易读文本：<1 秒用 ms，否则保留 1 位小数的 s（固定 Locale，避免地区小数点差异）。 */
        fun fmt(ms: Long): String {
            val v = ms.coerceAtLeast(0L)
            return if (v < 1000L) "${v}ms" else String.format(Locale.ROOT, "%.1fs", v / 1000.0)
        }
    }
}
