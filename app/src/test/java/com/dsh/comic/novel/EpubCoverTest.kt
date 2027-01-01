package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R107：EPUB 封面候选挑选与封面页取图纯逻辑单测。
 */
class EpubCoverTest {

    private fun item(
        id: String,
        href: String,
        mediaType: String = "image/jpeg",
        properties: String = "",
    ) = EpubCover.Item(id, href, mediaType, properties)

    @Test
    fun coverImagePropertyWinsAndToleratesMixedWhitespace() {
        val items = listOf(
            item("named", "OEBPS/images/cover.jpg"),
            item("prop", "OEBPS/images/p%20001.jpg".replace("%20", " "), properties = "foo  cover-image\nbar"),
            item("meta", "OEBPS/images/meta.jpg"),
        )
        val out = EpubCover.directCandidates(items, manifestCoverId = "meta", guideHref = "OEBPS/images/cover.jpg")
        assertEquals("OEBPS/images/p 001.jpg", out.first())
        assertTrue(EpubCover.isCoverImage(items[1]))
        assertFalse(EpubCover.isCoverImage(items[0]))
    }

    @Test
    fun metaCoverIdUsedWhenNoCoverProperty() {
        val items = listOf(
            item("named", "OEBPS/images/cover.jpg"),
            item("m1", "OEBPS/images/00001.jpg"),
        )
        val out = EpubCover.directCandidates(items, manifestCoverId = "m1", guideHref = null)
        assertEquals(listOf("OEBPS/images/00001.jpg"), out)
    }

    @Test
    fun guideImageItemComesAfterMetaAndIsDeduplicated() {
        val items = listOf(
            item("m1", "OEBPS/images/00001.jpg"),
            item("g1", "OEBPS/images/g0001.jpg"),
            item("cov", "OEBPS/images/cover.jpg"),
        )
        val out = EpubCover.directCandidates(items, manifestCoverId = "m1", guideHref = "OEBPS/images/g0001.jpg")
        assertEquals(listOf("OEBPS/images/00001.jpg", "OEBPS/images/g0001.jpg"), out)
        // guide 与 meta 指向同一张图时只出现一次
        val dup = EpubCover.directCandidates(items, manifestCoverId = "g1", guideHref = "OEBPS/images/g0001.jpg")
        assertEquals(listOf("OEBPS/images/g0001.jpg"), dup)
        assertTrue(EpubCover.isGuideImage(items, "OEBPS/images/g0001.jpg"))
    }

    @Test
    fun guideHrefPointingToXhtmlPageIsNotADirectImage() {
        val items = listOf(
            item("page", "OEBPS/text/cover.xhtml", mediaType = "application/xhtml+xml"),
            item("img", "OEBPS/images/00001.jpg"),
        )
        assertFalse(EpubCover.isGuideImage(items, "OEBPS/text/cover.xhtml"))
        assertFalse(EpubCover.isGuideImage(items, null))
        assertEquals(
            emptyList<String>(),
            EpubCover.directCandidates(items, manifestCoverId = null, guideHref = "OEBPS/text/cover.xhtml"),
        )
    }

    @Test
    fun nameCandidatesOnlyImagesWhoseFileNameContainsCover() {
        val items = listOf(
            item("a", "OEBPS/images/MyCover.jpg"),
            item("b", "OEBPS/text/cover.xhtml", mediaType = "application/xhtml+xml"),
            item("c", "OEBPS/images/p001.jpg"),
            item("d", "OEBPS/images/cover_01.png", mediaType = "image/png"),
            item("e", "OEBPS/images/PageCoverTest/001.jpg"),
        )
        assertEquals(
            listOf("OEBPS/images/MyCover.jpg", "OEBPS/images/cover_01.png"),
            EpubCover.nameCandidates(items),
        )
    }

    @Test
    fun firstImageSrcSupportsImgAndSvgCoverImage() {
        assertEquals(
            "../images/p1.jpg",
            EpubCover.firstImageSrc("""<html><body><p>x</p><img alt="" src="../images/p1.jpg"/></body></html>"""),
        )
        val svg = """<html><body><svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 600 800"><image width="600" height="800" xlink:href="../images/cover.jpg"/></svg></body></html>"""
        assertEquals("../images/cover.jpg", EpubCover.firstImageSrc(svg))
        assertNull(EpubCover.firstImageSrc("<html><body><p>没有图</p></body></html>"))
        assertNull(EpubCover.firstImageSrc(""))
    }

    @Test
    fun pageImageHrefResolvesRelativePathAndPercentDecoding() {
        val page = "OEBPS/text/guide-cover.xhtml"
        assertEquals(
            "OEBPS/images/p 1.jpg",
            EpubCover.pageImageHref(page, """<html><body><img src="../images/p%201.jpg"/></body></html>"""),
        )
        // 字面 `+` 保留（与 R106 EpubPath 同口径）
        assertEquals(
            "OEBPS/images/c+over.jpg",
            EpubCover.pageImageHref(page, """<html><body><img src="../images/c+over.jpg#frag"/></body></html>"""),
        )
        assertEquals(
            "OEBPS/images/cover.jpg",
            EpubCover.pageImageHref("OEBPS/cover.xhtml", """<html><body><img src="images/cover.jpg"/></body></html>"""),
        )
    }

    @Test
    fun pageImageHrefRejectsExternalAndBlankSources() {
        val page = "OEBPS/cover.xhtml"
        assertNull(EpubCover.pageImageHref(page, """<img src="data:image/png;base64,AAAA"/>"""))
        assertNull(EpubCover.pageImageHref(page, """<img src="https://example.com/cover.jpg"/>"""))
        assertNull(EpubCover.pageImageHref(page, """<img src="HTTP://example.com/cover.jpg"/>"""))
        assertNull(EpubCover.pageImageHref(page, """<img src="//cdn.example.com/cover.jpg"/>"""))
        assertNull(EpubCover.pageImageHref(page, ""))
        // 空 src 的 img 跳过，取后面真正的图
        assertEquals(
            "OEBPS/images/real.jpg",
            EpubCover.pageImageHref(page, """<img src=""/><img src="images/real.jpg"/>"""),
        )
    }
}
