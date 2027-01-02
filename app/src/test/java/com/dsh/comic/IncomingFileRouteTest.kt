package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R109 / v0.14.72：外部打开 / 分享文件的去向判定（[IncomingFileRoute] 纯 JVM 单测）。
 *
 * 覆盖：小说格式（含与 ZIP 魔数重叠的 epub/docx/fb2.zip）优先归小说书架；
 * 旧 .doc 交小说导入器报友好错误；漫画归档 / PDF 继续按魔数 + 扩展名识别；
 * 未知类型拒绝。
 */
class IncomingFileRouteTest {

    private fun zipHeader() = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
    private fun rar5Header() = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)
    private fun pdfHeader() = "%PDF-1.7\n".toByteArray(Charsets.US_ASCII)
    private fun txtBytes() = "第一章 开始\n正文".toByteArray(Charsets.UTF_8)

    @Test
    fun novelExtensionsRouteToNovelShelfEvenWhenZipMagic() {
        // epub / docx / fb2.zip 本身也是 ZIP，必须先按小说扩展名认领
        val zip = zipHeader()
        for (name in listOf(
            "小说.txt", "notes.text", "book.epub", "book.EPUB", "story.fb2",
            "book.fb2.zip", "doc.docx", "book.mobi", "book.prc", "book.azw3", "book.azw",
        )) {
            val d = IncomingFileRoute.decide(name, zip)
            assertEquals("$name 应归小说书架", IncomingFileRoute.Target.NOVEL, d.target)
            assertTrue("$name 应被接收", d.accepted)
            assertFalse("$name 非旧 doc", d.legacyDoc)
        }
    }

    @Test
    fun legacyDocRoutesToNovelWithFriendlyFlag() {
        val ole = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0, 0)
        val d = IncomingFileRoute.decide("旧稿.DOC", ole)
        assertEquals(IncomingFileRoute.Target.NOVEL, d.target)
        assertTrue("旧 doc 需交给导入器提示另存为 docx", d.legacyDoc)
    }

    @Test
    fun comicArchiveAndPdfExtensionsStillRouteToComic() {
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.ZIP),
            IncomingFileRoute.decide("卷01.cbz", zipHeader()),
        )
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.ZIP),
            IncomingFileRoute.decide("卷02.ZIP ", null),
        )
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.RAR),
            IncomingFileRoute.decide("卷03.cbr", null),
        )
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.PDF),
            IncomingFileRoute.decide("设定集.pdf", pdfHeader()),
        )
    }

    @Test
    fun magicOverridesMisleadingOrMissingComicExtension() {
        // 无扩展名 / .bin 通用名：按文件头认出 ZIP / RAR / PDF
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.ZIP),
            IncomingFileRoute.decide("download_123", zipHeader()),
        )
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.RAR),
            IncomingFileRoute.decide("共享文件.bin", rar5Header()),
        )
        // 改名成 .rar 的 ZIP 仍按实际内容走 ZIP
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.ZIP),
            IncomingFileRoute.decide("其实是zip.rar", zipHeader()),
        )
    }

    @Test
    fun zipExtensionWithoutHeadFallsBackToComicArchive() {
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.ZIP),
            IncomingFileRoute.decide("plain.zip", null),
        )
    }

    @Test
    fun unsupportedFilesAreRejected() {
        for (name in listOf("photo.jpg", "movie.mp4", "notes.rtf", "archive.7z", "无扩展名", "")) {
            val d = IncomingFileRoute.decide(name, txtBytes())
            assertEquals("$name 不应被接收", IncomingFileRoute.Target.UNSUPPORTED, d.target)
            assertFalse(d.accepted)
        }
    }

    @Test
    fun txtHeadDoesNotFakeComicArchive() {
        val d = IncomingFileRoute.decide("download.bin", txtBytes())
        assertEquals(IncomingFileRoute.Target.UNSUPPORTED, d.target)
    }

    @Test
    fun acceptsMatchesDecideForBothShelves() {
        assertTrue(IncomingFileRoute.accepts("漫画.cbz", zipHeader()))
        assertTrue(IncomingFileRoute.accepts("小说.epub", zipHeader()))
        assertTrue(IncomingFileRoute.accepts("手稿.txt", txtBytes()))
        assertFalse(IncomingFileRoute.accepts("视频.mkv", byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
    }

    @Test
    fun extensionlessNovelFilesAreSniffedByContentBeforeComicFallback() {
        // R114：无扩展名 / 通用 .bin 的小说文件按文件头收进小说书架
        val mobi = ByteArray(68).also { "BOOKMOBI".toByteArray(Charsets.US_ASCII).copyInto(it, 60) }
        assertEquals(IncomingFileRoute.Decision(IncomingFileRoute.Target.NOVEL), IncomingFileRoute.decide("共享文件.bin", mobi))
        assertEquals(IncomingFileRoute.Decision(IncomingFileRoute.Target.NOVEL), IncomingFileRoute.decide("download", mobi))
        val fb2 = ("<?xml version=\"1.0\"?><FictionBook><body/></FictionBook>").toByteArray()
        assertEquals(IncomingFileRoute.Decision(IncomingFileRoute.Target.NOVEL), IncomingFileRoute.decide("手稿", fb2))
        // 无扩展名的旧 Word 复合文档仍走友好提示分支
        val ole = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0, 0)
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.NOVEL, legacyDoc = true),
            IncomingFileRoute.decide("旧稿", ole),
        )
        // ZIP 头仍归漫画归档，不被小说嗅探抢走；纯文本仍拒绝
        assertEquals(
            IncomingFileRoute.Decision(IncomingFileRoute.Target.COMIC, Comic.Kind.ZIP),
            IncomingFileRoute.decide("download_123", zipHeader()),
        )
        assertEquals(IncomingFileRoute.Target.UNSUPPORTED, IncomingFileRoute.decide("notes.bin", txtBytes()).target)
        // 已支持扩展名照旧优先，不被内容嗅探改写
        assertEquals(IncomingFileRoute.Decision(IncomingFileRoute.Target.NOVEL), IncomingFileRoute.decide("book.epub", mobi))
    }
}
