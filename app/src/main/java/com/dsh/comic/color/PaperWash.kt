package com.dsh.comic.color

import android.graphics.Bitmap

/**
 * 纸白洗白 / 暗部中性化 / 高光洗白 —— PC 侧 `tools/pipeline.py::postproc_ycbcr` 的端侧移植。
 *
 * ## 为什么加这三个（2026-11-03）
 *
 * PC 侧 11-03 那轮把后处理整链重写，逐本实测（`tools/book_qc.py` 的纸白/暗部指标）解决的是
 * 三类**观感脏**的问题，与"发色对不对"无关：
 *
 * | 现象 | 根因 | 机制 |
 * |---|---|---|
 * | 整页像蒙了层暖滤镜、对话框奶黄 | 模型在**纸白**上也刷色度 | [PAPER_WASH] |
 * | 黑西装/夜景/深色衣服发褐 | 模型把"黑"画成"有颜色的黑" | [DARK_NEUTRAL] |
 * | 黑发里的反光条变粉/紫 | 模型把**黑底亮斑**当色块 | [HL_WASH] |
 *
 * ★ 说清楚边界：这三个都**不解决**"第 20 页发色跟第 1 页彩页对不上"。
 *   11-02 的评测已经证明事后处理的上限是 45~55° 的错位，那条路只有参考条件模型能走。
 *   这里做的是"成品干净一点"，不是"颜色对上了"。
 *
 * ## 与 PC 的三处刻意偏离（都是端侧约束，不是偷懒）
 *
 * 1. **肤色掩膜在低分辨率算**。PC 在全页分辨率上做 `MaxFilter(5)` + `GaussianBlur(3)`；
 *    端侧全页做一遍要两次 2.6 M 像素的形态学，而肤色是**大片连通区**，缩到 352×512
 *    再放回来形状不变。半径按缩放比折算：膨胀 2→1、模糊 3→1（见 [skinMask]）。
 * 2. **`keep_white_chroma` 不移植**。PC 里它只影响 `kill` 的前一项，而紧接着
 *    `kill = max(kill, paper_wash * w * ...)` 会把那一项盖掉 —— `paper_wash > 0` 时它是死代码。
 * 3. **洗白在 RGB 空间做**（PC 在 YCbCr 里把 Y 推到 255）。端侧洗白发生在
 *    `bookCalibrate` **之后**，位图已经是 RGB，再转一次 YCbCr 只为推白会引入往返误差；
 *    而 `kill=1` 时两种写法都得到纯白，`kill<1` 时差别只是亮度爬升略陡。
 *
 * ## ★ 顺序约定（PC 的 `defer_kill`，这条最容易踩）
 *
 * 洗白**必须**放在跨页色度归一（[PaletteStore.calibrateChroma] 的 `k`，上限 1.6）之后。
 * 先洗后归一的话，`paper_wash=0.8` 只把色度压到 20%，再被 `k=1.5` 放大就回到 30% ——
 * 纸白又黄了。所以 [composeKeepLuma] 只**收集**掩膜，由调用方在校准后调 [applyKill]。
 */
object PaperWash {

    // ------------------------------------------------------------------
    //  参数（全部沿用 PC 11-03 定稿值，改任何一个都要重跑 PC 侧的 book_qc）
    // ------------------------------------------------------------------

    /** 纸白洗白强度。PC 老扫描默认 0.8，数码稿/淡肤色用 0.45。 */
    const val PAPER_WASH = 0.8f

    /** 白高光洗白强度。 */
    const val HL_WASH = 0.85f

    /** 高光洗白的色度上限：超过这个色度就不当"白纸上的反光"处理。 */
    const val HL_CHROMA = 50f

    /** 纸白候选的阈值下探量：`wt = p95 − WHITE_OFF`（再钳到 190..247）。 */
    const val WHITE_OFF = 8f

    /** 暗部中性化强度。 */
    const val DARK_NEUTRAL = 1f

    /** 暗部中性化的亮度分界（0..255）：亮于此值完全不动。 */
    const val DN_G = 140f

    /** 分界到全黑的过渡宽度。 */
    const val DN_SPAN = 50f

    /** 暗部里"算得上有意为之"的色度门限：低于它一律退回中性。 */
    const val DN_CM = 55f

    // ------------------------------------------------------------------
    //  纸白掩膜
    // ------------------------------------------------------------------

    /**
     * 纸白阈值 `wt`：按**本页**亮度 p95 自适应，钳在 190..247。
     *
     * 为什么用分位数而不是固定阈值：老扫描页整体泛黄（p95 可能只有 210），固定 242
     * 会把纸全漏掉；数码稿 p95=255，固定阈值又太低。PC 用 `--white-off 28` 处理老扫描，
     * 端侧统一用 8（与 [com.dsh.comic.ColorizeBackend] 现有的 `PAPER_LO = 0.95`
     * 即 242 对齐，两套抑制在同一个亮度带工作，不会互相打架）。
     *
     * @param guide 内容区的低分辨率亮度（0..1），`composeKeepLuma` 里已经算好
     * @return 0..255 口径的阈值
     */
    fun paperThreshold(guide: FloatArray): Float {
        if (guide.isEmpty()) return 247f
        val hist = IntArray(256)
        for (v in guide) hist[(v * 255f).toInt().coerceIn(0, 255)]++
        val target = (guide.size * 0.95f).toInt().coerceAtLeast(1)
        var acc = 0
        var p95 = 255
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= target) { p95 = i; break }
        }
        return (p95 - WHITE_OFF).coerceIn(190f, 247f)
    }

    /**
     * 纸白候选权重 `w`（0..1）：亮度超过 `wt−6` 后 10 个灰阶内线性升到 1。
     *
     * PC 在 `white_off > 8` 时还有一项"再往下探 4 个灰阶"的兜底；端侧 [WHITE_OFF] 恒为 8，
     * 那一支永不生效，故不移植。
     */
    fun paperWeight(g255: Float, wt: Float): Float =
        ((g255 - (wt - 6f)) / 10f).coerceIn(0f, 1f)

    // ------------------------------------------------------------------
    //  肤色豁免掩膜（低分辨率）
    // ------------------------------------------------------------------

    /**
     * 肤色掩膜（0..1，低分辨率 `w×h`）。
     *
     * 纸白洗白对**脸**是灾难：模型给的淡肤色色度只有 20 出头，与纸白同一个量级，
     * 一刀切下去脸就成惨白。这里按 YCbCr 肤色区间（Cr 130~175 / Cb 90~134）圈出皮肤，
     * 先膨胀再模糊，让洗白绕开它。
     *
     * @param cbLow 低分辨率 Cb，**±0.5 归一化**口径（与 `composeKeepLuma` 一致）
     * @param crLow 同上，Cr
     */
    fun skinMask(cbLow: FloatArray, crLow: FloatArray, w: Int, h: Int): FloatArray {
        val n = w * h
        val m = FloatArray(n)
        for (i in 0 until n) {
            val cb = cbLow[i] * 255f + 128f
            val cr = crLow[i] * 255f + 128f
            m[i] = if (cr > 130f && cr < 175f && cb > 90f && cb < 134f) 1f else 0f
        }
        // 膨胀半径 1（PC 全页 MaxFilter(5)=半径 2，按 ~0.44 缩放折算）+ 两趟 3 抽头盒滤波
        // （≈ PC 的 GaussianBlur(3.0) 在全页上的等效半径）。两者都可分离，各做横竖一遍。
        val dil = FloatArray(n)
        maxFilter1(m, w, h, dil)
        val blur = FloatArray(n)
        boxBlur1(dil, w, h, blur)
        boxBlur1(blur, w, h, dil)
        return dil
    }

    /** 半径 1 的**可分离**最大值滤波（横一遍 + 竖一遍，clamp-to-edge）。 */
    private fun maxFilter1(src: FloatArray, w: Int, h: Int, out: FloatArray) {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val a = src[o + (x - 1).coerceIn(0, w - 1)]
                val b = src[o + x]
                val c = src[o + (x + 1).coerceIn(0, w - 1)]
                tmp[o + x] = maxOf(a, b, c)
            }
        }
        for (y in 0 until h) {
            val y0 = (y - 1).coerceIn(0, h - 1)
            val y1 = (y + 1).coerceIn(0, h - 1)
            for (x in 0 until w) {
                out[y * w + x] = maxOf(tmp[y0 * w + x], tmp[y * w + x], tmp[y1 * w + x])
            }
        }
    }

    /** 半径 1 的**可分离**盒滤波（3 抽头，clamp-to-edge，除数恒为 3）。 */
    private fun boxBlur1(src: FloatArray, w: Int, h: Int, out: FloatArray) {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val a = src[o + (x - 1).coerceIn(0, w - 1)]
                val b = src[o + x]
                val c = src[o + (x + 1).coerceIn(0, w - 1)]
                tmp[o + x] = (a + b + c) / 3f
            }
        }
        for (y in 0 until h) {
            val y0 = (y - 1).coerceIn(0, h - 1)
            val y1 = (y + 1).coerceIn(0, h - 1)
            for (x in 0 until w) {
                out[y * w + x] = (tmp[y0 * w + x] + tmp[y * w + x] + tmp[y1 * w + x]) / 3f
            }
        }
    }

    // ------------------------------------------------------------------
    //  高光洗白要的 5×5 局部极差
    // ------------------------------------------------------------------

    /**
     * 全分辨率亮度的 **5×5 局部极差**（max − min），流式逐行推进。
     *
     * 为什么要极差：`hl_wash` 只该命中"黑底上的**大片**亮斑"（头发反光、镜面高光）。
     * 判据是「比邻域亮 40+」**且**「邻域很平（极差 < 26）」—— 后者排除网点（极差大）、
     * 排除细亮线（5×5 窗口里既有亮又有暗），也排除眼白/成片白区（与邻域没有亮度差）。
     *
     * 内存：`(5 行 + 5 行) × 内容区宽 × 4 B`，1080 宽约 43 KB，**与页高无关**。
     * 窗口边界按 clamp-to-edge（与 [ChromaFilter.LocalMeanBuffer] 同口径）。
     */
    class Range5(
        private val width: Int,
        private val lo: Int,
        private val hi: Int,
    ) {
        private val n = 5
        private val rows = Array(n) { FloatArray(width) }
        private val colMn = FloatArray(width)
        private val colMx = FloatArray(width)
        private var step = 0

        /** 当前行（`lo + step`）的 5×5 极差，写进 [out]（长度须 ≥ width）。 */
        fun range(out: FloatArray) {
            // 先算每列在 5 行上的 min/max，再在横向做 5 抽头滑动
            for (i in 0 until width) {
                var mn = Float.MAX_VALUE
                var mx = -Float.MAX_VALUE
                for (r in 0 until n) {
                    val v = rows[r][i]
                    if (v < mn) mn = v
                    if (v > mx) mx = v
                }
                colMn[i] = mn
                colMx[i] = mx
            }
            for (i in 0 until width) {
                var mn = Float.MAX_VALUE
                var mx = -Float.MAX_VALUE
                for (j in -2..2) {
                    val k = (i + j).coerceIn(0, width - 1)
                    if (colMn[k] < mn) mn = colMn[k]
                    if (colMx[k] > mx) mx = colMx[k]
                }
                out[i] = mx - mn
            }
        }

        private fun slot(row: Int): Int = ((row % n) + n) % n

        private fun fill(row: Int, read: (Int, FloatArray) -> Unit) {
            read(row, rows[slot(row)])
        }

        private fun copyRow(from: Int, to: Int) {
            System.arraycopy(rows[slot(from)], 0, rows[slot(to)], 0, width)
        }

        /** 把窗口初始化到第 [lo] 行。之后每行调一次 [advance]。 */
        fun start(read: (Int, FloatArray) -> Unit) {
            step = 0
            fill(lo, read)
            for (k in 1..2) copyRow(lo, lo - k)
            val last = (lo + 2).coerceAtMost(hi)
            for (r in lo + 1..last) fill(r, read)
            for (r in last + 1..lo + 2) copyRow(last, r)
        }

        /** 窗口下移一行。**必须先复制旧行再填新行**（两者槽位相同）。 */
        fun advance(read: (Int, FloatArray) -> Unit) {
            val add = lo + step + 1 + 2
            if (add <= hi) fill(add, read) else copyRow(hi, add)
            step++
        }
    }

    // ------------------------------------------------------------------
    //  逐像素判据
    // ------------------------------------------------------------------

    /**
     * 暗部中性化的色度乘子 `fd`（1 = 不动，0 = 完全中性）。
     *
     * `darkw` 由**原页**亮度决定（原页画成黑/深灰的地方），`cmk` 由**模型色度**决定：
     * 色度很强（真·红发、彩色衣服的暗部）才留色，中等色度一律退回中性。
     * 否则整页发褐，像蒙了滤镜。
     *
     * @param lum 原页亮度 0..255
     * @param cm 当前色度幅值 `hypot(Cb−128, Cr−128)`，0..~180
     */
    fun darkNeutralFactor(lum: Float, cm: Float): Float {
        if (DARK_NEUTRAL <= 0f) return 1f
        val darkw = ((DN_G - lum) / DN_SPAN).coerceIn(0f, 1f) * DARK_NEUTRAL
        if (darkw <= 0f) return 1f
        val cmk = ((cm - DN_CM) / 20f).coerceIn(0f, 1f)
        return 1f - darkw * (1f - cmk)
    }

    /**
     * 本像素的洗白强度（0..1）。0 = 完全不动。
     *
     * @param g 原页亮度 0..255
     * @param wt [paperThreshold] 的结果
     * @param skin 肤色掩膜值（0..1）
     * @param loc 邻域亮度均值（用 `composeKeepLuma` 已有的 `DET_R` 均值，半径 6；
     *            PC 用半径 9，对"比邻域亮 40+"这个判据影响可忽略）
     * @param rng 5×5 局部极差（[Range5]）
     * @param cm 当前色度幅值
     */
    fun killAt(g: Float, wt: Float, skin: Float, loc: Float, rng: Float, cm: Float): Float {
        val w = paperWeight(g, wt)
        if (w <= 0f) return 0f
        var kill = PAPER_WASH * w * (1f - skin)
        if (HL_WASH > 0f) {
            val hl = w *
                ((g - loc - 40f) / 30f).coerceIn(0f, 1f) *
                ((26f - rng) / 10f).coerceIn(0f, 1f) *
                ((HL_CHROMA - cm) / 12f).coerceIn(0f, 1f)
            kill = maxOf(kill, hl * HL_WASH)
        }
        return kill
    }

    // ------------------------------------------------------------------
    //  延迟洗白（必须在跨页色度归一之后调用）
    // ------------------------------------------------------------------

    /**
     * 把收集好的洗白掩膜作用到**已校准**的位图上（就地修改）。
     *
     * @param kill 长度必须 ≥ `w*h`，值域 0..255（[composeKeepLuma] 里存 ByteArray 省内存：
     *             1080×2388 是 2.5 MB，用 FloatArray 要 10 MB）
     */
    fun applyKill(bmp: Bitmap, kill: ByteArray, w: Int, h: Int) {
        val row = IntArray(w)
        for (y in 0 until h) {
            val off = y * w
            var any = false
            for (x in 0 until w) {
                // ★ 必须 `and 0xFF`：Byte 是有符号的，255 存进去读出来是 -1
                if ((kill[off + x].toInt() and 0xFF) != 0) { any = true; break }
            }
            // 整行没有洗白就整行跳过：纸白是成片的，绝大多数行都会走这条
            if (!any) continue
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val k = kill[off + x].toInt() and 0xFF
                if (k == 0) continue
                val f = k / 255f
                val inv = 1f - f
                val c = row[x]
                val r = (((c shr 16) and 0xFF) * inv + 255f * f).toInt().coerceIn(0, 255)
                val g = (((c shr 8) and 0xFF) * inv + 255f * f).toInt().coerceIn(0, 255)
                val b = ((c and 0xFF) * inv + 255f * f).toInt().coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }
}
