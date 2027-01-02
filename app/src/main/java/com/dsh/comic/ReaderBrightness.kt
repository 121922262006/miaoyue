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
    fun floatFromPct(pct: Int): Float = (pct / 100f).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)

    /**
     * 系统当前亮度（0..[SYSTEM_MAX]）归一化到 0..100 百分比；越界钳位。
     * 读不到系统值时调用方传 `null`，不要在这里塞原始档。
     */
    fun pctFromSystemBrightness(raw: Int, max: Int = SYSTEM_MAX): Int {
        if (max <= 0) return 50
        val clamped = raw.coerceIn(0, max)
        return (clamped.toDouble() / max * 100).roundToInt().coerceIn(0, 100)
    }


    /** 窗口亮度有效下限（0% 等于黑屏）。 */
    const val MIN_BRIGHTNESS = 0.02f

    /** 窗口亮度有效上限。 */
    const val MAX_BRIGHTNESS = 1f

    /** 边缘滑动增益：向上滑约 83% 屏高即可从最暗拉到最亮。 */
    const val EDGE_GAIN = 1.2f

    /** 亮度浮层提示在停止滑动后自动隐藏的延迟。 */
    const val INDICATOR_AUTO_HIDE_MS: Long = 900L

    /** 「阅读调节」里屏幕亮度滑杆的档位百分比（5%..100%，步进 5%）。 */
    val SLIDER_PCTS: IntArray = intArrayOf(5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95, 100)

    /** 增量边缘滑动后的亮度：向上滑（dyUpNorm > 0）变亮，向下变暗，钳在有效亮度区间。 */
    fun step(current: Float, dyUpNorm: Float, gain: Float = EDGE_GAIN): Float =
        (current + dyUpNorm * gain).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)

    /** 窗口亮度浮点 → 0..100 百分比（四舍五入并钳位）。 */
    fun percentOf(value: Float): Int = (value * 100f).roundToInt().coerceIn(0, 100)

    /** 边缘滑动时的顶部浮层文案。 */
    fun indicatorText(value: Float): String = "屏幕亮度 ${percentOf(value)}%"

    /** 「阅读调节」亮度行下方状态/复位文案（[overrideValue] < 0 表示跟随系统）。 */
    fun tuneStatusText(overrideValue: Float): String =
        if (overrideValue >= 0f) "当前手动覆盖 ${percentOf(overrideValue)}%，点此恢复跟随系统"
        else "当前跟随系统亮度（拖动上方滑杆可手动设定）"

    /** 距离 [value] 最近的滑杆档位下标；越界值自动取最近端档。 */
    fun sliderLevelFor(value: Float): Int {
        val pct = percentOf(value)
        var best = 0
        var bestDist = kotlin.math.abs(SLIDER_PCTS[0] - pct)
        for (i in 1 until SLIDER_PCTS.size) {
            val d = kotlin.math.abs(SLIDER_PCTS[i] - pct)
            if (d < bestDist) { best = i; bestDist = d }
        }
        return best
    }

    fun sliderPctForLevel(level: Int): Int = SLIDER_PCTS[level.coerceIn(0, SLIDER_PCTS.size - 1)]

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
