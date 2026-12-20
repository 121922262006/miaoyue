package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test
import com.dsh.comic.ShelfBatch.Companion.BatchState

/**
 * [ShelfBatch] 批量选择纯状态转换契约测试（纯 JVM，不碰 Activity / Host / 控件）。
 *
 * 钉住：互切模式时另一套选中集必须清空；退出清空两套；同模式重复进入保留已选。
 * `ShelfBatch` 本体绑 Android 无法 JVM 实例化，这里测抽出的 [BatchState] 纯规则。
 */
class ShelfBatchTest {

    private fun emptyState() = BatchState(ShelfBatch.MODE_NONE, emptySet(), emptySet())

    @Test
    fun enterSource_fromNone_addsUrlAndClearsComics() {
        val next = emptyState().enterSource("src1")
        assertEquals(ShelfBatch.MODE_SOURCE, next.mode)
        assertEquals(setOf("src1"), next.sourceUrls)
        assertEquals(emptySet<String>(), next.comicKeys)
    }

    @Test
    fun enterSource_sameModeRepeat_keepsExistingSelection() {
        val start = emptyState()
            .enterSource("src1")
            .enterSource("src2")
        val next = start.enterSource("src3")
        assertEquals(ShelfBatch.MODE_SOURCE, next.mode)
        assertEquals(setOf("src1", "src2", "src3"), next.sourceUrls)
        assertEquals(emptySet<String>(), next.comicKeys)
    }

    @Test
    fun enterComic_afterSourceMode_clearsSourceSet() {
        val start = emptyState().enterSource("src1")
        val next = start.enterComic("book1")
        assertEquals(ShelfBatch.MODE_COMIC, next.mode)
        assertEquals(emptySet<String>(), next.sourceUrls)
        assertEquals(setOf("book1"), next.comicKeys)
    }

    @Test
    fun enterSource_afterComicMode_clearsComicSet() {
        val start = emptyState().enterComic("book1")
        val next = start.enterSource("src1")
        assertEquals(ShelfBatch.MODE_SOURCE, next.mode)
        assertEquals(setOf("src1"), next.sourceUrls)
        assertEquals(emptySet<String>(), next.comicKeys)
    }

    @Test
    fun exit_clearsBothSetsAndBackToNone() {
        val start = emptyState()
            .enterSource("src1")
            .enterComic("book1")
        val next = start.exit()
        assertEquals(ShelfBatch.MODE_NONE, next.mode)
        assertEquals(emptySet<String>(), next.sourceUrls)
        assertEquals(emptySet<String>(), next.comicKeys)
    }

    @Test
    fun enterComic_nullKey_keepsExistingComics() {
        val start = emptyState().enterComic("book1")
        val next = start.enterComic(null)
        assertEquals(ShelfBatch.MODE_COMIC, next.mode)
        assertEquals(setOf("book1"), next.comicKeys)
        assertEquals(emptySet<String>(), next.sourceUrls)
    }

    @Test
    fun enterSource_nullUrl_keepsExistingSources() {
        val start = emptyState().enterSource("src1")
        val next = start.enterSource(null)
        assertEquals(ShelfBatch.MODE_SOURCE, next.mode)
        assertEquals(setOf("src1"), next.sourceUrls)
        assertEquals(emptySet<String>(), next.comicKeys)
    }
}
