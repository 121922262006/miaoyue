package com.dsh.comic

import kotlin.math.abs
import kotlin.math.floor

/**
 * 图像重采样（**纯逻辑**，可 JVM 单测）。
 *
 * ## 为什么不用 `Bitmap.createScaledBitmap`
 * Android 那个走的是**双线性**。实测（见 `docs/research/06-超分能力评估.md`）在漫画线稿上：
 *
 * | 放大核 | PSNR | 边缘能量 | 平坦区噪声放大 |
 * |---|---|---|---|
 * | 双线性 | 20.71 | 8.50 | +44% |
 * | **双三次** | **21.35** | 8.05 | **+38%** |
 *
 * 双三次的 PSNR 高 **0.64 dB**、噪声反而更低（因为它更平滑，不会把双线性的块状台阶放大）。
 * 所以自己实现一个。
 *
 * ## 为什么是 Catmull-Rom
 * 它是双三次插值里最常用的核：4 抽头、无参数、对线稿足够好。
 * Lanczos 再多一点质量（实测 PSNR 只高 0.1 dB），但抽头更多、代码更复杂，不划算。
 *
 * ## 可分离
 * 二维重采样拆成「先横向、再纵向」两次一维重采样：复杂度从 O(n²) 降到 O(2n)。
 */
object Resample {

    /** 定点权重精度。用整数累加避免浮点误差在长循环里累积。 */
    private const val FIX = 1024

    /**
     * 把 [src]（ARGB_8888，`sw×sh`）重采样成 `dw×dh`，返回新数组。
     *
     * 尺寸不变时**直接返回入参的副本语义**（调用方通常紧接着就地锐化，所以这里返回新数组即可）。
     */
    fun resize(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        require(sw > 0 && sh > 0 && dw > 0 && dh > 0) { "尺寸必须为正" }
        require(src.size >= sw * sh) { "源数组长度不足" }

        // 横向：sw×sh → dw×sh
        val tmp = IntArray(dw * sh)
        if (dw == sw) {
            System.arraycopy(src, 0, tmp, 0, sw * sh)
        } else {
            val (idx, wts) = taps(sw, dw)
            for (y in 0 until sh) {
                val srcRow = y * sw
                val dstRow = y * dw
                for (x in 0 until dw) {
                    val base = idx[x]
                    val wb = x * 4
                    var a = 0; var r = 0; var g = 0; var b = 0
                    for (k in 0 until 4) {
                        val w = wts[wb + k]
                        val p = src[srcRow + (base + k).coerceIn(0, sw - 1)]
                        a += ((p ushr 24) and 0xFF) * w
                        r += ((p ushr 16) and 0xFF) * w
                        g += ((p ushr 8) and 0xFF) * w
                        b += (p and 0xFF) * w
                    }
                    tmp[dstRow + x] = pack(a, r, g, b)
                }
            }
        }

        // 纵向：dw×sh → dw×dh
        val out = IntArray(dw * dh)
        if (dh == sh) {
            System.arraycopy(tmp, 0, out, 0, dw * sh)
        } else {
            val (idx, wts) = taps(sh, dh)
            for (y in 0 until dh) {
                val base = idx[y]
                val wb = y * 4
                val r0 = base.coerceIn(0, sh - 1) * dw
                val r1 = (base + 1).coerceIn(0, sh - 1) * dw
                val r2 = (base + 2).coerceIn(0, sh - 1) * dw
                val r3 = (base + 3).coerceIn(0, sh - 1) * dw
                val w0 = wts[wb]; val w1 = wts[wb + 1]; val w2 = wts[wb + 2]; val w3 = wts[wb + 3]
                val dstRow = y * dw
                for (x in 0 until dw) {
                    val p0 = tmp[r0 + x]; val p1 = tmp[r1 + x]
                    val p2 = tmp[r2 + x]; val p3 = tmp[r3 + x]
                    val a = ((p0 ushr 24) and 0xFF) * w0 + ((p1 ushr 24) and 0xFF) * w1 +
                        ((p2 ushr 24) and 0xFF) * w2 + ((p3 ushr 24) and 0xFF) * w3
                    val r = ((p0 ushr 16) and 0xFF) * w0 + ((p1 ushr 16) and 0xFF) * w1 +
                        ((p2 ushr 16) and 0xFF) * w2 + ((p3 ushr 16) and 0xFF) * w3
                    val g = ((p0 ushr 8) and 0xFF) * w0 + ((p1 ushr 8) and 0xFF) * w1 +
                        ((p2 ushr 8) and 0xFF) * w2 + ((p3 ushr 8) and 0xFF) * w3
                    val b = (p0 and 0xFF) * w0 + (p1 and 0xFF) * w1 +
                        (p2 and 0xFF) * w2 + (p3 and 0xFF) * w3
                    out[dstRow + x] = pack(a, r, g, b)
                }
            }
        }
        return out
    }

    /** 定点累加 → 像素（除以 FIX 并四舍五入，再夹到 0..255）。 */
    private fun pack(a: Int, r: Int, g: Int, b: Int): Int {
        val half = FIX / 2
        val ca = ((a + half) / FIX).coerceIn(0, 255)
        val cr = ((r + half) / FIX).coerceIn(0, 255)
        val cg = ((g + half) / FIX).coerceIn(0, 255)
        val cb = ((b + half) / FIX).coerceIn(0, 255)
        return (ca shl 24) or (cr shl 16) or (cg shl 8) or cb
    }

    /**
     * 预计算每个输出位置对应的 4 个源下标与定点权重。
     *
     * 源坐标映射：`center = (o + 0.5) * srcSize / dstSize - 0.5`，
     * 取 `base = floor(center) - 1`，则 4 个抽头是 `base..base+3`。
     * 权重按 Catmull-Rom 核算，再**归一化到总和 = [FIX]**（边界处权重被裁掉，不归一化会整体变暗）。
     */
    private fun taps(srcSize: Int, dstSize: Int): Pair<IntArray, IntArray> {
        val idx = IntArray(dstSize)
        val wts = IntArray(dstSize * 4)
        val ratio = srcSize.toDouble() / dstSize
        for (o in 0 until dstSize) {
            val center = (o + 0.5) * ratio - 0.5
            val base = floor(center).toInt() - 1
            var sum = 0.0
            val w = DoubleArray(4)
            for (k in 0 until 4) {
                w[k] = cubic(center - (base + k))
                sum += w[k]
            }
            // 归一化（sum 理论上恒为 1，但边界/极小数情况下会有偏差）
            val inv = if (abs(sum) < 1e-9) 0.0 else 1.0 / sum
            idx[o] = base
            var acc = 0
            for (k in 0 until 4) {
                val wi = Math.round(w[k] * inv * FIX).toInt()
                wts[o * 4 + k] = wi
                acc += wi
            }
            // 把四舍五入的零头补到中间那个抽头上，保证总和精确 = FIX
            wts[o * 4 + 1] += FIX - acc
        }
        return idx to wts
    }

    /**
     * Catmull-Rom 三次核。
     * 支撑区间 (-2, 2)，在 |x|=1 处为 0（所以四个抽头里两端各贡献一点负瓣，用于锐化过渡）。
     */
    private fun cubic(x: Double): Double {
        val ax = abs(x)
        return when {
            ax <= 1.0 -> 1.5 * ax * ax * ax - 2.5 * ax * ax + 1.0
            ax < 2.0 -> -0.5 * ax * ax * ax + 2.5 * ax * ax - 4.0 * ax + 2.0
            else -> 0.0
        }
    }
}
