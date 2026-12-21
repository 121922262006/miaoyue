package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SourceEngine.titleOf] 的标题拼接口径（纯字符串逻辑，不联网、不碰 Android 上下文）。
 */
class SourceEngineTest {

    @Test
    fun titleOfCombinesBookAndChapter() {
        assertEquals("书A · 第1话", SourceEngine.titleOf("书A", "第1话"))
    }

    @Test
    fun titleOfBlankChapterUsesBook() {
        assertEquals("章节名空时只留书名", "书A", SourceEngine.titleOf("书A", ""))
        assertEquals("章节名纯空白时只留书名", "书A", SourceEngine.titleOf("书A", "  "))
    }

    @Test
    fun titleOfBlankBookFallsBackToChapter() {
        assertEquals("书名空时退到章节名，不带前导分隔符", "第1话", SourceEngine.titleOf("", "第1话"))
        assertEquals("书名纯空白时退到章节名", "第1话", SourceEngine.titleOf("  ", "第1话"))
    }

    @Test
    fun titleOfBothBlankIsEmpty() {
        assertEquals("两边都空时返回空串", "", SourceEngine.titleOf("", ""))
    }
}
