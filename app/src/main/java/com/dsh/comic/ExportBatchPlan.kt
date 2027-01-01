package com.dsh.comic

import java.util.Locale

/**
 * 批量导出落点规划（R94）。
 *
 * 参考开源项目 lanyeeee/copymanga-downloader（MIT）的导出设计（只借思路独立实现，不复制代码、不引依赖）：
 * - `ExportSkipMode`（`SkipExisting` / `None`）：批量重跑时可跳过目标目录已存在的导出项，
 *   跳过项也计入批次完成进度；用户主动单本/指定导出仍不跳过（本应用单本导出不走这里）。
 * - 目标路径按段清洗后再落盘。
 *
 * 在此基础上补齐书架批量导出的两个痛点：
 * 1. 批内同名或目录已有同名（含清洗后撞名、大小写差异）统一在扩展名前加 ` (2)`、` (3)` 序号：
 *    不覆盖旧导出，也避免 SAF `createFile` 失败或返回已有目录后被失败清理误删。
 * 2. `skipExisting` 只跳过「目录里预先就存在」的同名项；同一批里两本同名的书，
 *    第二本走加序号而不是被当成「已导出」误跳过。
 *
 * 纯 JVM：不碰 Android SDK，可直接单测。
 */
object ExportBatchPlan {

    data class Plan(
        /** 与输入 bases 等长；null 表示按 skipExisting 跳过，否则为可直接建文件/目录的名字（含 extSuffix）。 */
        val targets: List<String?>,
        val skippedCount: Int,
        val renamedCount: Int,
    )

    /** 默认目标名与目录现有项撞名的个数（大小写不敏感，用于决定要不要弹「跳过 / 加序号」确认框）。 */
    fun conflictCount(bases: List<String>, existingNames: Collection<String>): Int {
        val existing = existingNames.mapTo(HashSet()) { keyOf(it) }
        return bases.count { keyOf(it) in existing }
    }

    fun plan(
        bases: List<String>,
        existingNames: Collection<String> = emptyList(),
        skipExisting: Boolean = false,
        extSuffix: String = "",
        maxLength: Int = CbzExport.TITLE_SAFE_MAX + 4,
    ): Plan {
        val existingLower = existingNames.mapTo(HashSet()) { keyOf(it) }
        val taken = HashSet(existingLower)
        var skipped = 0
        var renamed = 0
        val targets = bases.map { raw ->
            val base = raw.trim().ifEmpty { "漫画" }
            val cleanBase = (if (extSuffix.isNotEmpty()) base.removeSuffix(extSuffix) else base)
                .trim().ifEmpty { "漫画" }
            if (skipExisting && keyOf(base) in existingLower) {
                skipped++
                null
            } else {
                val name = uniqueName(cleanBase, extSuffix, taken, maxLength)
                if (name != buildName(cleanBase, extSuffix, 1, maxLength)) renamed++
                name
            }
        }
        return Plan(targets, skipped, renamed)
    }

    private fun uniqueName(
        cleanBase: String,
        extSuffix: String,
        taken: MutableSet<String>,
        maxLength: Int,
    ): String {
        val first = buildName(cleanBase, extSuffix, 1, maxLength)
        if (keyOf(first) !in taken) {
            taken.add(keyOf(first))
            return first
        }
        var seq = 2
        while (true) {
            val candidate = buildName(cleanBase, extSuffix, seq, maxLength)
            if (keyOf(candidate) !in taken) {
                taken.add(keyOf(candidate))
                return candidate
            }
            seq++
        }
    }

    private fun buildName(cleanBase: String, extSuffix: String, seq: Int, maxLength: Int): String {
        val tag = if (seq <= 1) "" else " ($seq)"
        val stemMax = (maxLength - extSuffix.length - tag.length).coerceAtLeast(1)
        val stem = cleanBase.take(stemMax).trimEnd(' ', '.').ifEmpty { "漫" }
        return stem + tag + extSuffix
    }

    private fun keyOf(name: String): String = name.trim().lowercase(Locale.ROOT)
}
