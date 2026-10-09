package com.dsh.comic

/**
 * 从图片字节流里**只读尺寸**（不解码像素）。
 *
 * 为什么要它：
 * - **条漫占位防抖**：连续滚动模式下，item 高度要等位图解码完才知道 → 图片一到就"跳"。
 *   提前拿到宽高就能先把占位尺寸定好，滚动不再抖。
 * - **自动 webtoon 检测**：按前几页的平均长宽比判断这本是不是条漫。
 *
 * 纯逻辑（只吃 ByteArray），因此可以喂真实文件做单测——这类"按格式抠几个字节"的代码
 * 最容易在偏移量上写错，而且错了不会崩，只会静默显示错尺寸。
 *
 * 覆盖 JPEG（含渐进式/EXIF）/ PNG / GIF / WebP（VP8、VP8L、VP8X）/ BMP；
 * 认不出来就返回 null（调用方退回默认占位尺寸，绝不抛）。
 */
object ImageSize {

    data class Size(val width: Int, val height: Int) {
        /** 高宽比：条漫判定用 */
        val ratio: Float get() = if (width <= 0) 0f else height.toFloat() / width
    }

    /**
     * @param bytes 图片开头若干字节即可（JPEG 通常 <4KB，WebP/PNG 更少）；
     *              给全量也没问题，函数只读头部。
     */
    fun read(bytes: ByteArray?): Size? {
        val b = bytes ?: return null
        if (b.size < 12) return null
        return when {
            isJpeg(b) -> jpeg(b)
            isPng(b) -> png(b)
            isGif(b) -> gif(b)
            isWebp(b) -> webp(b)
            isBmp(b) -> bmp(b)
            else -> null
        }
    }

    // ---------------- 格式判定 ----------------

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun be16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)

    private fun be32(b: ByteArray, i: Int): Long =
        (u8(b, i).toLong() shl 24) or (u8(b, i + 1).toLong() shl 16) or
            (u8(b, i + 2).toLong() shl 8) or u8(b, i + 3).toLong()

    private fun le16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)

    private fun le24(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8) or (u8(b, i + 2) shl 16)

    private fun le32(b: ByteArray, i: Int): Long =
        u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or
            (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)

    private fun ascii(b: ByteArray, i: Int, s: String): Boolean {
        if (i + s.length > b.size) return false
        for (k in s.indices) if (u8(b, i + k) != s[k].code) return false
        return true
    }

    private fun isJpeg(b: ByteArray) = u8(b, 0) == 0xFF && u8(b, 1) == 0xD8
    private fun isPng(b: ByteArray) = ascii(b, 0, "\u0089PNG")
    private fun isGif(b: ByteArray) = ascii(b, 0, "GIF87a") || ascii(b, 0, "GIF89a")
    private fun isWebp(b: ByteArray) = ascii(b, 0, "RIFF") && ascii(b, 8, "WEBP")
    private fun isBmp(b: ByteArray) = ascii(b, 0, "BM")

    // ---------------- 各格式 ----------------

    /**
     * JPEG：顺序扫段，找到 SOFn（C0–CF，除了 C4 霍夫曼表 / C8 保留 / CC 算术编码表）。
     *
     * 必须**跳过 APPn/COM 段**而不是找固定偏移：手机拍的照片前面常有一大段 EXIF，
     * 按固定偏移读会读到垃圾。段长是**大端且包含长度字段自身**（2 字节），所以前进 length。
     */
    private fun jpeg(b: ByteArray): Size? {
        var i = 2
        while (i + 3 < b.size) {
            if (u8(b, i) != 0xFF) { i++; continue }
            var marker = u8(b, i + 1)
            // 填充字节：FF FF ... FF marker
            while (marker == 0xFF && i + 2 < b.size) {
                i++
                marker = u8(b, i + 1)
            }
            i += 2
            when {
                marker == 0xD8 || marker == 0x01 || (marker in 0xD0..0xD7) -> continue  // 无长度字段
                marker == 0xD9 -> return null                                           // EOI，没找到 SOF
                else -> {
                    if (i + 1 >= b.size) return null
                    val len = be16(b, i)
                    if (len < 2) return null
                    val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
                    if (isSof) {
                        // SOF: [len:2][precision:1][height:2][width:2]
                        if (i + 7 > b.size) return null
                        val h = be16(b, i + 3)
                        val w = be16(b, i + 5)
                        return if (w > 0 && h > 0) Size(w, h) else null
                    }
                    i += len
                }
            }
        }
        return null
    }

    /** PNG: 8 字节签名 + IHDR 块（宽高都是大端 4 字节） */
    private fun png(b: ByteArray): Size? {
        if (!ascii(b, 12, "IHDR") || b.size < 24) return null
        val w = be32(b, 16)
        val h = be32(b, 20)
        return if (w in 1..100_000 && h in 1..100_000) Size(w.toInt(), h.toInt()) else null
    }

    /** GIF: 逻辑屏幕宽高，小端 2 字节 */
    private fun gif(b: ByteArray): Size? {
        if (b.size < 10) return null
        val w = le16(b, 6)
        val h = le16(b, 8)
        return if (w > 0 && h > 0) Size(w, h) else null
    }

    /** BMP: 文件头偏移 18/22 的小端 4 字节（高度可能为负表示自上而下，取绝对值） */
    private fun bmp(b: ByteArray): Size? {
        if (b.size < 26) return null
        val w = le32(b, 18)
        val h = le32(b, 22)
        val hh = if (h > 2_147_483_647L) (4_294_967_296L - h) else h
        return if (w in 1..100_000 && hh in 1..100_000) Size(w.toInt(), hh.toInt()) else null
    }

    /**
     * WebP 三种子格式：
     * - `VP8 `（有损）：帧标签 3 字节 + 同步码 9D 01 2A + 宽(14bit)/高(14bit)，小端；
     * - `VP8L`（无损）：签名 0x2F + 14bit(宽-1) + 14bit(高-1)；
     * - `VP8X`（扩展）：24bit(宽-1) + 24bit(高-1)，小端。
     */
    private fun webp(b: ByteArray): Size? {
        if (b.size < 30) return null
        return when {
            ascii(b, 12, "VP8 ") -> {
                // 载荷从 20 开始：帧标签 3 字节，然后同步码 9D 01 2A，再是宽/高
                val sync = 20 + 3
                if (sync + 6 >= b.size ||
                    u8(b, sync) != 0x9D || u8(b, sync + 1) != 0x01 || u8(b, sync + 2) != 0x2A
                ) {
                    null
                } else {
                    val w = le16(b, sync + 3) and 0x3FFF
                    val h = le16(b, sync + 5) and 0x3FFF
                    if (w > 0 && h > 0) Size(w, h) else null
                }
            }
            ascii(b, 12, "VP8L") -> {
                // 载荷从 20 开始：1 字节签名 0x2F，随后 14bit(宽-1) + 14bit(高-1) 小端
                if (u8(b, 20) != 0x2F || b.size < 25) null
                else {
                    val bits = le32(b, 21)
                    val w = (bits and 0x3FFF).toInt() + 1
                    val h = ((bits shr 14) and 0x3FFF).toInt() + 1
                    if (w > 1 && h > 1) Size(w, h) else null
                }
            }
            ascii(b, 12, "VP8X") -> {
                val i = 20 + 4          // chunk 头 8 + 标志 4
                if (i + 6 > b.size) null
                else {
                    val w = le24(b, i) + 1
                    val h = le24(b, i + 3) + 1
                    if (w > 1 && h > 1) Size(w, h) else null
                }
            }
            else -> null
        }
    }
}
