package com.dsh.comic

/**
 * R101：备份顶层分节的「写出 / 应用」口径（纯 Kotlin，无 Android 依赖）。
 *
 * 背景（对照 Mihon 备份按分类导出、缺省分节在恢复端跳过的语义）：
 * 导出页可按 [Backup.Category] 勾选分类。未勾选某类时，顶层节必须**整节省略**而不是写空数组——
 * 否则恢复端会把显式空 `"sources":[]` 当成「用户备份时确实没有书源」，把本机书源清空。
 * 恢复端保持原有兼容口径：
 * - 键缺省（旧备份或导出时未勾选）→ 跳过，保留本机；
 * - 显式 `[]` → 清空（用户备份时确实没有书源）；
 * - 非空 → 至少解析出 1 个源才覆盖，全部脏数据时保守跳过。
 */
internal object BackupSections {

    /** 导出时是否写出 `sources` / `subs` 段（仅勾选「书源与订阅」）。 */
    fun writesSources(scope: Backup.ExportScope): Boolean =
        scope.includes(Backup.Category.SOURCES)

    /** 导出时是否写出 `comicIndex` / `novels` / `shelfMeta` 等书架段（仅勾选「书架元数据」）。 */
    fun writesShelf(scope: Backup.ExportScope): Boolean =
        scope.includes(Backup.Category.SHELF)

    /** 恢复端遇到 `sources` 段时的处置。 */
    enum class SourcesAction { SKIP_KEEP_LOCAL, CLEAR, APPLY }

    /**
     * 恢复端 `sources` 段处置判定（纯函数）：
     * - [hasSourcesKey] = false（缺省键）→ [SourcesAction.SKIP_KEEP_LOCAL]；
     * - 显式空数组（[arrayLen] <= 0）→ [SourcesAction.CLEAR]；
     * - 非空且 [parsedCount] > 0 → [SourcesAction.APPLY]；
     * - 非空但一个都没解析成功 → [SourcesAction.SKIP_KEEP_LOCAL]（保守，不误清本机源）。
     */
    fun sourcesAction(hasSourcesKey: Boolean, arrayLen: Int, parsedCount: Int): SourcesAction = when {
        !hasSourcesKey -> SourcesAction.SKIP_KEEP_LOCAL
        arrayLen <= 0 -> SourcesAction.CLEAR
        parsedCount > 0 -> SourcesAction.APPLY
        else -> SourcesAction.SKIP_KEEP_LOCAL
    }
}
