package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OpmlParser] 生成 / 判定纯逻辑的契约测试（纯 JVM，不碰 Context 与 XML 解析器）。
 *
 * 主代码内暂无调用方，属未接线纯逻辑；这里只钉住现有实现口径，不扩功能接线。
 * `esc` 为私有函数，转义结果通过 [OpmlParser.build] 的输出间接断言。
 */
class OpmlParserTest {

    private fun src(name: String, url: String, category: String) =
        RssSource(name = name, url = url, category = category, desc = "OPML 导入")

    // ============ build 生成 / 转义 ============

    @Test
    fun buildEscapesSpecialCharsInNameCategoryUrl() {
        val list = listOf(
            src("A & \"B\" <C> D", "https://x.example/a?b=1&c=2", "科技 & 资讯"),
        )
        val xml = OpmlParser.build(list)

        assertTrue("& 转义为 &amp;", xml.contains("&amp;"))
        assertTrue("引号转义为 &quot;", xml.contains("&quot;"))
        assertTrue("< 转义为 &lt;", xml.contains("&lt;"))
        assertTrue("> 转义为 &gt;", xml.contains("&gt;"))
        assertFalse("原始尖括号不应残留", xml.contains("<C>"))
        assertTrue("声明头完整", xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))
        assertTrue("尾标签完整", xml.trimEnd().endsWith("</opml>"))
    }

    @Test
    fun buildEscapesHeadTitle() {
        val xml = OpmlParser.build(emptyList(), title = "标题 & <X>")
        assertTrue("head 标题里的 & 转义为 &amp;", xml.contains("标题 &amp;"))
        assertTrue("head 标题里的 < > 转义为 &lt;X&gt;", xml.contains("&lt;X&gt;"))
    }

    @Test
    fun buildGroupsSameCategoryUnderOneOutline() {
        val list = listOf(
            src("源一", "https://x/1", "科技"),
            src("源二", "https://x/2", "科技"),
            src("源三", "https://x/3", "资讯"),
        )
        val xml = OpmlParser.build(list)

        val groupOutlines = xml.lines().count { it.trim().startsWith("<outline text=") }
        assertEquals("同一分组只开一个分组 outline", 2, groupOutlines)
        val itemOutlines = xml.lines().count { it.contains("type=\"rss\"") }
        assertEquals("三个条目都写出", 3, itemOutlines)
    }

    @Test
    fun buildEmptyListHasNoOutlineItems() {
        val xml = OpmlParser.build(emptyList())
        assertFalse("空列表不产生任何 outline", xml.contains("<outline"))
        assertTrue("空列表仍有 body 骨架", xml.contains("<body>"))
    }

    // ============ isOpmlName 形态矩阵 ============

    @Test
    fun isOpmlNameAcceptsOpmlAndXmlExtensions() {
        assertTrue(OpmlParser.isOpmlName("订阅.opml"))
        assertTrue("大写后缀也认", OpmlParser.isOpmlName("订阅.OPML"))
        assertTrue(OpmlParser.isOpmlName("订阅.xml"))
    }

    @Test
    fun isOpmlNameRejectsOtherSuffixesAndNoExtension() {
        assertFalse("双后缀 .opml.txt 不认", OpmlParser.isOpmlName("订阅.opml.txt"))
        assertFalse("无扩展名不认", OpmlParser.isOpmlName("订阅"))
        assertFalse("其它后缀不认", OpmlParser.isOpmlName("订阅.html"))
    }

    @Test
    fun isOpmlNameHandlesPathWithDotDirectory() {
        assertTrue("路径目录名带点不影响后缀判定", OpmlParser.isOpmlName("/home/foo.bar/feed.opml"))
        assertTrue("裸名 .opml 也算", OpmlParser.isOpmlName(".opml"))
        assertTrue(".opml.xml 以 .xml 结尾认", OpmlParser.isOpmlName("feed.opml.xml"))
    }
}
