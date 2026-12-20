package com.dsh.comic

import kotlin.math.roundToInt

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

    /** 系统亮度读取失败时的兜底起点（半亮）。 */
    const val FALLBACK_BRIGHTNESS = 0.5f

    /** 系统亮度满档（`Settings.System.SCREEN_BRIGHTNESS` 取值 0..255）。 */
    const val SYSTEM_MAX = 255

    /** 是否为跟随系统态（任何负值都按未覆盖处理，防御旧版本残留）。 */
    fun followSystem(override: Int): Boolean = override < 0

    /**
     * 持久化百分比 → 窗口亮度浮点；越界钳到 [0.02f, 1f]。
     * 下限不取 0：系统亮度 0 等于黑屏，边缘滑动到极暗时保留一点可见度。
     */
    fun floatFromPct(pct: Int): Float = (pct / 100f).coerceIn(0.02f, 1f)

    /**
     * 系统当前亮度（0..[SYSTEM_MAX]）归一化到 0..100 百分比；越界钳位。
     * 读不到系统值时调用方传 `null`，不要在这里塞原始档。
     */
    fun pctFromSystemBrightness(raw: Int, max: Int = SYSTEM_MAX): Int {
        if (max <= 0) return 50
        val clamped = raw.coerceIn(0, max)
        return (clamped.toDouble() / max * 100).roundToInt().coerceIn(0, 100)
    }

    /**
     * 首次边缘拖动的起点亮度：窗口已带有效亮度（≥0）优先用它；否则用系统当前亮度
     * 换算；系统亮度也读不到（`systemPct == null`）时回退 [FALLBACK_BRIGHTNESS]。
     */
    fun initialBrightness(windowValue: Float, systemPct: Int?): Float = when {
        windowValue >= 0f -> windowValue
        systemPct != null -> floatFromPct(systemPct)
        else -> FALLBACK_BRIGHTNESS
    }
}
