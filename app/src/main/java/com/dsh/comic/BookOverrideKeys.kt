package com.dsh.comic

/**
 * 「本书单独设置」（`bk_<book>_*`）的播种与重置短名表单一事实源（R98）。
 *
 * 对照 `mihonapp/mihon`「开启单作品覆盖时把当前生效设置快照到作品级」的行为口径：
 * 走 `getBoolSetting` / `getIntSetting` 的阅读设置都支持书级覆盖，开启覆盖时由
 * `Prefs.seedBookSettings` 快照全局值。此前「页间贴合」(`seamless`) 与「适宽不裁」
 * (`fitnocrop`) 支持书级读写、书级重置清单也会清它们，却漏在播种表外——开启本书覆盖后，
 * 这两项没有快照下来，仍随之后的全局改动漂移。
 *
 * 纯 Kotlin 无 Android 依赖；少量符号默认值由 `Prefs` 注入，避免纯逻辑层引用 View 枚举。
 */
object BookOverrideKeys {

    data class SymbolicDefaults(
        val fitOrdinal: Int,
        val superResLevel: Int,
        val gpuMinGainTenths: Int,
        val sharpenPct: Int,
        val tapZone: Int,
    )

    data class SeedEntry(
        val name: String,
        val globalKey: String,
        val defaultValue: Int,
        val isBool: Boolean,
    )

    /**
     * 参与开启覆盖 / 首次进书基线播种的条目（顺序与旧播种表一致，新补的 `seamless`、
     * `fitnocrop` 紧跟 `cont`）。`bright` 故意不播种：亮度「跟随系统」是删键语义，
     * 若播种后再设回跟随系统会删 `bk_*_bright` 而回落到全局亮度；它只在重置时清理。
     */
    fun seedEntries(d: SymbolicDefaults): List<SeedEntry> = listOf(
        SeedEntry("fit", "fit_mode", d.fitOrdinal, false),
        SeedEntry("rtl", "rtl", 0, true),
        SeedEntry("cont", "continuous", 0, true),
        SeedEntry("seamless", "seamless_scroll", 1, true),
        SeedEntry("fitnocrop", "fit_width_no_crop", 1, true),
        SeedEntry("dual", "reader_dual_page", 0, true),
        // -1 哨兵：本书未显式设过 pageLayout 时仍回落到旧 dual 布尔，不把横向连续书变单页
        SeedEntry("pagelayout", "reader_page_layout", -1, false),
        SeedEntry("dirmode", "reader_dir_mode", 0, false),
        SeedEntry("slice", "reader_slice_count", 0, false),
        SeedEntry("crop", "reader_crop_borders", 0, true),
        SeedEntry("superres", "reader_super_res", d.superResLevel, false),
        SeedEntry("gpumingain", "reader_gpu_min_gain", d.gpuMinGainTenths, false),
        SeedEntry("sharpenpct", "reader_sharpen_pct", d.sharpenPct, false),
        SeedEntry("wide", "reader_wide_split", 1, true),
        SeedEntry("autozoomwide", "reader_auto_zoom_wide", 1, true),
        SeedEntry("zoomstartedge", "reader_zoom_start_edge", 1, true),
        SeedEntry("tapzone", "reader_tap_zone", d.tapZone, false),
        SeedEntry("dim", "reader_dim_level", 0, false),
        SeedEntry("eink", "reader_eink_refresh", 0, false),
        SeedEntry("gray", "reader_eink_gray", 0, true),
        SeedEntry("res", "resolution", 1, false),
        SeedEntry("dualcover", "reader_dual_cover_alone", 1, true),
        SeedEntry("dualswap", "reader_dual_swap", 0, true),
    )

    /**
     * 书级「恢复默认阅读设置」要清除的短名 = 全部播种短名 + 历史可单独写入的 `bright`。
     * 覆盖开关 `override_enabled` 与基线标记 `baseline` 由 `Prefs` 在调用处追加。
     */
    fun resetBookShortNames(): List<String> =
        seedEntries(SymbolicDefaults(0, 0, 0, 0, 0)).map { it.name } + "bright"
}
