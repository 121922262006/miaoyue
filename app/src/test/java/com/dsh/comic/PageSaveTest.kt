package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 保存当前页：落点与文件名的纯逻辑。
 *
 * 要点：
 * * Android 10+ 走系统相册（`MediaStore`，不需要存储权限），更老走应用目录 ——
 *   为了"存一张图"去要整个存储权限不划算；
 * * 文件名要把书里可能出现的 `/ : * ? " < > |` 换掉（否则写盘会失败或建出错目录）；
 * * 页码补零，图库里按名字排序才顺。
 */
class PageSaveTest {

    @Test
    fun android10AndAboveGoesToMediaStore() {
        assertEquals(PageSave.Target.MEDIA_STORE, PageSave.decide(29))
        assertEquals(PageSave.Target.MEDIA_STORE, PageSave.decide(34))
    }

    @Test
    fun olderAndroidGoesToAppDir() {
        assertEquals(PageSave.Target.APP_DIR, PageSave.decide(28))
        assertEquals(PageSave.Target.APP_DIR, PageSave.decide(21))
    }

    @Test
    fun fileNameKeepsBookNameAndPadsPage() {
        val n = PageSave.fileName("葬送的芙莉莲", page = 7, total = 120)
        assertEquals("葬送的芙莉莲_007.jpg", n)
    }

    @Test
    fun fileNameStripsPathUnsafeChars() {
        val n = PageSave.fileName("""第1卷/上: "序"*?<>|""", page = 1, total = 9)
        assertFalse("不能留下斜杠等非法字符", n.contains("/") || n.contains(":") || n.contains("*") ||
            n.contains("?") || n.contains("<") || n.contains(">") || n.contains("|") || n.contains("\""))
        assertTrue(n.startsWith("第1卷_上_"))
        assertTrue(n.endsWith("_1.jpg"))
    }

    @Test
    fun blankTitleFallsBack() {
        assertEquals("漫画_01.jpg", PageSave.fileName("   ", page = 1, total = 12))
    }

    @Test
    fun trailingIllegalCharIsTrimmedNotDoubled() {
        // 尾部非法字符换成 "_" 后要剪掉，不能落成 `标题__01.jpg`（与 CBZ 导出同口径）
        assertEquals("标题_1.jpg", PageSave.fileName("标题\n", page = 1, total = 9))
        assertEquals("漫画_1.jpg", PageSave.fileName("漫画*", page = 1, total = 9))
    }

    @Test
    fun allIllegalTitleFallsBackToBook() {
        // 书名整体都是非法字符时，兜底「漫画」，不留一串下划线
        assertEquals("漫画_1.jpg", PageSave.fileName("***", page = 1, total = 9))
    }

    @Test
    fun veryLongTitleIsTruncated() {
        val long = "漫".repeat(200)
        val n = PageSave.fileName(long, page = 3, total = 9)
        assertTrue("标题要截断，避免超出文件系统长度限制", n.length < 70)
        assertTrue(n.endsWith("_3.jpg"))
    }

    @Test
    fun truncatedLengthMatchesCbzExport() {
        val long = "漫".repeat(200)
        val save = PageSave.fileName(long, 1, 9)
        val cbz = CbzExport.fileName(long)
        val saveBase = save.removeSuffix("_1.jpg")
        assertEquals("存图与 CBZ 导出截断到同一长度", CbzExport.TITLE_SAFE_MAX, saveBase.length)
        assertEquals("同书两条路径前缀一致", saveBase, cbz.removeSuffix(".cbz"))
    }

    @Test
    fun pagePaddingFollowsTotalDigits() {
        // 补零宽度跟着"总页数"的位数走：1000 页 → 4 位；9 页 / 1 页 → 1 位（本来就不需要补）
        assertEquals("A_0001.jpg", PageSave.fileName("A", 1, 1000))
        assertEquals("A_1.jpg", PageSave.fileName("A", 1, 9))
        assertEquals("A_1.jpg", PageSave.fileName("A", 1, 1))
        assertEquals("A_010.jpg", PageSave.fileName("A", 10, 120))
    }

    @Test
    fun mimeMatchesExtension() {
        assertEquals("image/jpeg", PageSave.mimeOf("jpg"))
        assertEquals("image/png", PageSave.mimeOf("PNG"))
        assertEquals("image/webp", PageSave.mimeOf("webp"))
        assertEquals("image/jpeg", PageSave.mimeOf("unknown"))
    }

    // ---- 真实格式嗅探（保存的是原始页字节，不能一律标 .jpg）----

    @Test
    fun sniffExt_matchesRealImageFormat() {
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        val webp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray()
        val gif = "GIF89a".toByteArray()
        assertEquals("jpg", PageSave.sniffExt(jpg))
        assertEquals("png", PageSave.sniffExt(png))
        assertEquals("webp", PageSave.sniffExt(webp))
        assertEquals("gif", PageSave.sniffExt(gif))
    }

    @Test
    fun sniffExt_unknownOrShortBytesFallBackToJpg() {
        // 旧行为兜底：认不出的字节流仍按 jpg 落盘，绝不抛异常
        assertEquals("jpg", PageSave.sniffExt(ByteArray(0)))
        assertEquals("jpg", PageSave.sniffExt(byteArrayOf(1, 2, 3)))
        // 只有 RIFF 头没有 WEBP 标记（如 WAV）不算 webp
        val wav = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WAVE".toByteArray()
        assertEquals("jpg", PageSave.sniffExt(wav))
    }

    @Test
    fun sniffExt_extendsFileNameAndMime() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ext = PageSave.sniffExt(png)
        assertEquals("漫画_1.png", PageSave.fileName("漫画", 1, 1, ext))
        assertEquals("image/png", PageSave.mimeOf(ext))
        assertEquals("image/gif", PageSave.mimeOf("gif"))
    }}
