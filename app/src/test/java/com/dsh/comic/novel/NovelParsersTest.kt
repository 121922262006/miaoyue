package com.dsh.comic.novel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 小说六格式解析器纯 JVM 单测（自造最小合法样本，不依赖外部版权文件）：
 * 编码探测 / 分章 / 懒加载偏移 / EPUB OPF+spine+封面 / FB2 嵌套 + binary /
 * DOCX 段落+标题 / MOBI(AZW3) 头 + PalmDOC LZ77 + EXTH 封面 + DRM 拒绝 / 魔数冲突。
 */
class NovelParsersTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class CaptureSink : ChapterSink {
        val chapters = HashMap<Int, String>()
        override fun write(index: Int, text: String) {
            chapters[index] = text
        }
    }

    private fun write(name: String, bytes: ByteArray): File {
        val f = File(tmp.root, name)
        f.writeBytes(bytes)
        return f
    }

    // ================= 注册表 / 魔数 =================

    @Test
    fun extOfHandlesCompoundFb2ZipAndCase() {
        assertEquals("fb2.zip", NovelParsers.extOf("Book.FB2.ZIP"))
        assertEquals("epub", NovelParsers.extOf("dir/My.Book.EPUB"))
        assertEquals("txt", NovelParsers.extOf("a.txt"))
        assertEquals("", NovelParsers.extOf("noext"))
    }

    @Test
    fun resolveUsesExtAndMagic() {
        val zip = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 0, 0)
        val txt = "第一章 开始\n正文".toByteArray()
        assertEquals(NovelFormat.TXT, NovelParsers.resolve("a.txt", txt)?.format)
        assertEquals(NovelFormat.EPUB, NovelParsers.resolve("a.epub", zip)?.format)
        assertEquals(NovelFormat.DOCX, NovelParsers.resolve("a.docx", zip)?.format)
        assertEquals(NovelFormat.FB2, NovelParsers.resolve("a.fb2.zip", zip)?.format)
        // 扩展名与魔数冲突：.epub 实际不是 zip → 不认领
        assertNull(NovelParsers.resolve("broken.epub", txt))
        // .txt 实际是 zip → TXT 解析器拒绝（魔数冲突）
        assertNull(NovelParsers.resolve("fake.txt", zip))
        // .fb2 但内容不是 XML（OLE/二进制）→ 不认领
        assertNull(NovelParsers.resolve("fake.fb2", byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0)))
    }

    @Test
    fun legacyDocIsRecognizedForFriendlyError() {
        val ole = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0, 0)
        assertTrue(NovelParsers.isLegacyDoc("old.doc", ole))
        assertFalse(NovelParsers.isLegacyDoc("old.txt", ole))
        assertTrue(NovelParsers.isOleHead(ole))
    }

    @Test
    fun mobiHeadCheckAndProbe() {
        val h = ByteArray(68)
        "BOOKMOBI".toByteArray().copyInto(h, 60)
        assertTrue(MobiNovelParser.isMobiHead(h))
        assertTrue(MobiNovelParser(NovelFormat.AZW3).probe("azw3", h))
        assertFalse(MobiNovelParser(NovelFormat.MOBI).probe("epub", h))
        h[66] = 'X'.code.toByte()
        assertFalse(MobiNovelParser.isMobiHead(h))
    }

    // ================= TXT =================

    @Test
    fun txtUtf8BomSplitsChaptersAndKeepsPreamble() {
        val text = "书名页\n第一章 开端\n正文一\n第二章 发展\n正文二"
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray(Charsets.UTF_8)
        val f = write("bom.txt", bytes)
        val sink = CaptureSink()
        val r = TxtNovelParser.parse(f, sink)
        assertEquals(NovelFormat.TXT, r.meta.format)
        assertEquals(TxtNovelParser.ENC_UTF8_BOM, r.meta.encoding)
        assertEquals(listOf("前言", "第一章 开端", "第二章 发展"), r.chapters.map { it.title })
        assertEquals(3, r.meta.chapterCount)
        assertEquals(3, r.chapters[0].charCount)
        assertEquals(3, r.chapters[1].charCount)
        assertTrue(r.chapters[1].ref is ChapterRef.TextOffset)
        assertEquals(0, sink.chapters.size) // TXT 不落缓存，只建偏移表
        assertEquals(r.chapters.sumOf { it.charCount }, r.meta.totalChars)

        val c1 = r.chapters[1].ref as ChapterRef.TextOffset
        val body1 = TxtNovelParser.readChapter(f, r.meta.encoding, c1.start, c1.end)
        assertEquals("正文一", body1)
        val c2 = r.chapters[2].ref as ChapterRef.TextOffset
        assertEquals("正文二", TxtNovelParser.readChapter(f, r.meta.encoding, c2.start, c2.end))
    }

    @Test
    fun txtGbkFallsBackToGb18030() {
        val text = "第一章 起点\n中文正文内容测试"
        val f = write("gbk.txt", text.toByteArray(Charset.forName("GB18030")))
        val r = TxtNovelParser.parse(f, CaptureSink())
        assertEquals(TxtNovelParser.ENC_GB18030, r.meta.encoding)
        val ref = r.chapters[0].ref as ChapterRef.TextOffset
        assertEquals("中文正文内容测试", TxtNovelParser.readChapter(f, r.meta.encoding, ref.start, ref.end))
    }

    @Test
    fun txtUtf16LeWithBom() {
        val text = "第一章 开始\n宽字符正文"
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val f = write("u16le.txt", bom + text.toByteArray(Charsets.UTF_16LE))
        val r = TxtNovelParser.parse(f, CaptureSink())
        assertEquals(TxtNovelParser.ENC_UTF16LE, r.meta.encoding)
        assertEquals(1, r.chapters.size)
        val ref = r.chapters[0].ref as ChapterRef.TextOffset
        assertEquals("宽字符正文", TxtNovelParser.readChapter(f, r.meta.encoding, ref.start, ref.end))
    }

    @Test
    fun txtNoTitleFallsBackToSingleChapter() {
        val f = write("plain.txt", "这是一段没有任何章节标题的纯文本。\n第二行。".toByteArray())
        val r = TxtNovelParser.parse(f, CaptureSink())
        assertEquals(1, r.chapters.size)
        assertEquals("正文", r.chapters[0].title)
        assertTrue(r.meta.totalChars > 0)
    }

    @Test
    fun txtTitleRuleRejectsLongLine() {
        val longLine = "第一章 " + "很长的句子".repeat(12)
        assertTrue(longLine.length > ChapterTitleRule.MAX_TITLE_LEN)
        assertFalse(ChapterTitleRule.isTitle(longLine))
        assertTrue(ChapterTitleRule.isTitle("第12章 归来"))
        assertTrue(ChapterTitleRule.isTitle("Chapter 12"))
        assertTrue(ChapterTitleRule.isTitle("番外 夏日"))
        assertFalse(ChapterTitleRule.isTitle("他说第三章还没写"))
        // 正文里出现「第三章」但不在行首 → 不算标题（正则 ^ 锚定）
        assertFalse(ChapterTitleRule.isTitle("这里提到第三章的情节，不是标题行"))
    }

    @Test
    fun txtEmptyOrWhitespaceFails() {
        val empty = write("empty.txt", ByteArray(0))
        try {
            TxtNovelParser.parse(empty, CaptureSink())
            fail("空文件应报错")
        } catch (e: NovelParseException) {
            assertTrue(e.message!!.contains("空"))
        }
        val spaces = write("spaces.txt", "   \n\n\t  ".toByteArray())
        try {
            TxtNovelParser.parse(spaces, CaptureSink())
            fail("纯空白应报错")
        } catch (e: NovelParseException) {
            assertTrue(e.message!!.contains("可读"))
        }
    }

    @Test
    fun txtLargeFileStreamsAndTruncatesHugeChapter() {
        // 1) 多章大文件：300 章 × ~3KB = ~1MB，流式解析只建偏移表
        val sb = StringBuilder()
        for (i in 1..300) {
            sb.append("第${i}章 标题$i\n")
            repeat(30) { sb.append("这是第${i}章的正文内容，用于验证流式分章不会把整本读进内存。\n") }
        }
        val big = write("big.txt", sb.toString().toByteArray(Charsets.UTF_8))
        val r = TxtNovelParser.parse(big, CaptureSink())
        assertEquals(300, r.chapters.size)
        assertEquals("第1章 标题1", r.chapters[0].title)
        assertEquals("第300章 标题300", r.chapters[299].title)
        val last = r.chapters[299].ref as ChapterRef.TextOffset
        val lastText = TxtNovelParser.readChapter(big, r.meta.encoding, last.start, last.end)
        assertTrue(lastText.startsWith("这是第300章的正文内容"))
        assertFalse(lastText.contains("（本章内容超过 1 MB"))

        // 2) 单章超 1MB：只读 1MB 并追加截断提示
        val huge = write("huge.txt", ("第一章 超长\n" + "字".repeat(500_000)).toByteArray(Charsets.UTF_8))
        val r2 = TxtNovelParser.parse(huge, CaptureSink())
        val ref = r2.chapters[0].ref as ChapterRef.TextOffset
        val text = TxtNovelParser.readChapter(huge, r2.meta.encoding, ref.start, ref.end)
        assertTrue(text.endsWith("（本章内容超过 1 MB，已截断显示）"))
        assertTrue(text.length <= TxtNovelParser.MAX_CHAPTER_BYTES + 40)
    }

    @Test
    fun txtHugeSingleLineIsCappedAndFollowingChaptersStillFound() {
        // 整行没有换行的超大行（网络抓的 TXT 常见毛病）：跨块累积有上限，不 OOM；
        // 这一行的章节边界仍按真实字节偏移记录，后面的章节照常分出来。
        val giant = "字".repeat(2_500_000) // ~7.5MB，单行
        val content = "第一章 巨行\n" + giant + "\n第二章 后续\n这是第二章正文。\n"
        val f = write("giantline.txt", content.toByteArray(Charsets.UTF_8))
        val r = TxtNovelParser.parse(f, CaptureSink())
        assertEquals(2, r.chapters.size)
        assertEquals("第一章 巨行", r.chapters[0].title)
        assertEquals("第二章 后续", r.chapters[1].title)

        val ref0 = r.chapters[0].ref as ChapterRef.TextOffset
        val text0 = TxtNovelParser.readChapter(f, r.meta.encoding, ref0.start, ref0.end)
        assertTrue(text0.endsWith("（本章内容超过 1 MB，已截断显示）"))
        // 字数口径与可见内容一致：只算到累积上限附近，不会把 250 万字全计进去
        assertTrue(
            "首章字数应被上限限制，实际 ${r.chapters[0].charCount}",
            r.chapters[0].charCount in 1..TxtNovelParser.MAX_LINE_BYTES,
        )

        val ref1 = r.chapters[1].ref as ChapterRef.TextOffset
        val text1 = TxtNovelParser.readChapter(f, r.meta.encoding, ref1.start, ref1.end)
        assertTrue(text1.contains("这是第二章正文"))
    }

    @Test
    fun txtSingleGiantLineWithoutAnyNewlineStillParses() {
        // 整本一行、没有任何换行：仍能出一个「正文」章，读取时按 1MB 截断
        val f = write("oneline.txt", "字".repeat(1_500_000).toByteArray(Charsets.UTF_8))
        val r = TxtNovelParser.parse(f, CaptureSink())
        assertEquals(1, r.chapters.size)
        assertEquals("正文", r.chapters[0].title)
        val ref = r.chapters[0].ref as ChapterRef.TextOffset
        val text = TxtNovelParser.readChapter(f, r.meta.encoding, ref.start, ref.end)
        assertTrue(text.endsWith("（本章内容超过 1 MB，已截断显示）"))
        assertTrue(text.length <= TxtNovelParser.MAX_CHAPTER_BYTES + 40)
    }

    // ================= 字数口径 / 纯工具 =================

    @Test
    fun countCharsIgnoresWhitespaceAndImagePlaceholders() {
        assertEquals(0, NovelText.countChars("  \n\t "))
        assertEquals(4, NovelText.countChars("你好世界"))
        assertEquals(4, NovelText.countChars("ab cd"))
        // [图片] 占位符整体不计字数
        assertEquals(2, NovelText.countChars("你好[图片]"))
        // emoji 按码点算 1 字（UTF-16 两个 char）
        assertEquals(1, NovelText.countChars("😀"))
        assertEquals("8500 字", NovelText.formatWords(8500))
        assertEquals("1 万字", NovelText.formatWords(10000))
        assertEquals("8.5 万字", NovelText.formatWords(85000))
        assertEquals(50, NovelText.percentOf(50, 100))
        assertEquals(0, NovelText.percentOf(5, 0))
        assertEquals(100, NovelText.percentOf(200, 100))
    }

    @Test
    fun htmlToTextKeepsBlocksAndImagePlaceholder() {
        val html = "<html><head><title>x</title><style>p{}</style></head><body>" +
            "<nav>目录导航</nav><h1>标题</h1><p>第一段</p><p>第二段<br/>换行</p>" +
            "<script>bad()</script><img src='a.png'/></body></html>"
        val t = NovelText.htmlToText(html)
        assertFalse(t.contains("目录导航"))
        assertFalse(t.contains("bad()"))
        assertTrue(t.contains("第一段"))
        assertTrue(t.contains("第二段"))
        assertTrue(t.contains("换行"))
        assertTrue(t.contains("[图片]"))
    }

    // ================= EPUB =================

    private fun epubBytes(
        title: String = "测试小说",
        extraEntries: List<Pair<String, ByteArray>> = emptyList(),
        cover: ByteArray? = null,
        withNav3: Boolean = false,
        linearNoCover: Boolean = false,
        linearNoAll: Boolean = false,
        guideCover: ByteArray? = null,
    ): ByteArray {
        val linear = if (linearNoAll) " linear=\"no\"" else ""
        val opf = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<package xmlns="http://www.idpf.org/2007/opf" version="3.0">""")
            append("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">""")
            append("<dc:title>$title</dc:title><dc:creator>作者甲</dc:creator>")
            if (cover != null) append("""<meta name="cover" content="cover-img"/>""")
            append("</metadata><manifest>")
            if (!withNav3) append("""<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""")
            if (withNav3) append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
            append("""<item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>""")
            append("""<item id="c2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>""")
            if (linearNoCover) append("""<item id="cov" href="text/cover.xhtml" media-type="application/xhtml+xml"/>""")
            if (cover != null) append("""<item id="cover-img" href="images/cover.jpg" media-type="image/jpeg"/>""")
            if (guideCover != null) append("""<item id="p1" href="images/p001.jpg" media-type="image/jpeg"/>""")
            append("</manifest><spine")
            if (!withNav3) append(" toc=\"ncx\"")
            append(">")
            if (linearNoCover) append("""<itemref idref="cov" linear="no"/>""")
            append("""<itemref idref="c1"$linear/><itemref idref="c2"$linear/></spine>""")
            // R107：只有 EPUB2 <guide><reference type="cover">（无 cover-image / meta cover / 文件名含 cover）
            if (guideCover != null) append("""<guide><reference type="cover" href="text/guide-cover.xhtml"/></guide>""")
            append("</package>")
        }
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val ncx = """<?xml version="1.0"?><ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap>
            <navPoint id="n1" playOrder="1"><navLabel><text>第一章 起</text></navLabel><content src="text/ch1.xhtml"/></navPoint>
            <navPoint id="n2" playOrder="2"><navLabel><text>第二章 承</text></navLabel><content src="text/ch2.xhtml"/></navPoint>
            </navMap></ncx>"""
        val nav = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><nav><ol>
            <li><a href="text/ch1.xhtml">第一章 起</a></li><li><a href="text/ch2.xhtml">第二章 承</a></li>
            </ol></nav></body></html>"""
        val ch1 = """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>第一章 起</h1><p>正文一</p><p>有图<img src="../images/x.png"/></p></body></html>"""
        val ch2 = """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>第二章 承</h1><p>正文二</p></body></html>"""
        val entries = ArrayList<Pair<String, ByteArray>>()
        entries.add("mimetype" to "application/epub+zip".toByteArray())
        entries.add("META-INF/container.xml" to container.toByteArray())
        entries.add("OEBPS/content.opf" to opf.toByteArray())
        if (!withNav3) entries.add("OEBPS/toc.ncx" to ncx.toByteArray())
        if (withNav3) entries.add("OEBPS/nav.xhtml" to nav.toByteArray())
        entries.add("OEBPS/text/ch1.xhtml" to ch1.toByteArray())
        entries.add("OEBPS/text/ch2.xhtml" to ch2.toByteArray())
        if (linearNoCover) {
            entries.add(
                "OEBPS/text/cover.xhtml" to
                    """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>封面页不应进正文</p></body></html>""".toByteArray()
            )
        }
        if (cover != null) entries.add("OEBPS/images/cover.jpg" to cover)
        if (guideCover != null) {
            entries.add(
                "OEBPS/text/guide-cover.xhtml" to
                    """<html xmlns="http://www.w3.org/1999/xhtml"><body><svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"><image xlink:href="../images/p001.jpg"/></svg></body></html>""".toByteArray()
            )
            entries.add("OEBPS/images/p001.jpg" to guideCover)
        }
        entries.addAll(extraEntries)
        return zipOf(entries, stored = setOf("mimetype"))
    }

    @Test
    fun epubParsesMetadataSpineTocAndCover() {
        val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val f = write("book.epub", epubBytes(cover = cover))
        val sink = CaptureSink()
        val r = EpubNovelParser.parse(f, sink)
        assertEquals(NovelFormat.EPUB, r.meta.format)
        assertEquals("测试小说", r.meta.title)
        assertEquals("作者甲", r.meta.author)
        assertEquals(2, r.meta.chapterCount)
        assertEquals(listOf("第一章 起", "第二章 承"), r.chapters.map { it.title })
        assertEquals(ChapterRef.ZipEntry("OEBPS/text/ch1.xhtml"), r.chapters[0].ref)
        assertNotNull(r.coverBytes)
        assertArrayEquals(cover, r.coverBytes)
        assertTrue(sink.chapters[0]!!.contains("正文一"))
        assertTrue(sink.chapters[0]!!.contains("[图片]"))
        assertTrue(sink.chapters[1]!!.contains("正文二"))
        assertEquals(r.chapters.sumOf { it.charCount }, r.meta.totalChars)
    }

    @Test
    fun epubGuideCoverPageFallbackWhenNoCoverPropertyMetaOrCoverName() {
        // R107：EPUB2 只写 <guide type="cover"> + cover.xhtml，图片流水名 images/p001.jpg
        // 旧实现三级回退全部落空 → coverBytes=null；新实现应通过封面页拿到图片
        val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 9, 8, 7, 6)
        val f = write("guide-cover.epub", epubBytes(guideCover = cover))
        val r = EpubNovelParser.parse(f, CaptureSink())
        assertNotNull("guide 封面页里的图片应被识别为封面", r.coverBytes)
        assertArrayEquals(cover, r.coverBytes)
        assertEquals(listOf("第一章 起", "第二章 承"), r.chapters.map { it.title })
    }

    @Test
    fun epub3NavTocAndFallbackHeadingTitle() {
        val f = write("book3.epub", epubBytes(withNav3 = true))
        val r = EpubNovelParser.parse(f, CaptureSink())
        assertEquals(listOf("第一章 起", "第二章 承"), r.chapters.map { it.title })
        // 不带 NCX 也能解析（EPUB3 nav）
        assertNull(r.coverBytes)
    }

    @Test
    fun epubEncryptedOrBrokenFailsWithFriendlyMessage() {
        val enc = write(
            "enc.epub",
            epubBytes(extraEntries = listOf("META-INF/encryption.xml" to "<encryption/>".toByteArray())),
        )
        try {
            EpubNovelParser.parse(enc, CaptureSink())
            fail("加密 EPUB 应失败")
        } catch (e: NovelParseException) {
            assertEquals("EPUB 已加密或文件损坏，暂不支持", e.message)
        }
        val broken = write("broken.epub", "PK\u0003\u0004not a real zip".toByteArray())
        try {
            EpubNovelParser.parse(broken, CaptureSink())
            fail("损坏 zip 应失败")
        } catch (e: NovelParseException) {
            assertEquals("EPUB 已加密或文件损坏，暂不支持", e.message)
        }
    }

    @Test
    fun epubMultipleRootfilesPickExistingPackagePath() {
        // R109：首个 rootfile 指向不存在的 OPF（旧实现直接判损坏），应跳到实际存在的 OPF
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>
            <rootfile full-path="OEBPS/missing.opf" media-type="application/oebps-package+xml"/>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
            </rootfiles></container>"""
        val opf = """<?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:title>多包 EPUB</dc:title></metadata><manifest>
            <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
            <spine><itemref idref="c1"/></spine></package>"""
        val ch1 = """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>唯一章</h1><p>正文内容</p></body></html>"""
        val f = write(
            "multi-root.epub",
            zipOf(
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(),
                    "META-INF/container.xml" to container.toByteArray(),
                    "OEBPS/content.opf" to opf.toByteArray(),
                    "OEBPS/text/ch1.xhtml" to ch1.toByteArray(),
                ),
                stored = setOf("mimetype"),
            ),
        )
        val r = EpubNovelParser.parse(f, CaptureSink())
        assertEquals("多包 EPUB", r.meta.title)
        assertEquals(listOf("唯一章"), r.chapters.map { it.title })
    }

    @Test
    fun epubWithoutSpineFailsEmpty() {
        val container = """<container><rootfiles><rootfile full-path="a.opf"/></rootfiles></container>"""
        val opf = """<package version="3.0"><metadata><title>空书</title></metadata><manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/></manifest><spine></spine></package>"""
        val f = write(
            "empty.epub",
            zipOf(
                listOf(
                    "META-INF/container.xml" to container.toByteArray(),
                    "a.opf" to opf.toByteArray(),
                    "a.xhtml" to "<html><body><p>不进 spine</p></body></html>".toByteArray(),
                )
            ),
        )
        try {
            EpubNovelParser.parse(f, CaptureSink())
            fail("空 spine 应失败")
        } catch (e: NovelParseException) {
            assertEquals("没有找到章节内容", e.message)
        }
    }

    // ================= FB2 =================

    private fun fb2Xml(coverBytes: ByteArray? = null): String {
        val binary = if (coverBytes != null) {
            val b64 = Base64.getEncoder().encodeToString(coverBytes)
            """<binary id="cover" content-type="image/png">$b64</binary>"""
        } else ""
        return """<?xml version="1.0" encoding="utf-8"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
<description><title-info>
<book-title>三体测试</book-title>
<author><first-name>刘</first-name><last-name>慈欣</last-name></author>
${if (coverBytes != null) """<coverpage><image l:href="#cover"/></coverpage>""" else ""}
</title-info></description>
<body>
<section><title><p>第一章 科学边界</p></title><p>正文第一段。</p><image l:href="#img1"/><empty-line/><p>第二段。</p>
  <section><title><p>小节一</p></title><p>嵌套正文。</p></section>
</section>
<section><title><p>第二章 台球</p></title><p>另一个世界。</p></section>
</body>
$binary
</FictionBook>"""
    }

    @Test
    fun fb2ParsesMetadataNestedSectionsAndBinaryCover() {
        val cover = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 1, 2)
        val f = write("book.fb2", fb2Xml(cover).toByteArray(Charsets.UTF_8))
        val sink = CaptureSink()
        val r = Fb2NovelParser.parse(f, sink)
        assertEquals(NovelFormat.FB2, r.meta.format)
        assertEquals("三体测试", r.meta.title)
        assertEquals("刘 慈欣", r.meta.author)
        // 第一章、嵌套小节、第二章（嵌套 section 单独成章）
        assertEquals(3, r.chapters.size)
        assertEquals("第一章 科学边界", r.chapters[0].title)
        assertEquals("小节一", r.chapters[1].title)
        assertEquals("第二章 台球", r.chapters[2].title)
        assertTrue(r.chapters[0].ref is ChapterRef.InlineRange)
        assertTrue(sink.chapters[0]!!.contains("正文第一段"))
        assertTrue(sink.chapters[0]!!.contains("[图片]"))
        assertTrue(sink.chapters[0]!!.contains("第二段"))
        assertNotNull(r.coverBytes)
        assertArrayEquals(cover, r.coverBytes)
    }

    @Test
    fun fb2ZipWrapperUsesZipEntryRefs() {
        val f = write("book.fb2.zip", zipOf(listOf("inside.fb2" to fb2Xml().toByteArray())))
        val r = Fb2NovelParser.parse(f, CaptureSink())
        assertEquals(3, r.chapters.size)
        assertEquals(ChapterRef.ZipEntry("inside.fb2"), r.chapters[0].ref)
        assertNull(r.coverBytes)
    }

    @Test
    fun fb2Base64DecoderHandlesStandardUrlSafePaddingAndInvalid() {
        assertArrayEquals("PNG".toByteArray(), Fb2NovelParser.decodeBase64("UE5H"))
        assertArrayEquals("RGBA".toByteArray(), Fb2NovelParser.decodeBase64("UkdCQQ=="))
        assertArrayEquals(byteArrayOf(0xFB.toByte(), 0xFF.toByte()), Fb2NovelParser.decodeBase64("-_8="))
        assertArrayEquals(byteArrayOf(0xFB.toByte(), 0xFF.toByte()), Fb2NovelParser.decodeBase64("+/8="))
        assertNull(Fb2NovelParser.decodeBase64(""))
        assertNull(Fb2NovelParser.decodeBase64("!!!!"))
    }

    @Test
    fun fb2NotFictionBookIsRejected() {
        val f = write("bad.fb2", "<root><x>不是 FB2</x></root>".toByteArray())
        try {
            Fb2NovelParser.parse(f, CaptureSink())
            fail("非 FB2 根元素应失败")
        } catch (e: NovelParseException) {
            assertEquals("文件不是有效的 FB2 电子书", e.message)
        }
    }

    // ================= DOCX =================

    private fun docxBytes(
        documentXml: String,
        media: Pair<String, ByteArray>? = null,
        coreXml: ByteArray? = null,
    ): ByteArray {
        val entries = ArrayList<Pair<String, ByteArray>>()
        entries.add("[Content_Types].xml" to "<Types/>".toByteArray())
        entries.add("word/document.xml" to documentXml.toByteArray(Charsets.UTF_8))
        if (coreXml != null) entries.add("docProps/core.xml" to coreXml)
        if (media != null) entries.add(media)
        return zipOf(entries)
    }

    @Test
    fun docxParsesHeadingsParagraphsAndInlineImage() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
<w:p><w:r><w:t>扉页文字</w:t></w:r></w:p>
<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>第一章 开端</w:t></w:r></w:p>
<w:p><w:r><w:t>正文第一段</w:t><w:br/><w:t>换行后</w:t></w:r></w:p>
<w:p><w:r><w:drawing><w:t>图片内文字不应出现</w:t></w:drawing></w:r></w:p>
<w:p><w:pPr><w:outlineLvl w:val="0"/></w:pPr><w:r><w:t>第二章 发展</w:t></w:r></w:p>
<w:p><w:r><w:t>第二段</w:t></w:r></w:p>
</w:body></w:document>"""
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3, 4, 9)
        val f = write("book.docx", docxBytes(xml, "word/media/cover.png" to png))
        val sink = CaptureSink()
        val r = DocxNovelParser.parse(f, sink)
        assertEquals(NovelFormat.DOCX, r.meta.format)
        assertEquals(listOf("前言", "第一章 开端", "第二章 发展"), r.chapters.map { it.title })
        assertTrue(sink.chapters[0]!!.contains("扉页文字"))
        assertTrue(sink.chapters[1]!!.contains("正文第一段"))
        assertTrue(sink.chapters[1]!!.contains("换行后"))
        assertTrue(sink.chapters[1]!!.contains("[图片]"))
        assertFalse(sink.chapters[1]!!.contains("图片内文字"))
        assertEquals("第二段", sink.chapters[2])
        assertArrayEquals(png, r.coverBytes)
    }

    @Test
    fun docxWithoutHeadingsChunksIntoOneChapterWhenShort() {
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
<w:p><w:r><w:t>第一段</w:t></w:r></w:p>
<w:p><w:r><w:t>第二段</w:t></w:r></w:p>
</w:body></w:document>"""
        val r = DocxNovelParser.parse(write("plain.docx", docxBytes(xml)), CaptureSink())
        assertEquals(1, r.chapters.size)
        assertEquals("正文", r.chapters[0].title)
    }

    @Test
    fun docxReadsCorePropertiesTitleAndAuthor() {
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
<w:p><w:r><w:t>正文段落</w:t></w:r></w:p>
</w:body></w:document>"""
        val core = """<?xml version="1.0" encoding="UTF-8"?>
<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:title>长夜余烬</dc:title><dc:creator>示例作者</dc:creator><cp:keywords>忽略</cp:keywords>
</cp:coreProperties>""".toByteArray(Charsets.UTF_8)
        val withMeta = DocxNovelParser.parse(write("meta.docx", docxBytes(xml, coreXml = core)), CaptureSink())
        assertEquals("长夜余烬", withMeta.meta.title)
        assertEquals("示例作者", withMeta.meta.author)
        val plain = DocxNovelParser.parse(write("nometa.docx", docxBytes(xml)), CaptureSink())
        assertEquals("", plain.meta.title)
        assertEquals("", plain.meta.author)
    }

    @Test
    fun docxMissingDocumentXmlOrEmptyFails() {
        val noDoc = write("nodoc.docx", zipOf(listOf("word/other.xml" to "<x/>".toByteArray())))
        try {
            DocxNovelParser.parse(noDoc, CaptureSink())
            fail("缺 document.xml 应失败")
        } catch (e: NovelParseException) {
            assertEquals("不是有效的 DOCX（缺少正文文档）", e.message)
        }
        val emptyDoc = write("emptydoc.docx", docxBytes("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body></w:body></w:document>"""))
        try {
            DocxNovelParser.parse(emptyDoc, CaptureSink())
            fail("空正文应失败")
        } catch (e: NovelParseException) {
            assertEquals("没有找到章节内容", e.message)
        }
    }

    // ================= MOBI / AZW3 =================

    private fun buildMobi(
        text: String,
        title: String = "测试 MOBI",
        compression: Int = 1,
        encoding: Long = 65001L,
        encryption: Int = 0,
        cover: ByteArray? = null,
        payload: ByteArray? = null,
        author: String? = null,
    ): ByteArray {
        val charset: Charset = MobiNovelParser.charsetForEncoding(encoding)
        val textBytes = payload ?: text.toByteArray(charset)
        val headerLen = 232
        val exthEntries = ArrayList<Pair<Int, ByteArray>>()
        if (cover != null) exthEntries.add(201 to le32(0L))
        if (author != null) exthEntries.add(100 to author.toByteArray(Charsets.UTF_8))
        val exthSize = 12 + exthEntries.sumOf { 8 + it.second.size }
        val exthBase = 16 + headerLen
        val titleBytes = title.toByteArray(charset)
        val fullNameOffset = exthBase + exthSize
        val r0 = ByteArray(fullNameOffset + titleBytes.size + 4)
        putLe16(r0, 0, compression)
        putLe32(r0, 4, textBytes.size.toLong())
        putLe16(r0, 8, 1) // 文本 record 数
        putLe16(r0, 12, encryption)
        "MOBI".toByteArray(Charsets.US_ASCII).copyInto(r0, 16)
        putLe32(r0, 20, headerLen.toLong())
        putLe32(r0, 28, encoding)
        putLe32(r0, 0x54, fullNameOffset.toLong())
        putLe32(r0, 0x58, titleBytes.size.toLong())
        putLe32(r0, 0x6C, if (cover != null) 2L else 0xFFFFFFFFL)
        putLe32(r0, 0x80, 0x40L) // EXTH flags
        if (exthEntries.isNotEmpty()) {
            "EXTH".toByteArray(Charsets.US_ASCII).copyInto(r0, exthBase)
            putLe32(r0, exthBase + 4, exthSize.toLong())
            putLe32(r0, exthBase + 8, exthEntries.size.toLong())
            var p = exthBase + 12
            for ((type, data) in exthEntries) {
                putLe32(r0, p, type.toLong())
                putLe32(r0, p + 4, (8 + data.size).toLong())
                data.copyInto(r0, p + 8)
                p += 8 + data.size
            }
        }
        titleBytes.copyInto(r0, fullNameOffset)

        val records = ArrayList<ByteArray>()
        records.add(r0)
        records.add(textBytes)
        if (cover != null) records.add(cover)

        val numRecords = records.size
        val headerSize = 78 + numRecords * 8
        val out = ByteArrayOutputStream()
        val palm = ByteArray(78)
        palm[0] = 't'.code.toByte()
        "BOOKMOBI".toByteArray(Charsets.US_ASCII).copyInto(palm, 60)
        putLe16(palm, 76, numRecords)
        out.write(palm)
        var offset = headerSize
        val table = ByteArray(numRecords * 8)
        for (i in 0 until numRecords) {
            putLe32(table, i * 8, offset.toLong())
            offset += records[i].size
        }
        out.write(table)
        for (r in records) out.write(r)
        return out.toByteArray()
    }

    @Test
    fun mobiUncompressedParsesTitleChaptersAndExthCover() {
        val text = "第一章 起始\n正文内容甲\n第二章 继续\n正文内容乙"
        val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val f = write("book.mobi", buildMobi(text, title = "测试 MOBI", cover = cover))
        val sink = CaptureSink()
        val r = MobiNovelParser(NovelFormat.MOBI).parse(f, sink)
        assertEquals(NovelFormat.MOBI, r.meta.format)
        assertEquals("测试 MOBI", r.meta.title)
        assertEquals(listOf("第一章 起始", "第二章 继续"), r.chapters.map { it.title })
        assertTrue(r.chapters[0].ref is ChapterRef.RecordRange)
        assertEquals("正文内容甲", sink.chapters[0])
        assertEquals("正文内容乙", sink.chapters[1])
        assertNotNull(r.coverBytes)
        assertArrayEquals(cover, r.coverBytes)
    }

    @Test
    fun mobiReadsAuthorFromExthRecord() {
        val f = write("author.mobi", buildMobi("第一章 开始\n正文内容", title = "三体", author = "刘慈欣"))
        val r = MobiNovelParser(NovelFormat.MOBI).parse(f, CaptureSink())
        assertEquals("三体", r.meta.title)
        assertEquals("刘慈欣", r.meta.author)
    }

    @Test
    fun azw3FlagAndHtmlBodyInsideMobi() {
        val html = "<html><body><h1>第一章 来客</h1><p>你好，世界。</p><img src='x'/></body></html>"
        val f = write("book.azw3", buildMobi(html, title = "AZW3 书"))
        val r = MobiNovelParser(NovelFormat.AZW3).parse(f, CaptureSink())
        assertEquals(NovelFormat.AZW3, r.meta.format)
        assertEquals("AZW3 书", r.meta.title)
        assertTrue(r.chapters.isNotEmpty())
        assertEquals("第一章 来客", r.chapters[0].title)
    }

    @Test
    fun mobiCompressedUsesPalmDocLiterals() {
        val payload = "Chapter 1\nHello world.".toByteArray(Charsets.UTF_8)
        val f = write("comp.mobi", buildMobi("", compression = 2, payload = payload))
        val sink = CaptureSink()
        val r = MobiNovelParser(NovelFormat.MOBI).parse(f, sink)
        assertEquals(listOf("Chapter 1"), r.chapters.map { it.title })
        assertEquals("Hello world.", sink.chapters[0])
    }

    @Test
    fun mobiDrmAndUnsupportedCompressionAreRejected() {
        val drm = write("drm.mobi", buildMobi("第一章\n正文", encryption = 2))
        try {
            MobiNovelParser(NovelFormat.MOBI).parse(drm, CaptureSink())
            fail("DRM 应被拒绝")
        } catch (e: NovelParseException) {
            assertEquals(MobiNovelParser.FAIL_DRM, e.message)
        }
        val huff = write("huff.mobi", buildMobi("第一章\n正文", compression = 17480))
        try {
            MobiNovelParser(NovelFormat.MOBI).parse(huff, CaptureSink())
            fail("HUFF/CDIC 压缩应明确拒绝")
        } catch (e: NovelParseException) {
            assertEquals(MobiNovelParser.FAIL_BROKEN, e.message)
        }
    }

    @Test
    fun palmDocDecompressHandlesLiteralsBackrefsSpaceAndZero() {
        // 字面量 + 回指：'A'(0x41) 'B'(0x42) 然后 dist=2,len=4 → "ABABAB"
        val pair = (2 shl 3) or 1
        val src = byteArrayOf(0x41, 0x42, (0x80 or (pair ushr 8)).toByte(), (pair and 0xFF).toByte())
        assertEquals("ABABAB", String(MobiNovelParser.palmDocDecompress(src), Charsets.US_ASCII))
        // 0x00 → 0x00；0xC1 → 空格 + 'A'；0x01 → 后 1 字节原样复制
        val src2 = byteArrayOf(0x00, 0xC1.toByte(), 0x01, 0x5A)
        assertArrayEquals(byteArrayOf(0x00, ' '.code.toByte(), 'A'.code.toByte(), 0x5A), MobiNovelParser.palmDocDecompress(src2))
    }

    // ================= 工具：字节/zip =================

    private fun zipOf(entries: List<Pair<String, ByteArray>>, stored: Set<String> = emptySet()): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, data) in entries) {
                val e = ZipEntry(name)
                if (name in stored) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.compressedSize = data.size.toLong()
                    val crc = CRC32()
                    crc.update(data)
                    e.crc = crc.value
                }
                zos.putNextEntry(e)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun putLe16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putLe32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun le32(v: Long): ByteArray {
        val b = ByteArray(4)
        putLe32(b, 0, v)
        return b
    }

    // ---- R5（v0.13.470）：MOBI 编码 / EPUB 损坏章节 / 原始偏移↔字数口径 ----

    @Test
    fun charsBeforeMatchesCharCountAndIgnoresWhitespaceAndPlaceholders() {
        val raw = "第一段。\n\n  第二段[图片]收尾。\n"
        assertEquals(0, NovelText.charsBefore(raw, 0))
        assertEquals(NovelText.countChars(raw), NovelText.charsBefore(raw, raw.length))
        assertEquals(NovelText.countChars(raw), NovelText.charsBefore(raw, raw.length + 50))
        // 截到「收尾」之前：4（第一段。）+ 3（第二段）＝7；换行/空格/[图片] 都不计
        val cut = raw.indexOf("收尾")
        assertEquals(7, NovelText.charsBefore(raw, cut))
    }

    @Test
    fun rawOffsetForCharsIsInverseOfCharsBefore() {
        val raw = "甲乙。\n\n丙丁[图片]戊己😀\n庚"
        val total = NovelText.countChars(raw)
        assertEquals(0, NovelText.rawOffsetForChars(raw, 0))
        assertEquals(0, NovelText.rawOffsetForChars(raw, -3))
        assertEquals(raw.length, NovelText.rawOffsetForChars(raw, total + 99))
        var prev = 0
        for (k in 1..total) {
            val idx = NovelText.rawOffsetForChars(raw, k)
            assertTrue("原始下标应单调递增：k=$k idx=$idx prev=$prev", idx >= prev)
            assertEquals("k=$k 反算字数应回到 k", k, NovelText.charsBefore(raw, idx))
            prev = idx
        }
    }

    @Test
    fun mobiTextEncodingSelectsCommonCharsets() {
        assertEquals("UTF-8", MobiNovelParser.charsetForEncoding(65001L).name())
        assertEquals("windows-1252", MobiNovelParser.charsetForEncoding(1252L).name())
        assertEquals("GB18030", MobiNovelParser.charsetForEncoding(936L).name())
        assertEquals("Shift_JIS", MobiNovelParser.charsetForEncoding(932L).name())
        assertEquals("Big5", MobiNovelParser.charsetForEncoding(950L).name())
        assertEquals("EUC-KR", MobiNovelParser.charsetForEncoding(949L).name())
        assertEquals("windows-1251", MobiNovelParser.charsetForEncoding(1251L).name())
        // 未知编码保持旧兜底，绝不抛异常
        assertEquals("windows-1252", MobiNovelParser.charsetForEncoding(12345L).name())
    }

    @Test
    fun mobiGbkEncodedBookDecodesTitleAndBody() {
        // 老中文 MOBI 常见 textEncoding=936（GBK）：以前除 65001 外一律按 windows-1252 → 乱码
        val f = write("gbk.mobi", buildMobi("第一章 起始\n正文内容甲", title = "中文书名", encoding = 936L))
        val sink = CaptureSink()
        val r = MobiNovelParser(NovelFormat.MOBI).parse(f, sink)
        assertEquals("中文书名", r.meta.title)
        assertEquals(listOf("第一章 起始"), r.chapters.map { it.title })
        assertEquals("正文内容甲", sink.chapters[0])
    }

    /** 把 zip 里指定条目的压缩方法改成不支持的 method（本地头 + 中央目录都改），模拟损坏条目。 */
    private fun corruptEntryMethod(zip: ByteArray, name: String, method: Int): ByteArray {
        val out = zip.copyOf()
        val target = name.toByteArray(Charsets.US_ASCII)
        for (i in 0..out.size - target.size) {
            var match = true
            for (k in target.indices) if (out[i + k] != target[k]) { match = false; break }
            if (!match) continue
            // 本地头：签名 0..3，压缩方法在 +8，名字在 +30
            if (i >= 30 && out[i - 30] == 'P'.code.toByte() && out[i - 29] == 'K'.code.toByte() &&
                out[i - 28] == 3.toByte() && out[i - 27] == 4.toByte()
            ) {
                out[i - 22] = (method and 0xFF).toByte()
                out[i - 21] = ((method shr 8) and 0xFF).toByte()
            }
            // 中央目录：签名 0..3，压缩方法在 +10，名字在 +46（48 处长度是文件名长度）
            if (i >= 46 && out[i - 46] == 'P'.code.toByte() && out[i - 45] == 'K'.code.toByte() &&
                out[i - 44] == 1.toByte() && out[i - 43] == 2.toByte()
            ) {
                out[i - 36] = (method and 0xFF).toByte()
                out[i - 35] = ((method shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    @Test
    fun epubCorruptChapterEntryFailsInsteadOfSilentlyDroppingChapter() {
        // 第 2 章条目在 zip 里但压缩方式 12（bzip2）不被 NovelZip 支持：以前 z.read 吞成 null → continue
        // 静默少一章且导入成功；现在必须按文件损坏失败，不能悄悄丢章
        val broken = corruptEntryMethod(epubBytes(), "OEBPS/text/ch2.xhtml", 12)
        val f = write("corrupt-ch2.epub", broken)
        try {
            EpubNovelParser.parse(f, CaptureSink())
            fail("损坏章节应抛错，不能静默少一章")
        } catch (e: NovelParseException) {
            assertEquals("EPUB 已加密或文件损坏，暂不支持", e.message)
        }
    }
    // ---- R6（v0.13.471）：XML 声明编码 / 无 BOM UTF-16 / linear=no / 空章 / ZIP 名称与 CRC ----

    @Test
    fun epubXmlDeclaredEncodingDecodesGbkMetadataAndChapters() {
        val gbk = Charset.forName("GBK")
        val container = """<?xml version="1.0" encoding="GBK"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val opf = """<?xml version="1.0" encoding="GBK"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>中文书名</dc:title><dc:creator>作者乙</dc:creator></metadata><manifest><item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>"""
        val ch = """<?xml version="1.0" encoding="GBK"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h1>第一章 开端</h1><p>中文正文内容</p></body></html>"""
        val f = write(
            "gbk.epub",
            zipOf(
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(),
                    "META-INF/container.xml" to container.toByteArray(gbk),
                    "OEBPS/content.opf" to opf.toByteArray(gbk),
                    "OEBPS/text/ch1.xhtml" to ch.toByteArray(gbk),
                ),
                stored = setOf("mimetype"),
            ),
        )
        val sink = CaptureSink()
        val r = EpubNovelParser.parse(f, sink)
        assertEquals("中文书名", r.meta.title)
        assertEquals("作者乙", r.meta.author)
        assertEquals(1, r.chapters.size)
        assertEquals("第一章 开端", r.chapters[0].title)
        assertTrue(sink.chapters[0]!!.contains("中文正文内容"))
    }

    @Test
    fun fb2Windows1251XmlDeclarationIsDecoded() {
        val xml = """<?xml version="1.0" encoding="windows-1251"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
<description><title-info><book-title>Книга</book-title>
<author><first-name>Лев</first-name><last-name>Толстой</last-name></author></title-info></description>
<body><section><title><p>Глава</p></title><p>Текст главы.</p></section></body>
</FictionBook>"""
        val cp1251 = Charset.forName("windows-1251")
        val f = write("ru.fb2", xml.toByteArray(cp1251))
        val sink = CaptureSink()
        val r = Fb2NovelParser.parse(f, sink)
        assertEquals("Книга", r.meta.title)
        assertEquals("Лев Толстой", r.meta.author)
        assertEquals(1, r.chapters.size)
        assertEquals("Глава", r.chapters[0].title)
        assertTrue(sink.chapters[0]!!.contains("Текст главы"))
    }

    @Test
    fun txtNoBomUtf16LeAndBeAreDetectedAndReadable() {
        val content = "第一章 开始\n这是正文内容。\n第二章 继续\n第二段内容。\n"
        val cases = listOf(
            Charsets.UTF_16LE to TxtNovelParser.ENC_UTF16LE_NOBOM,
            Charsets.UTF_16BE to TxtNovelParser.ENC_UTF16BE_NOBOM,
        )
        for ((charset, expectedEncoding) in cases) {
            val f = write("nobom-${charset.name()}.txt", content.toByteArray(charset))
            val r = TxtNovelParser.parse(f, CaptureSink())
            assertEquals(expectedEncoding, r.meta.encoding)
            assertEquals(2, r.chapters.size)
            assertEquals("第一章 开始", r.chapters[0].title)
            val ref0 = r.chapters[0].ref as ChapterRef.TextOffset
            val text0 = TxtNovelParser.readChapter(f, r.meta.encoding, ref0.start, ref0.end)
            assertTrue("LE/BE 正文不能乱码：$text0", text0.contains("这是正文内容"))
            val ref1 = r.chapters[1].ref as ChapterRef.TextOffset
            val text1 = TxtNovelParser.readChapter(f, r.meta.encoding, ref1.start, ref1.end)
            assertTrue("第二章正文不能丢：$text1", text1.contains("第二段内容"))
            assertEquals(0, TxtNovelParser.bomLen(r.meta.encoding!!))
        }
    }

    @Test
    fun epubSkipsLinearNoSpineItems() {
        val f = write("linear.epub", epubBytes(linearNoCover = true))
        val r = EpubNovelParser.parse(f, CaptureSink())
        assertEquals("linear=no 的封面页不应进正文", listOf("第一章 起", "第二章 承"), r.chapters.map { it.title })
        // 整本 spine 都标 linear=no 的不规范书：退回全收，别变成空书
        val allNo = write("all-no.epub", epubBytes(linearNoAll = true))
        val r2 = EpubNovelParser.parse(allNo, CaptureSink())
        assertEquals(2, r2.chapters.size)
    }

    @Test
    fun epubHrefWithLiteralPlusResolvesMatchingZipEntry() {
        // R106：OPF/nav href 里的字面 '+' 不能被当表单空格解码，否则 OEBPS/text/ch+1.xhtml 找不到
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val opf = """<?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
            <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>加号书</dc:title></metadata>
            <manifest>
              <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
              <item id="c1" href="text/ch+1.xhtml" media-type="application/xhtml+xml"/>
            </manifest>
            <spine><itemref idref="c1"/></spine></package>"""
        val nav = """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
            <nav epub:type="toc"><ol><li><a href="text/ch+1.xhtml">第一章 加号</a></li></ol></nav>
            </body></html>"""
        val ch = """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>内嵌标题</h1><p>加号章节正文</p></body></html>"""
        val f = write(
            "plus.epub",
            zipOf(
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(),
                    "META-INF/container.xml" to container.toByteArray(),
                    "OEBPS/content.opf" to opf.toByteArray(),
                    "OEBPS/nav.xhtml" to nav.toByteArray(),
                    "OEBPS/text/ch+1.xhtml" to ch.toByteArray(),
                ),
                stored = setOf("mimetype"),
            ),
        )
        val sink = CaptureSink()
        val r = EpubNovelParser.parse(f, sink)
        assertEquals(1, r.chapters.size)
        assertEquals("第一章 加号", r.chapters[0].title)
        assertEquals(ChapterRef.ZipEntry("OEBPS/text/ch+1.xhtml"), r.chapters[0].ref)
        assertTrue(sink.chapters[0]!!.contains("加号章节正文"))
    }

    @Test
    fun epub3NavIgnoresLandmarksWhenTocNavPresent() {
        // R106：landmarks 辅助导航指向同一章时不得覆盖 toc 的章节标题
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val opf = """<?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
            <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>导航书</dc:title></metadata>
            <manifest>
              <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
              <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
            </manifest>
            <spine><itemref idref="c1"/></spine></package>"""
        val nav = """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
            <nav epub:type="toc"><ol><li><a href="text/ch1.xhtml">第一章 正题</a></li></ol></nav>
            <nav epub:type="landmarks"><ol><li><a href="text/ch1.xhtml#start">正文开始</a></li></ol></nav>
            </body></html>"""
        val ch = """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>章节小标题</h1><p>正文一</p></body></html>"""
        val f = write(
            "nav-landmarks.epub",
            zipOf(
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(),
                    "META-INF/container.xml" to container.toByteArray(),
                    "OEBPS/content.opf" to opf.toByteArray(),
                    "OEBPS/nav.xhtml" to nav.toByteArray(),
                    "OEBPS/text/ch1.xhtml" to ch.toByteArray(),
                ),
                stored = setOf("mimetype"),
            ),
        )
        val r = EpubNovelParser.parse(f, CaptureSink())
        assertEquals(1, r.chapters.size)
        assertEquals("第一章 正题", r.chapters[0].title)
    }

    @Test
    fun txtConsecutiveHeadingsDoNotCreateEmptyChapters() {
        val f = write("empty-heading.txt", "第一章 空标题\n第二章 有内容\n正文内容。\n".toByteArray())
        val r = TxtNovelParser.parse(f, CaptureSink())
        assertEquals(1, r.chapters.size)
        assertEquals("第二章 有内容", r.chapters[0].title)
        assertEquals(0, r.chapters[0].index)
        assertTrue(r.chapters[0].charCount > 0)
        val ref = r.chapters[0].ref as ChapterRef.TextOffset
        assertTrue(TxtNovelParser.readChapter(f, r.meta.encoding, ref.start, ref.end).contains("正文内容"))

        val onlyHeadings = write("only-headings.txt", "第一章 空\n第二章 也空\n".toByteArray())
        try {
            TxtNovelParser.parse(onlyHeadings, CaptureSink())
            fail("只有空标题应报错")
        } catch (e: NovelParseException) {
            assertTrue(e.message!!.contains("可读"))
        }
    }

    @Test
    fun docxAdjacentHeadingsDoNotCreateEmptyChapters() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>第一章 空标题</w:t></w:r></w:p>
<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>第二章 有内容</w:t></w:r></w:p>
<w:p><w:r><w:t>正文段落</w:t></w:r></w:p>
<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>第三章 末尾空标题</w:t></w:r></w:p>
</w:body></w:document>"""
        val r = DocxNovelParser.parse(write("adjacent.docx", docxBytes(xml)), CaptureSink())
        assertEquals(1, r.chapters.size)
        assertEquals("第二章 有内容", r.chapters[0].title)
        assertTrue(r.chapters[0].charCount > 0)
    }

    @Test
    fun zipEntryNameUsesUtf8FlagElseCp437() {
        // Java 的 ZipOutputStream 默认对 ASCII 名也置 bit 11；这里把名字 '_' 换成 CP437 的 0x82（é）
        // 并清掉本地头/中央目录的 UTF-8 标志位，模拟老 ZIP 的 CP437 文件名
        val zip = zipOf(listOf("caf_.txt" to "x".toByteArray()))
        val from = "caf_.txt".toByteArray(Charsets.US_ASCII)
        val to = byteArrayOf('c'.code.toByte(), 'a'.code.toByte(), 'f'.code.toByte(), 0x82.toByte(), '.'.code.toByte(), 't'.code.toByte(), 'x'.code.toByte(), 't'.code.toByte())
        val patched = zip.copyOf()
        for (i in 0..patched.size - from.size) {
            var match = true
            for (k in from.indices) if (patched[i + k] != from[k]) { match = false; break }
            if (!match) continue
            to.copyInto(patched, i)
            if (i >= 30 && patched[i - 30] == 'P'.code.toByte() && patched[i - 29] == 'K'.code.toByte() &&
                patched[i - 28] == 3.toByte() && patched[i - 27] == 4.toByte()
            ) {
                // 本地头 flags 在 +6（名字在 +30，bit 11 在 flags 高字节 +7）
                patched[i - 23] = (patched[i - 23].toInt() and 0xF7).toByte()
            }
            if (i >= 46 && patched[i - 46] == 'P'.code.toByte() && patched[i - 45] == 'K'.code.toByte() &&
                patched[i - 44] == 1.toByte() && patched[i - 43] == 2.toByte()
            ) {
                // 中央目录 flags 在 +8（名字在 +46，bit 11 在 flags 高字节 +9）
                patched[i - 37] = (patched[i - 37].toInt() and 0xF7).toByte()
            }
        }
        val f = write("cp437.zip", patched)
        NovelZip.open(f).use { z ->
            assertTrue("未置 UTF-8 标志的 CP437 名称应被正确解码：${z.entries.map { it.name }}", z.entries.any { it.name == "café.txt" })
        }
    }

    @Test
    fun zipCrcMismatchIsRejectedOnRead() {
        val zip = zipOf(listOf("data.txt" to "hello world".toByteArray()), stored = setOf("data.txt"))
        val good = write("crc-good.zip", zip)
        NovelZip.open(good).use { z ->
            val e = z.find("data.txt")!!
            assertEquals("hello world", String(z.read(e)))
        }
        // 翻转存储条目正文里的 1 个 bit：CRC32 校验必须拦下，不能把坏数据当正文返回
        val needle = "hello world".toByteArray()
        var at = -1
        for (i in 0..zip.size - needle.size) {
            if (needle.indices.all { zip[i + it] == needle[it] }) { at = i; break }
        }
        assertTrue("zip 里应能找到存储的正文", at >= 0)
        val bad = zip.copyOf()
        bad[at + 3] = (bad[at + 3].toInt() xor 0x01).toByte()
        val f = write("crc-bad.zip", bad)
        NovelZip.open(f).use { z ->
            val e = z.find("data.txt")!!
            try {
                z.read(e)
                fail("CRC32 不匹配应抛 IOException")
            } catch (ex: java.io.IOException) {
                assertTrue(ex.message!!.contains("CRC32"))
            }
        }
    }}
