package com.dsh.comic

import kotlin.math.round

/**
 * 阅读器页内菜单/书签弹窗与书架批量/导出弹窗的圆角选项卡视觉规格（R127 / v0.14.90「UI 画的好看点」延续）。
 *
 * 零 Android import：只产出文案、高亮/选中判定与图标语义键；具体 `R.drawable` 映射由两个 Activity 各自完成。
 * 复用 R126 `UiKit.optionCardView`（`bg_card_round` 16dp 圆角卡、48dp 行高、选中 `accent_soft` 浅底 + `accent_deep` 加粗 ✓）。
 */
object OptionDialogVisualSpec {

    /** 当前视口页书签行尾提示后缀。 */
    const val BOOKMARK_CURRENT_SUFFIX: String = "（当前页）"

    // ---- 图标语义键（纯字符串，不依赖 R.drawable） ----
    const val ICON_BOOKMARK_OFF = "bookmark_off"
    const val ICON_BOOKMARK_ON = "bookmark_on"
    const val ICON_SAVE = "save"
    const val ICON_PALETTE = "palette"
    const val ICON_JUMP = "jump"
    const val ICON_PAUSE = "pause"
    const val ICON_PLAY = "play"
    const val ICON_EYE = "eye"
    const val ICON_PAIRING = "pairing"
    const val ICON_DUPLICATE = "duplicate"
    const val ICON_TRANSLATE = "translate"
    const val ICON_EXPORT = "export"
    const val ICON_IMPORT = "import"
    const val ICON_DELETE = "delete"
    const val ICON_CLOUD = "cloud"
    const val ICON_PROOFREAD = "proofread"
    const val ICON_COLLECTION = "collection"
    const val ICON_LOCK = "lock"
    const val ICON_LOCK_OPEN = "lock_open"
    const val ICON_SCRAPE = "scrape"
    const val ICON_ARCHIVE = "archive"
    const val ICON_FOLDER = "folder"
    const val ICON_SHARE = "share"
    const val ICON_MORE = "more"

    /** 全部合法图标语义键集合（供测试核对无重复、无空串）。 */
    val ALL_ICON_KEYS: Set<String> = setOf(
        ICON_BOOKMARK_OFF, ICON_BOOKMARK_ON, ICON_SAVE, ICON_PALETTE, ICON_JUMP,
        ICON_PAUSE, ICON_PLAY, ICON_EYE, ICON_PAIRING, ICON_DUPLICATE, ICON_TRANSLATE,
        ICON_EXPORT, ICON_IMPORT, ICON_DELETE, ICON_CLOUD, ICON_PROOFREAD, ICON_COLLECTION,
        ICON_LOCK, ICON_LOCK_OPEN, ICON_SCRAPE, ICON_ARCHIVE, ICON_FOLDER, ICON_SHARE, ICON_MORE,
    )

    /** 该书签是否落在当前视口页（仅当页号与当前页均非负且相等时高亮）。 */
    fun isCurrentBookmark(page: Int, currentPage: Int): Boolean =
        page >= 0 && currentPage >= 0 && page == currentPage

    /**
     * 页级书签行文案：保持原「第 N 页」/「第 N 页 · 约 P%」格式，当前页书签追加 [BOOKMARK_CURRENT_SUFFIX]。
     * 非有限（NaN/±∞）或四舍五入后 ≤0 的比例不显示百分比。
     */
    fun bookmarkLabel(page: Int, fraction: Float, currentPage: Int): String {
        val pct = if (fraction.isFinite()) round(fraction * 100).toInt() else 0
        val base = if (pct > 0) "第 ${page + 1} 页 · 约 $pct%" else "第 ${page + 1} 页"
        return if (isCurrentBookmark(page, currentPage)) base + BOOKMARK_CURRENT_SUFFIX else base
    }

    /** 阅读页长按菜单文案 → 图标语义键。未知动作回退 [ICON_MORE]，保证图标与文案含义对应。 */
    fun longPressIconKey(label: String): String = when {
        label.startsWith("取消本页书签") -> ICON_BOOKMARK_OFF
        label.startsWith("加入页级书签") || label.startsWith("书签列表") -> ICON_BOOKMARK_ON
        label.startsWith("保存这一页") -> ICON_SAVE
        label.startsWith("AI 上色预览") -> ICON_PALETTE
        label.startsWith("跳到第") -> ICON_JUMP
        label.startsWith("关闭自动翻页") -> ICON_PAUSE
        label.startsWith("自动翻页") -> ICON_PLAY
        label.contains("原图") -> ICON_EYE
        label.startsWith("调整本章配页") -> ICON_PAIRING
        label.startsWith("检查重复页") -> ICON_DUPLICATE
        label.startsWith("翻译整本") -> ICON_TRANSLATE
        label.startsWith("导出本章译文") -> ICON_EXPORT
        label.startsWith("导入本章译文") -> ICON_IMPORT
        label.startsWith("清除本书译文") -> ICON_DELETE
        label.startsWith("切换云端配置") -> ICON_CLOUD
        label.startsWith("本页译文对照") -> ICON_PROOFREAD
        else -> ICON_MORE
    }

    /** 云端配置行文案：去掉原 `setItems` 手写「✓ / 全角空格」前缀列，改由选中色带表达。 */
    fun cloudProfileLabel(name: String, model: String): String = "$name  ·  $model"

    /** 云端配置是否当前激活项（activeIndex 为负时不标任何项）。 */
    fun cloudProfileSelected(index: Int, activeIndex: Int): Boolean =
        activeIndex >= 0 && index >= 0 && index == activeIndex

    /** 书架批量「更多」四项动作图标键；willHide 决定锁/解锁图标。 */
    fun batchMoreIconKey(which: Int, willHide: Boolean): String = when (which) {
        0 -> ICON_COLLECTION
        1 -> if (willHide) ICON_LOCK else ICON_LOCK_OPEN
        2 -> ICON_SCRAPE
        3 -> ICON_EXPORT
        else -> ICON_MORE
    }

    /** 批量导出格式图标键：0=CBZ、1=ZIP 用压缩包图标，2=原图文件夹用文件夹图标。 */
    fun exportFormatIconKey(which: Int): String = when (which) {
        0, 1 -> ICON_ARCHIVE
        2 -> ICON_FOLDER
        else -> ICON_MORE
    }

    /** 单本导出目标图标键：0=导出并分享、1=CBZ、2=ZIP、3=原图文件夹。 */
    fun exportTargetIconKey(which: Int): String = when (which) {
        0 -> ICON_SHARE
        1, 2 -> ICON_ARCHIVE
        3 -> ICON_FOLDER
        else -> ICON_MORE
    }
}
