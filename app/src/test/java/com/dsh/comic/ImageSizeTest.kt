package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 读取图片尺寸（条漫占位与 webtoon 检测的基础）。
 *
 * 用例分两类：
 * 1. **真实文件**（`src/test/resources/imgsize/`，用 Pillow 生成）——格式细节交给真实编码器来考，
 *    比手搓字节更可信；覆盖普通/渐进 JPEG、带大 EXIF 段的 JPEG、PNG/GIF/BMP/WebP；
 * 2. **畸形输入**——截断、伪装扩展名、空数据：必须返回 null 而不是抛异常或给出错误尺寸。
 */
class ImageSizeTest {

    private fun res(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("imgsize/$name")!!.readBytes()

    private fun size(name: String): ImageSize.Size? = ImageSize.read(res(name))

    // ---------------- 真实文件 ----------------

    @Test
    fun readsPlainFormats() {
        assertEquals(120 to 80, size("plain_120x80.jpg").let { it!!.width to it.height })
        assertEquals(120 to 80, size("plain_120x80.png").let { it!!.width to it.height })
        assertEquals(120 to 80, size("plain_120x80.gif").let { it!!.width to it.height })
        assertEquals(120 to 80, size("plain_120x80.bmp").let { it!!.width to it.height })
        assertEquals(120 to 80, size("plain_120x80.webp").let { it!!.width to it.height })
    }

    @Test
    fun readsProgressiveJpeg() {
        // 渐进式 JPEG 的 SOF2 —— 只找 SOF0 的实现会在这里返回 null
        assertEquals(321 to 234, size("progressive_321x234.jpg").let { it!!.width to it.height })
    }

    @Test
    fun skipsExifSegmentBeforeSof() {
        // 前面挂了一大段 APP1(EXIF)，按固定偏移读会读到垃圾
        assertEquals(77 to 55, size("exif_77x55.jpg").let { it!!.width to it.height })
    }

    @Test
    fun readsLongStripAndWidePages() {
        val strip = size("longstrip_200x1600.png")!!
        assertEquals(200, strip.width)
        assertEquals(1600, strip.height)
        assertEquals("条漫的高宽比应为 8", 8f, strip.ratio, 0.01f)

        // ratio 是「高/宽」：800x200 的宽页是 0.25（<1），条漫才会 >1
        val wide = size("wide_800x200.jpg")!!
        assertEquals(0.25f, wide.ratio, 0.01f)
    }

    @Test
    fun onlyTheHeadIsNeeded() {
        // 调用方只会喂头部若干字节：截到 4KB 也必须能读出来（JPEG 的 SOF 通常很靠前）
        for (name in listOf("plain_120x80.jpg", "progressive_321x234.jpg", "plain_120x80.png")) {
            val head = res(name).copyOfRange(0, minOf(4096, res(name).size))
            assertTrue("$name 只给头部也应读得出", ImageSize.read(head) != null)
        }
    }

    // ---------------- 畸形输入 ----------------

    @Test
    fun handlesJunkAndTruncation() {
        assertNull(ImageSize.read(null))
        assertNull(ImageSize.read(ByteArray(0)))
        assertNull(ImageSize.read(ByteArray(11)))                 // 太短
        assertNull(ImageSize.read("这不是图片，只是文本内容而已".toByteArray()))
        assertNull(ImageSize.read(ByteArray(4096) { 0x41 }))      // 全 'A'
    }

    @Test
    fun truncatedRealFilesReturnNullOrCorrect() {
        // 截断到只剩签名：不该崩，也不该给出垃圾尺寸
        assertNull(ImageSize.read(res("plain_120x80.png").copyOfRange(0, 8)))
        assertNull(ImageSize.read(res("plain_120x80.jpg").copyOfRange(0, 3)))
        assertNull(ImageSize.read(res("plain_120x80.webp").copyOfRange(0, 27)))
    }

    @Test
    fun jpegWithOnlySoiAndEoiIsNull() {
        // FFD8 FFD9：合法开头但永远等不到 SOF
        assertNull(ImageSize.read(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()) + ByteArray(20)))
    }

    @Test
    fun zeroDimensionIsRejected() {
        // 手工构造 PNG 头，宽高写 0 → 必须当作无效
        val png = ByteArray(40)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        sig.copyInto(png)
        "IHDR".toByteArray().copyInto(png, 12)
        // 宽高保持 0
        assertNull(ImageSize.read(png))
    }

    @Test
    fun jpegMarkerFillBytesAreHandled() {
        // 有些编码器会写 FF FF FF C0（填充字节），解析器要能跳过
        val b = ByteArray(32)
        b[0] = 0xFF.toByte(); b[1] = 0xD8.toByte()      // SOI
        b[2] = 0xFF.toByte(); b[3] = 0xFF.toByte()      // 填充
        b[4] = 0xFF.toByte(); b[5] = 0xC0.toByte()      // SOF0
        b[6] = 0x00; b[7] = 0x11                        // 段长 17
        b[8] = 0x08                                     // 精度
        b[9] = 0x02; b[10] = 0x58                       // 高 600
        b[11] = 0x03; b[12] = 0x20                      // 宽 800
        val s = ImageSize.read(b)
        assertEquals(800, s!!.width)
        assertEquals(600, s.height)
    }
}
