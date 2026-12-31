package com.dsh.comic.novel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * R54 / v0.14.18（D-01）：小说内嵌插图存储 + 三格式解析提取 + 占位序号对齐 纯 JVM 单测。
 *
 * 图字节用「魔数 + 填充」自造（识别只认魔数），不依赖外部版权素材。
 */
class NovelImagesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class ImageSink : ChapterSink {
        val texts = HashMap<Int, String>()
        val images = HashMap<Int, MutableMap<Int, ByteArray>>()
        override fun write(index: Int, text: String) {
            texts[index] = text
        }

        override fun image(index: Int, ordinal: Int, bytes: ByteArray) {
            images.getOrPut(index) { HashMap() }[ordinal] = bytes
        }
    }

    private fun png(): ByteArray =
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4, 5)

    private fun jpg(): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 5, 6, 7, 8)

    private fun gif(): ByteArray = "GIF89a-1234567".toByteArray()

    private fun webp(): ByteArray =
        "RIFF".toByteArray() + byteArrayOf(1, 2, 3, 4) + "WEBP".toByteArray() + byteArrayOf(9, 9)

    private fun bmp(): ByteArray = "BM0123456789".toByteArray()

    // ================= 魔数识别 =================

    @Test
    fun detectExtRecognizesCommonFormatsAndRejectsJunk() {
        assertEquals("png", NovelImages.detectExt(png()))
        assertEquals("jpg", NovelImages.detectExt(jpg()))
        assertEquals("gif", NovelImages.detectExt(gif()))
        assertEquals("webp", NovelImages.detectExt(webp()))
        assertEquals("bmp", NovelImages.detectExt(bmp()))
        assertNull(NovelImages.detectExt("not an image at all".toByteArray()))
        assertNull(NovelImages.detectExt(byteArrayOf(1, 2, 3)))
        // RIFF 但不是 WEBP（如 WAV）
        assertNull(NovelImages.detectExt("RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WAVE".toByteArray() + byteArrayOf(0, 0)))
    }

    // ================= 存储 =================

    @Test
    fun saveAndMapForKeepsOrdinalAlignmentOrder() {
        val cache = File(tmp.root, "book-cache")
        val p = png()
        val j = jpg()
        assertTrue(NovelImages.save(cache, 2, 0, p))
        assertTrue(NovelImages.save(cache, 2, 2, j))
        assertFalse("非法序号不写", NovelImages.save(cache, 2, -1, p))

        val map = NovelImages.mapFor(cache, 2)
        assertEquals(listOf(0, 2), map.keys.toList())
        assertArrayEquals(p, map[0]!!.readBytes())
        assertArrayEquals(j, map[2]!!.readBytes())
        // 缺失的序号 1 不补位：reader 按第 k 个占位找第 k 张
        assertNull(map[1])

        // 别的章互不干扰
        assertTrue(NovelImages.mapFor(cache, 3).isEmpty())
        assertTrue(NovelImages.save(cache, 3, 0, gif()))
        assertEquals(listOf(0), NovelImages.list(cache, 3).map { NovelImages.ordinalOf(it.name) })
        assertEquals(2, NovelImages.list(cache, 2).size)
        // fileFor 与 mapFor 一致
        assertNotNull(NovelImages.fileFor(cache, 2, 0))
        assertNull(NovelImages.fileFor(cache, 2, 1))
    }

    @Test
    fun saveRejectsBadBytesAndRespectsPerChapterCap() {
        val cache = File(tmp.root, "book-cache2")
        assertFalse("非图片字节不落盘", NovelImages.save(cache, 0, 0, "hello world, not image".toByteArray()))
        assertTrue(NovelImages.mapFor(cache, 0).isEmpty())

        // 序号 >= 单章上限直接拒绝
        assertFalse(NovelImages.save(cache, 0, NovelImages.MAX_IMAGES_PER_CHAPTER, png()))
        // 上限以内逐张写满
        for (i in 0 until NovelImages.MAX_IMAGES_PER_CHAPTER) {
            assertTrue("第 $i 张应可写", NovelImages.save(cache, 0, i, png()))
        }
        assertEquals(NovelImages.MAX_IMAGES_PER_CHAPTER, NovelImages.mapFor(cache, 0).size)
        // 已存在的序号可覆盖（重解析回填场景）
        assertTrue(NovelImages.save(cache, 0, 0, jpg()))
        assertEquals("jpg", NovelImages.detectExt(NovelImages.fileFor(cache, 0, 0)!!.readBytes()))
    }

    @Test
    fun saveRejectsOversizedImage() {
        val cache = File(tmp.root, "book-cache3")
        val huge = png() + ByteArray(NovelImages.MAX_IMAGE_BYTES)
        assertFalse(NovelImages.isSupported(huge))
        assertFalse(NovelImages.save(cache, 0, 0, huge))
        assertTrue(NovelImages.mapFor(cache, 0).isEmpty())
    }

    // ================= 占位工具 =================

    @Test
    fun placeholderOffsetsFindsAllInOrderAndMatchesCharCount() {
        val text = "开头[图片]中段[图片][图片]结尾"
        val offs = NovelText.placeholderOffsets(text)
        assertEquals(3, offs.size)
        for (i in offs) {
            assertEquals("[图片]", text.substring(i, i + NovelText.IMAGE_PLACEHOLDER.length))
        }
        // 占位符 "[图片]" 共 4 个字符：2 / 8 / 12，序号即列表下标
        assertEquals(listOf(2, 8, 12), offs)
        // 占位不计字数：6 个汉字（开头 / 中段 / 结尾）
        assertEquals(text.length - 3 * NovelText.IMAGE_PLACEHOLDER.length, NovelText.countChars(text))
        assertEquals(6, NovelText.countChars(text))
        assertTrue(NovelText.placeholderOffsets("没有图的普通正文").isEmpty())
        // 截断的半截占位不算
        assertTrue(NovelText.placeholderOffsets("残留[图片").isEmpty())
    }

    @Test
    fun htmlToTextPutsImagePlaceholderOnItsOwnLine() {
        val t = NovelText.htmlToText("<html><body><p>前文<img src='a.png'/>后文</p></body></html>")
        val lines = t.split('\n')
        assertTrue(lines.contains("[图片]"))
        assertEquals(1, NovelText.placeholderOffsets(t).size)
        assertTrue(t.contains("前文"))
        assertTrue(t.contains("后文"))
    }

    // ================= 解析器提取 =================

    private fun zipOf(entries: List<Pair<String, ByteArray>>, stored: Set<String> = emptySet()): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, bytes) in entries) {
                val e = ZipEntry(name)
                if (name in stored) {
                    e.method = ZipEntry.STORED
                    e.size = bytes.size.toLong()
                    e.compressedSize = bytes.size.toLong()
                    e.crc = CRC32().apply { update(bytes) }.value
                }
                zos.putNextEntry(e)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    @Test
    fun epubInlineImageSavedAtPlaceholderOrdinalAndMissingOneIsSkipped() {
        val p = png()
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val opf = """<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>图文书</dc:title></metadata><manifest><item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/><item id="i1" href="images/x.png" media-type="image/png"/></manifest><spine><itemref idref="c1"/></spine></package>"""
        val ch1 = """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>第一章 起</h1><p>文字一</p><p><img src="../images/x.png"/></p><p><img src="../images/missing.png"/></p><p>文字二</p></body></html>"""
        val zip = zipOf(
            listOf(
                "mimetype" to "application/epub+zip".toByteArray(),
                "META-INF/container.xml" to container.toByteArray(),
                "OEBPS/content.opf" to opf.toByteArray(),
                "OEBPS/text/ch1.xhtml" to ch1.toByteArray(),
                "OEBPS/images/x.png" to p,
            ),
            stored = setOf("mimetype"),
        )
        val f = File(tmp.root, "img.epub").apply { writeBytes(zip) }
        val sink = ImageSink()
        val r = EpubNovelParser.parse(f, sink)
        val text = sink.texts[0]!!
        assertEquals(2, NovelText.placeholderOffsets(text).size)
        // 第 0 张图落在序号 0；第 1 个 img 指向不存在的文件 → 不保存、也不占序号 1 的文件
        assertEquals(setOf(0), sink.images[0]!!.keys)
        assertArrayEquals(p, sink.images[0]!![0])
        // 字数口径不含占位
        assertEquals(NovelText.countChars(text), r.chapters[0].charCount)
    }

    @Test
    fun fb2InlineImageDecodesBinaryAtOrdinal() {
        val p = png()
        val b64 = Base64.getEncoder().encodeToString(p)
        val xml = """<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink"><description><title-info><book-title>图文书</book-title></title-info></description><body><section><title><p>第一章 起</p></title><p>文字一</p><image l:href="#pic1"/><p>文字二</p><image l:href="#nope"/><image l:href="#pic3"/></section></body><binary id="pic1" content-type="image/png">$b64</binary><binary id="pic3" content-type="image/jpeg">${Base64.getEncoder().encodeToString(jpg())}</binary></FictionBook>"""
        val f = File(tmp.root, "img.fb2").apply { writeBytes(xml.toByteArray()) }
        val sink = ImageSink()
        Fb2NovelParser.parse(f, sink)
        val text = sink.texts[0]!!
        assertEquals(3, NovelText.placeholderOffsets(text).size)
        // #nope 不存在：序号 1 缺失，但第三张仍落序号 2（不错位）
        assertEquals(setOf(0, 2), sink.images[0]!!.keys)
        assertArrayEquals(p, sink.images[0]!![0])
        assertArrayEquals(jpg(), sink.images[0]!![2])
    }

    @Test
    fun docxInlineImageResolvesRelAndKeepsOrdinalForMissingRel() {
        val p = png()
        val docXml = """<?xml version="1.0" encoding="utf-8"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><w:body><w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>第一章 起</w:t></w:r></w:p><w:p><w:r><w:t>文字一</w:t></w:r></w:p><w:p><w:r><w:drawing><a:blip r:embed="rId9"/></w:drawing></w:r></w:p><w:p><w:r><w:drawing><a:blip r:embed="rId404"/></w:drawing></w:r></w:p><w:p><w:r><w:t>文字二</w:t></w:r></w:p></w:body></w:document>"""
        val rels = """<?xml version="1.0" encoding="utf-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId9" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/image1.png"/></Relationships>"""
        val zip = zipOf(
            listOf(
                "word/document.xml" to docXml.toByteArray(),
                "word/_rels/document.xml.rels" to rels.toByteArray(),
                "word/media/image1.png" to p,
            )
        )
        val f = File(tmp.root, "img.docx").apply { writeBytes(zip) }
        val sink = ImageSink()
        DocxNovelParser.parse(f, sink)
        val text = sink.texts[0]!!
        assertEquals(2, NovelText.placeholderOffsets(text).size)
        assertEquals(setOf(0), sink.images[0]!!.keys)
        assertArrayEquals(p, sink.images[0]!![0])
        assertFalse(text.contains("图片内文字"))
    }

    @Test
    fun txtNovelHasNoInlineImages() {
        val f = File(tmp.root, "plain.txt").apply { writeBytes("第一章 起\n没有图片的正文，[图片]只是文字。\n".toByteArray()) }
        val sink = ImageSink()
        TxtNovelParser.parse(f, sink)
        assertTrue(sink.images.isEmpty())
    }
}
