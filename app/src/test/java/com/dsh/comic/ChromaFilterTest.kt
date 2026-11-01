package com.dsh.comic

import com.dsh.comic.color.ChromaFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ChromaFilter] 的纯函数单测（不需要 Android 图形，普通 JUnit 即可）。
 *
 * ## 为什么单独测这几个数学函数
 *
 * 导向滤波的错法**都是"看起来没事"的类型**：
 *  - `boxFilter` 的边界处理写成"窗口越界就少算几个" → 页边一圈变暗，肉眼像是暗角滤镜；
 *  - `coeffs` 里 `var` 忘了减 `mI²` → `a` 恒为 0，导向滤波**完全不生效**，
 *    结果退回双线性，而所有"线稿没糊""白纸没染色"的用例仍然全绿；
 *  - `blendRow` 的 `fy` 用反 → 整页色度上下错半行，看着像"颜色整体偏了一点"。
 *
 * 所以这里钉的是**数学性质**，不是像素观感：常数进常数出、脉冲进均匀出、
 * 平坦引导的斜率必须恰好是 0。
 */
class ChromaFilterTest {

    private fun assertArr(expected: FloatArray, actual: FloatArray, tol: Float, msg: String) {
        assertEquals("$msg（长度）", expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("$msg 在 [$i]", expected[i], actual[i], tol)
        }
    }

    // ------------------------------------------------------------------
    //  boxFilter
    // ------------------------------------------------------------------

    /**
     * ★ 常数进、常数出。
     *
     * 边界处理错了（比如越界不补、只除以实际参与个数）时，页边一圈会比中间暗 ——
     * 而 `a/b` 是由均值算出来的，页边的 `a` 会被系统性压小，表现为"四周的颜色
     * 不跟着线条走"。这种"边缘效应"在整页缩略图上看不出来。
     */
    @Test
    fun boxFilterOfConstantStaysConstantEverywhere() {
        val w = 9
        val h = 7
        val src = FloatArray(w * h) { 0.42f }
        val dst = FloatArray(w * h)
        val tmp = FloatArray(w * h)
        ChromaFilter.boxFilter(src, w, h, 3, dst, tmp)
        assertArr(src, dst, 1e-6f, "常数图经均值滤波必须还是同一个常数（含页边）")
    }

    /** 脉冲进、均匀出：半径 r 的均值滤波把单点摊成 (2r+1)×(2r+1) 的均匀块。 */
    @Test
    fun boxFilterSpreadsImpulseOverTheWindow() {
        val w = 11
        val h = 1
        val r = 1
        val src = FloatArray(w)
        src[5] = 1f
        val dst = FloatArray(w)
        ChromaFilter.boxFilter(src, w, h, r, dst, FloatArray(w))
        // 横向窗口宽 3，所以 1 被摊成 1/3
        assertEquals("脉冲左侧一格", 1f / 3f, dst[4], 1e-5f)
        assertEquals("脉冲本身", 1f / 3f, dst[5], 1e-5f)
        assertEquals("脉冲右侧一格", 1f / 3f, dst[6], 1e-5f)
        assertEquals("窗口外必须为 0", 0f, dst[3], 1e-6f)
        assertEquals("窗口外必须为 0", 0f, dst[7], 1e-6f)
    }

    /** r = 0 必须原样返回（否则 `coeffs` 在极小图上会除零/越界）。 */
    @Test
    fun boxFilterWithZeroRadiusIsIdentity() {
        val w = 4
        val h = 3
        val src = FloatArray(w * h) { it * 0.1f }
        val dst = FloatArray(w * h)
        ChromaFilter.boxFilter(src, w, h, 0, dst, FloatArray(w * h))
        assertArr(src, dst, 0f, "r=0 必须是恒等变换")
    }

    /** `dst` 与 `src` 是同一个数组时结果必须和不原地时一致（实现依赖这一点省内存）。 */
    @Test
    fun boxFilterIsSafeInPlace() {
        val w = 8
        val h = 6
        val src = FloatArray(w * h) { (it % 7) * 0.13f }
        val ref = FloatArray(w * h)
        ChromaFilter.boxFilter(src, w, h, 2, ref, FloatArray(w * h))

        val inPlace = src.copyOf()
        ChromaFilter.boxFilter(inPlace, w, h, 2, inPlace, FloatArray(w * h))
        assertArr(ref, inPlace, 1e-6f, "原地滤波必须与非原地等价")
    }

    // ------------------------------------------------------------------
    //  coeffs
    // ------------------------------------------------------------------

    /**
     * ★ 最重要的一条：**引导平坦 → 斜率必须是 0**。
     *
     * `q = a·guide + b`。引导没有变化时（`var(I) = 0`），正确的行为是
     * `a = 0`、`b = 局部均值` —— 也就是"没有边缘可吸，原样保留模型给的色"。
     *
     * 如果 `coeffs` 里 `var` 忘了减 `mI²`（或 eps 位置写错），`a` 会变成一个
     * 非零的大数，`q` 就跟着亮度走 —— **颜色被"重画"成另一套**，而所有
     * "线稿没糊""白纸没染色"的用例依然全绿（因为亮度本来就来自原图）。
     * 所以这条必须单独钉。
     */
    @Test
    fun coeffsGiveZeroSlopeOnFlatGuide() {
        val w = 12
        val h = 10
        val n = w * h
        val guide = FloatArray(n) { 0.5f }
        val p = FloatArray(n) { 0.2f }
        val a = FloatArray(n)
        val b = FloatArray(n)
        ChromaFilter.coeffs(guide, p, w, h, 3, 1e-4f, a, b, FloatArray(n))

        for (i in 0 until n) {
            assertEquals("平坦引导上斜率必须为 0（[$i]）", 0f, a[i], 1e-4f)
            assertEquals("平坦引导上截距必须等于信号本身（[$i]）", 0.2f, b[i], 1e-4f)
        }
    }

    /** 引导有边缘、信号也恰好在同一位置有边缘 → 斜率必须为正（否则等于没吸附）。 */
    @Test
    fun coeffsArePositiveWhereGuideAndSignalShareAnEdge() {
        val w = 20
        val h = 8
        val n = w * h
        val guide = FloatArray(n) { if (it % w < 10) 0.2f else 0.8f }
        val p = FloatArray(n) { if (it % w < 10) -0.3f else 0.3f }
        val a = FloatArray(n)
        val b = FloatArray(n)
        ChromaFilter.coeffs(guide, p, w, h, 2, 1e-4f, a, b, FloatArray(n))

        // 取中间行的边缘处（x=10）
        val at = 4 * w + 10
        assertTrue("引导与信号同位置有边缘时斜率必须为正（实际 ${a[at]}）", a[at] > 0.1f)
    }

    // ------------------------------------------------------------------
    //  blendRow
    // ------------------------------------------------------------------

    @Test
    fun blendRowPicksTheRightRows() {
        val w = 3
        val src = floatArrayOf(0f, 0f, 0f, 10f, 20f, 30f, 100f, 200f, 300f)
        val out = FloatArray(w)

        ChromaFilter.blendRow(src, w, 0, 1, 0f, out)
        assertArr(floatArrayOf(0f, 0f, 0f), out, 1e-6f, "fy=0 必须取第 y0 行")

        ChromaFilter.blendRow(src, w, 0, 1, 1f, out)
        assertArr(floatArrayOf(10f, 20f, 30f), out, 1e-6f, "fy=1 必须取第 y1 行")

        ChromaFilter.blendRow(src, w, 0, 2, 0.25f, out)
        assertArr(floatArrayOf(25f, 50f, 75f), out, 1e-5f, "fy=0.25 必须按比例混合")

        // y0 == y1（页底/只有一行）时不能除零，也不能读到别处
        ChromaFilter.blendRow(src, w, 2, 2, 0.9f, out)
        assertArr(floatArrayOf(100f, 200f, 300f), out, 1e-6f, "y0==y1 时直接取该行")
    }

    // ------------------------------------------------------------------
    //  chromaScale（暗部抑制 × 纸白保护）
    // ------------------------------------------------------------------

    /**
     * 两端必须归零、中灰必须满额。
     *
     * - 纯黑归零 → 线稿不被染色（"黑线发紫"的回归）；
     * - 纯白归零 → 纸白不被染色（"对话框变奶黄"的回归）；
     * - 中灰满额 → 上色功能真的在工作（否则把系数写成恒 0 也能让上面两条通过）。
     */
    @Test
    fun chromaScaleIsZeroAtBothEndsAndFullInMidtones() {
        val lo = 0.06f
        val hi = 0.35f
        val paper = 0.95f
        assertEquals("纯黑必须完全不染色", 0f,
            ChromaFilter.chromaScale(0, lo, hi, paper), 1e-6f)
        assertEquals("纯白必须完全不染色（纸白保护）", 0f,
            ChromaFilter.chromaScale(255, lo, hi, paper), 1e-6f)
        assertEquals("中灰必须全额染色", 1f,
            ChromaFilter.chromaScale(128, lo, hi, paper), 1e-6f)
        assertEquals("刚进纸白区间时还是满额（阈值处不削）", 1f,
            ChromaFilter.chromaScale(240, lo, hi, paper), 1e-6f)
    }

    /** 纸白区间内必须单调下降（否则会出现"越白越黄"的怪现象）。 */
    @Test
    fun chromaScaleDecreasesMonotonicallyInsideThePaperRamp() {
        var prev = 1f
        for (i in 240..255) {
            val v = ChromaFilter.chromaScale(i, 0.06f, 0.35f, 0.95f)
            assertTrue("纸白区间必须单调不增（$i → $v，上一个 $prev）", v <= prev + 1e-6f)
            prev = v
        }
    }

    /** 中间调区间（暗部抑制之后、纸白之前）必须恒为 1，不能有凹陷。 */
    @Test
    fun chromaScaleIsFlatBetweenTheTwoRamps() {
        for (i in 90..242) {
            assertEquals("亮度 $i 落在两个 ramp 之间，必须满额", 1f,
                ChromaFilter.chromaScale(i, 0.06f, 0.35f, 0.95f), 1e-6f)
        }
    }

    // ------------------------------------------------------------------
    //  线条去色：lineScale
    // ------------------------------------------------------------------

    /**
     * 两端与单调性。`detail` 是「局部亮度均值 − 本像素亮度」：
     *  - ≤ [ChromaFilter.DET_LO]（20）→ 视为平涂，**一点色都不能削**；
     *  - ≥ [ChromaFilter.DET_HI]（60）→ 视为线稿，**色度完全收掉**；
     *  - 中间单调下降（不能有凹陷，否则会出现"比邻域暗一点反而更艳"）。
     */
    @Test
    fun lineScaleKeepsFlatAreasAndRemovesLinesCompletely() {
        assertEquals("平涂区（detail=0）必须满额", 1f, ChromaFilter.lineScale(0f), 1e-6f)
        assertEquals("刚好到 DET_LO 还是满额", 1f, ChromaFilter.lineScale(ChromaFilter.DET_LO), 1e-6f)
        assertEquals("detail=60 必须完全去色", 0f, ChromaFilter.lineScale(ChromaFilter.DET_HI), 1e-6f)
        assertEquals("更暗的线也必须完全去色（不能溢出成负数）", 0f, ChromaFilter.lineScale(255f), 1e-6f)
        // 比邻域**亮**的像素（白点、高光）detail 为负 → 同样满额，不能被当成线
        assertEquals("比邻域亮的像素不能被去色", 1f, ChromaFilter.lineScale(-30f), 1e-6f)

        var prev = 1f
        for (d in 0..80) {
            val v = ChromaFilter.lineScale(d.toFloat())
            assertTrue("必须随 detail 单调不增（$d → $v，上一个 $prev）", v <= prev + 1e-6f)
            assertTrue("必须在 0..1（$d → $v）", v in 0f..1f)
            prev = v
        }
    }

    // ------------------------------------------------------------------
    //  局部亮度均值：LocalMeanBuffer（滑窗 + 边界复制）
    // ------------------------------------------------------------------

    /** 暴力枚举的方窗均值（clamp-to-edge），当作标准答案。 */
    private fun bruteMean(g: FloatArray, w: Int, h: Int, r: Int, y: Int, x: Int): Float {
        var s = 0f
        var c = 0
        for (dy in -r..r) {
            val yy = (y + dy).coerceIn(0, h - 1)
            for (dx in -r..r) {
                s += g[yy * w + (x + dx).coerceIn(0, w - 1)]
                c++
            }
        }
        return s / c
    }

    /**
     * 逐行滑动的局部均值必须**逐像素**等于暴力枚举的方窗均值。
     *
     * 这条挡的是两类错法，它们都"看着没事"：
     *  - **先填后减**：被淘汰的行与新增的行槽位相同，先填就把新值当旧值减掉了，
     *    `sum` 会单调漂移 —— 表现为"线条去色越靠页面下方越不准"；
     *  - **边界少算几行**：内容区上下 6 行内的均值会偏高，`detail` 变成负数，
     *    那附近的线不去色（而且只差几行，翻页时基本看不出来）。
     */
    private fun assertMatchesBruteForce(g: FloatArray, w: Int, h: Int, r: Int) {
        val buf = ChromaFilter.LocalMeanBuffer(w, r, 0, h - 1)
        val reader = ChromaFilter.LocalMeanBuffer.RowLum { row, out ->
            for (i in 0 until w) out[i] = g[row * w + i]
        }
        buf.start(reader)
        val got = FloatArray(w)
        for (y in 0 until h) {
            buf.mean(got)
            for (x in 0 until w) {
                assertEquals(
                    "局部均值在 ($x,$y) 处与暴力枚举不一致（r=$r, ${w}x$h）",
                    bruteMean(g, w, h, r, y, x), got[x], 1e-2f
                )
            }
            if (y < h - 1) buf.advance(reader)
        }
    }

    /** 内容区比窗口高：正常的滑动路径。线性梯度最能暴露"漂移"。 */
    @Test
    fun localMeanMatchesBruteForceOnLinearRamp() {
        val w = 9
        val h = 37
        val g = FloatArray(w * h) { ((it % w) * 3 + (it / w) * 5).toFloat() }
        assertMatchesBruteForce(g, w, h, 6)
    }

    /** 内容区比窗口高：无规律数据，防止"线性数据刚好互相抵消"。 */
    @Test
    fun localMeanMatchesBruteForceOnIrregularData() {
        val w = 11
        val h = 41
        val g = FloatArray(w * h) { ((it * 37 + 11) % 251).toFloat() }
        assertMatchesBruteForce(g, w, h, 6)
    }

    /**
     * ★ 内容区比窗口**矮**：窗口上下都要靠"复制首/末行"补齐。
     *
     * 这是最容易写错的分支 —— 如果改成"越界就不算"，短内容区（条漫的窄格、
     * 只含一行字的格子）的均值会偏高，那里的线一根都不去色。
     */
    @Test
    fun localMeanMatchesBruteForceWhenContentIsShorterThanWindow() {
        val w = 8
        val h = 4
        val g = FloatArray(w * h) { ((it * 53 + 7) % 199).toFloat() }
        assertMatchesBruteForce(g, w, h, 6)
    }

    /** 半径 0（只看本行）必须是恒等映射。 */
    @Test
    fun localMeanWithZeroRadiusIsIdentity() {
        val w = 6
        val h = 5
        val g = FloatArray(w * h) { (it * 17 % 91).toFloat() }
        assertMatchesBruteForce(g, w, h, 0)
    }

    /**
     * 常数图必须处处输出该常数（含边界）—— 边界处理写成"少算几行"时，
     * 四角会偏，这一条会立刻红。
     */
    @Test
    fun localMeanOfConstantStaysConstantEverywhere() {
        val w = 10
        val h = 13
        val g = FloatArray(w * h) { 77f }
        val buf = ChromaFilter.LocalMeanBuffer(w, 6, 0, h - 1)
        val reader = ChromaFilter.LocalMeanBuffer.RowLum { _, out -> for (i in 0 until w) out[i] = 77f }
        buf.start(reader)
        val got = FloatArray(w)
        for (y in 0 until h) {
            buf.mean(got)
            for (x in 0 until w) assertEquals("常数图在 ($x,$y) 处必须仍是 77", 77f, got[x], 1e-3f)
            if (y < h - 1) buf.advance(reader)
        }
    }
}
