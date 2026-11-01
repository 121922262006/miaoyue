package com.dsh.comic.color

/**
 * 色度的**边缘吸附**（Fast Guided Filter，He & Sun 2015）与**纸白保护**。
 *
 * ## 这里解决的是什么问题
 *
 * AI 上色模型在 512 长边上推理，色度是"哪块该是什么颜色"的**低频**信息。
 * 把它放大到全分辨率时，纯双线性会得到"云状"的色块边界 —— 而线稿是锐的，
 * 两者不重合，肉眼立刻判定为"滤镜感"。
 *
 * 导向滤波用**全分辨率亮度**当引导：`q = a·I + b`。
 * 在引导平坦处 `a≈0`、`q≈b`（保留模型给的色），在引导有边缘处 `a` 变大、
 * `q` 跟着 `I` 走 —— 色度边界就被"吸"到线稿上了。
 *
 * ## 为什么是 Fast 版本（低分辨率算系数）
 *
 * 朴素实现在全分辨率上开一堆 Float 数组：
 * 8 MP 的页（[com.dsh.comic.ColorizeBackend.MAX_SOURCE_PIXELS] 的上限）
 * 每个数组 32 MB，内部要 6~8 个 → **150 MB+，必 OOM**。
 *
 * Fast 版本在低分辨率（= 推理分辨率，≤512 长边）算 `a/b`，
 * 再上采样后乘**全分辨率**引导。`a/b` 是局部线性模型的系数，本身是低频的，
 * 低分辨率算不影响精度；而 `I` 是全分辨率的，边缘吸附一点不损失。
 * 内存从 ~150 MB 降到 **~4 MB**（都是 512 级别的数组），且与页尺寸无关。
 *
 * ★ 实测（`tools/fast_guided_check.py`，3 张带真值的页）：
 *   它不只是省内存，**比全分辨率版本更好** ——
 *
 *   | 接法 | edgeAlign | meanC | corr |
 *   |---|---|---|---|
 *   | 纯双线性（0.13.46 现状） | 0.538 | 0.0606 | 1.000 |
 *   | **Fast r=5（现用）** | **0.683** | 0.0606 | 0.942 |
 *   | 全分辨率 r=12 | 0.613 | 0.0591 | 0.969 |
 *
 *   原因：全分辨率上色度是双线性放大的结果、本身已平滑，它与全分辨率亮度的
 *   **高频**分量几乎不相关，`cov(I,P)/var(I)` 就在噪声里晃；
 *   而低分辨率上色度与引导同源同尺寸，协方差是有意义的。
 *
 * ## `edgeAlign` 可以作弊，所以还钉了 meanC / corr
 *
 * 把色度做成 `a·亮度 + b`（`a` 取全局常数）能让 edgeAlign 冲到 1.0，
 * 但颜色全错。半径越大越容易滑向这个退化。所以 `tools/fast_guided_check.py`
 * 同时量「整页平均彩度」（洗掉色就会掉）与「与未滤波色度的相关系数」（重画成另一套就掉）。
 * r 从 3 扫到 20：corr 单调 0.960 → 0.865，meanC 在 r≥12 开始掉。
 * **r=5 是 meanC 一点不掉、corr 仍有 0.94 的最大半径**。
 */
internal object ChromaFilter {

    /**
     * 低分辨率上的滤波半径（推理分辨率口径，长边约 512）。
     *
     * 见类注释的表格：r=5 时 `meanC` 与未滤波完全一致、`corr` 0.942、
     * `edgeAlign` 比双线性高 27%；r≥12 开始把颜色洗淡。
     *
     * 固定值而不是按尺寸缩放：推理长边被 [com.dsh.comic.ColorizeBackend.CAP]
     * 钉死在 512，所以"推理空间里的 5 像素"在不同页上是同一个物理尺度。
     */
    const val R = 5

    /**
     * 导向滤波的正则项。`a = cov / (var + eps)`。
     *
     * 引导亮度是 0..1 口径，`var` 最大 0.25。`eps = 1e-4` 相当于
     * "局部标准差小于 0.01 的区域一律视为平坦"（此时 `a→0`、`q→b`，保留模型原色）。
     * 这个数直接沿用 He 的参考实现量级，也是 PC 端验证时用的值。
     */
    const val EPS = 1e-4f

    /**
     * 半径 r 的**均值滤波**，可分离 + 滑动窗口，O(N)，边界复制（clamp-to-edge）。
     *
     * @param src 输入 (h×w)，只读
     * @param dst 输出 (h×w)。**可以与 [src] 是同一个数组** —— 横向结果先落 [tmp]，
     *   纵向再读 [tmp] 写 [dst]，全程没有"边读边写同一位置"的时刻。
     * @param tmp 长度 ≥ w*h 的暂存区
     */
    fun boxFilter(src: FloatArray, w: Int, h: Int, r: Int, dst: FloatArray, tmp: FloatArray) {
        if (w <= 0 || h <= 0) return
        if (r <= 0) { src.copyInto(dst, 0, 0, w * h); return }
        val k = 2 * r + 1
        val inv = 1f / k

        // ① 横向：逐行滑动窗口。累加器用 Double —— 一行可能有 512 个 ~0.5 的数，
        //    Float 累加到最后几位的误差会随行宽线性增长，而这里做的是**平方**和，
        //    误差会进 varI，进而污染 a（a 是除法，误差被放大）。
        for (y in 0 until h) {
            val off = y * w
            var sum = 0.0
            for (i in -r..r) sum += src[off + i.coerceIn(0, w - 1)]
            tmp[off] = (sum * inv).toFloat()
            for (x in 1 until w) {
                sum += src[off + (x + r).coerceAtMost(w - 1)] - src[off + (x - r - 1).coerceAtLeast(0)]
                tmp[off + x] = (sum * inv).toFloat()
            }
        }

        // ② 纵向：按列滑动窗口。内存访问是跨行的（stride = w），
        //    对 512 级别的小图无所谓，不值得为它做转置。
        for (x in 0 until w) {
            var sum = 0.0
            for (i in -r..r) sum += tmp[i.coerceIn(0, h - 1) * w + x]
            dst[x] = (sum * inv).toFloat()
            for (y in 1 until h) {
                sum += tmp[(y + r).coerceAtMost(h - 1) * w + x] - tmp[(y - r - 1).coerceAtLeast(0) * w + x]
                dst[y * w + x] = (sum * inv).toFloat()
            }
        }
    }

    /**
     * 算导向滤波的线性系数 `a`、`b`（低分辨率），使 `q ≈ a·guide + b`。
     *
     * 公式（He et al.）：
     * ```
     * a = (cov(I,P) - … ) / (var(I) + eps)   → 先算逐像素，再 box 一次
     * b = mean(P) - a·mean(I)
     * ```
     * 最后的 box 是"把局部线性模型的系数也做一次平均"，避免块状接缝。
     *
     * @param guide 引导（0..1 的亮度）
     * @param p 待滤波信号（色度，±0.5 口径）
     * @param a 输出：斜率，**可传长度 ≥ w*h 的任意缓冲**
     * @param b 输出：截距
     * @param scratch 暂存区，长度 ≥ w*h
     */
    fun coeffs(
        guide: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, eps: Float,
        a: FloatArray, b: FloatArray, scratch: FloatArray,
    ) {
        val n = w * h
        val mI = FloatArray(n)
        val mP = FloatArray(n)
        boxFilter(guide, w, h, r, mI, scratch)
        boxFilter(p, w, h, r, mP, scratch)

        // corrI = box(I²)、corrIP = box(I·P)。复用 mI 当临时乘积缓冲会读脏，
        // 这里多开两个 n 级数组 —— n 是推理尺寸（≤262144），一共 ~1 MB，值得。
        val corrI = FloatArray(n)
        val corrIP = FloatArray(n)
        for (i in 0 until n) {
            scratch[i] = guide[i] * guide[i]
        }
        boxFilter(scratch, w, h, r, corrI, FloatArray(n))
        for (i in 0 until n) {
            scratch[i] = guide[i] * p[i]
        }
        boxFilter(scratch, w, h, r, corrIP, FloatArray(n))

        for (i in 0 until n) {
            val varI = corrI[i] - mI[i] * mI[i]
            val covIP = corrIP[i] - mI[i] * mP[i]
            a[i] = covIP / (varI + eps)
            b[i] = mP[i] - a[i] * mI[i]
        }
        // 系数再做一次 box（原地安全：boxFilter 的 dst 可以与 src 同数组）
        boxFilter(a, w, h, r, a, scratch)
        boxFilter(b, w, h, r, b, scratch)
    }

    /**
     * 把低分辨率的系数按**行**混合到 [out]（长度 = 低分辨率宽）。
     *
     * 输出行 `y` 对应低分辨率的 `y0`/`y1` 两行按 `fy` 混合。横向的插值不在这里做 ——
     * 调用方对每个输出像素算一次 `lerp(out[x0], out[x1], fx)` 即可，
     * 那样每行只需 2 次查表，而不是 4 次（二维双线性）。
     */
    fun blendRow(src: FloatArray, w: Int, y0: Int, y1: Int, fy: Float, out: FloatArray) {
        val o0 = y0 * w
        val o1 = y1 * w
        if (fy <= 0f || o0 == o1) {
            src.copyInto(out, 0, o0, o0 + w)
            return
        }
        val g = 1f - fy
        for (x in 0 until w) {
            out[x] = src[o0 + x] * g + src[o1 + x] * fy
        }
    }

    /**
     * 亮度 → 色度抑制系数（0..1），**同时**包含两件事：
     *
     *  1. **暗部抑制** `smoothstep(0.06, 0.35, y)`：黑线不染色（否则 `R = Y + 1.402Cr`
     *     会让 Y≈20 的线变成暗红）。见 `ColorizeBackend.GUARD_LO`。
     *  2. **纸白保护** `1 - smoothstep(0.95, 1.0, y)`：纸/对话框不染色。
     *
     * ## 纸白保护为什么是 0.95（`tools/paper_threshold_pick2.py` 实测）
     *
     * 假设是「亮度接近纯白的地方，真人也画成白的」。这个假设可以直接验证 ——
     * 拿 3 张带真值的全彩页，量**施加保护后残余彩度**与真值彩度的差 `gap`：
     *
     * | lo | 残余彩度 | 真值彩度 | gap |
     * |---|---|---|---|
     * | 0.90 | 0.0335 | 0.0463 | **−0.0128**（削过头） |
     * | 0.94 | 0.0446 | 0.0463 | −0.0017 |
     * | **0.95** | **0.0467** | **0.0463** | **+0.0003** |
     * | 0.96 | 0.0484 | 0.0463 | +0.0021 |
     * | 0.98 | 0.0520 | 0.0463 | +0.0057 |
     * | 0.99 | 0.0547 | 0.0463 | +0.0083（清不干净） |
     *
     * 0.95 是**内部极小值**（两侧都单调变差），不是边界效应 —— 这是能选它的理由。
     * 0.96 与它只差 0.0021（255 刻度上不可见），留作备选。
     *
     * ⚠ 第一版拿「y>lo 区域里真值有颜色的像素占比」当误伤率，那是**错的**：
     * `1 - smoothstep(lo,1,y)` 在 `y = lo` 处等于 1，紧贴 lo 的像素一点都不削，
     * 那个比例把代价算高了。
     */
    fun chromaScale(lum: Int, guardLo: Float, guardHi: Float, paperLo: Float): Float {
        val y = lum.coerceIn(0, 255) / 255f
        val td = ((y - guardLo) / (guardHi - guardLo)).coerceIn(0f, 1f)
        val dark = td * td * (3f - 2f * td)
        val tp = ((y - paperLo) / (1f - paperLo)).coerceIn(0f, 1f)
        val paper = 1f - tp * tp * (3f - 2f * tp)
        return dark * paper
    }
}
