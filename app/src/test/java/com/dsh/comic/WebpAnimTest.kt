package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WebpAnim] 动画 WebP 头部检测契约测试（纯 JVM，不碰 Context / 解码管线）。
 *
 * 覆盖：null / 空 / 短包、RIFF 与 WEBP 四cc 校验、VP8 静态帧、VP8L 无损、
 * VP8X 动画位 0/1、坏 chunk 长度、奇数载荷对齐步进。样本字节布局严格对照
 * `WebpAnim.isAnimated` 的逐分支实现构造。
 */
class WebpAnimTest {

    private fun riffWebpHead(): ByteArray {
        val h = ByteArray(12)
        h[0] = 'R'.code.toByte(); h[1] = 'I'.code.toByte()
        h[2] = 'F'.code.toByte(); h[3] = 'F'.code.toByte()
        h[8] = 'W'.code.toByte(); h[9] = 'E'.code.toByte()
        h[10] = 'B'.code.toByte(); h[11] = 'P'.code.toByte()
        return h
    }

    /** 构造一个 chunk：fourcc(4) + size(4, LE) + payload；奇数载荷补 1 字节对齐。 */
    private fun chunk(fourcc: String, payload: ByteArray, sizeOverride: Int? = null): ByteArray {
        val hdr = ByteArray(8)
        hdr[0] = fourcc[0].code.toByte()
        hdr[1] = fourcc[1].code.toByte()
        hdr[2] = fourcc[2].code.toByte()
        hdr[3] = fourcc[3].code.toByte()
        val size = sizeOverride ?: payload.size
        hdr[4] = (size and 0xFF).toByte()
        hdr[5] = ((size shr 8) and 0xFF).toByte()
        hdr[6] = ((size shr 16) and 0xFF).toByte()
        hdr[7] = ((size shr 24) and 0xFF).toByte()
        var body = hdr + payload
        if (size and 1 == 1) body += 0
        return body
    }

    /** VP8X chunk：payload 首字节为全局标志位，其余 9 字节置 0。 */
    private fun vp8x(flags: Int): ByteArray {
        val payload = ByteArray(10)
        payload[0] = flags.toByte()
        return chunk("VP8X", payload)
    }

    private fun join(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    // ============ 入参防御 ============

    @Test
    fun isAnimated_nullBytes_returnsFalse() {
        assertFalse(WebpAnim.isAnimated(null))
    }

    @Test
    fun isAnimated_emptyBytes_returnsFalse() {
        assertFalse(WebpAnim.isAnimated(ByteArray(0)))
    }

    @Test
    fun isAnimated_shorterThan30Bytes_returnsFalse() {
        assertFalse(WebpAnim.isAnimated(ByteArray(10)))
        assertFalse(WebpAnim.isAnimated(ByteArray(29)))
    }

    // ============ 头部四cc 校验 ============

    @Test
    fun isAnimated_nonRiffHeader_returnsFalse() {
        val bytes = join(riffWebpHead(), chunk("VP8 ", ByteArray(10)))
        for (i in 0..3) bytes[i] = 'X'.code.toByte()
        assertFalse(WebpAnim.isAnimated(bytes))
    }

    @Test
    fun isAnimated_riffWithoutWebpFourcc_returnsFalse() {
        val bytes = join(riffWebpHead(), chunk("VP8 ", ByteArray(10)))
        for (i in 8..11) bytes[i] = 'X'.code.toByte()
        assertFalse(WebpAnim.isAnimated(bytes))
    }

    // ============ 静态 / 无损帧 ============

    @Test
    fun isAnimated_vp8StaticFrame_returnsFalse() {
        val bytes = join(riffWebpHead(), chunk("VP8 ", ByteArray(10)))
        assertFalse(WebpAnim.isAnimated(bytes))
    }

    @Test
    fun isAnimated_vp8LosslessFrame_returnsFalse() {
        val bytes = join(riffWebpHead(), chunk("VP8L", ByteArray(10)))
        assertFalse(WebpAnim.isAnimated(bytes))
    }

    // ============ VP8X 动画位 ============

    @Test
    fun isAnimated_vp8xWithoutAnimationBit_returnsFalse() {
        assertFalse(WebpAnim.isAnimated(join(riffWebpHead(), vp8x(0x00))))
    }

    @Test
    fun isAnimated_vp8xWithAnimationBit_returnsTrue() {
        assertTrue(WebpAnim.isAnimated(join(riffWebpHead(), vp8x(0x02))))
    }

    @Test
    fun isAnimated_vp8xMixedFlagsAnimationBitSet_returnsTrue() {
        // bit0 (0x01) 与 bit1 (0x02) 同时置位：动画位仍应识别为 true。
        assertTrue(WebpAnim.isAnimated(join(riffWebpHead(), vp8x(0x03))))
    }

    // ============ chunk 步进 ============

    @Test
    fun isAnimated_badChunkLengthJumpsPastEnd_returnsFalseWithoutCrash() {
        // 首 chunk 长度字段给一个超大值，步进后越过包尾；不应越界读，循环退出即 false。
        val bytes = join(riffWebpHead(), chunk("VP8 ", ByteArray(1), sizeOverride = 0x00FFFFFF))
        assertFalse(WebpAnim.isAnimated(bytes))
    }

    @Test
    fun isAnimated_oddPayloadAlignment_findsFollowingVp8x() {
        // 前置 chunk 载荷为奇数（5 字节），按 1 字节对齐步进；其后 VP8X 动画位应被扫到。
        val bytes = join(riffWebpHead(), chunk("VP8 ", ByteArray(5)), vp8x(0x02))
        assertTrue(WebpAnim.isAnimated(bytes))
    }

    @Test
    fun isAnimated_evenPayloadAlignment_findsFollowingVp8x() {
        // 前置 chunk 载荷为偶数（10 字节），无对齐填充；其后 VP8X 动画位应被扫到。
        val bytes = join(riffWebpHead(), chunk("VP8 ", ByteArray(10)), vp8x(0x02))
        assertTrue(WebpAnim.isAnimated(bytes))
    }

    /** R32：VP8X 头后没有标志字节（size=0 / 文件被截断）不能越界崩溃。 */
    @Test
    fun isAnimated_truncatedVp8xHeader_returnsFalseWithoutCrash() {
        val bytes = join(riffWebpHead(), chunk("VP8X", ByteArray(0), sizeOverride = 0))
        assertFalse(WebpAnim.isAnimated(bytes))
    }

    /** R32：chunk 长度设为 Int.MAX_VALUE 时步进会溢出回绕成负下标，必须安全返回 false。 */
    @Test
    fun isAnimated_intMaxChunkSize_returnsFalseWithoutCrash() {
        val bytes = join(riffWebpHead(), chunk("VP8 ", ByteArray(0), sizeOverride = Int.MAX_VALUE))
        assertFalse(WebpAnim.isAnimated(bytes))
    }
}
