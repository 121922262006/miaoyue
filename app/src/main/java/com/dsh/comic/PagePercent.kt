package com.dsh.comic

/**
 * R91：阅读页码百分比（参考 Mihon / tachiyomiJ2K 的阅读百分比显示）。
 *
 * 纯逻辑：按 1-based 当前页 / 总页数算 0–100 的整数百分比（向下取整），
 * 并可选地把 ` · NN%` 装饰在页码文案后面。总页数 <= 0 时返回 0 / 原样返回。
 */
object PagePercent {
    fun of(current: Int, total: Int): Int {
        if (total <= 0) return 0
        val cur = current.coerceIn(1, total)
        return ((cur * 100L) / total).toInt().coerceIn(0, 100)
    }

    fun decorate(label: String, current: Int, total: Int, enabled: Boolean): String {
        if (!enabled || label.isBlank() || total <= 0) return label
        return "$label · ${of(current, total)}%"
    }
}
