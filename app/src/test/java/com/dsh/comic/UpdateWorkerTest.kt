package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [UpdateNotification.build] 纯 JVM 测试：追更 / 在线书更新通知的标题与条目摘要口径。
 *
 * 不实例化 Worker、不碰通知框架：只钉住条目上限、「…还有 N 部」后缀、单本 / 多本
 * 标题措辞，以及空白书名兜底。
 */
class UpdateWorkerTest {

    @Test
    fun singleFollowShowsTitleAndChapterCount() {
        val p = UpdateNotification.build(
            listOf("葬送的芙莉莲" to 2),
            singleSuffix = "更新了",
            multiNoun = "部漫画",
            moreNoun = "部",
        )
        assertEquals("《葬送的芙莉莲》更新了", p.title)
        assertEquals("《葬送的芙莉莲》 +2 章", p.body)
    }

    @Test
    fun multipleFollowsShowCountAndLines() {
        val p = UpdateNotification.build(
            listOf("A" to 1, "B" to 3),
            singleSuffix = "更新了",
            multiNoun = "部漫画",
            moreNoun = "部",
        )
        assertEquals("2 部漫画更新了", p.title)
        assertEquals("《A》 +1 章\n《B》 +3 章", p.body)
    }

    @Test
    fun fiveItemsKeepFirstFourAndTailCount() {
        val items = (1..5).map { "书$it" to it }
        val p = UpdateNotification.build(items, "更新了", "部漫画", "部")
        assertEquals("5 部漫画更新了", p.title)
        assertTrue(p.body.contains("《书4》 +4 章"))
        assertFalse("第 5 本不进正文", p.body.contains("《书5》"))
        assertTrue("超出上限补「还有 1 部」", p.body.contains("…还有 1 部"))
    }

    @Test
    fun fourItemsHaveNoTailLine() {
        val p = UpdateNotification.build((1..4).map { "书$it" to it }, "更新了", "部漫画", "部")
        assertFalse("正好 4 条不补后缀", p.body.contains("…还有"))
    }

    @Test
    fun onlineChannelUsesOwnWording() {
        val single = UpdateNotification.build(listOf("xxx" to 1), "有新章", "部在线漫画", "部在线漫画")
        assertEquals("《xxx》有新章", single.title)
        val multi = UpdateNotification.build(listOf("A" to 1, "B" to 2, "C" to 1), "有新章", "部在线漫画", "部在线漫画")
        assertEquals("3 部在线漫画更新了", multi.title)
    }

    @Test
    fun onlineFiveItemsUseOnlineNounInTail() {
        val items = (1..5).map { "在线书$it" to it }
        val p = UpdateNotification.build(items, "有新章", "部在线漫画", "部在线漫画")
        assertEquals("5 部在线漫画更新了", p.title)
        assertTrue("尾行单位随在线频道走", p.body.contains("…还有 1 部在线漫画"))
        assertFalse("尾行不残留泛称「部」", p.body.contains("…还有 1 部\n"))
        assertFalse("第 5 本不进正文", p.body.contains("在线书5"))
    }

    @Test
    fun blankTitleFallsBackToUntitled() {
        val p = UpdateNotification.build(listOf("   " to 0), "更新了", "部漫画", "部")
        assertEquals("《未命名》更新了", p.title)
        assertEquals("《未命名》 +0 章", p.body)
    }
}
