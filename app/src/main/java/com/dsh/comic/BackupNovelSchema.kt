package com.dsh.comic

/**
 * R103：备份里 `novels` 嵌套 schema 版本校验（纯 Kotlin，无 Android 依赖）。
 *
 * 背景（对照 mihonapp/mihon 备份 schema 的版本守卫语义，只借口径不复制代码）：
 * 导出时 `novels` 数组伴随顶层 `novelSchema` 字段写出（[Backup.NOVEL_SCHEMA]）；
 * 但恢复端此前只校验顶层 `schemaVersion`，从不读 `novelSchema`。未来若小说条目
 * 结构升级而旧版 App 拿到新备份，旧解析器会按旧字段口径静默忽略不认识的字段，
 * 把半截数据写进小说索引。本轮在恢复端补上版本守卫：
 * - 无 `novels` 字段（旧备份 / 导出未勾选书架）→ 跳过，不动本机小说；
 * - `novelSchema` 缺省（旧备份）或落在 `0..CURRENT` → 正常应用；
 * - `novelSchema` 高于当前支持的版本 → 整段跳过并保留本机小说，不按旧口径误读。
 */
internal object BackupNovelSchema {

    /** 当前支持的 `novels` 结构版本（与 [Backup.NOVEL_SCHEMA] 同源）。 */
    const val CURRENT = 1

    /** 恢复端遇到 `novels` 段时的处置。 */
    enum class Action { SKIP_ABSENT, APPLY, SKIP_TOO_NEW }

    /** `novels` 段处置判定（纯函数）。 */
    fun action(hasNovels: Boolean, novelSchemaVersion: Int): Action = when {
        !hasNovels -> Action.SKIP_ABSENT
        novelSchemaVersion > CURRENT -> Action.SKIP_TOO_NEW
        else -> Action.APPLY
    }

    /** 版本是否可被当前解析器读取：缺省 0 与负数按旧格式处理，高于 [CURRENT] 拒绝。 */
    fun compatible(novelSchemaVersion: Int): Boolean = novelSchemaVersion <= CURRENT

    /** 跳过 `novels` 段时给用户的说明（无跳过时调用方不写入）。 */
    fun tooNewNote(novelSchemaVersion: Int): String =
        "小说数据格式过新（novelSchema $novelSchemaVersion），已跳过，本机小说未改动"
}
