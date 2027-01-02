package com.dsh.comic.novel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 小说 N1 数据层（[NovelStore] / [NovelImporter] / [NovelReaderPrefs]）的 Robolectric 测试。
 *
 * 重点钉住：索引原子写与损坏兜底不删文件、TOC 四种引用编解码、TXT 懒加载读章、
 * 非 TXT 缓存缺失自动回填、导入失败清理半成品且不产生索引、重复导入拒绝、
 * `remove` 清掉按书 `novel_*` 键但不碰漫画目录。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelStoreImporterRobolectricTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
        NovelStore.clearMemory()
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun sampleNovel(
        id: String,
        title: String = "书名 $id",
        author: String = "作者",
        format: NovelFormat = NovelFormat.TXT,
        localFile: String = "$id.txt",
    ) = Novel(
        id = id,
        title = title,
        author = author,
        format = format,
        localFile = localFile,
        sizeBytes = 1234L,
        chapterCount = 3,
        totalChars = 5000,
        encoding = "UTF-8",
        addedAt = 100L,
        originUri = "content://test/$id",
        hasCover = true,
    )

    /** 最小可用 EPUB（两章 + 可选无封面），用于导入缓存路径。 */
    private fun minimalEpubBytes(): ByteArray {
        val opf = """
            <?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
            <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:title>导入测试</dc:title><dc:creator>作者乙</dc:creator>
            </metadata>
            <manifest>
            <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
            <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
            </manifest>
            <spine toc="ncx"><itemref idref="c1"/><itemref idref="c2"/></spine>
            </package>
        """.trimIndent()
        val ncx = """
            <?xml version="1.0"?>
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap>
            <navPoint id="n1" playOrder="1"><navLabel><text>第一章 起</text></navLabel><content src="ch1.xhtml"/></navPoint>
            <navPoint id="n2" playOrder="2"><navLabel><text>第二章 承</text></navLabel><content src="ch2.xhtml"/></navPoint>
            </navMap></ncx>
        """.trimIndent()
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            fun put(name: String, text: String) {
                z.putNextEntry(ZipEntry(name))
                z.write(text.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", container)
            put("content.opf", opf)
            put("toc.ncx", ncx)
            put("ch1.xhtml", "<html><body><h1>第一章 起</h1><p>第一章正文内容。</p></body></html>")
            put("ch2.xhtml", "<html><body><h1>第二章 承</h1><p>第二章正文内容。</p></body></html>")
        }
        return bos.toByteArray()
    }

    // ---------------- NovelStore 索引 / 目录 ----------------

    @Test
    fun indexRoundTripAndCorruptionFallsBackToEmptyWithoutDeletingFile() {
        val a = sampleNovel("a")
        val b = sampleNovel("b", title = "另一本", author = "", format = NovelFormat.EPUB, localFile = "b.epub")
        assertTrue(NovelStore.saveIndex(ctx, listOf(a, b)))
        val listed = NovelStore.list(ctx)
        assertEquals(listOf(a, b), listed)
        assertEquals("索引文件必须存在", true, NovelStore.indexFile(ctx).exists())

        // 损坏索引 → 空列表，但文件不能被删（用户数据兜底）
        NovelStore.indexFile(ctx).writeText("{not json")
        assertEquals(emptyList<Novel>(), NovelStore.list(ctx))
        assertTrue(NovelStore.indexFile(ctx).exists())

        // 版本不符 → 空列表
        NovelStore.indexFile(ctx).writeText("""{"version":99,"novels":[{"id":"a","localFile":"a.txt","format":"TXT"}]}""")
        assertEquals(emptyList<Novel>(), NovelStore.list(ctx))
    }

    @Test
    fun decodeIndexSkipsDirtyEntries() {
        val arr = JSONArray()
        arr.put(JSONObject().apply { put("id", ""); put("localFile", "a.txt"); put("format", "TXT") })
        arr.put(JSONObject().apply { put("id", "x"); put("localFile", "../evil.txt"); put("format", "TXT") })
        arr.put(JSONObject().apply { put("id", "y"); put("localFile", "y.txt"); put("format", "UNKNOWN") })
        arr.put(JSONObject().apply { put("id", "ok"); put("title", "好书"); put("localFile", "ok.txt"); put("format", "FB2") })
        val list = NovelStore.decodeIndex("""{"version":1,"novels":$arr}""")
        assertEquals(1, list.size)
        assertEquals("ok", list[0].id)
        assertEquals(NovelFormat.FB2, list[0].format)
    }

    @Test
    fun upsertReplacesByIdAndUpdateChangesOneEntry() {
        val a = sampleNovel("a")
        val b = sampleNovel("b")
        assertTrue(NovelStore.upsert(ctx, a))
        assertTrue(NovelStore.upsert(ctx, b))
        assertTrue(NovelStore.upsert(ctx, a.copy(title = "改过名")))
        assertEquals(2, NovelStore.list(ctx).size)
        assertEquals("改过名", NovelStore.list(ctx).first { it.id == "a" }.title)

        assertTrue(NovelStore.update(ctx, "b") { it.copy(author = "新作者") })
        assertEquals("新作者", NovelStore.list(ctx).first { it.id == "b" }.author)
        assertFalse(NovelStore.update(ctx, "nope") { it })
    }

    @Test
    fun tocRoundTripsAllFourRefTypes() {
        val chapters = listOf(
            ChapterToc(0, "一", 10, ChapterRef.TextOffset(0L, 128L)),
            ChapterToc(1, "二", 20, ChapterRef.ZipEntry("OEBPS/ch1.xhtml")),
            ChapterToc(2, "三", 30, ChapterRef.RecordRange(3, 9)),
            ChapterToc(3, "四", 40, ChapterRef.InlineRange(11, 22)),
        )
        val text = NovelStore.encodeToc(chapters)
        assertEquals(chapters, NovelStore.decodeToc(text))
        assertTrue(NovelStore.decodeToc("garbage").isEmpty())
        assertTrue(NovelStore.decodeToc("""{"version":1,"chapters":[{"i":0,"title":"x","chars":1,"ref":{"t":"??"}}]}""").isEmpty())
    }

    @Test
    fun saveTocAndLoadTocUseCacheAndCleanMemoryReloadsFromDisk() {
        val chapters = listOf(ChapterToc(0, "第一章", 5, ChapterRef.TextOffset(0L, 10L)))
        assertTrue(NovelStore.saveToc(ctx, "id1", chapters))
        assertTrue(NovelStore.metaFile(ctx, "id1").exists())
        assertEquals(chapters, NovelStore.loadToc(ctx, "id1"))
        NovelStore.clearMemory()
        assertEquals(chapters, NovelStore.loadToc(ctx, "id1"))
        assertTrue(NovelStore.loadToc(ctx, "missing").isEmpty())
    }

    // ---------------- 导入器 ----------------

    @Test
    fun txtImportStoresFilesChapterReadingAndProgressBookmarks() {
        val text = "第一章 开始\n正文内容甲。\n第二章 继续\n正文内容乙。"
        val uri = "content://docs/txt-1"
        val novel = NovelImporter.import(ctx, "斗破.txt", uri) { ByteArrayInputStream(text.toByteArray()) }

        assertEquals(NovelStore.idOf(uri), novel.id)
        assertEquals("斗破", novel.title)
        assertEquals(NovelFormat.TXT, novel.format)
        assertEquals("UTF-8", novel.encoding)
        assertEquals(2, novel.chapterCount)
        assertEquals("${novel.id}.txt", novel.localFile)
        assertTrue(novel.hasCover)
        assertTrue(NovelStore.localFile(ctx, novel).exists())
        assertTrue(NovelStore.coverFile(ctx, novel.id).exists())
        assertTrue(NovelStore.metaFile(ctx, novel.id).exists())
        assertTrue("TXT 不写章节缓存", !File(NovelStore.cacheDir(ctx), novel.id).exists())
        assertEquals(listOf(novel), NovelStore.list(ctx))

        val toc = NovelStore.loadToc(ctx, novel.id)
        assertEquals(2, toc.size)
        assertTrue(toc[0].ref is ChapterRef.TextOffset)
        assertTrue(NovelStore.readChapter(ctx, novel, 1).contains("正文内容乙"))
        assertEquals("", NovelStore.readChapter(ctx, novel, -1))
        assertEquals("", NovelStore.readChapter(ctx, novel, 99))

        // 进度 / 书签 / 最近打开：按书存 novel_* 前缀键
        assertNull(NovelStore.progress(ctx, novel.id))
        NovelStore.saveProgress(ctx, novel.id, 1, 6, 80)
        val p = NovelStore.progress(ctx, novel.id)
        assertNotNull(p)
        assertEquals(1, p!!.ch)
        assertEquals(6, p.off)
        assertEquals(80, p.percent)
        assertTrue(p.updatedAt > 0L)

        NovelStore.saveBookmarks(
            ctx, novel.id,
            listOf(NovelStore.NovelBookmark(1, 6, "第二章 继续", "第二章", 1234L)),
        )
        val bms = NovelStore.bookmarks(ctx, novel.id)
        assertEquals(1, bms.size)
        assertEquals(NovelStore.NovelBookmark(1, 6, "第二章 继续", "第二章", 1234L), bms[0])

        assertEquals(0L, NovelStore.openedAt(ctx, novel.id))
        NovelStore.markOpened(ctx, novel.id, 999L)
        assertEquals(999L, NovelStore.openedAt(ctx, novel.id))

        // remove：清副本/封面/目录/缓存 + 按书键，其它书保留
        val dog = sampleNovel("keep", localFile = "keep.txt")
        assertTrue(NovelStore.upsert(ctx, dog))
        NovelStore.remove(ctx, novel)
        assertFalse(NovelStore.localFile(ctx, novel).exists())
        assertFalse(NovelStore.coverFile(ctx, novel.id).exists())
        assertFalse(NovelStore.metaFile(ctx, novel.id).exists())
        val sp = ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE)
        assertFalse(sp.contains("novel_progress_${novel.id}"))
        assertFalse(sp.contains("novel_bookmarks_${novel.id}"))
        assertFalse(sp.contains("novel_opened_at_${novel.id}"))
        assertEquals(listOf("keep"), NovelStore.list(ctx).map { it.id })
    }

    @Test
    fun epubImportWritesChapterCacheCoverAndRepopulatesMissingCache() {
        val uri = "content://docs/epub-1"
        val novel = NovelImporter.import(ctx, "测试.epub", uri) { ByteArrayInputStream(minimalEpubBytes()) }

        assertEquals(NovelFormat.EPUB, novel.format)
        assertEquals("导入测试", novel.title)
        assertEquals("作者乙", novel.author)
        assertEquals(2, novel.chapterCount)
        assertEquals("${novel.id}.epub", novel.localFile)
        assertTrue("无内嵌封面时回退文字封面", novel.hasCover)
        assertTrue(NovelStore.coverFile(ctx, novel.id).length() > 0L)
        val cache0 = NovelStore.chapterCacheFile(ctx, novel.id, 0)
        val cache1 = NovelStore.chapterCacheFile(ctx, novel.id, 1)
        assertTrue(cache0.exists() && cache1.exists())
        assertEquals(listOf("第一章 起", "第二章 承"), NovelStore.loadToc(ctx, novel.id).map { it.title })
        assertTrue(NovelStore.readChapter(ctx, novel, 0).contains("第一章正文内容"))
        assertTrue(NovelStore.readChapter(ctx, novel, 1).contains("第二章正文内容"))

        // 缓存被清后 readChapter 自动重解析回填
        File(NovelStore.cacheDir(ctx), novel.id).deleteRecursively()
        assertFalse(cache1.exists())
        assertTrue(NovelStore.readChapter(ctx, novel, 1).contains("第二章正文内容"))
        assertTrue(cache1.exists())

        // 私有副本丢失 → 返回空串且不崩
        NovelStore.localFile(ctx, novel).delete()
        File(NovelStore.cacheDir(ctx), novel.id).deleteRecursively()
        assertEquals("", NovelStore.readChapter(ctx, novel, 0))
    }

    // ---------------- N3（v0.13.463）：读章失败可见 / 回填兜底 / 大文件 ----------------

    @Test
    fun readChapterOrNullSeparatesFailureFromEmptyChapter() {
        val novel = NovelImporter.import(ctx, "空章.txt", "content://docs/null-ch") {
            ByteArrayInputStream("第一章 甲\n正文甲。\n第二章 乙\n\n".toByteArray())
        }
        val ch0 = NovelStore.readChapterOrNull(ctx, novel, 0)
        assertNotNull(ch0)
        assertTrue(ch0!!.contains("正文甲"))

        // 索引越界 / 负数：null（读取失败），旧入口仍返回空串
        assertNull(NovelStore.readChapterOrNull(ctx, novel, -1))
        assertNull(NovelStore.readChapterOrNull(ctx, novel, 99))
        assertEquals("", NovelStore.readChapter(ctx, novel, 99))

        // 私有副本丢失：null（可重试的失败），不能当成「空章」骗过阅读页
        NovelStore.localFile(ctx, novel).delete()
        assertNull(NovelStore.readChapterOrNull(ctx, novel, 0))
        assertEquals("", NovelStore.readChapter(ctx, novel, 0))
    }

    @Test
    fun readChapterOrNullFailsWhenCacheCannotBeRebuiltThenRecovers() {
        val novel = NovelImporter.import(ctx, "缓存.epub", "content://docs/epub-cache") {
            ByteArrayInputStream(minimalEpubBytes())
        }
        val cacheDir = File(NovelStore.cacheDir(ctx), novel.id)
        cacheDir.deleteRecursively()
        // 用同名普通文件占住缓存目录：mkdirs / 写章节缓存都会失败
        assertTrue(cacheDir.createNewFile())
        assertNull("缓存目录不可写时回填失败应返回 null", NovelStore.readChapterOrNull(ctx, novel, 0))
        assertEquals("", NovelStore.readChapter(ctx, novel, 0))

        // 移走占位文件后重试：回填成功，目标章可读
        assertTrue(cacheDir.delete())
        val text = NovelStore.readChapterOrNull(ctx, novel, 0)
        assertNotNull(text)
        assertTrue(text!!.contains("第一章正文内容"))
        assertTrue(cacheDir.exists() && cacheDir.isDirectory)
    }

    @Test
    fun largeTxtImportStreamsAndLastChapterReadable() {
        // ~4MB、300 章：验证流式导入能完成、章节数正确、首尾章都能按偏移读回
        val sb = StringBuilder()
        for (i in 1..300) {
            sb.append("第${i}章 大文件$i\n")
            repeat(150) { sb.append("这是第${i}章的正文内容，用于验证大文件流式导入与分章是否正确。\n") }
        }
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        assertTrue("样本应 > 3MB，实际 ${bytes.size}", bytes.size > 3 * 1024 * 1024)
        val novel = NovelImporter.import(ctx, "大文件.txt", "content://docs/big-txt") {
            ByteArrayInputStream(bytes)
        }
        assertEquals(300, novel.chapterCount)
        assertEquals(bytes.size.toLong(), novel.sizeBytes)
        assertFalse("TXT 不写章节缓存", File(NovelStore.cacheDir(ctx), novel.id).exists())
        val first = NovelStore.readChapterOrNull(ctx, novel, 0)
        assertNotNull(first)
        assertTrue(first!!.contains("这是第1章的正文内容"))
        val last = NovelStore.readChapterOrNull(ctx, novel, 299)
        assertNotNull(last)
        assertTrue(last!!.contains("这是第300章的正文内容"))
    }

    @Test
    fun duplicateAndLegacyDocAndUnsupportedAreRejectedWithFriendlyMessages() {
        val uri = "content://docs/dup"
        NovelImporter.import(ctx, "重复.txt", uri) { ByteArrayInputStream("第一章 甲\n正文".toByteArray()) }
        try {
            NovelImporter.import(ctx, "重复.txt", uri) { ByteArrayInputStream("第一章 甲\n正文".toByteArray()) }
            fail("重复导入应被拒绝")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_EXISTS, e.message)
        }
        try {
            NovelImporter.import(ctx, "旧文档.doc", "content://docs/doc") { ByteArrayInputStream("x".toByteArray()) }
            fail(".doc 应提示另存")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_LEGACY_DOC, e.message)
        }
        try {
            NovelImporter.import(ctx, "文件.pdf", "content://docs/pdf") { ByteArrayInputStream("x".toByteArray()) }
            fail("不支持扩展名应拒绝")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_UNSUPPORTED, e.message)
        }
        assertEquals(1, NovelStore.list(ctx).size)
    }

    @Test
    fun failedImportCleansUpAndDoesNotAddIndexEntry() {
        // 空文件
        try {
            NovelImporter.import(ctx, "空.txt", "content://docs/empty") { ByteArrayInputStream(ByteArray(0)) }
            fail("空文件应失败")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_EMPTY_FILE, e.message)
        }
        // 内容不是 epub 的 .epub（魔数不符）
        try {
            NovelImporter.import(ctx, "假.epub", "content://docs/fake") { ByteArrayInputStream("not a zip".toByteArray()) }
            fail("假 epub 应失败")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_MISMATCH, e.message)
        }
        // 扩展名对但 zip 损坏
        val badZip = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 0, 0, 0, 0)
        try {
            NovelImporter.import(ctx, "坏.epub", "content://docs/badzip") { ByteArrayInputStream(badZip) }
            fail("损坏 epub 应失败")
        } catch (e: NovelParseException) {
            assertNotNull(e.message)
        }
        // 打开流返回 null（文件不可读）
        try {
            NovelImporter.import(ctx, "读不了.txt", "content://docs/null") { null }
            fail("流为空应失败")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_BROKEN, e.message)
        }

        assertTrue("失败导入不产生索引", NovelStore.list(ctx).isEmpty())
        val books = NovelStore.booksDir(ctx)
        val leftovers = books.listFiles()?.map { it.name } ?: emptyList()
        assertTrue("失败导入不能残留副本/临时文件：$leftovers", leftovers.isEmpty())
        val covers = NovelStore.coversDir(ctx).listFiles()?.map { it.name } ?: emptyList()
        assertTrue("失败导入不能残留封面：$covers", covers.isEmpty())
        val metas = NovelStore.metaDir(ctx).listFiles()?.map { it.name } ?: emptyList()
        assertTrue("失败导入不能残留目录：$metas", metas.isEmpty())
        val caches = NovelStore.cacheDir(ctx).listFiles()?.map { it.name } ?: emptyList()
        assertTrue("失败导入不能残留缓存：$caches", caches.isEmpty())
    }

    @Test
    fun titleFromFileNameStripsKnownExtsAndHandlesCompound() {
        assertEquals("斗破苍穹", NovelImporter.titleFromFileName("斗破苍穹.txt"))
        assertEquals("三体", NovelImporter.titleFromFileName("三体.EPUB"))
        assertEquals("书", NovelImporter.titleFromFileName("书.fb2.zip"))
        assertEquals("无扩展", NovelImporter.titleFromFileName("无扩展"))
        assertEquals("未命名小说", NovelImporter.titleFromFileName(""))
    }

    // ---------------- 进度换算 / 设置夹紧 ----------------

    @Test
    fun percentOfUsesCharCountsAcrossChapters() {
        val toc = listOf(
            ChapterToc(0, "一", 100, ChapterRef.TextOffset(0, 1)),
            ChapterToc(1, "二", 300, ChapterRef.TextOffset(1, 2)),
        )
        assertEquals(0, NovelStore.percentOf(toc, 0, 0))
        assertEquals(12, NovelStore.percentOf(toc, 0, 50)) // 50/400 = 12.5%
        assertEquals(25, NovelStore.percentOf(toc, 0, 999)) // 偏移夹到章长
        assertEquals(50, NovelStore.percentOf(toc, 1, 100)) // 200/400
        assertEquals(100, NovelStore.percentOf(toc, 1, 300))
        assertEquals(0, NovelStore.percentOf(emptyList(), 0, 0))
    }

    @Test
    fun readerPrefsClampToValidRangesAndDefault() {
        assertEquals(18, NovelReaderPrefs.fontSp(ctx))
        NovelReaderPrefs.setFontSp(ctx, 99)
        assertEquals(30, NovelReaderPrefs.fontSp(ctx))
        NovelReaderPrefs.setFontSp(ctx, 1)
        assertEquals(14, NovelReaderPrefs.fontSp(ctx))

        NovelReaderPrefs.setLineGapPercent(ctx, 5)
        assertEquals(100, NovelReaderPrefs.lineGapPercent(ctx))
        NovelReaderPrefs.setLineGapPercent(ctx, 999)
        assertEquals(200, NovelReaderPrefs.lineGapPercent(ctx))

        NovelReaderPrefs.setParaGapDp(ctx, -3)
        assertEquals(0, NovelReaderPrefs.paraGapDp(ctx))
        NovelReaderPrefs.setParaGapDp(ctx, 100)
        assertEquals(32, NovelReaderPrefs.paraGapDp(ctx))

        NovelReaderPrefs.setMarginDp(ctx, 0)
        assertEquals(8, NovelReaderPrefs.marginDp(ctx))
        NovelReaderPrefs.setMarginDp(ctx, 100)
        assertEquals(40, NovelReaderPrefs.marginDp(ctx))

        // R55 / D-02：背景新增「4 自定义」档，上限从 3 → 4
        NovelReaderPrefs.setBgMode(ctx, 9)
        assertEquals(4, NovelReaderPrefs.bgMode(ctx))
        NovelReaderPrefs.setPageMode(ctx, -1)
        assertEquals(0, NovelReaderPrefs.pageMode(ctx))
        assertEquals(true, NovelReaderPrefs.volKey(ctx))
        NovelReaderPrefs.setVolKey(ctx, false)
        assertFalse(NovelReaderPrefs.volKey(ctx))
        NovelReaderPrefs.setShelfSort(ctx, 9)
        assertEquals(3, NovelReaderPrefs.shelfSort(ctx))
    }

    // ---- R5（v0.13.470）：MOBI 经导入器走通（头部采样必须覆盖 60..67 的 BOOKMOBI）----

    /** 最小可用 MOBI（未压缩、UTF-8、单章、无封面）。 */
    private fun minimalMobiBytes(text: String = "第一章 开始\n正文内容。"): ByteArray {
        fun p16(b: ByteArray, off: Int, v: Int) {
            b[off] = (v and 0xFF).toByte()
            b[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        fun p32(b: ByteArray, off: Int, v: Int) {
            for (k in 0..3) b[off + k] = ((v ushr (8 * k)) and 0xFF).toByte()
        }
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val headerLen = 232
        val r0 = ByteArray(16 + headerLen)
        p16(r0, 0, 1) // compression = 1（未压缩）
        p32(r0, 4, textBytes.size) // textLength
        p16(r0, 8, 1) // 文本 record 数
        p16(r0, 12, 0) // encryption = 0
        "MOBI".toByteArray(Charsets.US_ASCII).copyInto(r0, 16)
        p32(r0, 20, headerLen)
        p32(r0, 28, 65001) // UTF-8
        val palm = ByteArray(78)
        "BOOKMOBI".toByteArray(Charsets.US_ASCII).copyInto(palm, 60)
        p16(palm, 76, 2) // numRecords = 2（record0 头 + record1 正文）
        val headerSize = 78 + 2 * 8
        val table = ByteArray(2 * 8)
        p32(table, 0, headerSize)
        p32(table, 8, headerSize + r0.size)
        val out = ByteArrayOutputStream()
        out.write(palm)
        out.write(table)
        out.write(r0)
        out.write(textBytes)
        return out.toByteArray()
    }

    @Test
    fun mobiImportResolvesThroughImporterHeadSample() {
        // 旧实现只读前 64 字节做魔数采样，而 BOOKMOBI 在 60..67 → 合法 MOBI 全部被拒；
        // 该用例走完整 NovelImporter 路径（单测里原来直接调 parser，绕过了采样）
        val novel = NovelImporter.import(ctx, "旧书.mobi", "content://docs/mobi-ok") {
            ByteArrayInputStream(minimalMobiBytes())
        }
        assertEquals(NovelFormat.MOBI, novel.format)
        assertEquals("旧书", novel.title)
        assertEquals(1, novel.chapterCount)
        assertTrue("导入后应进书架", NovelStore.list(ctx).any { it.id == novel.id })
        assertTrue(NovelStore.readChapter(ctx, novel, 0).contains("正文内容"))
    }

    // ---- R114（v0.14.77）：无扩展名 / .bin 小说文件按文件头嗅探导入 ----

    @Test
    fun sniffedNovelImportWorksForExtensionlessAndBinFiles() {
        val mobi = NovelImporter.import(ctx, "旧书.bin", "content://docs/mobi-bin") {
            ByteArrayInputStream(minimalMobiBytes())
        }
        assertEquals(NovelFormat.MOBI, mobi.format)
        assertEquals("旧书", mobi.title)
        assertTrue(mobi.localFile.endsWith(".mobi"))
        assertTrue(NovelStore.readChapter(ctx, mobi, 0).contains("正文内容"))

        val fb2Text = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><FictionBook>" +
            "<description><title-info><book-title>手稿</book-title></title-info></description>" +
            "<body><section><title>第一章</title><p>嗅探正文。</p></section></body></FictionBook>"
        val fb2 = NovelImporter.import(ctx, "手稿", "content://docs/fb2-noext") {
            ByteArrayInputStream(fb2Text.toByteArray(Charsets.UTF_8))
        }
        assertEquals(NovelFormat.FB2, fb2.format)
        assertEquals("手稿", fb2.title)
        assertTrue(NovelStore.readChapter(ctx, fb2, 0).contains("嗅探正文"))

        // 旧 Word 复合文档（OLE）给友好提示；内容不认识的 .bin 照旧不支持
        try {
            NovelImporter.import(ctx, "旧稿.bin", "content://docs/ole-bin") {
                ByteArrayInputStream(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0, 0))
            }
            fail("OLE .bin 应提示另存")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_LEGACY_DOC, e.message)
        }
        try {
            NovelImporter.import(ctx, "杂项.bin", "content://docs/junk-bin") {
                ByteArrayInputStream("随便一段文字".toByteArray())
            }
            fail("无法识别的 .bin 应拒绝")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_UNSUPPORTED, e.message)
        }
        assertEquals(2, NovelStore.list(ctx).size)
    }

    // ---- R7（v0.13.472）：TOC 自愈 / 内容指纹去重 / 取消语义 / 封面缓存失效 / 索引并发 ----

    @Test
    fun missingOrCorruptTocIsRebuiltFromLocalBook() {
        val novel = NovelImporter.import(ctx, "自愈.epub", "content://docs/toc-heal") {
            ByteArrayInputStream(minimalEpubBytes())
        }
        val original = NovelStore.loadToc(ctx, novel.id).map { it.title }
        assertEquals(listOf("第一章 起", "第二章 承"), original)

        // 1) toc.json 被删：重建目录，且同一次解析顺带回填章节缓存
        assertTrue(NovelStore.metaFile(ctx, novel.id).delete())
        File(NovelStore.cacheDir(ctx), novel.id).deleteRecursively()
        NovelStore.clearMemory()
        assertTrue(NovelStore.loadToc(ctx, novel.id).isEmpty())
        val rebuilt = NovelStore.rebuildToc(ctx, novel)
        assertEquals(original, rebuilt.map { it.title })
        assertTrue("重建后 toc 应重新落盘", NovelStore.metaFile(ctx, novel.id).exists())
        assertTrue("重建目录时应顺带回填章节缓存", NovelStore.chapterCacheFile(ctx, novel.id, 1).exists())
        assertTrue(NovelStore.readChapter(ctx, novel, 1).contains("第二章正文内容"))

        // 2) toc.json 内容损坏（不是合法 JSON）：同样重建
        NovelStore.metaFile(ctx, novel.id).writeText("{broken")
        NovelStore.clearMemory()
        assertEquals(original, NovelStore.rebuildToc(ctx, novel).map { it.title })

        // 3) 目录已在时直接返回缓存，不再整本解析（删掉缓存章后不会被重建）
        val cache0 = NovelStore.chapterCacheFile(ctx, novel.id, 0)
        cache0.delete()
        assertTrue(NovelStore.rebuildToc(ctx, novel).isNotEmpty())
        assertFalse("目录已存在时不应触发整本重解析", cache0.exists())

        // 4) 私有副本缺失：返回空，不崩、不伪造目录
        NovelStore.metaFile(ctx, novel.id).delete()
        NovelStore.clearMemory()
        NovelStore.localFile(ctx, novel).delete()
        assertTrue(NovelStore.rebuildToc(ctx, novel).isEmpty())

        // 5) TXT 同样可自愈（偏移表重算）
        val txt = NovelImporter.import(ctx, "自愈.txt", "content://docs/toc-heal-txt") {
            ByteArrayInputStream("第一章 甲\n正文甲。\n第二章 乙\n正文乙。".toByteArray())
        }
        NovelStore.metaFile(ctx, txt.id).delete()
        NovelStore.clearMemory()
        val txtToc = NovelStore.rebuildToc(ctx, txt)
        assertEquals(listOf(0, 1), txtToc.map { it.index })
        assertTrue(NovelStore.readChapter(ctx, txt, 1).contains("正文乙"))
    }

    @Test
    fun sameContentFromDifferentUriIsRejectedAsExisting() {
        val bytes = "第一章 开始\n正文内容甲。".toByteArray()
        NovelImporter.import(ctx, "原书.txt", "content://docs/fp-1") { ByteArrayInputStream(bytes) }
        try {
            NovelImporter.import(ctx, "副本.txt", "content://downloads/fp-2") { ByteArrayInputStream(bytes.copyOf()) }
            fail("同内容不同 URI 应判为已存在")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_EXISTS, e.message)
        }
        assertEquals(1, NovelStore.list(ctx).size)
        assertEquals("被拒的副本不应残留正式文件", 1, NovelStore.booksDir(ctx).listFiles()?.size ?: 0)

        // 同样大小、仅末字节不同的另一本书：头尾指纹不同，不能被误杀
        val other = bytes.copyOf()
        other[other.lastIndex - 2] = '一'.code.toByte() // 结尾「。」→「一」：字节数相同、内容不同
        val second = NovelImporter.import(ctx, "另一本.txt", "content://docs/fp-3") { ByteArrayInputStream(other) }
        assertEquals(2, NovelStore.list(ctx).size)
        assertEquals(NovelFormat.TXT, second.format)

        // > 32KB 的大文件：头 32KB 相同、尾 32KB 不同 → 指纹不同，允许入库
        val head = "第一章 开始\n".toByteArray()
        val bigA = head + ByteArray(40 * 1024) { 'a'.code.toByte() }
        val bigB = bigA.copyOf().also { it[it.lastIndex] = 'b'.code.toByte() }
        NovelImporter.import(ctx, "大甲.txt", "content://docs/fp-big-a") { ByteArrayInputStream(bigA) }
        NovelImporter.import(ctx, "大乙.txt", "content://docs/fp-big-b") { ByteArrayInputStream(bigB) }
        assertEquals(4, NovelStore.list(ctx).size)
        try {
            NovelImporter.import(ctx, "大甲副本.txt", "content://other/fp-big-a2") { ByteArrayInputStream(bigA.copyOf()) }
            fail("大文件同内容不同 URI 也应判为已存在")
        } catch (e: NovelParseException) {
            assertEquals(NovelImporter.FAIL_EXISTS, e.message)
        }
        assertEquals(4, NovelStore.list(ctx).size)
    }

    @Test
    fun cancellationExceptionPropagatesOutOfImportAndCleansUp() {
        val openUri = "content://docs/cancel-open"
        try {
            NovelImporter.import(ctx, "取消.txt", openUri) {
                throw kotlinx.coroutines.CancellationException("cancel-open")
            }
            fail("取消异常不应被包装成 NovelParseException")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("cancel-open", e.message)
        }

        val readUri = "content://docs/cancel-read"
        try {
            NovelImporter.import(ctx, "读取消.txt", readUri) {
                object : java.io.InputStream() {
                    override fun read(): Int = throw kotlinx.coroutines.CancellationException("cancel-read")
                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        throw kotlinx.coroutines.CancellationException("cancel-read")
                }
            }
            fail("读取阶段的取消异常不应被包装成「文件已损坏」")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("cancel-read", e.message)
        }

        assertEquals("取消的导入不应写入索引", 0, NovelStore.list(ctx).size)
        val leftovers = NovelStore.booksDir(ctx).listFiles()?.map { it.name } ?: emptyList()
        assertTrue("取消后不应留下副本/临时文件：$leftovers", leftovers.isEmpty())
    }

    @Test
    fun removingNovelEvictsCachedCoverForSameId() {
        val novel = NovelImporter.import(ctx, "封面.txt", "content://docs/cover-evict") {
            ByteArrayInputStream("第一章 甲\n正文甲。".toByteArray())
        }
        assertTrue(novel.hasCover)
        assertNotNull("导入后应能加载封面", NovelCoverLoader.load(ctx, novel, 120, 160))
        NovelStore.remove(ctx, novel)
        assertNull("删除书籍后同 id 的内存封面必须失效", NovelCoverLoader.load(ctx, novel, 120, 160))

        // 另一本书的封面缓存不能受牵连
        val other = NovelImporter.import(ctx, "留着.txt", "content://docs/cover-keep") {
            ByteArrayInputStream("第一章 甲\n别的正文。".toByteArray())
        }
        assertNotNull(NovelCoverLoader.load(ctx, other, 120, 160))
        // 别的书封面内存缓存仍在：删掉磁盘文件仍能从 LRU 命中
        assertTrue(NovelStore.coverFile(ctx, other.id).delete())
        assertNotNull("其它书的封面缓存不应被清空", NovelCoverLoader.load(ctx, other, 120, 160))
    }

    @Test
    fun concurrentIndexWritesDoNotLoseEntries() {
        val threads = 4
        val perThread = 8
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        val start = java.util.concurrent.CountDownLatch(1)
        val futures = (0 until threads).map { t ->
            pool.submit {
                start.await()
                for (i in 0 until perThread) {
                    assertTrue(NovelStore.upsert(ctx, sampleNovel("t$t-$i", title = "书名$t-$i")))
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals("并发 upsert 不应丢条目", threads * perThread, NovelStore.list(ctx).size)
    }

    @Test
    fun mergeKeepsLocalEntriesAndOverwritesSameId() {
        assertTrue(NovelStore.upsert(ctx, sampleNovel("local")))
        assertTrue(NovelStore.upsert(ctx, sampleNovel("same", title = "旧标题")))
        assertTrue(
            NovelStore.merge(
                ctx,
                listOf(sampleNovel("same", title = "新标题"), sampleNovel("incoming")),
            )
        )
        val byId = NovelStore.list(ctx).associateBy { it.id }
        assertEquals(3, byId.size)
        assertEquals("新标题", byId["same"]?.title)
        assertTrue(byId.containsKey("local") && byId.containsKey("incoming"))
        // 合并结果按本机已有 + 新增落盘，重新读盘一致
        NovelStore.clearMemory()
        assertEquals(3, NovelStore.list(ctx).size)
    }
}
