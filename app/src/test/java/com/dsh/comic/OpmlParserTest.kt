package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * [OpmlParser] 生成 / 判定纯逻辑的契约测试。
 *
 * 主代码内暂无调用方，属未接线纯逻辑；这里只钉住现有实现口径，不扩功能接线。
 * `esc` 为私有函数，转义结果通过 [OpmlParser.build] 的输出间接断言。
 *
 * 说明：`build` / `isOpmlName` 不碰 Android 运行时，在任何 runner 下都能跑；
 * `parse(InputStream)` 走 `android.util.Xml`，纯 JVM 桩不可用，因此回环用例
 * 与既有纯逻辑用例同处 Robolectric runner（JVM 内 shadow Android）执行。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OpmlParserTest {

    private fun src(name: String, url: String, category: String) =
        RssSource(name = name, url = url, category = category, desc = "OPML 导入")

    /** build 导出后再经 parse 解析回清单，钉住导出→导入的回环口径。 */
    private fun roundTrip(list: List<RssSource>): List<RssSource> =
        OpmlParser.parse(ByteArrayInputStream(OpmlParser.build(list).toByteArray(Charsets.UTF_8)))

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

    // ============ build → parse 回环 ============

    @Test
    fun roundTripPreservesCategoriesOrderAndFields() {
        val list = listOf(
            src("源一", "https://x/1", "科技"),
            src("源二", "https://x/2", "科技"),
            src("源三", "https://x/3", "资讯"),
        )
        val out = roundTrip(list)

        assertEquals("条目不丢", 3, out.size)
        assertEquals("源一", out[0].name)
        assertEquals("https://x/1", out[0].url)
        assertEquals("科技", out[0].category)
        assertEquals("源二", out[1].name)
        assertEquals("https://x/2", out[1].url)
        assertEquals("科技", out[1].category)
        assertEquals("源三", out[2].name)
        assertEquals("https://x/3", out[2].url)
        assertEquals("资讯", out[2].category)
    }

    @Test
    fun roundTripSpecialCharactersSurviveUnescaped() {
        val list = listOf(
            src("A & \"B\" <C> D", "https://x.example/a?b=1&c=2", "科技 & 资讯"),
        )
        val out = roundTrip(list)

        assertEquals(1, out.size)
        assertEquals("名称特殊字符往返不乱码", "A & \"B\" <C> D", out[0].name)
        assertEquals("URL 查询串特殊字符往返不乱码", "https://x.example/a?b=1&c=2", out[0].url)
        assertEquals("分类特殊字符往返不乱码", "科技 & 资讯", out[0].category)
    }

    @Test
    fun roundTripEmptyCategoryFallsBackToImport() {
        // 既有口径：分组节点 text 为空时，解析侧分类落「导入」
        val list = listOf(src("源一", "https://x/1", ""))
        val out = roundTrip(list)

        assertEquals(1, out.size)
        assertEquals("空分类回填默认名", "导入", out[0].category)
    }

    @Test
    fun roundTripDuplicateUrlKeptOnce() {
        // 解析侧按 url.trim 去重：同一地址只保留首条
        val list = listOf(
            src("源一", "https://x/1", "科技"),
            src("源一别称", "https://x/1", "科技"),
        )
        val out = roundTrip(list)

        assertEquals("重复 URL 只保留一条", 1, out.size)
        assertEquals("https://x/1", out[0].url)
    }

    @Test
    fun roundTripEmptyListYieldsEmpty() {
        val out = roundTrip(emptyList())
        assertTrue("空列表回环仍为空", out.isEmpty())
    }

    // ============ 嵌套分组解析 ============

    /** 直接喂裸 OPML XML，不走 build 回环。 */
    private fun parseXml(xml: String): List<RssSource> =
        OpmlParser.parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))

    @Test
    fun nestedTwoLevelGroupsKeepEntriesAndCorrectCategories() {
        // 两层分组：内层子组闭合后，外层分组下的兄弟条目仍归外层分类
        val xml = """
            <opml version="2.0"><body>
              <outline text="分组A">
                <outline type="rss" text="源一" xmlUrl="https://x/1"/>
                <outline text="子组B">
                  <outline type="rss" text="源二" xmlUrl="https://x/2"/>
                </outline>
                <outline type="rss" text="源三" xmlUrl="https://x/3"/>
              </outline>
            </body></opml>
        """.trimIndent()
        val out = parseXml(xml)

        assertEquals("嵌套分组下条目不丢", 3, out.size)
        assertEquals("源一", out[0].name)
        assertEquals("外层分组分类", "分组A", out[0].category)
        assertEquals("源二", out[1].name)
        assertEquals("内层子组分类", "子组B", out[1].category)
        assertEquals("源三", out[2].name)
        assertEquals("子组闭合后兄弟条目归回外层分组", "分组A", out[2].category)
    }

    @Test
    fun flatSingleLevelGroupBehaviorIsUnchanged() {
        // 单层分组口径不变：条目归所属分组，无分组的顶层条目回填「导入」
        val xml = """
            <opml version="2.0"><body>
              <outline text="科技">
                <outline type="rss" text="源一" xmlUrl="https://x/1"/>
                <outline type="rss" text="源二" xmlUrl="https://x/2"/>
              </outline>
              <outline type="rss" text="源三" xmlUrl="https://x/3"/>
            </body></opml>
        """.trimIndent()
        val out = parseXml(xml)

        assertEquals(3, out.size)
        assertEquals("科技", out[0].category)
        assertEquals("科技", out[1].category)
        assertEquals("无分组顶层条目回填默认名", "导入", out[2].category)
    }
}
