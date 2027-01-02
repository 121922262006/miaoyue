package com.dsh.comic

/**
 * 阅读器「调整本章配页」弹窗纯视觉与边界输入规格（R134 / v0.14.97）。
 *
 * 零 Android 依赖，供纯 JVM 单测 [PairingVisualSpecTest] 直接验证：
 * - 输入页码为 1-based 页号，闭区间 [first, last]（来自 `DualPair.restartInputRange`，下界可非 1）；
 * - 已保存列表为 0-based 起点页号，与 `Prefs.pairingRestartsForChapter` / `DualPair` 口径一致（非负、去重、升序）；
 * - 步进先解析当前输入并钳到区间（防加减溢出），非法/溢出回退 fallback 再钳制，最后加 delta 再钳制。
 */
object PairingVisualSpec {

    const val CARD_GAP_DP: Int = 14
    const val FIELD_CARD_RADIUS_DP: Int = 14
    const val PILL_RADIUS_DP: Int = 100
    const val STEP_BUTTON_MIN_DP: Int = 40
    const val STEP_BUTTON_RADIUS_DP: Int = 12
    const val INPUT_SP: Float = 22f

    /** 已保存边界行模型：page0 用于写回 Prefs 删除，displayPage 为 1-based 展示页码。 */
    data class PairingRow(val page0: Int, val displayPage: Int)

    /** 解析 1-based 输入页码：trim + toLongOrNull 防溢出 + [first, last] 闭区间校验；非法返回 null。 */
    fun parseInRange(raw: String, first: Int, last: Int): Int? {
        if (first > last) return null
        val n = raw.trim().toLongOrNull() ?: return null
        if (n < first.toLong() || n > last.toLong()) return null
        return n.toInt()
    }

    /**
     * `−`/`+` 步进：当前输入先解析（Long 防溢出）并钳到 [first, last]，非法/溢出用 fallback（同样钳制）兜底；
     * 加 delta（转 Long 防 Int 溢出）后再钳到 [first, last]。
     */
    fun step(currentRaw: String, delta: Int, first: Int, last: Int, fallback: Int): Int {
        if (first > last) return fallback
        val lo = first.toLong()
        val hi = last.toLong()
        val base = currentRaw.trim().toLongOrNull()?.coerceIn(lo, hi) ?: fallback.toLong().coerceIn(lo, hi)
        return (base + delta.toLong()).coerceIn(lo, hi).toInt()
    }

    /** 输入框默认起点：0-based 当前页 [currentIndex0] 转 1-based 后钳到 [first, last]。 */
    fun defaultStart(currentIndex0: Int, first: Int, last: Int): Int {
        if (first > last) return first
        return (currentIndex0.toLong() + 1L).coerceIn(first.toLong(), last.toLong()).toInt()
    }

    /**
     * 已保存 0-based 起点转展示行：过滤负数、按可选 1-based 合法区间 [range] 过滤、去重并升序排列，
     * 与 Prefs 落盘规范化（distinct().sorted()）口径对齐。
     */
    fun toRows(saved: List<Int>, range: IntRange? = null): List<PairingRow> {
        return saved.asSequence()
            .filter { it >= 0 }
            .filter { range == null || (it.toLong() + 1L) in (range.first.toLong()..range.last.toLong()) }
            .distinct()
            .sorted()
            .map { PairingRow(it, (it.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
            .toList()
    }

    /** 「恢复本章默认」仅在存在已保存边界时可点。 */
    fun canRestore(savedCount: Int): Boolean = savedCount > 0
}
