package com.dsh.comic

/**
 * 「在线书更新」一层式圆角卡片设置面板纯规格（R135 / v0.14.98）。
 *
 * 零 Android import，供纯 JVM 单测 [OnlineUpdatePanelSpecTest] 直接验证：
 * - 4 枚间隔胶囊（6/12/24/48 小时）标签与选中态、非标历史小时数的兜底索引与右侧当前值文案；
 * - 定期检查开关与智能调度开关行模型（标题、勾选态、副标题文案）与关闭时设置区淡化/禁用交互参数；
 * - 正在盯名单预览截断、剩余条数文案、空态提示、上次结果与手动追更提示行及原 toast 文案契约。
 */
object OnlineUpdatePanelSpec {

    val PRESET_INTERVALS: List<Int> = listOf(6, 12, 24, 48)

    const val CARD_GAP_DP: Int = 10
    const val CARD_PADDING_DP: Int = 14
    const val CHIP_RADIUS_DP: Int = 100
    const val PILL_RADIUS_DP: Int = 999
    const val MAX_ROSTER_SHOW: Int = 6
    const val DISABLED_ALPHA: Float = 0.5f
    const val ENABLED_ALPHA: Float = 1f
    const val UNNAMED_TITLE: String = "未命名"

    const val EMPTY_ROSTER_HINT: String = "名单还是空的：去「在线漫画」里下载或打开任意一章就会自动登记。"
    const val FOLLOW_NOTE: String = "提示：手动「追更」的书由另一个名单单独管（设置里那行「追更」），互不干扰。"

    data class IntervalChip(val hours: Int, val label: String, val selected: Boolean)

    data class ToggleRowModel(val title: String, val checked: Boolean, val subtitle: String)

    data class RosterRow(val title: String, val tag: String?)

    data class RosterPreview(
        val rows: List<RosterRow>,
        val totalCount: Int,
        val isEmpty: Boolean,
        val remainingCount: Int,
        val remainingText: String?,
        val emptyHint: String?,
        val headerCountText: String,
    )

    fun intervalLabel(hours: Int): String = "${hours.coerceAtLeast(0)} 小时"

    /** 原弹窗 fallback 索引口径：`indexOf` 找不到（非标历史小时数）时 `coerceAtLeast(0)` 落到 0 号索引。 */
    fun intervalSelectedIndex(currentHours: Int): Int =
        PRESET_INTERVALS.indexOf(currentHours).coerceAtLeast(0)

    /** 右侧当前值文案：如实显示当前小时数（非标值如 18 也如实显示「每 18 小时」，不被兜底索引误导）。 */
    fun intervalCurrentText(currentHours: Int): String = "每 ${currentHours.coerceAtLeast(1)} 小时"

    /** 4 枚胶囊模型：仅精确匹配 currentHours 的高亮，避免非标小时数误把「6 小时」画成当前值。 */
    fun intervalChips(currentHours: Int): List<IntervalChip> =
        PRESET_INTERVALS.map { h -> IntervalChip(h, intervalLabel(h), selected = h == currentHours) }

    fun settingsAlpha(enabled: Boolean): Float = if (enabled) ENABLED_ALPHA else DISABLED_ALPHA

    fun settingsInteractive(enabled: Boolean): Boolean = enabled

    fun regularSubtitle(enabled: Boolean): String =
        if (enabled) "已开启 · 自动比对章节数，有新章通知" else "已关闭 · 开启后定期检查（开启下方间隔与智能调度后可调）"

    fun regularToggle(enabled: Boolean): ToggleRowModel =
        ToggleRowModel("在线书更新检查", enabled, regularSubtitle(enabled))

    fun smartSubtitle(smartOn: Boolean): String =
        if (smartOn) "已学会更新节奏，未到期不请求源站，更省流稳定" else "每轮按时检查，不跳过间隔"

    fun smartToggle(smartOn: Boolean): ToggleRowModel =
        ToggleRowModel("智能调度", smartOn, smartSubtitle(smartOn))

    /** 与 LibraryA11y.displayTitle 同口径的纯文本清洗（本文件零 Android import）。 */
    fun cleanTitle(raw: String): String = raw.trim().ifBlank { UNNAMED_TITLE }

    fun cleanTag(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 名单预览：最多取 [maxShow] 行（`maxShow` 负数兜底 0；[totalCount] 兜底非负），
     * 返回截断行、剩余条数与「…等 N 部」文案、空态提示及卡头「共 N 部」计数。
     */
    fun previewRoster(
        pairs: List<Pair<String, String?>>,
        totalCount: Int,
        maxShow: Int = MAX_ROSTER_SHOW,
    ): RosterPreview {
        val safeTotal = totalCount.coerceAtLeast(0)
        val safeMax = maxShow.coerceAtLeast(0)
        val rows = pairs.take(minOf(safeTotal, safeMax)).map { (title, tag) ->
            RosterRow(cleanTitle(title), cleanTag(tag))
        }
        val isEmpty = rows.isEmpty()
        val remaining = if (isEmpty) 0 else (safeTotal - rows.size).coerceAtLeast(0)
        return RosterPreview(
            rows = rows,
            totalCount = safeTotal,
            isEmpty = isEmpty,
            remainingCount = remaining,
            remainingText = if (remaining > 0) "…等 $remaining 部" else null,
            emptyHint = if (isEmpty) EMPTY_ROSTER_HINT else null,
            headerCountText = "共 $safeTotal 部",
        )
    }

    fun lastSummaryLine(last: String): String? =
        last.trim().takeIf { it.isNotEmpty() }?.let { "上次：$it" }

    fun followNoteLine(hasFollow: Boolean): String? = if (hasFollow) FOLLOW_NOTE else null

    fun intervalToast(hours: Int): String = "已改为每 ${hours.coerceAtLeast(1)} 小时检查"

    fun regularToast(on: Boolean): String = if (on) "已开启在线书更新检查" else "已关闭在线书更新检查"

    fun smartToast(on: Boolean): String =
        if (on) "已开启智能调度：没到预测更新时间就不查" else "已关闭智能调度：每轮按时检查"
}
