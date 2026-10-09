package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ComicInfoFile] 读写验收（纯 JVM，不需要 Android）。
 *
 * 样本都是「真会遇到的文件」：别的工具导出的带命名空间/CRLF/BOM 的 XML、
 * 只写 `<Pages>` 不写 `<PageCount>` 的库、以及被误当成元数据的 HTML 和乱码。
 */
class ComicInfoTest {

    /** 贴近真实产物的一份 ComicInfo.xml：XML 声明 + 命名空间 + `<Pages>` 多页 + 中文字段。 */
    private val realFile = """
        <?xml version="1.0" encoding="utf-8"?>
        <ComicInfo xmlns:xsd="http://www.w3.org/2001/XMLSchema" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="https://anansi-project.github.io/comicinfo/ComicInfo.xsd">
          <Title>夏日重现 第3话</Title>
          <Series>夏日重现</Series>
          <Number>3</Number>
          <Volume>2022</Volume>
          <Writer>田中 太郎</Writer>
          <Penciller>田中 太郎</Penciller>
          <Publisher>小学馆</Publisher>
          <Summary>离岛上的怪事接连发生，慎平回到故乡参加葬礼。</Summary>
          <Genre>悬疑, 奇幻</Genre>
          <Tags>时间循环, 悬疑</Tags>
          <LanguageISO>zh</LanguageISO>
          <Year>2022</Year>
          <Month>4</Month>
          <Day>15</Day>
          <PageCount>3</PageCount>
          <Manga>YesAndRightToLeft</Manga>
          <ScanInformation>Digital</ScanInformation>
          <Notes>扫描于 2024-06</Notes>
          <Pages>
            <Page Image="0" Type="FrontCover" />
            <Page Image="1" />
            <Page Image="2" />
          </Pages>
        </ComicInfo>
    """.trimIndent()

    @Test
    fun parsesRealWorldFile() {
        val info = ComicInfoFile.parse(realFile)!!
        assertEquals("夏日重现 第3话", info.title)
        assertEquals("夏日重现", info.series)
        assertEquals("3", info.number)
        assertEquals("2022", info.volume)
        assertEquals("田中 太郎", info.writer)
        assertEquals("田中 太郎", info.penciller)
        assertEquals("小学馆", info.publisher)
        assertEquals("离岛上的怪事接连发生，慎平回到故乡参加葬礼。", info.summary)
        assertEquals("悬疑, 奇幻", info.genre)
        assertEquals("时间循环, 悬疑", info.tags)
        assertEquals("zh", info.languageIso)
        assertEquals(2022, info.year)
        assertEquals(4, info.month)
        assertEquals(15, info.day)
        assertEquals(3, info.pageCount)
        assertEquals("YesAndRightToLeft", info.manga)
        assertEquals("Digital", info.scanInformation)
        assertEquals("扫描于 2024-06", info.notes)
        assertEquals(3, info.pageElements)
    }

    /** Windows 工具导出常见 BOM + CRLF；BOM 在 jsoup 里会变成根节点前的一个文本节点。 */
    @Test
    fun toleratesBomAndCrlf() {
        val info = ComicInfoFile.parse("\uFEFF" + realFile.replace("\n", "\r\n"))!!
        assertEquals("夏日重现 第3话", info.title)
        assertEquals(15, info.day)
        assertEquals(3, info.pageElements)
    }

    /** 根上带命名空间属性（常见），以及带前缀的标签（少见但要认）。 */
    @Test
    fun acceptsNamespaceOnRootAndPrefixedTags() {
        val withAttrs = """<ComicInfo xmlns="https://anansi-project.github.io/comicinfo" xmlns:xsd="http://www.w3.org/2001/XMLSchema"><Title>带命名空间的根</Title></ComicInfo>"""
        assertEquals("带命名空间的根", ComicInfoFile.parse(withAttrs)!!.title)

        val prefixed = """<c:ComicInfo xmlns:c="urn:comicinfo"><c:Title>前缀标签</c:Title><c:PageCount>8</c:PageCount></c:ComicInfo>"""
        val info = ComicInfoFile.parse(prefixed)!!
        assertEquals("前缀标签", info.title)
        assertEquals(8, info.pageCount)
    }

    @Test
    fun readsLowercaseTags() {
        val info = ComicInfoFile.parse(
            """<comicinfo><title>小写</title><pagecount>7</pagecount><pages><page image="0"/></pages></comicinfo>"""
        )!!
        assertEquals("小写", info.title)
        assertEquals(7, info.pageCount)
        assertEquals(1, info.pageElements)
    }

    /** 数字字段写坏（空、中文、小数、非数字）取 0；边界值仍要读得进来。 */
    @Test
    fun nonNumericNumbersBecomeZero() {
        val info = ComicInfoFile.parse(
            "<ComicInfo><Year></Year><Month>七月</Month><Day>12.5</Day><PageCount>abc</PageCount></ComicInfo>"
        )!!
        assertEquals(0, info.year)
        assertEquals(0, info.month)
        assertEquals(0, info.day)
        assertEquals(0, info.pageCount)

        // 超出 Int 范围 → 0（而不是抛异常）
        assertEquals(0, ComicInfoFile.parse("<ComicInfo><PageCount>99999999999</PageCount></ComicInfo>")!!.pageCount)
        assertEquals(Int.MAX_VALUE, ComicInfoFile.parse("<ComicInfo><PageCount>2147483647</PageCount></ComicInfo>")!!.pageCount)
    }

    @Test
    fun nonComicInfoRootsReturnNull() {
        assertNull(ComicInfoFile.parse("<html><body><h1>hi</h1></body></html>"))
        // 名字相近但不是 ComicInfo，不能按前缀匹配放行
        assertNull(ComicInfoFile.parse("<ComicInfoX><Title>t</Title></ComicInfoX>"))
        // 根不是它就不算：这是别人的文档结构（如 RSS/OPF 里嵌了一段）
        assertNull(ComicInfoFile.parse("<rss><ComicInfo><Title>t</Title></ComicInfo></rss>"))
    }

    @Test
    fun nullBlankAndGarbageReturnNull() {
        assertNull(ComicInfoFile.parse(null))
        assertNull(ComicInfoFile.parse(""))
        assertNull(ComicInfoFile.parse("   \n\t  "))
        // BOM 是格式字符（不是空白），只剥掉它之后才轮到「空文档」判断
        assertNull(ComicInfoFile.parse("\uFEFF"))
        assertNull(ComicInfoFile.parse("乱码不是 xml <<<>>> & 未闭合"))
        assertNull(ComicInfoFile.parse("<?xml version=\"1.0\" encoding=\"utf-8\"?>"))
    }

    /** 全字段往返：转义写出去，解析再读回来必须一模一样。 */
    @Test
    fun roundTripKeepsEveryField() {
        val info = ComicInfo(
            title = "标题 & <特> \"引号\" '单引号'",
            series = "系列 A&B",
            number = "3.5",
            volume = "2022",
            writer = "作者",
            penciller = "作画",
            publisher = "出版社 <社>",
            summary = "摘要里有 & 和 <标签>",
            genre = "悬疑, 奇幻",
            tags = "a & b",
            languageIso = "zh-CN",
            year = 2024,
            month = 5,
            day = 6,
            pageCount = 12,
            manga = "Yes",
            scanInformation = "Digital",
            notes = "备注 & 更多",
            pageElements = 12,
        )
        assertEquals(info, ComicInfoFile.parse(ComicInfoFile.toXml(info)))
    }

    @Test
    fun reservedCharactersAreEscaped() {
        val xml = ComicInfoFile.toXml(ComicInfo(title = "A & B <C> \"D\" 'E'"))
        assertTrue(xml.contains("<Title>A &amp; B &lt;C&gt; &quot;D&quot; &apos;E&apos;</Title>"))
        // 链式 replace 写反顺序会留下 &amp;lt; 这种双重转义
        assertFalse(xml.contains("&amp;lt;"))
        // 中文按 UTF-8 原样输出，不做实体化
        assertTrue(ComicInfoFile.toXml(ComicInfo(title = "中文")).contains("<Title>中文</Title>"))
    }

    @Test
    fun emptyFieldsAreOmitted() {
        val xml = ComicInfoFile.toXml(ComicInfo(title = "只有标题"))
        assertTrue(xml.contains("<Title>只有标题</Title>"))
        assertFalse(xml.contains("<Series>"))
        assertFalse(xml.contains("<Summary>"))
        assertFalse(xml.contains("<Notes>"))
        assertFalse(xml.contains("<Year>"))
        assertFalse(xml.contains("<PageCount>"))
        assertFalse(xml.contains("<Pages>"))
    }

    /** 全空序列化成「只有根」的文档；它仍是一份合法（但没填内容）的元数据。 */
    @Test
    fun emptyInfoSerializesToBareRoot() {
        val xml = ComicInfoFile.toXml(ComicInfo())
        assertEquals("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n</ComicInfo>\n", xml)
        assertNotNull(ComicInfoFile.parse(xml))
    }

    @Test
    fun countsPageElements() {
        val three = """<ComicInfo><Pages><Page Image="0"/><Page Image="1"/><Page Image="2"/></Pages></ComicInfo>"""
        assertEquals(3, ComicInfoFile.parse(three)!!.pageElements)
        assertEquals(0, ComicInfoFile.parse("<ComicInfo><Pages></Pages></ComicInfo>")!!.pageElements)
        // <Page> 不在 <Pages> 里不算（只有 Pages 才是页清单）
        assertEquals(0, ComicInfoFile.parse("""<ComicInfo><Page Image="0"/></ComicInfo>""")!!.pageElements)
    }

    /** 有些库只写 `<Pages>`：不替作者把 pageCount 猜成页元素数，两个字段各记各的。 */
    @Test
    fun pageCountAndPageElementsAreIndependent() {
        val info = ComicInfoFile.parse(
            """<ComicInfo><Pages><Page Image="0"/><Page Image="1"/></Pages></ComicInfo>"""
        )!!
        assertEquals(0, info.pageCount)
        assertEquals(2, info.pageElements)
    }

    @Test
    fun unknownTagsAreIgnored() {
        val info = ComicInfoFile.parse(
            "<ComicInfo><Title>t</Title><BlackAndWhite>No</BlackAndWhite>" +
                "<CommunityRating>4.5</CommunityRating><Custom>忽略我</Custom></ComicInfo>"
        )!!
        assertEquals("t", info.title)
        assertEquals("", info.summary)
    }

    /** 缩进换行不能读进内容里：`text()` 折叠空白，多行简介变单行。 */
    @Test
    fun multilineTagIsFoldedToOneLine() {
        val info = ComicInfoFile.parse("<ComicInfo><Summary>\n  第一行\n  第二行\n</Summary></ComicInfo>")!!
        assertEquals("第一行 第二行", info.summary)
    }

    @Test
    fun selfClosingAndBlankTagsBecomeEmpty() {
        val info = ComicInfoFile.parse(
            "<ComicInfo><Notes/><Title>  </Title><Series>\n</Series></ComicInfo>"
        )!!
        assertEquals("", info.notes)
        assertEquals("", info.title)
        assertEquals("", info.series)
    }

    @Test
    fun commentBeforeRootAndCdataAreHandled() {
        val info = ComicInfoFile.parse(
            "<?xml version=\"1.0\"?>\n<!-- 由 Komga 生成 -->\n" +
                "<ComicInfo><Summary><![CDATA[a & b < c]]></Summary></ComicInfo>"
        )!!
        assertEquals("a & b < c", info.summary)
    }

    /** 同名标签取第一个（后写的多是补丁/重复导出）；`<Number>` 是文本，`3.5` 不能按数字读。 */
    @Test
    fun firstDuplicateTagWinsAndNumberStaysText() {
        val info = ComicInfoFile.parse(
            "<ComicInfo><Title>先</Title><Title>后</Title><Number>3.5</Number><Volume>2022</Volume></ComicInfo>"
        )!!
        assertEquals("先", info.title)
        assertEquals("3.5", info.number)
        assertEquals("2022", info.volume)
    }

    @Test
    fun serializesPagesBlockWithIndent() {
        val xml = ComicInfoFile.toXml(ComicInfo(title = "t", pageElements = 2))
        assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n"))
        assertTrue(xml.contains("  <Title>t</Title>\n"))
        assertTrue(xml.contains("  <Pages>\n    <Page Image=\"0\" />\n    <Page Image=\"1\" />\n  </Pages>\n"))
        assertTrue(xml.endsWith("</ComicInfo>\n"))
        // 往返后页数不丢
        assertEquals(2, ComicInfoFile.parse(xml)!!.pageElements)
    }
}
