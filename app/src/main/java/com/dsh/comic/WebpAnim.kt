package com.dsh.comic

/**
 * 动画 WebP 检测（纯逻辑，头部即可判定，可单测）。
 *
 * 背景：阅读器的位图解码管线（BitmapFactory）对动画 WebP 只出**第一帧** ——
 * 用户书架里的动图漫画打开全成了静止画面。检测到动画页后交给
 * `PageLoader.decodeAnimated`（ImageDecoder，**API 31+**；`createSource(byte[])` 自 31 才有）走 Drawable 播放路径；
 * API 31 以下或解码失败仍回退静态第一帧（老设备行为不变）。
 *
 * WebP 结构：`RIFF<size>WEBP` 12 字节头后跟 chunk；动画页必有 `VP8X` 扩展头，
 * 其 payload 第 1 字节的 bit1（0x02）= ANIMATION 标志。
 */
object WebpAnim {

    fun isAnimated(bytes: ByteArray?): Boolean {
        val b = bytes ?: return false
        if (b.size < 30) return false
        if (b[0] != 'R'.code.toByte() || b[1] != 'I'.code.toByte() ||
            b[2] != 'F'.code.toByte() || b[3] != 'F'.code.toByte()
        ) return false
        if (b[8] != 'W'.code.toByte() || b[9] != 'E'.code.toByte() ||
            b[10] != 'B'.code.toByte() || b[11] != 'P'.code.toByte()
        ) return false
        var i = 12
        while (i + 8 <= b.size) {
            val isVp8x = b[i] == 'V'.code.toByte() && b[i + 1] == 'P'.code.toByte() &&
                b[i + 2] == '8'.code.toByte() && b[i + 3] == 'X'.code.toByte()
            // 跳到下一 chunk：fourcc(4) + size(4, LE) + payload(+1 奇数对齐)
            val size = (b[i + 4].toInt() and 0xFF) or
                ((b[i + 5].toInt() and 0xFF) shl 8) or
                ((b[i + 6].toInt() and 0xFF) shl 16) or
                ((b[i + 7].toInt() and 0xFF) shl 24)
            // R32：负长度（最高位为 1）与越界长度都必须拒绝，避免 i 溢出回绕/循环失控
            if (size < 0) return false
            val payloadStart = i + 8
            if (payloadStart.toLong() + size > b.size) return false
            if (isVp8x) {
                // R32：VP8X 至少要有 1 字节标志位；旧实现只查了 chunk 头，截断文件会在 b[i+8] 越界崩溃
                if (size < 1) return false
                val flags = b[payloadStart].toInt() and 0xFF   // 块头(8B)后第 1 字节 = 全局标志
                return (flags and 0x02) != 0            // bit1 = ANIMATION
            }
            val step = 8L + size + (size and 1)
            if (step > Int.MAX_VALUE || i.toLong() + step > b.size) return false
            i += step.toInt()
        }
        return false
    }
}
