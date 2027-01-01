package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportBatchPlanTest {

    @Test
    fun noConflictKeepsBaseNamesInOrder() {
        val p = ExportBatchPlan.plan(listOf("甲.cbz", "乙.cbz"), listOf("丙.cbz"), extSuffix = ".cbz")
        assertEquals(listOf("甲.cbz", "乙.cbz"), p.targets)
        assertEquals(0, p.skippedCount)
        assertEquals(0, p.renamedCount)
        assertEquals(0, ExportBatchPlan.conflictCount(listOf("甲.cbz", "乙.cbz"), listOf("丙.cbz")))
    }

    @Test
    fun batchInternalDuplicatesGetSequentialSuffixBeforeExtension() {
        val p = ExportBatchPlan.plan(
            listOf("同名.cbz", "同名.cbz", "同名.cbz"),
            emptyList(),
            skipExisting = false,
            extSuffix = ".cbz",
        )
        assertEquals(listOf("同名.cbz", "同名 (2).cbz", "同名 (3).cbz"), p.targets)
        assertEquals(0, p.skippedCount)
        assertEquals(2, p.renamedCount)
    }

    @Test
    fun existingConflictIsCaseInsensitiveAndRenamedWhenNotSkipping() {
        val p = ExportBatchPlan.plan(
            listOf("书名.cbz", "旧.cbz"),
            listOf("书名.CBZ"),
            skipExisting = false,
            extSuffix = ".cbz",
        )
        assertEquals(listOf("书名 (2).cbz", "旧.cbz"), p.targets)
        assertEquals(1, p.renamedCount)
        assertEquals(1, ExportBatchPlan.conflictCount(listOf("书名.cbz", "别的.cbz"), listOf("书名.CBZ")))
    }

    @Test
    fun skipExistingSkipsOnlyPreexistingNotBatchDuplicates() {
        val p = ExportBatchPlan.plan(
            listOf("已有.cbz", "新书.cbz", "新书.cbz"),
            listOf("已有.cbz"),
            skipExisting = true,
            extSuffix = ".cbz",
        )
        assertEquals(listOf<String?>(null, "新书.cbz", "新书 (2).cbz"), p.targets)
        assertEquals(1, p.skippedCount)
        assertEquals(1, p.renamedCount)
        assertEquals(3, p.targets.size)
    }

    @Test
    fun longBaseTruncatesToFitMaxLengthWithSuffixTag() {
        val longName = "长".repeat(60) + ".cbz"
        val p = ExportBatchPlan.plan(
            listOf(longName, longName),
            listOf(longName),
            skipExisting = false,
            extSuffix = ".cbz",
            maxLength = 64,
        )
        for (name in p.targets) {
            requireNotNull(name)
            assertTrue(name.length <= 64)
            assertTrue(name.endsWith(".cbz"))
        }
        assertTrue(p.targets[0]!!.endsWith(" (2).cbz"))
        assertTrue(p.targets[1]!!.endsWith(" (3).cbz"))
    }

    @Test
    fun folderNamesWithoutExtensionAndBlankFallback() {
        val p = ExportBatchPlan.plan(
            listOf("  ", "分卷", "分卷"),
            listOf("漫画"),
            skipExisting = false,
            extSuffix = "",
            maxLength = 60,
        )
        assertEquals(listOf("漫画 (2)", "分卷", "分卷 (2)"), p.targets)
        val allSkipped = ExportBatchPlan.plan(listOf("a"), listOf("a"), skipExisting = true, extSuffix = ".cbz")
        assertEquals(listOf(null), allSkipped.targets)
        assertEquals(1, allSkipped.skippedCount)
    }
}
