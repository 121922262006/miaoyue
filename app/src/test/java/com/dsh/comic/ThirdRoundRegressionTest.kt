package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第三轮排查的回归测试。
 *
 * 覆盖这一轮修掉、且**能脱离 Android 运行时验证**的几条：
 *  - `FolderBookRule`：两条扫描路径共用的「目录算不算一本书」判定（原本各写一份、分叉出过 bug）；
 *  - `RssParser.FeedCollector`：RSS/Atom 状态机，重点是**嵌套标签**那个真 bug；
 *  - `AtomicWrite.writeBytes`：二进制原子写（见 `AtomicWriteTest`，这里不重复）。
 *
 * 依赖 `Context` 的条目（SourceStore/SuperResRenderer/ZipArchive 的 I/O）无法在此覆盖，
 * 已在报告里标注取证方式。
 */
class ThirdRoundRegressionTest {

    // ---------------- FolderBookRule：两条扫描路径共用 ----------------

    @Test
    fun folderBelowThresholdIsNotABook() {
        // 「塞了几张图的杂项目录」不该被当漫画
        assertFalse(FolderBookRule.isBookFolder(0, false))
        assertFalse(FolderBookRule.isBookFolder(7, false))
        assertTrue(FolderBookRule.isBookFolder(8, false))
        assertTrue(FolderBookRule.isBookFolder(100, false))
    }

    @Test
    fun folderWithBookLikeSubdirYieldsToSubdir() {
        // 图片够数、但子目录自己就像一本书 → 让位给子目录，否则会吞掉整棵子树
        // （这正是 SAF 路径当年的 bug：`imageCount > 0` 就把整个漫画库吞成一本 1 页的书）
        assertFalse(FolderBookRule.isBookFolder(50, true))
    }

    @Test
    fun looksLikeBookUsesSameThreshold() {
        assertFalse(FolderBookRule.looksLikeBook(FolderBookRule.MIN_IMAGES - 1))
        assertTrue(FolderBookRule.looksLikeBook(FolderBookRule.MIN_IMAGES))
    }

    /**
     * ★ 这条是**分叉检测**：`DeviceScanner` 与 `LibraryScanner` 曾各写一份判定，
     * 一处改了、另一处没改 → 同一批文件「扫描本机」正常、「导入目录」只剩一本。
     * 现在两边都必须调 [FolderBookRule]，这条测试锁住阈值不再被偷偷改单边。
     */
    @Test
    fun minImagesIsTheSingleSourceOfTruth() {
        assertEquals("阈值是对外承诺的常量，改它要同步两边行为", 8, FolderBookRule.MIN_IMAGES)
    }

    // ---------------- FeedCollector：嵌套标签 ----------------

    /** 便捷驱动器：投喂一个扁平的 (type, name, text) 事件序列。 */
    private fun collect(vararg events: Array<String>): Feed {
        val c = RssParser.FeedCollector()
        for (e in events) {
            when (e[0]) {
                "s" -> c.onStart(e[1], null)
                "t" -> c.onText(e[1])
                "e" -> c.onEnd(e[1])
            }
        }
        return c.finish()
    }

    /**
     * ★ 核心回归：`<title>Vol.1 <b>特别版</b></title>`。
     *
     * 旧实现里内层 `<b>` 的 START_TAG 会 `buf.setLength(0)`，把已经收到的 "Vol.1 " 抹掉；
     * 内层 `</b>` 又会把"当前字段"清空。最终标题只剩 "特别版"，前半段静默丢失 ——
     * 不崩、不报错，用户只是看到标题少了半截。
     */
    @Test
    fun nestedInlineTagDoesNotTruncateTitle() {
        val f = collect(
            arrayOf("s", "rss"), arrayOf("s", "channel"),
            arrayOf("s", "item"),
            arrayOf("s", "title"), arrayOf("t", "Vol.1 "),
            arrayOf("s", "b"), arrayOf("t", "特别版"), arrayOf("e", "b"),
            arrayOf("t", " 终章"),
            arrayOf("e", "title"),
            arrayOf("e", "item"),
            arrayOf("e", "channel"), arrayOf("e", "rss"),
        )
        assertEquals("嵌套标签不该吞掉外层文本", "Vol.1 特别版 终章", f.items[0].title)
    }

    @Test
    fun nestedTagsInDescriptionArePreserved() {
        val f = collect(
            arrayOf("s", "item"),
            arrayOf("s", "description"), arrayOf("t", "前"),
            arrayOf("s", "p"), arrayOf("t", "中"), arrayOf("e", "p"),
            arrayOf("t", "后"), arrayOf("e", "description"),
            arrayOf("e", "item"),
        )
        assertTrue("摘要要包含全部片段，实际：${f.items[0].summary}", f.items[0].summary.contains("前"))
        assertTrue(f.items[0].summary.contains("中"))
        assertTrue(f.items[0].summary.contains("后"))
    }

    @Test
    fun plainFieldsStillParse() {
        val f = collect(
            arrayOf("s", "item"),
            arrayOf("s", "title"), arrayOf("t", "第一话"), arrayOf("e", "title"),
            arrayOf("s", "link"), arrayOf("t", "https://x/1"), arrayOf("e", "link"),
            arrayOf("s", "pubdate"), arrayOf("t", "Tue, 10 Jun 2025 12:30:00 +0800"), arrayOf("e", "pubdate"),
            arrayOf("e", "item"),
        )
        val it = f.items[0]
        assertEquals("第一话", it.title)
        assertEquals("https://x/1", it.link)
        assertTrue("日期该被解析出来", it.date > 0)
    }

    @Test
    fun feedLevelFieldsAreRead() {
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "title"), arrayOf("t", "我的订阅"), arrayOf("e", "title"),
            arrayOf("s", "link"), arrayOf("t", "https://x/feed"), arrayOf("e", "link"),
            arrayOf("e", "channel"),
        )
        assertEquals("我的订阅", f.title)
        assertEquals("https://x/feed", f.link)
    }

    @Test
    fun missingTitleFallsBackToPlaceholder() {
        val f = collect(arrayOf("s", "item"), arrayOf("e", "item"))
        assertEquals("(无标题)", f.items[0].title)
    }

    @Test
    fun atomStyleLinkHrefIsUsed() {
        val c = RssParser.FeedCollector()
        c.onStart("entry")
        c.onStart("link", "https://atom/1")
        c.onEnd("link")
        c.onEnd("entry")
        assertEquals("https://atom/1", c.finish().items[0].link)
    }

    /** 多个 item 之间不能串味（第二条的 title 不能拿到第一条的残留）。 */
    @Test
    fun itemsDoNotBleedIntoEachOther() {
        val f = collect(
            arrayOf("s", "item"),
            arrayOf("s", "title"), arrayOf("t", "A"), arrayOf("e", "title"),
            arrayOf("e", "item"),
            arrayOf("s", "item"),
            arrayOf("s", "title"), arrayOf("t", "B"), arrayOf("e", "title"),
            arrayOf("e", "item"),
        )
        assertEquals(2, f.items.size)
        assertEquals("A", f.items[0].title)
        assertEquals("B", f.items[1].title)
    }

    /** 空文本不该把已有值抹掉（`xmlpull` 会给纯空白 TEXT 事件）。 */
    @Test
    fun blankTextDoesNotClearField() {
        val f = collect(
            arrayOf("s", "item"),
            arrayOf("s", "title"), arrayOf("t", "标题"), arrayOf("e", "title"),
            arrayOf("t", "   "),
            arrayOf("e", "item"),
        )
        assertEquals("标题", f.items[0].title)
    }
}
