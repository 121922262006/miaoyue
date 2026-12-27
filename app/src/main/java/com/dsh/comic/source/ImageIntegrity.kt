package com.dsh.comic.source

import com.dsh.comic.ImageSize

/**
 * 下载图片完整性判定（A-05）：**容器尾标记** + **头部尺寸可解** 双判据。
 *
 * 为什么需要：下载链路原来把 HTTP 200 的字节直接 `writeBytes` 落盘，
 * 遇到连接中途断开 / 代理返回半截内容 / 源站返回错误页时，截断图会静默进缓存，
 * 直到用户翻到那一页才看到裂图。
 *
 * 判据故意只用**纯字节运算**（不依赖 Android Bitmap），因此可离线单测：
 * - 容器尾标记：JPEG 以 `FF D9` 结束；PNG 末尾是 `IEND` 块；GIF 以 `0x3B` 结束；
 *   带明显长度或声明尺寸的容器核对声明长度不超出现有字节（半截即截断）；
 * - 头部尺寸：复用 [ImageSize.read] 只读头部的宽高解析，宽高均需 > 0（能“解出尺寸”）。
 *
 * 未知魔数（例如错误页 HTML、纯文本）判为 [Verdict.UNKNOWN_FORMAT]，同样视为不完整。
 */
object ImageIntegrity {

    enum class Verdict {
        OK,
        EMPTY,
        UNKNOWN_FORMAT,
        TRUNCATED,
        BAD_DIMENSIONS,
    }

    /** 判定一条下载到的图片字节是否完整可用。 */
    fun check(bytes: ByteArray): Verdict {
        if (bytes.isEmpty()) return Verdict.EMPTY
        val verdict = when {
            isJpeg(bytes) -> checkJpeg(bytes)
            isPng(bytes) -> checkPng(bytes)
            isGif(bytes) -> checkGif(bytes)
            isWebp(bytes) -> checkWebp(bytes)
            isBmp(bytes) -> checkBmp(bytes)
            else -> Verdict.UNKNOWN_FORMAT
        }
        if (verdict != Verdict.OK) return verdict
        // 第二判据：头部尺寸解析成功且宽高都为正
        val size = ImageSize.read(bytes)
        if (size == null || size.width <= 0 || size.height <= 0) return Verdict.BAD_DIMENSIONS
        return Verdict.OK
    }

    /** 便捷布尔入口：完整返回 true。 */
    fun isCompleteImage(bytes: ByteArray): Boolean = check(bytes) == Verdict.OK

    // - ----- ----- ----- 格式判定 - ----- ----- -----

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun ascii(b: ByteArray, i: Int, s: String): Boolean {
        if (i < 0 || i + s.length > b.size) return false
        for (k in s.indices) if (u8(b, i + k) != s[k].code) return false
        return true
    }

    private fun le32(b: ByteArray, i: Int): Long =
        if (i + 3 >= b.size) -1L
        else u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or
            (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)

    private fun isJpeg(b: ByteArray) = b.size >= 2 && u8(b, 0) == 0xFF && u8(b, 1) == 0xD8
    private fun isPng(b: ByteArray) =
        b.size >= 8 && u8(b, 0) == 0x89 && ascii(b, 1, "PNG") && u8(b, 4) == 0x0D && u8(b, 5) == 0x0A

    private fun isGif(b: ByteArray) = ascii(b, 0, "GIF87a") || ascii(b, 0, "GIF89a")
    private fun isWebp(b: ByteArray) = b.size >= 12 && ascii(b, 0, "RIFF") && ascii(b, 8, "WEBP")
    private fun isBmp(b: ByteArray) = b.size >= 2 && ascii(b, 0, "BM")

    /** JPEG：从末尾回看找 EOI `FF D9`，其后只允许 0x00 填充。 */
    private fun checkJpeg(b: ByteArray): Verdict {
        if (b.size < 4) return Verdict.TRUNCATED
        var end = b.size - 1
        // 少数源站会在 EOI 后补 0x00 对齐
        var zeros = 0
        while (end > 1 && u8(b, end) == 0x00 && zeros < 16) {
            end--
            zeros++
        }
        if (end < 1) return Verdict.TRUNCATED
        return if (u8(b, end) == 0xD9 && u8(b, end - 1) == 0xFF) Verdict.OK else Verdict.TRUNCATED
    }

    /** PNG：末尾必须是 IEND 块（长度 0 + "IEND" + CRC）。 */
    private fun checkPng(b: ByteArray): Verdict {
        if (b.size < 12) return Verdict.TRUNCATED
        val n = b.size
        // 最后一 12 字节 = [len:4=0]["IEND"][crc:4]
        val iend = n - 8
        if (le32(b, n - 12) != 0L || !ascii(b, iend, "IEND")) return Verdict.TRUNCATED
        return Verdict.OK
    }

    /** GIF：尾字节必须是 trailer `0x3B`。 */
    private fun checkGif(b: ByteArray): Verdict {
        if (b.size < 8) return Verdict.TRUNCATED
        return if (u8(b, b.size - 1) == 0x3B) Verdict.OK else Verdict.TRUNCATED
    }

    /** WebP：RIFF 头声明的 `size + 8` 必须不超过实际字节数（小于等于即未截断）。 */
    private fun checkWebp(b: ByteArray): Verdict {
        if (b.size < 30) return Verdict.TRUNCATED
        val declared = le32(b, 4)
        if (declared < 12L) {
            // 老式「简单有损」WebP 偶见 RIFF 大小字段为 0：退回按文件长度接近判断，交给 ImageSize 判尺寸
            return Verdict.OK
        }
        val total = declared + 8L
        return if (b.size.toLong() >= total) Verdict.OK else Verdict.TRUNCATED
    }

    /** BMP：文件头声明的总长度必须不超过实际字节数。 */
    private fun checkBmp(b: ByteArray): Verdict {
        if (b.size < 26) return Verdict.TRUNCATED
        val declared = le32(b, 2)
        if (declared > 0L && b.size.toLong() < declared) return Verdict.TRUNCATED
        return Verdict.OK
    }
}