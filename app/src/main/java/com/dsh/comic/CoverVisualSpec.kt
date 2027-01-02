package com.dsh.comic

import kotlin.math.roundToInt

/**
 * 书架/列表封面与小封面的纯几何视觉口径（R122 / v0.14.85「UI 画的好看点」）。
 *
 * 零 Android 依赖，便于纯 JVM 单测（`CoverVisualSpecTest`）：
 * - 普通网格封面高宽比：原写死 `4f / 3f`（1.333，偏正方形），常见漫画单行本封面约
 *   1.41–1.45（B5 / 文库本），旧比例 centerCrop 会多裁掉两侧画面；改为 [GRID_RATIO] = 1.4
 *   （7:5），更贴近漫画封面、两档列数下裁切量更小。
 * - 瀑布流占位比例：[WATERFALL_PLACEHOLDER_RATIO] 从 1.45 微调到 1.42，贴近 1.4 目标比，
 *   真图加载完成替换占位时高度跳动更小。
 * - 列宽公式：普通网格与瀑布流共用 [colWidthPx]，统一扣除 RecyclerView 左右内边距
 *   （`activity_library.xml` 的 10dp×2）与每项水平外边距（`item_comic.xml` 的 6dp×2），
 *   修正瀑布流原先漏减父容器左右 padding 导致算出的高度略偏高的问题。
 */
object CoverVisualSpec {

    /** 普通网格封面高 / 宽目标比（1.4，替代原 4:3≈1.333）。 */
    const val GRID_RATIO: Float = 1.4f

    /** 瀑布流未出图时的占位高宽比。 */
    const val WATERFALL_PLACEHOLDER_RATIO: Float = 1.42f

    /** 瀑布流真实封面高宽比夹紧区间（防长条漫海报把一行拉成整屏 / 横图压扁）。 */
    const val MIN_RATIO: Float = 0.8f
    const val MAX_RATIO: Float = 2.4f

    /** `activity_library.xml` 中 grid 的 `android:padding="10dp"`（左右合计 20dp）。 */
    const val GRID_PARENT_H_PAD_DP: Int = 20

    /** `item_comic.xml` 中卡片 `android:layout_margin="6dp"`（每列左右合计 12dp）。 */
    const val ITEM_H_MARGIN_DP: Int = 12

    /** 列宽下限（dp），极窄屏也保底。 */
    const val MIN_COL_W_DP: Int = 80

    /** 瀑布流列数：与 `LibraryActivity` 的 `StaggeredGridLayoutManager(2, VERTICAL)` 一致。 */
    const val WATERFALL_SPAN: Int = 2

    /** 搜索/聚合结果小封面宽度（dp）：保持原 54dp 宽度不挤占标题列。 */
    const val THUMB_W_DP: Int = 54

    /** 普通网格列宽（px）：扣除 RecyclerView 左右 padding 与每列 item 左右 margin，夹紧最小列宽。 */
    fun colWidthPx(parentW: Int, cols: Int, density: Float): Int {
        val d = if (density > 0f) density else 1f
        val safeCols = cols.coerceAtLeast(2)
        val minW = (MIN_COL_W_DP * d).toInt()
        val raw = (parentW - (GRID_PARENT_H_PAD_DP * d).toInt()) / safeCols - (ITEM_H_MARGIN_DP * d).toInt()
        return raw.coerceAtLeast(minW)
    }

    /** 封面高度（px）：网格按 [GRID_RATIO]，瀑布流按真图比例夹紧后计算（未出图用占位比）。 */
    fun coverHeightPx(colW: Int, waterfall: Boolean, bmpW: Int, bmpH: Int): Int {
        if (colW <= 0) return 0
        if (!waterfall) return (colW * GRID_RATIO).toInt()
        val ratio = if (bmpW > 0 && bmpH > 0) {
            bmpH.toFloat() / bmpW.toFloat()
        } else {
            WATERFALL_PLACEHOLDER_RATIO
        }
        return (colW * ratio.coerceIn(MIN_RATIO, MAX_RATIO)).toInt()
    }

    /** 列表小封面高度（dp）：与网格封面同一高宽比，宽度仍是 [THUMB_W_DP]（54×1.4≈76）。 */
    fun thumbHeightDp(widthDp: Int = THUMB_W_DP): Int =
        Math.round(widthDp * GRID_RATIO)

    /** R123 书源插件封面墙：单格宽上限（px，超出截断防极端大屏/异常测量值）。 */
    const val MAX_SLOT_W_PX: Int = 2000

    /** R123 书源插件封面墙：封面高度硬上限（px，兜底防溢出）。 */
    const val MAX_COVER_H_PX: Int = 4800

    /**
     * R123 书源插件三列封面墙：按格子实测宽度 [slotWidthPx] 与封面高宽比 [ratio] 换算高度（px）。
     *
     * - 宽度为 0 或负数返回 0（未测量到有效宽度时不撑高）；
     * - 非法比例（NaN / 无穷 / 非正数）回退 [GRID_RATIO]，有效比例夹紧在 [MIN_RATIO, MAX_RATIO]；
     * - 超宽截断到 [MAX_SLOT_W_PX]，最终高度夹在 `[1, MAX_COVER_H_PX]` 内。
     */
    fun heightForSlotWidth(slotWidthPx: Int, ratio: Float = GRID_RATIO): Int {
        if (slotWidthPx <= 0) return 0
        val safeRatio = when {
            ratio.isNaN() || ratio.isInfinite() || ratio <= 0f -> GRID_RATIO
            else -> ratio.coerceIn(MIN_RATIO, MAX_RATIO)
        }
        val w = slotWidthPx.coerceAtMost(MAX_SLOT_W_PX)
        return (w * safeRatio).roundToInt().coerceIn(1, MAX_COVER_H_PX)
    }
}
