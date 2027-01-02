package com.dsh.comic

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 阅读器「阅读调节」浮层纯视觉与档位映射规格（R136 / v0.14.99）。
 *
 * 零 Android 依赖，供纯 JVM 单测 [ReaderTuneVisualSpecTest] 直接验证：
 * - 滑杆值标签安全取值（空列表兜底空串、越界钳制）与两端刻度端点对；
 * - 锐化强度档位标签（默认档带「（默认）」后缀）与百分比 ↔ 档位索引映射钳制；
 * - 屏幕亮度胶囊文案、「恢复跟随系统」按钮状态模型、精简状态行与复位目标档位。
 */
object ReaderTuneVisualSpec {

    const val CARD_GAP_DP: Int = 12
    const val PILL_RADIUS_DP: Int = 100
    const val DISABLED_ALPHA: Float = 0.45f
    const val ENABLED_ALPHA: Float = 1f
    const val DEFAULT_FALLBACK_BRIGHTNESS: Float = 0.5f

    const val RESET_BUTTON_TEXT: String = "恢复跟随系统"
    const val FOLLOWING_BUTTON_TEXT: String = "已跟随系统"

    data class ResetButtonModel(val text: String, val enabled: Boolean, val alpha: Float)

    /** 安全标签取值：空列表返回 ""，index 越界钳制到首/末元素。 */
    fun labelAt(labels: List<String>, index: Int): String {
        if (labels.isEmpty()) return ""
        return labels[index.coerceIn(0, labels.lastIndex)]
    }

    /** 两端刻度对：空列表返回 "" to ""，单元素首尾相同，多元素取 first / last。 */
    fun endLabels(labels: List<String>): Pair<String, String> {
        if (labels.isEmpty()) return "" to ""
        return labels.first() to labels.last()
    }

    /** 锐化滑杆最大下标（max=100、step=5 时为 20，共 21 档）；非法参数返回 0。 */
    fun sharpenMaxIndex(maxPct: Int, stepPct: Int): Int {
        if (maxPct <= 0 || stepPct <= 0) return 0
        return maxPct / stepPct
    }

    /** 锐化档位百分比标签：默认档标为「$pct%（默认）」，其余为「$pct%」。 */
    fun sharpenLabels(maxPct: Int, stepPct: Int, defaultPct: Int): List<String> {
        if (stepPct <= 0 || maxPct < 0) return emptyList()
        val maxIndex = sharpenMaxIndex(maxPct, stepPct)
        return List(maxIndex + 1) { i ->
            val pct = i * stepPct
            if (pct == defaultPct) "$pct%（默认）" else "$pct%"
        }
    }

    /** 百分比 → 锐化档位下标（沿用整数除法口径并钳制到 0..maxIndex）。 */
    fun sharpenIndexForPct(pct: Int, maxPct: Int, stepPct: Int): Int {
        if (stepPct <= 0) return 0
        return (pct / stepPct).coerceIn(0, sharpenMaxIndex(maxPct, stepPct))
    }

    /** 档位下标 → 锐化百分比（钳制后乘步进）。 */
    fun sharpenPctForIndex(index: Int, maxPct: Int, stepPct: Int): Int {
        if (stepPct <= 0) return 0
        return index.coerceIn(0, sharpenMaxIndex(maxPct, stepPct)) * stepPct
    }

    /** 亮度胶囊文案：按档位取百分比加「%」；空表兜底 "0%"。 */
    fun brightnessPillText(level: Int, sliderPcts: List<Int>): String {
        if (sliderPcts.isEmpty()) return "0%"
        val pct = sliderPcts[level.coerceIn(0, sliderPcts.lastIndex)]
        return "$pct%"
    }

    /** 「恢复跟随系统」胶囊状态：手动覆盖中可点，跟随系统时禁用并淡化到 0.45。 */
    fun resetButtonModel(brightnessOverride: Float): ResetButtonModel =
        if (brightnessOverride >= 0f) {
            ResetButtonModel(RESET_BUTTON_TEXT, true, ENABLED_ALPHA)
        } else {
            ResetButtonModel(FOLLOWING_BUTTON_TEXT, false, DISABLED_ALPHA)
        }

    /** 亮度控制条左侧精简状态文案（不含「点此」引导，避免与右侧按钮重复）。 */
    fun brightnessStatusText(brightnessOverride: Float, overridePct: Int): String =
        if (brightnessOverride >= 0f) "手动覆盖 ${overridePct.coerceIn(0, 100)}%" else "当前跟随系统亮度"

    /**
     * 恢复跟随系统后的滑杆复位档位：
     * 目标亮度有效（有限且 ≥0）优先用目标亮度，否则用回退亮度（再无效兜底 0.5f）；
     * 取距离换算百分比最近的滑杆档（平局取较前档），空表返回 0。
     */
    fun resetSliderLevel(
        targetBrightness: Float,
        sliderPcts: List<Int>,
        fallbackBrightness: Float,
    ): Int {
        if (sliderPcts.isEmpty()) return 0
        val value = when {
            targetBrightness.isValidBrightness() -> targetBrightness
            fallbackBrightness.isValidBrightness() -> fallbackBrightness
            else -> DEFAULT_FALLBACK_BRIGHTNESS
        }
        val targetPct = (value * 100f).roundToInt().coerceIn(0, 100)
        var best = 0
        var bestDist = abs(sliderPcts[0] - targetPct)
        for (i in 1 until sliderPcts.size) {
            val d = abs(sliderPcts[i] - targetPct)
            if (d < bestDist) {
                best = i
                bestDist = d
            }
        }
        return best
    }

    private fun Float.isValidBrightness(): Boolean = !isNaN() && !isInfinite() && this >= 0f
}
