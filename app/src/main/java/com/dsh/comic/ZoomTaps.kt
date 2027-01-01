package com.dsh.comic

/**
 * R87：双击缩放倍率档位（参考 tachiyomiJ2K / Mihon 的双击缩放档位设置）。
 *
 * 纯逻辑：档位用百分数持久化（150/200/250/300），非法值一律回落到默认 250（2.5×，与旧版一致）。
 */
object ZoomTaps {
    val STEPS: List<Int> = listOf(150, 200, 250, 300)
    const val DEFAULT_PCT = 250

    fun normalizePct(pct: Int): Int = if (pct in STEPS) pct else DEFAULT_PCT

    fun factor(pct: Int): Float = normalizePct(pct) / 100f

    fun label(pct: Int): String {
        val n = normalizePct(pct)
        return "${n / 100}.${(n % 100) / 10}×"
    }
}
