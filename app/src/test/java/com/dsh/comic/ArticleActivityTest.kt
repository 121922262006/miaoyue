package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [ArticleActivity] 标题兜底纯函数契约测试（纯 JVM，不碰 Context / WebView）。
 *
 * 覆盖：null、空串、纯空白都退回「文章」；非空白标题做去首尾空白。
 */
class ArticleActivityTest {

    @Test
    fun displayTitle_nullFallsBackToArticle() {
        assertEquals("文章", ArticleActivity.displayTitle(null))
    }

    @Test
    fun displayTitle_blankFallsBackToArticle() {
        assertEquals("文章", ArticleActivity.displayTitle(""))
        assertEquals("文章", ArticleActivity.displayTitle("   "))
    }

    @Test
    fun displayTitle_nonBlankIsTrimmed() {
        assertEquals("测试文章", ArticleActivity.displayTitle(" 测试文章 "))
    }
}
