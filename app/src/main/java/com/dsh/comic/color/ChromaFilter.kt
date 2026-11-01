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

    // ------------------------------------------------------------------
    //  线条去色（2026-11-01 第三轮）
    // ------------------------------------------------------------------

    /**
     * 求「局部亮度均值」时的窗口半径（全分辨率像素）。窗口是 `(2R+1)²`。
     *
     * 6 是按"漫画的线宽"定的：分格线/轮廓线通常 1~4 px，`(2·6+1)=13` 的窗口
     * 能把线整根包住、又不会被两侧的填充区淹没。
     *
     * ★ 实测**垂直半径几乎不影响指标**（`tools/blotch_eval.py` 那轮扫过
     * ±0 / ±1 / ±2 / ±3 / ±6：bleed 0.0101 / 0.0101 / 0.0100 / 0.0100 / 0.0099）。
     * 但 ±0（只做横向）**抓不到水平线**，所以仍取 ±6 求稳 —— 内存代价只有
     * `13 × 内容区宽 × 4 B`（832 宽的页约 43 KB），与页高无关。
     */
    const val DET_R = 6

    /** 局部对比度低于这个值（0..255 亮度刻度）视为"平涂区"，不动它的颜色。 */
    const val DET_LO = 20f

    /** 局部对比度高于这个值视为"线稿"，色度**完全**收掉。 */
    const val DET_HI = 60f

    /**
     * 线条去色：`detail` = 局部亮度均值 − 该像素亮度（**正数 = 比邻域暗 = 线**）。
     *
     * ## 为什么需要它（0.13.48 之后仍然难看的那一块）
     *
     * 暗部抑制只看**绝对亮度**（Y<89 才开始削）。但漫画里的线不都是黑的：
     * 草稿线、网点过渡、铅笔质感的分格线常常是**中灰**（Y 100~180）。
     * 实测 `bw_face` 上，局部比邻域暗 >25 的像素在 Y 60~180 区间的平均彩度是
     * **40~42**，和填充区一模一样 —— 于是整张脸的轮廓线被涂成橙色，
     * 而纸白保护又把脸漂成纯白，**橙色线条成了脸上唯一的颜色**，非常刺眼。
     *
     * 绝对亮度分不开"中灰的线"和"中灰的填充"，**局部对比度可以**：
     *  - 线像素比邻域暗 → `detail` 大；
     *  - 平涂区即使亮度不高，局部也是平的 → `detail ≈ 0`；
     *  - 网点：黑点的 `detail` 大（但它本来就被暗部抑制归零），
     *    白点的 `detail` 是负数，中间调像素 `detail ≈ 0` → **网点仍然上色**。
     *
     * ## 实测 A：18 种程序生成的结构页，**逐像素线掩码**当标准答案
     *
     * `tools/gen_stress_pages.py` 造图时顺手输出精确线掩码，
     * `tools/line_dechroma_stress.py` 直接算"线上彩度去掉多少（decolor）"和
     * "非线像素彩度保留多少（keep）"：
     *
     * | 阈值 | decolor（线上，越高越好） | keep（非线，越高越好） | 最低 keep |
     * |---|---|---|---|
     * | 30~90 | 45.2% | 99.2% | 89.2%（文字页） |
     * | **20~60（现用）** | **61.1%** | **99.1%** | 89.2%（文字页） |
     * | 14~45 | 68.8% | 98.6% | 89.1% |
     * | 10~40 | 72.2% | 98.1% | 86.8%（**网点**） |
     * | 5~25 | 79.2% | 96.5% | **67.5%（网点）** |
     *
     * 抓得最准的：水平/垂直 1px 细线 99.9%、抗锯齿灰晕线 92.9%、网点 91.9%、
     * 渐变 88.4%、中灰草稿线 69.9%。
     * 再往下调阈值，**先塌的不是"低对比线"而是网点** —— 20~60 是 keep ≥99% 的最后一档。
     *
     * ## 实测 B：39 张真页走模型真推理
     *
     * | 阈值 | bleed（暗部彩度，越低越好） | paper | meanC | meanC 变化 |
     * |---|---|---|---|---|
     * | 不去色（0.13.48） | 0.0266 | 0.0176 | 0.0491 | — |
     * | 30~90 | 0.0096 | 0.0176 | 0.0454 | −7.6% |
     * | **20~60（现用）** | **0.0069** | 0.0176 | 0.0433 | **−12.0%** |
     * | 10~40 | 0.0055 | 0.0176 | 0.0409 | −16.8% |
     * | 5~25 | 0.0045 | 0.0176 | 0.0387 | −21.2% |
     *
     * `bleed` 降 **3.9 倍**，`paper` **一动不动**（纸白保护与线条去色互不干扰）。
     * 逐页收益极不均匀，正好证明它作用在"线"上而不是全局减色：
     * `col_shoujo` 0.2741→0.0001（2000×）、`bw_city` 37×、`col_park` 25×。
     * 更激进的 10~40 只多换 20% 的 bleed，却多掉 5% 的彩度，不划算。
     *
     * ## ⚠ `edgeAlign` 不是这轮的裁判
     *
     * 5 页上它从 0.658 升到 0.690，看着像加分项；扩到 39 页后是 **0.596→0.559（降）**。
     * 原因是它奖励"色度变化处与亮度变化处重合"，而线条去色**故意**让色度在线上不变 ——
     * 同一件好事，在它上面一半记正分一半记负分（细黑线的页降、颜色涂在中灰线上的页升）。
     * **以后"去色/减色"类改动别拿 `edgeAlign` 当卖点**，用 `bleed` + `meanC` + 结构页的 `keep`。
     *
     * ⚠ 别把它当成"边缘检测"去调：`detail` 是**相对**量，一片整体偏暗的区域
     * （比如纯黑西装）内部 `detail ≈ 0`，不会被误判成线。
     * 反过来的已知短板：**反相线稿（黑底白线）** `detail` 为负，抓不到。
     */
    fun lineScale(detail: Float): Float {
        val t = ((detail - DET_LO) / (DET_HI - DET_LO)).coerceIn(0f, 1f)
        return 1f - t * t * (3f - 2f * t)
    }

    /**
     * 逐行滚动的**局部亮度均值**：方窗 `(2·radius+1)²`，只缓存 `2·radius+1` 行。
     *
     * ## 为什么要单独一个类
     *
     * 这是 [lineScale] 的输入。它必须是**精确**的方窗均值 —— 一旦算错，
     * `detail` 会整片偏移，表现是"线条去色时灵时不灵"，而肉眼看不出是哪一行错的。
     *
     * 朴素写法是在全分辨率上开一张局部均值图（8 MP 的页要 32 MB），
     * 或者每像素重算 `13×13=169` 次（一张页 3 亿次加法）。
     * 这里用「横向滑窗 + 纵向滑窗」：每行 O(width)，内存 `(2r+1)×width×4 B`
     * （832 宽的页约 43 KB），**与页高无关**。
     *
     * ## 三个必须踩对的地方（都有 `ChromaFilterTest` 用暴力枚举对照钉着）
     *
     * 1. **先减后填**：[advance] 里被淘汰的行和新增的行**槽位相同**（相差 `2r+1`）。
     *    先填再减，等于拿新值当旧值减掉，`sum` 会越滑越偏，而且偏差是单调累积的。
     * 2. **窗口越过首/末行时复制该行**（clamp-to-edge），而不是少算几行。
     *    少算会让内容区上下边缘 6 行内的均值偏高，`detail` 变成负的 → 那里的线不去色。
     *    复制还让"滑窗加减"在边界处依然精确 —— 否则窗口形状会跳变。
     * 3. **横向同理，且除数是固定的 `2r+1`**（复制边界像素，不是"窗口收缩"）。
     *    两种写法只在最外侧 r 列不同，但必须和 [boxFilter] / PC 原型
     *    （`tools/colorize_quality_eval.py` 的 `box_filter`，`np.pad(mode="edge")`）一致。
     *
     * @param width 内容区宽度（列数）
     * @param radius 窗口半径；`radius=0` 时退化为"只看本行"
     * @param lo 首个有效行（含），[start] 时窗口的中心
     * @param hi 末个有效行（含）
     */
    class LocalMeanBuffer(
        private val width: Int,
        private val radius: Int,
        private val lo: Int,
        private val hi: Int,
    ) {
        /** 读第 `row` 行亮度写进 `out[0 until width]` 的回调（每行只调一次）。 */
        fun interface RowLum {
            fun read(row: Int, out: FloatArray)
        }

        private val n = 2 * radius + 1
        private val hm = FloatArray(n * width)      // 横向窗口均值，按 (行号 mod n) 分槽
        private val sum = FloatArray(width)         // n 行的纵向和
        private val lum = FloatArray(width)         // 当前行的亮度
        private var step = 0                        // 窗口相对 lo 下移了几行

        private fun slot(row: Int): Int = ((row % n) + n) % n

        /**
         * 读一行、算它的横向窗口均值、写进它的槽。
         *
         * ★ 边界是**复制**（clamp-to-edge，除数恒为 `2r+1`），不是"窗口收缩、除数变小"。
         *   两者只在最外侧 r 列不同，但必须和 [boxFilter] / PC 原型
         *   （`tools/colorize_quality_eval.py` 的 `box_filter`，`np.pad(mode="edge")`）一致 ——
         *   否则内容区左右各 6 列的 `detail` 会偏，那里的竖线去不干净。
         */
        private fun fill(row: Int, read: RowLum) {
            read.read(row, lum)
            val off = slot(row) * width
            var s = 0f
            for (j in -radius..radius) s += lum[j.coerceIn(0, width - 1)]
            for (i in 0 until width) {
                hm[off + i] = s / n
                s -= lum[(i - radius).coerceIn(0, width - 1)]
                s += lum[(i + radius + 1).coerceIn(0, width - 1)]
            }
        }

        private fun copyRow(from: Int, to: Int) {
            System.arraycopy(hm, slot(from) * width, hm, slot(to) * width, width)
        }

        /** 把窗口初始化到第 [lo] 行。之后每行调一次 [advance]。 */
        fun start(read: RowLum) {
            java.util.Arrays.fill(sum, 0f)
            step = 0
            fill(lo, read)
            for (k in 1..radius) copyRow(lo, lo - k)
            val last = (lo + radius).coerceAtMost(hi)
            for (r in lo + 1..last) fill(r, read)
            for (r in last + 1..lo + radius) copyRow(last, r)
            for (r in lo - radius..lo + radius) {
                val off = slot(r) * width
                for (i in 0 until width) sum[i] += hm[off + i]
            }
        }

        /** 当前窗口（第 `lo + step` 行）的局部均值，写进 [out]（长度须 ≥ width）。 */
        fun mean(out: FloatArray) {
            val inv = 1f / n
            for (i in 0 until width) out[i] = sum[i] * inv
        }

        /** 窗口下移一行。**必须先减旧行再填新行**（两者槽位相同）。 */
        fun advance(read: RowLum) {
            val add = lo + step + 1 + radius
            val drop = lo + step - radius
            val dropOff = slot(drop) * width
            for (i in 0 until width) sum[i] -= hm[dropOff + i]
            if (add <= hi) fill(add, read) else copyRow(hi, add)
            val addOff = slot(add) * width
            for (i in 0 until width) sum[i] += hm[addOff + i]
            step++
        }
    }
}
