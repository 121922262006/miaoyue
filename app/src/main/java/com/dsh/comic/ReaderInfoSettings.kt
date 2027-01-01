package com.dsh.comic

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * R81 / C-12：阅读信息浮层配置模型与纯逻辑（不碰 Android 视图，可单测）。
 *
 * 漫画阅读器在沉浸态（工具栏收起）时可在屏幕一角常驻一小组阅读信息：
 * 时钟 / 电量 / 章节名 / 页码，四项独立开关；位置四角可选、字号 10–28sp、
 * 描边 0–4dp、预设颜色、边距可调。默认关闭，不影响既有「指示栏」页码。
 *
 * 本对象只负责取值钳制、文案格式化与行组装；绘制与可见性由 ReaderInfoOverlayView
 * 与 ReaderActivity 负责。
 */
data class ReaderInfoConfig(
    val enabled: Boolean = false,
    val clock: Boolean = true,
    val battery: Boolean = true,
    val chapter: Boolean = true,
    val page: Boolean = true,
    val fontSizeSp: Int = ReaderInfoSettings.DEFAULT_FONT_SP,
    val strokeDp: Int = ReaderInfoSettings.DEFAULT_STROKE_DP,
    val colorIndex: Int = ReaderInfoSettings.DEFAULT_COLOR_INDEX,
    val marginDp: Int = ReaderInfoSettings.DEFAULT_MARGIN_DP,
    val corner: Int = ReaderInfoSettings.DEFAULT_CORNER,
) {
    /** 任一显示项开启。 */
    fun hasAnyItem(): Boolean = clock || battery || chapter || page

    /** 浮层实际要显示（总开关开 + 至少一项开）。 */
    fun active(): Boolean = enabled && hasAnyItem()

    /** 颜色值（ARGB）。 */
    fun colorArgb(): Int = ReaderInfoSettings.colorOf(colorIndex)

    /** 把越界值钳回合法范围（坏备份 / 旧版本残留不崩）。 */
    fun normalized(): ReaderInfoConfig = copy(
        fontSizeSp = ReaderInfoSettings.normalizeFontSp(fontSizeSp),
        strokeDp = ReaderInfoSettings.normalizeStrokeDp(strokeDp),
        colorIndex = ReaderInfoSettings.normalizeColorIndex(colorIndex),
        marginDp = ReaderInfoSettings.normalizeMarginDp(marginDp),
        corner = ReaderInfoSettings.normalizeCorner(corner),
    )
}

object ReaderInfoSettings {
    const val FONT_MIN_SP = 10
    const val FONT_MAX_SP = 28
    const val STROKE_MIN_DP = 0
    const val STROKE_MAX_DP = 4
    const val MARGIN_MIN_DP = 0
    const val MARGIN_MAX_DP = 48
    const val DEFAULT_FONT_SP = 14
    const val DEFAULT_STROKE_DP = 1
    const val DEFAULT_COLOR_INDEX = 0
    const val DEFAULT_MARGIN_DP = 12
    const val DEFAULT_CORNER = 1

    /** 字号可选档（sp）。 */
    val FONT_CHOICES = intArrayOf(10, 12, 14, 16, 18, 20, 24, 28)

    /** 描边可选档（dp，0 = 无描边）。 */
    val STROKE_CHOICES = intArrayOf(0, 1, 2, 3, 4)

    /** 边距可选档（dp）。 */
    val MARGIN_CHOICES = intArrayOf(4, 8, 12, 16, 24, 32)

    /** 预设文字颜色（ARGB）：白 / 黑 / 琥珀 / 薄荷 / 珊瑚。 */
    val COLOR_VALUES = intArrayOf(
        0xFFFFFFFF.toInt(),
        0xFF000000.toInt(),
        0xFFFFD54F.toInt(),
        0xFF80CBC4.toInt(),
        0xFFFFAB91.toInt(),
    )
    val COLOR_NAMES = arrayOf("白色", "黑色", "琥珀", "薄荷", "珊瑚")

    /** 四角位置：0 左上 / 1 右上 / 2 左下 / 3 右下。 */
    val CORNER_NAMES = arrayOf("左上", "右上", "左下", "右下")

    fun normalizeFontSp(v: Int): Int = v.coerceIn(FONT_MIN_SP, FONT_MAX_SP)

    fun normalizeStrokeDp(v: Int): Int = v.coerceIn(STROKE_MIN_DP, STROKE_MAX_DP)

    fun normalizeMarginDp(v: Int): Int = v.coerceIn(MARGIN_MIN_DP, MARGIN_MAX_DP)

    fun normalizeColorIndex(v: Int): Int = v.coerceIn(0, COLOR_VALUES.size - 1)

    fun normalizeCorner(v: Int): Int = v.coerceIn(0, CORNER_NAMES.size - 1)

    fun colorOf(index: Int): Int = COLOR_VALUES[normalizeColorIndex(index)]

    /**
     * 描边颜色：浅色字配深色描边、深色字配浅色描边 —— 无论漫画页是白底还是黑底都能读清。
     */
    fun outlineColor(textColor: Int): Int {
        val r = (textColor shr 16) and 0xFF
        val g = (textColor shr 8) and 0xFF
        val b = textColor and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        return if (luma >= 140) 0xCC000000.toInt() else 0xCCFFFFFF.toInt()
    }

    /** 字号档下标（不在档内时找最接近的档）。 */
    fun fontChoiceIndex(sp: Int): Int {
        val v = normalizeFontSp(sp)
        var best = 0
        var bestDiff = Int.MAX_VALUE
        for (i in FONT_CHOICES.indices) {
            val d = kotlin.math.abs(FONT_CHOICES[i] - v)
            if (d < bestDiff) {
                bestDiff = d
                best = i
            }
        }
        return best
    }

    fun strokeChoiceIndex(dp: Int): Int = STROKE_CHOICES.indexOf(normalizeStrokeDp(dp)).let { if (it >= 0) it else 1 }

    fun marginChoiceIndex(dp: Int): Int {
        val v = normalizeMarginDp(dp)
        var best = 0
        var bestDiff = Int.MAX_VALUE
        for (i in MARGIN_CHOICES.indices) {
            val d = kotlin.math.abs(MARGIN_CHOICES[i] - v)
            if (d < bestDiff) {
                bestDiff = d
                best = i
            }
        }
        return best
    }

    fun fontLabel(sp: Int): String = "${normalizeFontSp(sp)}sp"

    fun strokeLabel(dp: Int): String = normalizeStrokeDp(dp).let { if (it == 0) "无" else "${it}dp" }

    fun marginLabel(dp: Int): String = "${normalizeMarginDp(dp)}dp"

    fun cornerLabel(corner: Int): String = CORNER_NAMES[normalizeCorner(corner)]

    fun colorLabel(index: Int): String = COLOR_NAMES[normalizeColorIndex(index)]

    /** 时:分（24 小时制，两位补零）。非法输入钳到当天范围内。 */
    fun clockText(hour: Int, minute: Int): String {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        return String.format(Locale.US, "%02d:%02d", h, m)
    }

    fun clockText(nowMillis: Long, tz: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(tz)
        cal.timeInMillis = nowMillis
        return clockText(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }

    /** 电量百分比文案；未知（<0）返回空串由 [lines] 跳过。 */
    fun batteryText(percent: Int): String = if (percent < 0) "" else "${percent.coerceIn(0, 100)}%"

    /** 章节名清洗：压空白、去首尾；过长截断加省略号。空标题返回空串。 */
    fun chapterText(title: String?, maxChars: Int = 18): String {
        val t = title?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        if (t.isEmpty()) return ""
        if (maxChars <= 0) return ""
        if (t.length <= maxChars) return t
        if (maxChars == 1) return "…"
        return t.take(maxChars - 1).trimEnd() + "…"
    }

    /** 章节行：多章时前缀「第 N 话」，再接清洗后的标题。单章无标题时返回空串。 */
    fun chapterLine(chapterIndex: Int, chapterTotal: Int, title: String?, maxChars: Int = 18): String {
        val clean = chapterText(title, maxChars)
        val hasNo = chapterTotal > 1 && chapterIndex >= 0
        if (!hasNo) return clean
        val prefix = "第 ${chapterIndex + 1} 话"
        return if (clean.isEmpty()) prefix else "$prefix · $clean"
    }

    /** 页码行：原样 trim。 */
    fun pageLine(label: String?): String = label?.trim().orEmpty()

    /**
     * 组装最终显示的行（时钟 → 电量 → 章节 → 页码）。关闭的项与空文案都跳过；
     * 总开关关或四项全关返回空列表（调用方据此隐藏浮层）。
     */
    fun lines(
        cfg: ReaderInfoConfig,
        clock: String,
        battery: String,
        chapter: String,
        page: String,
    ): List<String> {
        val c = cfg.normalized()
        if (!c.active()) return emptyList()
        val out = ArrayList<String>(4)
        if (c.clock && clock.isNotBlank()) out.add(clock.trim())
        if (c.battery && battery.isNotBlank()) out.add(battery.trim())
        if (c.chapter && chapter.isNotBlank()) out.add(chapter.trim())
        if (c.page && page.isNotBlank()) out.add(page.trim())
        return out
    }
}
