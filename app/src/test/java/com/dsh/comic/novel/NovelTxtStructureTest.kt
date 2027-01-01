package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * R102 / v0.14.65：TXT 小说分章标题容错与前言区书名/作者标注提取纯 JVM 单测。
 * 覆盖 `ChapterTitleRule`（空白/全角/繁体/卷首/英文序号）+ `TxtHeaderMeta` + TXT 解析端到端。
 */
class NovelTxtStructureTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class CaptureSink : ChapterSink {
        override fun write(index: Int, text: String) {}
    }

    private fun write(name: String, text: String): File {
        val f = File(tmp.root, name)
        f.writeText(text, Charsets.UTF_8)
        return f
    }

    @Test
    fun titleRuleAcceptsSpacedFullWidthAndTraditionalHeadings() {
        assertTrue(ChapterTitleRule.isTitle("第 1 章 开端"))
        assertTrue(ChapterTitleRule.isTitle("第１２章\u3000远行"))
        assertTrue(ChapterTitleRule.isTitle("第 一百 回 归来"))
        assertTrue(ChapterTitleRule.isTitle("第一節 雨夜"))
        assertTrue(ChapterTitleRule.isTitle("第二話 相遇"))
        assertTrue(ChapterTitleRule.isTitle("终章 归途"))
        assertTrue(ChapterTitleRule.isTitle("外传 雪夜"))
        assertTrue(ChapterTitleRule.isTitle("後記"))
        assertTrue(ChapterTitleRule.isTitle("序言"))
    }

    @Test
    fun titleRuleAcceptsVolumeAndEnglishNumberForms() {
        assertTrue(ChapterTitleRule.isTitle("卷一 风起"))
        assertTrue(ChapterTitleRule.isTitle("卷 12 云涌"))
        assertTrue(ChapterTitleRule.isTitle("Chapter 7"))
        assertTrue(ChapterTitleRule.isTitle("chapter１２"))
        assertTrue(ChapterTitleRule.isTitle("Part IV 终局"))
        assertTrue(ChapterTitleRule.isTitle("Vol. 3"))
    }

    @Test
    fun titleRuleStillRejectsBodyTextAndOverlongLines() {
        assertFalse(ChapterTitleRule.isTitle("他说第三章还没写"))
        assertFalse(ChapterTitleRule.isTitle("这里提到 卷一 不是标题"))
        assertFalse(ChapterTitleRule.isTitle("book is on the table"))
        assertFalse(ChapterTitleRule.isTitle("part is missing from the box"))
        assertFalse(ChapterTitleRule.isTitle("   "))
        val long = "第 1 章 " + "很长的句子".repeat(12)
        assertTrue(long.length > ChapterTitleRule.MAX_TITLE_LEN)
        assertFalse(ChapterTitleRule.isTitle(long))
    }

    @Test
    fun normalizeConvertsWideDigitsLettersAndSpaces() {
        assertEquals("第12章 AB ab", ChapterTitleRule.normalize("\uFEFF第１２章　ＡＢ ａｂ").trim())
        assertEquals("Chapter 3", ChapterTitleRule.normalize("Chapter\u00A03"))
        // 归一化只用于判定，不改变目录展示文本
        val f = write("fullwidth.txt", "第一章 开始\n正文。\n第１２章 继续\n正文二。\n")
        val r = TxtNovelParser.parse(f, CaptureSink())
        assertEquals(listOf("第一章 开始", "第１２章 继续"), r.chapters.map { it.title })
    }

    @Test
    fun headerMetaParsesLabeledTitleAndAuthorVariants() {
        val m = TxtHeaderMeta.parse(listOf("书名：斗破苍穹", "作者: 天蚕土豆"))
        assertEquals("斗破苍穹", m.title)
        assertEquals("天蚕土豆", m.author)

        val m2 = TxtHeaderMeta.parse(listOf("书 名：《三体》", "作 者：刘慈欣 著"))
        assertEquals("三体", m2.title)
        assertEquals("刘慈欣", m2.author)

        val m3 = TxtHeaderMeta.parse(listOf("小说名称: 诡秘之主", "Author: 爱潜水的乌贼"))
        assertEquals("诡秘之主", m3.title)
        assertEquals("爱潜水的乌贼", m3.author)
    }

    @Test
    fun headerMetaIgnoresUnlabeledLongOrTooLateLines() {
        val none = TxtHeaderMeta.parse(listOf("这是一段普通正文", "作者：这里跟了一大段很长的句子" + "字".repeat(80)))
        assertEquals("", none.title)
        assertEquals("", none.author)

        val late = ArrayList<String>()
        repeat(TxtHeaderMeta.MAX_SCAN_LINES) { late.add("普通正文第 $it 行") }
        late.add("书名：太晚出现")
        late.add("作者：太晚出现")
        val m = TxtHeaderMeta.parse(late)
        assertEquals("", m.title)
        assertEquals("", m.author)
    }

    @Test
    fun txtParserAppliesHeaderMetaAndSpacedChaptersEndToEnd() {
        val text = "书名：《测试之书》\n作者：张三\n\n" +
            "第 1 章 开端\n正文甲。\n" +
            "第２章 发展\n正文乙。\n" +
            "终章 尾声\n完了。\n"
        val r = TxtNovelParser.parse(write("meta.txt", text), CaptureSink())
        assertEquals("测试之书", r.meta.title)
        assertEquals("张三", r.meta.author)
        assertEquals(listOf("前言", "第 1 章 开端", "第２章 发展", "终章 尾声"), r.chapters.map { it.title })
        assertEquals(4, r.meta.chapterCount)
        assertEquals(r.chapters.sumOf { it.charCount }, r.meta.totalChars)
        val pre = r.chapters[0].ref as ChapterRef.TextOffset
        assertTrue(TxtNovelParser.readChapter(write("meta.txt", text), r.meta.encoding, pre.start, pre.end).contains("书名：《测试之书》"))
    }

    @Test
    fun txtParserDoesNotTreatBodyAuthorLineAsMeta() {
        val text = "第一章 甲\n作者：正文里出现的作者不是元数据\n第二章 乙\n内容。\n"
        val r = TxtNovelParser.parse(write("body-author.txt", text), CaptureSink())
        assertEquals("", r.meta.title)
        assertEquals("", r.meta.author)
        assertEquals(listOf("第一章 甲", "第二章 乙"), r.chapters.map { it.title })
    }
}
