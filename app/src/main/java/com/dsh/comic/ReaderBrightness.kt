package com.dsh.comic

/**
 * 阅读器手动亮度覆盖的取值口径（纯逻辑，可单测）。
 *
 * 持久化口径：[FOLLOW_SYSTEM] = 跟随系统（不写有效亮度）；0..100 = 覆盖亮度百分比。
 * 窗口 `screenBrightness` 用 0.02f..1f 的浮点，由 [floatFromPct] 换算并钳位。
 * 覆盖只作用于本阅读器窗口，不改系统亮度（见 `ReaderActivity.onEdgeDrag` 的注释）。
 */
internal object ReaderBrightness {

    /** 跟随系统：覆盖值存这个号，读取时按「未覆盖」处理，不落有效亮度。 */
    const val FOLLOW_SYSTEM = -1

    /** 是否为跟随系统态（任何负值都按未覆盖处理，防御旧版本残留）。 */
    fun followSystem(override: Int): Boolean = override < 0

    /**
     * 持久化百分比 → 窗口亮度浮点；越界钳到 [0.02f, 1f]。
     * 下限不取 0：系统亮度 0 等于黑屏，边缘滑动到极暗时保留一点可见度。
     */
    fun floatFromPct(pct: Int): Float = (pct / 100f).coerceIn(0.02f, 1f)
}
