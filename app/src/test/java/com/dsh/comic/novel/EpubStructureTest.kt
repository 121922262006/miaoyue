package com.dsh.comic.novel

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R106：EPUB 资源路径解析（EpubPath）与 EPUB3 目录 nav 挑选（EpubToc）纯 JVM 单测。
 */
class EpubStructureTest {

    // ================= EpubPath.decode =================

    @Test
    fun decodeKeepsLiteralPlusAndDecodesPercentBytes() {
        // URLDecoder 会把字面 '+' 解成空格导致 ZIP 条目对不上；这里只解 %XX
        assertEquals("text/ch+1.xhtml", EpubPath.decode("text/ch+1.xhtml"))
        assertEquals("a b.xhtml", EpubPath.decode("a%20b.xhtml"))
        assertEquals("第一章.xhtml", EpubPath.decode("%E7%AC%AC%E4%B8%80%E7%AB%A0.xhtml"))
        assertEquals("a+b.xhtml", EpubPath.decode("a%2Bb.xhtml"))
        assertEquals("A.xhtml", EpubPath.decode("A%2exhtml"))
    }

    @Test
    fun decodeKeepsMalformedPercentLiteral() {
        assertEquals("100%.xhtml", EpubPath.decode("100%.xhtml"))
        assertEquals("%ZZ.xhtml", EpubPath.decode("%ZZ.xhtml"))
        assertEquals("a%B.xhtml", EpubPath.decode("a%25B.xhtml"))
        assertEquals("tail%2", EpubPath.decode("tail%2"))
        assertEquals("", EpubPath.decode(""))
    }

    // ================= EpubPath.resolve =================

    @Test
    fun resolveKeepsPlusAndJoinsBaseDir() {
        assertEquals("OEBPS/text/ch+1.xhtml", EpubPath.resolve("OEBPS", "text/ch+1.xhtml"))
        assertEquals("OEBPS/text/ch+1.xhtml", EpubPath.resolve("OEBPS/", "text/ch+1.xhtml"))
        assertEquals("OEBPS/text/a%b.xhtml", EpubPath.resolve("OEBPS", "text/a%b.xhtml"))
    }

    @Test
    fun resolveStripsFragmentQueryAndNormalizesDots() {
        assertEquals("OEBPS/text/ch1.xhtml", EpubPath.resolve("OEBPS", "text/ch1.xhtml#sec2"))
        assertEquals("OEBPS/text/ch1.xhtml", EpubPath.resolve("OEBPS", "text/ch1.xhtml?x=1#frag"))
        assertEquals("OEBPS/images/x.png", EpubPath.resolve("OEBPS/text", "../images/x.png"))
        assertEquals("OEBPS/text/ch1.xhtml", EpubPath.resolve("OEBPS", "./text/./ch1.xhtml"))
        assertEquals("OEBPS/text/ch1.xhtml", EpubPath.resolve("", "/OEBPS/text/ch1.xhtml"))
        // Windows 打包器写的反斜杠也按路径分隔符处理
        assertEquals("OEBPS/text/ch1.xhtml", EpubPath.resolve("OEBPS", "text\\ch1.xhtml"))
        assertEquals("", EpubPath.resolve("", ""))
    }

    // ================= EpubToc =================

    @Test
    fun tocNavPrefersTocTypeOverLandmarks() {
        val doc = Jsoup.parse(
            """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>
               <nav epub:type="landmarks"><ol><li><a href="text/ch1.xhtml#start">正文开始</a></li></ol></nav>
               <nav epub:type="toc"><ol><li><a href="text/ch1.xhtml">第一章 起</a></li></ol></nav>
               </body></html>"""
        )
        val nav = EpubToc.tocNav(doc)
        assertTrue(nav != null && EpubToc.isTocNav(nav))
        assertEquals(listOf("text/ch1.xhtml" to "第一章 起"), EpubToc.links(doc))
    }

    @Test
    fun tocNavMatchesRoleAndFallsBackToFirstNav() {
        val roleDoc = Jsoup.parse(
            """<html><body>
               <nav epub:type="page-list"><a href="text/ch1.xhtml#p1">1</a></nav>
               <nav role="doc-toc"><a href="text/ch1.xhtml">第一章</a></nav>
               </body></html>"""
        )
        assertEquals(listOf("text/ch1.xhtml" to "第一章"), EpubToc.links(roleDoc))

        // 没有任何目录标记：退回第一个 nav，保持旧行为
        val plainDoc = Jsoup.parse(
            """<html><body>
               <nav><a href="text/ch1.xhtml">甲</a></nav>
               <nav><a href="text/ch2.xhtml">乙</a></nav>
               </body></html>"""
        )
        assertEquals(listOf("text/ch1.xhtml" to "甲"), EpubToc.links(plainDoc))
        assertFalse(EpubToc.isTocNav(plainDoc.selectFirst("nav")!!))

        // 完全没有 nav：空列表，不抛
        assertNull(EpubToc.tocNav(Jsoup.parse("<html><body><p>无目录</p></body></html>")))
        assertTrue(EpubToc.links(Jsoup.parse("<html><body><p>无目录</p></body></html>")).isEmpty())
    }

    @Test
    fun tocLinksTrimAndSkipBlankEntries() {
        val doc = Jsoup.parse(
            """<html><body><nav epub:type="toc"><ol>
               <li><a href=" text/ch1.xhtml ">  第一章  </a></li>
               <li><a href="">空链接</a></li>
               <li><a href="text/ch2.xhtml">   </a></li>
               <li><a href="text/ch3.xhtml"><span>第三章</span></a></li>
               </ol></nav></body></html>"""
        )
        assertEquals(
            listOf("text/ch1.xhtml" to "第一章", "text/ch3.xhtml" to "第三章"),
            EpubToc.links(doc),
        )
    }

    @Test
    fun tocNavWorksWithXmlParserDocument() {
        // EPUB 解析器按 XML 解析 nav.xhtml；带命名空间前缀的属性仍要识别
        val doc = NovelXml.parse(
            """<?xml version="1.0" encoding="utf-8"?>
               <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
               <body>
                 <nav epub:type="lot"><ol><li><a href="text/ch1.xhtml">插图</a></li></ol></nav>
                 <nav epub:type="toc"><ol><li><a href="text/ch1.xhtml">第一章 起</a></li></ol></nav>
               </body></html>"""
        )
        assertEquals(listOf("text/ch1.xhtml" to "第一章 起"), EpubToc.links(doc))
    }

    // ================= EpubPackage.pick =================

    @Test
    fun packageCandidatesNormalizePathsAndSkipBlank() {
        val doc = NovelXml.parse(
            """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>
               <rootfile full-path="  OEBPS\content.opf  " media-type=" application/oebps-package+xml "/>
               <rootfile full-path="   "/>
               <rootfile media-type="application/oebps-package+xml"/>
               <rootfile full-path="/./OEBPS/../OPS/book%20one.opf" media-type="text/xml"/>
               </rootfiles></container>"""
        )
        assertEquals(
            listOf(
                EpubPackage.Rootfile("OEBPS/content.opf", "application/oebps-package+xml"),
                EpubPackage.Rootfile("OPS/book one.opf", "text/xml"),
            ),
            EpubPackage.candidates(doc),
        )
    }

    @Test
    fun packagePrefersOpfMediaTypeAmongExistingRootfiles() {
        val doc = NovelXml.parse(
            """<container><rootfiles>
               <rootfile full-path="OEBPS/other.xml" media-type="application/xml"/>
               <rootfile full-path="OEBPS/content.opf" media-type="APPLICATION/OEBPS-PACKAGE+XML"/>
               </rootfiles></container>"""
        )
        val existing = setOf("OEBPS/other.xml", "OEBPS/content.opf")
        assertEquals("OEBPS/content.opf", EpubPackage.pick(doc) { it in existing })
    }

    @Test
    fun packageSkipsMissingFirstRootfileAndUsesExistingLaterOne() {
        val doc = NovelXml.parse(
            """<container><rootfiles>
               <rootfile full-path="OEBPS/missing.opf" media-type="application/oebps-package+xml"/>
               <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
               </rootfiles></container>"""
        )
        assertEquals("OEBPS/content.opf", EpubPackage.pick(doc) { it == "OEBPS/content.opf" })
    }

    @Test
    fun packageUsesExistingNonPreferredRootfileWhenPreferredMissing() {
        val doc = NovelXml.parse(
            """<container><rootfiles>
               <rootfile full-path="OEBPS/missing.opf" media-type="application/oebps-package+xml"/>
               <rootfile full-path="OEBPS/legacy.opf" media-type="application/xml"/>
               </rootfiles></container>"""
        )
        assertEquals("OEBPS/legacy.opf", EpubPackage.pick(doc) { it == "OEBPS/legacy.opf" })
    }

    @Test
    fun packageFallsBackToFirstCandidateWhenNothingExists() {
        val doc = NovelXml.parse(
            """<container><rootfiles>
               <rootfile full-path="OEBPS/a.opf" media-type="application/xml"/>
               <rootfile full-path="OEBPS/b.opf" media-type="application/oebps-package+xml"/>
               </rootfiles></container>"""
        )
        assertEquals("OEBPS/a.opf", EpubPackage.pick(doc) { false })
    }

    @Test
    fun packageWithoutRootfilesReturnsNull() {
        assertNull(EpubPackage.pick(NovelXml.parse("<container><rootfiles/></container>")) { true })
        assertNull(EpubPackage.pick(NovelXml.parse("<container/>")) { true })
    }
}
