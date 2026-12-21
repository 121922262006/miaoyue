package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * CBZ 导出（P1-9）的纯 JVM 测试。
 *
 * 重点不是"函数能跑"，而是三件导出后才发现就晚了的错：
 * 1. **页序**：不补零时 `10.jpg` 会排在 `2.jpg` 前面（不少阅读器按字典序）；
 * 2. **扩展名与内容一致**：包里命名 `page_1` 或错扩展名，严格的解码器会拒读；
 * 3. **写出来的包自己能读回来**：这是端到端判据——用自家 [ZipArchive] 读回页数与字节，
 *    同时钉住 STORED（不重压缩）这条工程取舍。
 */
class CbzExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun jpg() = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
    private fun png() = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 9, 9)
    private fun webp() = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray() + byteArrayOf(1, 2)

    @Test
    fun pageName_padsToTotalWidth() {
        assertEquals("1.jpg", CbzExport.pageName(1, 3, "jpg"))
        assertEquals("01.jpg", CbzExport.pageName(1, 12, "jpg"))
        assertEquals("0007.png", CbzExport.pageName(7, 1000, "png"))
    }

    @Test
    fun extOf_sniffsMagicBytesNotFileNames() {
        assertEquals("jpg", CbzExport.extOf(jpg()))
        assertEquals("png", CbzExport.extOf(png()))
        assertEquals("webp", CbzExport.extOf(webp()))
        assertEquals("gif", CbzExport.extOf("GIF89a".toByteArray() + byteArrayOf(1)))
        assertEquals("bmp", CbzExport.extOf(byteArrayOf('B'.code.toByte(), 'M'.code.toByte(), 3)))
        assertEquals("判不出就退回 jpg", "jpg", CbzExport.extOf(byteArrayOf(1, 2, 3)))
        assertEquals("jpg", CbzExport.extOf(ByteArray(0)))
    }

    @Test
    fun fileName_sanitizesUnsafeCharsAndKeepsExtension() {
        assertEquals("a_b_c.cbz", CbzExport.fileName("a/b:c"))
        assertEquals("漫画.cbz", CbzExport.fileName("   "))
        assertEquals("标题.cbz", CbzExport.fileName("标题\n"))
    }

    @Test
    fun fileName_longTitleIsTruncatedToSharedMax() {
        val n = CbzExport.fileName("漫".repeat(200))
        assertEquals(CbzExport.TITLE_SAFE_MAX + ".cbz".length, n.length)
        assertTrue(n.endsWith(".cbz"))
    }

    @Test
    fun write_producesCbzThatOurOwnReaderCanReadBack() {
        val pages = listOf(jpg(), png(), webp())
        val f = tmp.newFile("导出.cbz")
        f.outputStream().use { out ->
            val n = CbzExport.write(
                out, pages.size, { pages[it] },
                comicInfoXml = ComicInfoFile.toXml(ComicInfo(title = "测试书", pageCount = pages.size)),
            )
            assertEquals(3, n)
        }

        ZipArchive.openFile(f).use { z ->
            assertEquals(3, z.pageCount)
            assertEquals(listOf("1.jpg", "2.png", "3.webp"), z.pages.map { it.name })
            assertTrue(z.read(0).contentEquals(pages[0]))
            assertTrue(z.read(1).contentEquals(pages[1]))
            assertTrue(z.read(2).contentEquals(pages[2]))
            assertEquals("页不重压缩（STORED）", 0, z.pages[0].method)
            val xml = z.readEntryByName(ComicInfoFile.FILE_NAME)
            assertNotNull("包内应带 ComicInfo.xml", xml)
            assertTrue(String(xml!!, Charsets.UTF_8).contains("<Title>测试书</Title>"))
        }
    }

    @Test
    fun write_withoutComicInfoStillWritesOnlyPages() {
        val pages = listOf(jpg())
        val f = tmp.newFile("无元数据.cbz")
        f.outputStream().use { out -> CbzExport.write(out, 1, { pages[it] }) }
        ZipArchive.openFile(f).use { z ->
            assertEquals(1, z.pageCount)
            assertEquals(null, z.readEntryByName(ComicInfoFile.FILE_NAME))
        }
    }

    @Test
    fun write_reportsPageLevelProgress() {
        // 导出几百页的书时，进度必须"1..N 不跳号"：结尾才更新/跳着报，
        // 用户会以为卡死（R6 导出体验）。
        val pages = listOf(jpg(), png(), webp())
        val f = tmp.newFile("进度.cbz")
        val seen = ArrayList<Int>()
        f.outputStream().use { out ->
            CbzExport.write(out, pages.size, { pages[it] }, onPage = { seen.add(it) })
        }
        assertEquals(listOf(1, 2, 3), seen)
    }
}
