package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** [ArchiveSniff] 纯 JVM 单测 + [DeviceScanner] 误标扩展名端到端用例（不依赖 Android 运行时） */
class ArchiveSniffTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun zipHeader() = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
    private fun rar4Header() = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
    private fun rar5Header() = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)
    private fun pdfHeader() = "%PDF-1.7\n".toByteArray(Charsets.US_ASCII)

    @Test
    fun zipMagicOverridesMisleadingRarExtension() {
        assertEquals(Comic.Kind.ZIP, ArchiveSniff.resolve(zipHeader(), Comic.Kind.RAR))
        assertEquals(Comic.Kind.ZIP, ArchiveSniff.resolve(zipHeader(), null))
    }

    @Test
    fun rar4AndRar5MagicOverrideMisleadingZipExtension() {
        assertEquals(Comic.Kind.RAR, ArchiveSniff.resolve(rar4Header(), Comic.Kind.ZIP))
        assertEquals(Comic.Kind.RAR, ArchiveSniff.resolve(rar5Header(), Comic.Kind.ZIP))
        val badVer = rar4Header().also { it[6] = 0x02 }
        assertNull("第 7 字节非 0/1 版本标记的不应判为 RAR", ArchiveSniff.kindFromHeader(badVer))
    }

    @Test
    fun pdfMagicAndUnknownHeaderFallback() {
        assertEquals(Comic.Kind.PDF, ArchiveSniff.resolve(pdfHeader(), Comic.Kind.ZIP))
        assertEquals(Comic.Kind.PDF, ArchiveSniff.resolve(byteArrayOf('x'.code.toByte()), Comic.Kind.PDF))
        assertEquals(Comic.Kind.ZIP, ArchiveSniff.resolve(null, Comic.Kind.ZIP))
        assertNull(ArchiveSniff.resolve(null, null))
    }

    @Test
    fun extensionlessNamesAreRecognizedByMagic() {
        val name = "download_file_12345"
        assertNull(LibraryScanner.kindOf(name))
        assertEquals(Comic.Kind.ZIP, ArchiveSniff.resolve(zipHeader(), LibraryScanner.kindOf(name)))
        assertEquals(Comic.Kind.RAR, ArchiveSniff.resolve(rar5Header(), LibraryScanner.kindOf(name)))
        assertEquals(Comic.Kind.PDF, ArchiveSniff.resolve(pdfHeader(), LibraryScanner.kindOf(name)))
    }

    @Test
    fun kindOfTrimsWhitespaceAroundExtension() {
        assertEquals(Comic.Kind.ZIP, LibraryScanner.kindOf("卷01.CBZ "))
        assertEquals(Comic.Kind.RAR, LibraryScanner.kindOf("卷02.cbr\t"))
        assertEquals(Comic.Kind.PDF, LibraryScanner.kindOf("设定集.pdf "))
        assertNull(LibraryScanner.kindOf("普通笔记.txt"))
    }

    @Test
    fun readHeadHandlesShortReadsAndEmptyStreams() {
        val full = zipHeader() + byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        val oneByteAtATime = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < full.size) full[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= full.size) return -1
                b[off] = full[pos++]
                return 1
            }
        }
        val head = ArchiveSniff.readHead(oneByteAtATime)!!
        assertEquals(ArchiveSniff.HEAD_BYTES, head.size)
        assertEquals(Comic.Kind.ZIP, ArchiveSniff.kindFromHeader(head))
        assertNull(ArchiveSniff.readHead(ByteArrayInputStream(ByteArray(0))))
        assertEquals(pdfHeader().size, ArchiveSniff.readHead(ByteArrayInputStream(pdfHeader()))!!.size)
    }

    @Test
    fun scannerAcceptsRealZipMisnamedAsRarByContent() {
        val root = tmp.newFolder("downloads")
        val renamed = File(root, "其实是zip的漫画.rar")
        ZipOutputStream(renamed.outputStream()).use { z ->
            for (i in 1..6) {
                z.putNextEntry(ZipEntry(String.format("%03d.jpg", i)))
                z.write(ByteArray(16))
                z.closeEntry()
            }
        }
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals(Comic.Kind.ZIP, found[0].kind)
        assertEquals(6, found[0].pageCount)
        assertEquals("其实是zip的漫画", found[0].title)
    }

    @Test
    fun plainImagesAreNotSniffedAsArchives() {
        val root = tmp.newFolder("pics")
        for (i in 1..10) File(root, "p$i.jpg").writeBytes(zipHeader())
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals(Comic.Kind.FOLDER, found[0].kind)
    }
}
