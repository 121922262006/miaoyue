package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * R115 / v0.14.78：DOCX 文档属性元数据（DocxMeta）与 MOBI EXTH 记录（MobiExth）纯 JVM 单测。
 */
class NovelMetaTest {

    private fun le32(v: Long): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )

    private fun coreXml(body: String): ByteArray =
        ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/">$body</cp:coreProperties>""").toByteArray(Charsets.UTF_8)

    /** 构造 record 0 的 EXTH 区：前 16 字节随便，随后 headerLen 字节的 MOBI 头占位，再接 EXTH。 */
    private fun record0(
        entries: List<Pair<Int, ByteArray>>,
        headerLen: Int = 32,
        flags: Long = MobiExth.FLAG_EXTH,
        magic: String = "EXTH",
        tail: ByteArray = ByteArray(0),
    ): ByteArray {
        val exthBody = ByteArrayOutputStream()
        exthBody.write(magic.toByteArray(Charsets.US_ASCII))
        // EXTH 长度字段（含 12 字节头）：先占位，回头填
        exthBody.write(le32(0))
        exthBody.write(le32(entries.size.toLong()))
        for ((type, data) in entries) {
            exthBody.write(le32(type.toLong()))
            exthBody.write(le32((8 + data.size).toLong()))
            exthBody.write(data)
        }
        val exth = exthBody.toByteArray()
        val totalLen = exth.size
        System.arraycopy(le32(totalLen.toLong()), 0, exth, 4, 4)
        val out = ByteArrayOutputStream()
        out.write(ByteArray(16))
        out.write(ByteArray(headerLen))
        out.write(exth)
        out.write(tail)
        return out.toByteArray()
    }

    // ================= DocxMeta =================

    @Test
    fun docxMetaParsesTitleAndCreator() {
        val m = DocxMeta.parse(
            coreXml("<dc:title>  长夜余烬  </dc:title><dc:creator>示例作者</dc:creator><cp:keywords>忽略</cp:keywords>")
        )
        assertEquals("长夜余烬", m.title)
        assertEquals("示例作者", m.author)
    }

    @Test
    fun docxMetaCollapsesWhitespaceAndDecodesUtf16Bom() {
        val text = """<?xml version="1.0" encoding="UTF-16"?>
<cp:coreProperties xmlns:cp="x" xmlns:dc="y"><dc:title>第一行
    第二行   第三段</dc:title><dc:creator>作者
甲</dc:creator></cp:coreProperties>"""
        val raw = ByteArray(2 + text.toByteArray(Charsets.UTF_16LE).size)
        raw[0] = 0xFF.toByte()
        raw[1] = 0xFE.toByte()
        text.toByteArray(Charsets.UTF_16LE).copyInto(raw, 2)
        val m = DocxMeta.parse(raw)
        assertEquals("第一行 第二行 第三段", m.title)
        assertEquals("作者 甲", m.author)
    }

    @Test
    fun docxMetaTakesFirstNonBlankCreatorAndIgnoresOtherFields() {
        val m = DocxMeta.parse(
            coreXml("<dc:title></dc:title><dc:subject>标题</dc:subject><dc:creator>  </dc:creator><dc:creator>乙</dc:creator><dc:creator>丙</dc:creator>")
        )
        assertEquals("", m.title)
        assertEquals("乙", m.author)
        val t = DocxMeta.parse(coreXml("<cp:keywords>不是书名</cp:keywords><dc:title>真书名</dc:title>"))
        assertEquals("真书名", t.title)
        assertEquals("", t.author)
    }

    @Test
    fun docxMetaHandlesNullEmptyAndBrokenBytes() {
        assertEquals(DocxMeta.Meta(), DocxMeta.parse(null))
        assertEquals(DocxMeta.Meta(), DocxMeta.parse(ByteArray(0)))
        val broken = DocxMeta.parse(byteArrayOf(0x00, 0x01, 0x02, 0x7F))
        assertEquals("", broken.title)
        assertEquals("", broken.author)
        // 没有 dc 字段的合法 XML 也不抛、返回空
        assertEquals(DocxMeta.Meta(), DocxMeta.parse("<root><other>书名</other></root>".toByteArray()))
    }

    @Test
    fun docxMetaCapsFieldLengthAt200() {
        val long = "长".repeat(260)
        val m = DocxMeta.parse(coreXml("<dc:title>$long</dc:title>"))
        assertEquals(DocxMeta.MAX_FIELD, m.title.length)
        assertEquals("长".repeat(DocxMeta.MAX_FIELD), m.title)
        // 限长在空白折叠之后：中间换行不会把上限撑破
        val mixed = DocxMeta.parse(coreXml("<dc:creator>${"a\n".repeat(300)}</dc:creator>"))
        assertTrue(mixed.author.length <= DocxMeta.MAX_FIELD)
        assertFalse(mixed.author.contains('\n'))
    }

    // ================= MobiExth =================

    @Test
    fun mobiExthParsesAuthorAndCoverOffset() {
        val author = "刘慈欣".toByteArray(Charsets.UTF_8)
        val r0 = record0(listOf(100 to author, 201 to le32(3), 204 to le32(1)))
        val info = MobiExth.parse(r0, headerLen = 32, exthFlags = MobiExth.FLAG_EXTH)
        assertEquals("刘慈欣", info.author)
        assertEquals(3, info.coverOffset)
    }

    @Test
    fun mobiExthDecodeTextStripsNulAndFallsBackToCharset() {
        // 尾部 NUL 去掉；UTF-8 BOM 与空白折叠
        val utf8 = "\uFEFF  作者  甲\u0000\u0000".toByteArray(Charsets.UTF_8)
        assertEquals("作者 甲", MobiExth.decodeText(utf8, 0, utf8.size))
        // GB18030 非合法 UTF-8 → 回退到书内编码
        val gbk = "鲁迅".toByteArray(Charset.forName("GB18030"))
        val r0 = record0(listOf(100 to (gbk + byteArrayOf(0, 0))))
        val info = MobiExth.parse(r0, headerLen = 32, exthFlags = MobiExth.FLAG_EXTH, fallbackCharset = Charset.forName("GB18030"))
        assertEquals("鲁迅", info.author)
        // 越界 / 空长度安全返回空串
        assertEquals("", MobiExth.decodeText(utf8, 0, 0))
        assertEquals("", MobiExth.decodeText(utf8, utf8.size - 1, 5))
    }

    @Test
    fun mobiExthSkipsAuthorOnceFoundAndToleratesEmptyRecords() {
        val r0 = record0(
            listOf(100 to "第一作者".toByteArray(Charsets.UTF_8), 100 to "第二作者".toByteArray(Charsets.UTF_8), 201 to le32(0))
        )
        val info = MobiExth.parse(r0, headerLen = 32, exthFlags = MobiExth.FLAG_EXTH)
        assertEquals("第一作者", info.author)
        assertEquals(0, info.coverOffset)

        val emptyAuthor = record0(listOf(100 to ByteArray(0)))
        val info2 = MobiExth.parse(emptyAuthor, headerLen = 32, exthFlags = MobiExth.FLAG_EXTH)
        assertEquals("", info2.author)
        assertEquals(-1, info2.coverOffset)
    }

    @Test
    fun mobiExthRejectsFlagOffBadMagicAndTruncatedInput() {
        val r0 = record0(listOf(100 to "作者".toByteArray(Charsets.UTF_8)))
        assertEquals(MobiExth.Info(), MobiExth.parse(r0, 32, exthFlags = 0L))
        assertEquals(MobiExth.Info(), MobiExth.parse(r0, 32, exthFlags = 0x2000L))
        val badMagic = record0(listOf(100 to "作者".toByteArray(Charsets.UTF_8)), magic = "EXTH".replace('X', 'Z'))
        assertEquals(MobiExth.Info(), MobiExth.parse(badMagic, 32, exthFlags = MobiExth.FLAG_EXTH))
        assertEquals(MobiExth.Info(), MobiExth.parse(r0, 0, exthFlags = MobiExth.FLAG_EXTH))
        assertEquals(MobiExth.Info(), MobiExth.parse(r0, r0.size + 10, exthFlags = MobiExth.FLAG_EXTH))
        // 记录长度越界 → 遍历立即停止，不越界读取
        val broken = record0(listOf(100 to "作者".toByteArray(Charsets.UTF_8)))
        broken[16 + 32 + 12 + 4] = 0x7F
        assertEquals(MobiExth.Info(), MobiExth.parse(broken, 32, exthFlags = MobiExth.FLAG_EXTH))
        // 超多记录数直接拒绝，防异常头卡死遍历
        val hugeCount = record0(listOf(100 to "作者".toByteArray(Charsets.UTF_8)))
        System.arraycopy(le32(999_999L), 0, hugeCount, 16 + 32 + 8, 4)
        assertEquals(MobiExth.Info(), MobiExth.parse(hugeCount, 32, exthFlags = MobiExth.FLAG_EXTH))
    }
}
