package com.dsh.comic

import kotlin.math.abs
import kotlin.math.max

/**
 * 超分的**像素算法层** —— 纯 IntArray 运算，不碰 Android 框架，可 JVM 单测。
 *
 * 算法是标准的 **unsharp mask（USM）**：`出 = 原 + 强度 × (原 − 邻域均值)`。
 * 邻域均值相当于一次低通模糊，「原 − 模糊」就是高频（线条/边缘），把它加回去，
 * 线条就变实了 —— 这正是"放大发虚"的解药。
 *
 * ## 两个防止"越修越难看"的护栏
 * 1. **光晕抑制（halo slack）**：结果允许超出邻域各通道极值，但**只允许一点点**
 * （见 [SuperRes.haloSlack]）。没有这道限制，强锐化会在黑线两侧修出白边、
 * 白线两侧修出黑边（USM 的经典副作用）；但**限制得太死（直接夹在极值内）会把锐化废掉**
 * ——漫画是硬边线条画，阶跃边缘的暗侧本身就是邻域最小值，夹住它就永远无法变暗。
 * 这个坑是第一版写错、被单测抓出来的，详见 [SuperRes.haloSlack] 的注释。
 * 2. **边缘自适应（仅增强档）**：算中心与邻域均值的差当作"这里是不是边缘"，
 * 差值小（平坦区）就不锐化。否则平坦区的压缩噪点会被当成细节一起放大，
 * 画面看着"脏"。平坦区保持原样，是漫画（大面积纯色）最需要的。
 *
 * ## 为什么是**就地**处理（第一版不是）
 * 第一版 `enhance` 返回一个新数组，于是内存里同时躺着「输入数组 + 输出数组 + 结果位图」
 * 三份 4 B/px —— 一张 2000×3000 的页就是 72 MB，只能把像素上限压到 400 万，
 * 结果**常见扫描页全被跳过**（实测：功能形同虚设）。
 * 改成就地处理后只剩「数组 + 位图」两份，上限翻倍到 800 万像素，覆盖 2000×3000。
 *
 * 就地处理的关键是**不能让写入踩到还没读的原图**：这里用「延迟 r 行写回 + 2r+1 行环形缓冲」
 * 解决 —— 第 k 轮先把原图第 k 行拷进环，再算并写回第 (k−r) 行。此刻：
 * - 环里正好是原图第 (k−2r)…k 行，覆盖了计算第 (k−r) 行所需的全部邻域；
 * - 第 (k−r) 行早在第 (k−r) 轮就拷进环了，所以写回它不会破坏任何**还没读**的数据。
 *
 * 颜色格式沿用 Android 的 ARGB_8888（`IntArray`，每像素 0xAARRGGBB）。
 */
object SuperResFilter {

    /** 边缘自适应的软阈值下界：差值小于它 → 判定为平坦，不锐化。 */
    private const val EDGE_LO = 4f

    /** 边缘自适应的软阈值上界：差值大于它 → 判定为强边缘，全力锐化。 */
    private const val EDGE_HI = 24f

    /**
     * **就地**增强：直接修改 [px]（ARGB_8888，长度须 ≥ w×h）。
     *
     * @return 是否真的改动了像素。档位为关 / 尺寸过小 / 数组不够长时返回 false 且**不动**数组。
     */
    fun enhanceInPlace(
        px: IntArray, w: Int, h: Int, level: Int,
        sharpenPct: Int = SuperRes.SHARPEN_PCT_DEFAULT,
    ): Boolean {
        if (level == SuperRes.LEVEL_OFF) return false
        if (w < 3 || h < 3) return false
        if (px.size < w * h) return false
        // R53 / C-05：强度 0% → 系数 0 → 直接返回（不做任何多余算力，也不动数组）
        val strength = SuperRes.sharpenStrength(level, sharpenPct)
        if (strength <= 0f) return false
        unsharpInPlace(
            px, w, h,
            strength = strength,
            radius = SuperRes.sampleRadius(level).coerceIn(1, 2),
            adaptive = SuperRes.edgeAdaptive(level),
            slack = SuperRes.haloSlack(level).coerceAtLeast(0)
        )
        return true
    }

    /**
     * USM 主循环（就地）。
     *
     * @param radius 邻域半径：1 = 3×3，2 = 5×5（粗线条受益更多，代价是采样点翻倍）
     * @param adaptive 是否按边缘强度调节锐化量（见类注释的护栏 2）
     * @param slack 光晕余量：结果允许超出邻域极值的色阶数（见类注释的护栏 1）
     */
    private fun unsharpInPlace(
        px: IntArray, w: Int, h: Int,
        strength: Float, radius: Int, adaptive: Boolean, slack: Int
    ) {
        val r = radius
        val ringRows = 2 * r + 1
        // 环形缓冲：只存原图的 2r+1 行（r=2 时 5 行，2000 宽 ≈ 40 KB）
        val ring = IntArray(ringRows * w)

        // k 从 0 走到 h-1+r：前 h 轮负责"把原图第 k 行装进环"，
        // 从第 r 轮起负责"算出并写回第 k-r 行"；最后 r 轮只出不进（收尾最后几行）。
        for (k in 0 until h + r) {
            if (k < h) System.arraycopy(px, k * w, ring, (k % ringRows) * w, w)

            val outY = k - r
            if (outY < 0) continue

            val outRowBase = outY * w
            val centerRowBase = (outY % ringRows) * w
            val y0 = (outY - r).coerceAtLeast(0)
            val y1 = (outY + r).coerceAtMost(h - 1)

            for (x in 0 until w) {
                val c = ring[centerRowBase + x]
                val ca = (c ushr 24) and 0xFF
                val cr = (c ushr 16) and 0xFF
                val cg = (c ushr 8) and 0xFF
                val cb = c and 0xFF

                val x0 = (x - r).coerceAtLeast(0)
                val x1 = (x + r).coerceAtMost(w - 1)

                // 邻域统计：均值（做模糊）+ 各通道极值（定光晕余量）
                var sumR = 0; var sumG = 0; var sumB = 0; var n = 0
                var mnR = 255; var mxR = 0
                var mnG = 255; var mxG = 0
                var mnB = 255; var mxB = 0
                for (yy in y0..y1) {
                    val row = (yy % ringRows) * w
                    for (xx in x0..x1) {
                        val p = ring[row + xx]
                        val pr = (p ushr 16) and 0xFF
                        val pg = (p ushr 8) and 0xFF
                        val pb = p and 0xFF
                        sumR += pr; sumG += pg; sumB += pb; n++
                        if (pr < mnR) mnR = pr
                        if (pr > mxR) mxR = pr
                        if (pg < mnG) mnG = pg
                        if (pg > mxG) mxG = pg
                        if (pb < mnB) mnB = pb
                        if (pb > mxB) mxB = pb
                    }
                }
                val blurR = sumR.toFloat() / n
                val blurG = sumG.toFloat() / n
                val blurB = sumB.toFloat() / n

                // 边缘自适应：差值越大越像边缘，锐化越足；平坦区（差 < EDGE_LO）完全不锐化
                var kk = strength
                if (adaptive) {
                    val edge = max(abs(cr - blurR), max(abs(cg - blurG), abs(cb - blurB)))
                    kk *= ((edge - EDGE_LO) / (EDGE_HI - EDGE_LO)).coerceIn(0f, 1f)
                }

                // 光晕余量：允许超出邻域极值 slack 个色阶，但不许更多
                // （直接夹在极值内会把硬边线条的锐化彻底废掉，见类注释）
                val loR = (mnR - slack).coerceAtLeast(0); val hiR = (mxR + slack).coerceAtMost(255)
                val loG = (mnG - slack).coerceAtLeast(0); val hiG = (mxG + slack).coerceAtMost(255)
                val loB = (mnB - slack).coerceAtLeast(0); val hiB = (mxB + slack).coerceAtMost(255)

                val rr = (cr + kk * (cr - blurR)).toInt().coerceIn(loR, hiR)
                val gg = (cg + kk * (cg - blurG)).toInt().coerceIn(loG, hiG)
                val bb = (cb + kk * (cb - blurB)).toInt().coerceIn(loB, hiB)
                px[outRowBase + x] = (ca shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
    }
}
