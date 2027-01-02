package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R114 / v0.14.77：小说文件头内容嗅探（[NovelSniff]）与解析器兜底（[NovelParsers.resolve]）纯 JVM 单测。
 */
class NovelSniffTest {

    private fun mobiHead(): ByteArray = ByteArray(68).also {
        "BOOKMOBI".toByteArray(Charsets.US_ASCII).copyInto(it, 60)
    }

    private fun oleHead(): ByteArray =
        byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0, 0)

    private fun zipHead(): ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)

    private fun fb2Bytes(prefix: String = ""): ByteArray =
        (prefix + "<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\"><body/></FictionBook>")
            .toByteArray(Charsets.UTF_8)

    @Test
    fun sniffRejectsNullEmptyAndZipContainers() {
        assertNull(NovelSniff.sniff(null))
        assertNull(NovelSniff.sniff(ByteArray(0)))
        // ZIP 容器（EPUB / DOCX / FB2.zip / 漫画归档）只看头分不清，不擅自认领
        assertNull(NovelSniff.sniff(zipHead()))
        assertNull(NovelSniff.sniff(zipHead() + ByteArray(240)))
    }

    @Test
    fun sniffDetectsMobiAtOffset60() {
        assertEquals(NovelSniff.Hint.MOBI, NovelSniff.sniff(mobiHead()))
        assertEquals("mobi", NovelSniff.Hint.MOBI.ext)
        assertEquals("fb2", NovelSniff.Hint.FB2.ext)
        // 第 67 字节（I）被改 / 头部不足 68 字节都不认
        val bad = mobiHead().also { it[67] = 'X'.code.toByte() }
        assertNull(NovelSniff.sniff(bad))
        assertNull(NovelSniff.sniff(mobiHead().copyOf(64)))
    }

    @Test
    fun sniffDetectsOleAsLegacyDoc() {
        assertEquals(NovelSniff.Hint.LEGACY_DOC, NovelSniff.sniff(oleHead()))
        assertTrue("旧 doc 标记须为 true 交导入器给另存提示", NovelSniff.Hint.LEGACY_DOC.legacyDoc)
        assertEquals("doc", NovelSniff.Hint.LEGACY_DOC.ext)
    }

    @Test
    fun sniffDetectsFb2WithDeclarationCommentAndDoctype() {
        val withDecl = fb2Bytes("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!-- generated -->\n")
        assertEquals(NovelSniff.Hint.FB2, NovelSniff.sniff(withDecl))
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + fb2Bytes()
        assertEquals(NovelSniff.Hint.FB2, NovelSniff.sniff(withBom))
        val withDoctype = fb2Bytes("<?xml version=\"1.0\"?>\n<!DOCTYPE FictionBook SYSTEM \"FictionBook.dtd\">\n")
        assertEquals(NovelSniff.Hint.FB2, NovelSniff.sniff(withDoctype))
    }

    @Test
    fun sniffHandlesUtf16Fb2AndRejectsNonFictionBookXml() {
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "<FictionBook><body/></FictionBook>".toByteArray(Charsets.UTF_16LE)
        assertEquals(NovelSniff.Hint.FB2, NovelSniff.sniff(utf16))
        // 其他 XML / 同名不同根 / 根元素前有正文，都不算 FB2
        assertNull(NovelSniff.sniff("<?xml version=\"1.0\"?><html><body/></html>".toByteArray()))
        assertNull(NovelSniff.sniff("<FictionBookExtra><body/></FictionBookExtra>".toByteArray()))
        assertNull(NovelSniff.sniff("前言<FictionBook/>".toByteArray()))
        assertNull(NovelSniff.sniff("<?xml version=\"1.0\"".toByteArray()))
    }

    @Test
    fun sniffRejectsPlainTextPdfAndTruncatedHead() {
        assertNull(NovelSniff.sniff("第一章 开始\n正文".toByteArray(Charsets.UTF_8)))
        assertNull(NovelSniff.sniff("%PDF-1.7\n".toByteArray(Charsets.US_ASCII)))
        // 声明 encoding=GBK 时按 NovelXml 的解码口径识别根元素（ASCII 兼容字节）
        val gbk = "<?xml version=\"1.0\" encoding=\"GBK\"?><FictionBook><body/></FictionBook>"
            .toByteArray(Charsets.ISO_8859_1)
        assertEquals(NovelSniff.Hint.FB2, NovelSniff.sniff(gbk))
    }

    @Test
    fun resolveFallsBackToSniffOnlyForUnknownExtension() {
        assertEquals(NovelFormat.MOBI, NovelParsers.resolve("旧书.bin", mobiHead())?.format)
        assertEquals(NovelFormat.MOBI, NovelParsers.resolve("download", mobiHead())?.format)
        assertEquals(NovelFormat.FB2, NovelParsers.resolve("手稿.bin", fb2Bytes())?.format)
        assertEquals(NovelFormat.FB2, NovelParsers.resolve("无扩展名", fb2Bytes("<?xml version=\"1.0\"?>"))?.format)
        // 旧 doc 嗅探不交给解析器（由导入器的友好提示分支处理）
        assertNull(NovelParsers.resolve("旧稿.bin", oleHead()))
        // 已支持扩展名的魔数冲突照旧拒绝，不被嗅探改写
        assertNull(NovelParsers.resolve("broken.epub", fb2Bytes()))
        assertNull(NovelParsers.resolve("fake.txt", zipHead()))
        assertNull(NovelParsers.resolve("fake.fb2", oleHead()))
        // 未知扩展名但内容对不上任何小说格式 → null
        assertNull(NovelParsers.resolve("notes.bin", "第一章\n正文".toByteArray()))
    }
}
