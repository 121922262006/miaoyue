package com.dsh.comic.color

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 用**彩页**的色相当基准，校准黑白页的发色/衣服色。
 *
 * ## 为什么需要（用户原话）
 * > 很多漫画都是这样第一页是彩页，其他页是黑白页，黑白页上色可以参考第一页的彩页
 *
 * 上色模型是逐页独立推理的，它没见过这本书的彩页 —— 对同一角色会自己"编"一个发色。
 * 真书实测：彩页（`01/67`）是**浅蓝发 + 深蓝制服**，模型在黑白页上给的是**橙棕发**。
 * 这不是"上色质量差"，是**猜错了**，再好的模型也不会自己纠正。
 *
 * ## 为什么不是「吸附到调色板」（`Palette.snap`，已实测证伪）
 * 吸附 = 把像素吸到最近的调色板色。实测在真书上**几乎无效**：
 * 模型涂橙棕 (200,150,100)，彩页浅蓝 (137,176,228)，redmean 距离 **227**，
 * 远超任何合理门限，被完全挡住。而且 k-means 调色板的最近邻**天然改不了色相**
 * （橙棕的最近邻是米黄，永远变不成蓝）。10 页样本：与彩页交集 0.308 → 0.318，
 * 是噪声。所以这条路放弃，换成下面的色相校准。
 *
 * ## 三条实测出来的设计
 *
 * ### 1. 只动高彩区
 * 彩度分层观察（真书 69 页）：
 *
 * | | 低彩 | 中彩 | 高彩 |
 * |---|---|---|---|
 * | 彩页 67 | 315° 蓝 | 135° 肤 | **315° 蓝**（发/衣） |
 * | 黑白页 20 | 135° | 135° 肤 | **135° 橙**（发/衣） |
 *
 * 肤色在中彩层，两边一致（不该动）；发色/衣服在高彩层，差 180°。
 * 阈值 0.06 时皮肤会被卷进来（05 页脸发青），0.13 才干净 —— **这是 PC 管线的数**。
 *
 * ### 2. 换色度、不换亮度（不是「转色相」）
 * 只转色相会保留模型自己的彩度：模型给头发 0.18 彩度、亮度 130，
 * 转到 322° 就是**饱和紫罗兰**；彩页浅蓝是亮度 170 / 彩度 0.158 的**淡蓝**。
 * 同一色相下亮度差 40 就足以让"淡蓝"变"紫罗兰"。
 * 所以只替换色度向量 (Cb,Cr)、保留每个像素自己的 Y —— 发丝的高光暗部原样保留，
 * 等于给线稿上一层彩页配好的赛璐璐底色。
 *
 * ### 3. 页面级判定 + 整片统一涂（不做逐像素色相带）
 * 逐像素按色相带判断会在**一撮头发内部**留下"带外橙 / 带内蓝"的渐变，那撮头发就花了。
 * 改成：整页统计一次，判定通过就**整片高彩区统一涂**。
 *
 * ## ★ 彩度闸为什么要「相对本页」而不是写死 0.13
 *
 * 0.13 是在 **PC 管线**（`tools/paper_cc.py` 的 `base`）上量出来的：20 页高彩占 5.8%、
 * 头发彩度 0.175。但 **App 管线更狠** —— 它多了 `LINE_K`（按局部对比度给线条去色，
 * 见 `ColorizeBackend` §十三），而头发正是"由无数细发丝 + 黑线组成"的区域，
 * 局部对比度大，被削得比平涂区多得多。
 *
 * 真机实测（0.13.51 首版，`未曾化为怪物之人` 第 20 页）：全页只有 **3.45%** 的像素
 * 彩度 ≥ 0.13 —— 那是格子裙，**头发没到线**。结果就是"裙子变蓝、头发还是粉的"，
 * 比不校准更难看（颜色不一致）。
 *
 * 所以闸门改成：`lo = clamp(GATE_REL × 本页彩度 p99, GATE_MIN, GATE_MAX)`。
 * p99 代表"这一页最艳的地方有多艳"，闸门跟着它走 —— 换管线、换模型都不用重调常数。
 * `p99` 只统计**非纸非黑**的像素（Y 在 [Y_MIN, Y_MAX]），否则大片白纸会把分位数压到 0。
 *
 * ## 三道安全闸（都是实测出来的）
 * 1. `hiFrac <= 0.12` —— 高彩像素（**固定 0.13 口径**，与 PC 端可比）占全页比例。
 *    31 页（女孩被打 + 速度线）模型给整页涂了高饱和红棕，占 17.2%、彩度 0.223。
 *    那不是"发色"，是整页色调，转过来会**整个人发绿**。20 页是 5.8%、05 是 6.3%。
 * 2. `bandDeg <= 75°` —— 主峰段宽度。整页摊平（31 页 60°、02 页 24.3%）的不要。
 * 3. `|delta| >= 60°` —— 彩页和本页的主峰差得不够多就不动。
 *    11/13 页模型本来就给对了蓝（主峰 292°，delta 30°）→ 正确放过，不制造没必要的色偏。
 *
 * ## 实测效果（PC 管线，真书 10 页，`tools/hue_ref.py --mode paintall`）
 * | 页 | 高彩% | 主峰 | 判定 | 皮肤Δ(0~255) | 头发 |
 * |---|---|---|---|---|---|
 * | 04 | 8.3% | 128° | 涂 | 0.2 | 248,122,74 → 130,157,198 |
 * | 05 | 6.3% | 142° | 涂 | 0.3 | 230,188,126 → 176,196,222 |
 * | 20 | 5.8% | 128° | 涂 | 0.3 | 232,176,132 → 172,188,216 |
 * | 47 | 2.6% | 158° | 涂 | 0.3 | 228,190,127 → 177,197,219 |
 * | 02/06/07/31 | 13~24% | — | 不涂 | — | 整页色调 / 主峰是背景 |
 * | 11/13 | 8~11% | 292° | 不涂 | — | 模型本来就对 |
 *
 * 「皮肤Δ」是按色相 110~175°、彩度 0.04~0.13 筛出的肤色像素的 RGB 平均变化：
 * **0.2~0.3，>10 的像素占 0.0%** —— 皮肤一个像素都没动。
 *
 * ## 已知边界（别指望它解决）
 * - 主峰是**背景**而不是头发时（07 页紫色背景占 15.1%）判定会失败 → 不涂，保持原样。
 * - 一页里两个角色不同发色时，都在高彩区 → 会被涂成同一色。这本书的彩页本身就是单主色，
 *   所以是可接受的取舍；多主色的书会退化成"全书一个主色"。
 * - 没有彩页的书（纯黑白本）→ `refProvider` 返回 null，整个功能自动关闭。
 */
object HueRef {

    /** 取参考色（彩页）用的绝对彩度下界。彩页是**真彩图**，不走管线，绝对阈值没问题。 */
    const val HI_LO = 0.13f

    /** 取参考色用的彩度上沿（超过就是"已经够艳"，全额计入）。 */
    const val HI_HI = 0.15f

    /** 参考色的彩度上限：多主色的书向量均值可能偏大，限住免得涂出妖色。 */
    const val MAX_CH = 0.20f

    /**
     * 涂色闸 = `GATE_REL × 本页彩度 p99`。
     *
     * 0.50 是真机三档试出来的（`未曾化为怪物之人` 第 20 页，p99 = 0.199）：
     *
     * | 闸门 | 头发 | 皮肤 | 涂色面积 |
     * |---|---|---|---|
     * | 0.123 | **粉的（没涂到）** | 粉的 | 4.5% |
     * | **0.10** | **蓝的** | **粉的** | 9.5% |
     * | 0.08 | 蓝的 | **褪成冷白** | 14.6% |
     *
     * 0.62 那版算出 0.123 —— 头发差一点没过闸，结果"裙子变蓝、头发还是粉的"，
     * 比不校准更难看。0.50 让这一页正好落到 [GATE_MIN]。
     */
    const val GATE_REL = 0.50f

    /**
     * 闸门下限：低于它一律按它算（防止整页灰的页把闸压到 0，那会连皮肤一起涂）。
     *
     * 0.10 是**皮肤的安全线**：真机实测皮肤彩度 ≈ 0.075~0.082。闸门低于它，
     * 脸就会被涂成蓝色 —— 那比"头发没校准"严重得多，所以这里刻意保守。
     * 代价是彩度低于 0.10 的发色不会被校准（这一页就保持原样）。
     */
    const val GATE_MIN = 0.10f

    /**
     * 闸门上限：高于它一律按它算（防止一页极端艳色把闸抬到头发之上）。
     *
     * 0.12 而不是更高：0.123 那档在真机上就漏掉了头发（见 [GATE_REL] 的表）。
     */
    const val GATE_MAX = 0.12f

    /** 闸门的过渡宽度：`lo → lo + GATE_SPAN` 之间 smoothstep，避免硬边界。 */
    const val GATE_SPAN = 0.02f

    /** 高彩占比闸：**固定 0.13 口径**，与 PC 端 10 页标定可比。 */
    const val FRAC_LO = 0.13f

    /** 高彩像素占全页比例上限：超过就是"整页色调"而不是"局部发色"。 */
    const val MAX_HI_FRAC = 0.12f

    /** 主峰段宽度上限：整页摊平的不要。 */
    const val MAX_BAND_DEG = 75f

    /** 与彩页主峰的色相差下限：差得不多就别动，避免制造无谓色偏。 */
    const val MIN_DELTA_DEG = 60f

    /** 色相直方图桶数（每桶 15°）。 */
    const val BINS = 24

    /** 主峰段的判定：从峰桶向两侧扩张，连续且 ≥ rel×峰高。 */
    const val BAND_REL = 0.4f

    /** 参考页至少要有这么多高彩像素，否则不算彩页。 */
    const val MIN_REF_PIXELS = 400

    /** 参考页的高彩像素占比下限（2%）：低于它是"黑白页上有点彩色点缀"，不能当基准。 */
    const val MIN_REF_FRAC = 0.02f

    /** 彩度直方图：256 桶 × 0.002 = 覆盖 0~0.512，够到 YCbCr 的理论上限。 */
    const val CH_BINS = 256
    const val CH_STEP = 0.002f

    /** p99 只统计"非纸非黑"的像素：大片白纸（彩度 0）会把分位数压到 0。 */
    private const val Y_MIN = 40
    private const val Y_MAX = 250

    private const val BIN_DEG = 360f / BINS

    /** 这本书的"招牌色"：色度向量 + 平均 RGB（后者只用于日志/排障）。 */
    data class Ref(val cb: Float, val cr: Float, val rgb: Int) {
        val hueDeg: Float get() = degOf(cb, cr)
    }

    /** 一页的统计结果。`ok == false` 时 `why` 说明为什么不动。 */
    data class Stats(
        val peakDeg: Float,
        val bandDeg: Float,
        val hiFrac: Float,
        val deltaDeg: Float,
        val ok: Boolean,
        val why: String,
        /** 本页彩度 p99（决定闸门的量）。 */
        val p99: Float,
        /** 实际用的闸门下界。 */
        val gateLo: Float,
    )

    /**
     * 逐行累积器。**分两趟**：先 `addChroma` 求 p99，再 `addHue(lo)` ——
     * 因为闸门依赖 p99，一趟算不出来。每趟只占一行内存。
     */
    class PageAcc {
        private val chHist = IntArray(CH_BINS)
        private val hueHist = FloatArray(BINS)
        private var total = 0
        private var aboveGate = 0
        private var aboveFixed = 0
        private var p99v = 0f
        private var loV = HI_LO

        val p99: Float get() = p99v
        val gateLo: Float get() = loV

        /** 第一趟：彩度直方图（只为求 p99）。 */
        fun addChroma(px: IntArray) {
            for (c in px) {
                if ((c ushr 24) < 0xFF) continue
                val y = lumOf(c)
                if (y < Y_MIN || y > Y_MAX) continue
                val ch = chromaOf(c)
                val b = (ch / CH_STEP).toInt()
                if (b in 0 until CH_BINS) chHist[b]++
            }
        }

        /** 由第一趟的直方图定闸门，返回 `lo`。 */
        fun decideGate(loOverride: Float? = null): Float {
            var n = 0
            for (v in chHist) n += v
            if (n > 0) {
                val target = (n * 0.99f).toInt().coerceAtLeast(1)
                var acc = 0
                var bin = CH_BINS - 1
                for (i in chHist.indices) {
                    acc += chHist[i]
                    if (acc >= target) { bin = i; break }
                }
                p99v = (bin + 0.5f) * CH_STEP
            }
            loV = loOverride ?: gateLoFor(p99v)
            return loV
        }

        /** 第二趟：色相直方图（闸门以上）+ 两个计数。 */
        fun addHue(px: IntArray) {
            for (c in px) {
                if ((c ushr 24) < 0xFF) continue
                total++
                val ch = chromaOf(c)
                if (ch >= FRAC_LO) aboveFixed++
                if (ch < loV) continue
                aboveGate++
                val bin = (degOf(cbOf(c), crOf(c)) / BIN_DEG).toInt().coerceIn(0, BINS - 1)
                hueHist[bin] += ch
            }
        }

        /** 判定。 */
        fun stats(ref: Ref): Stats? {
            if (total == 0 || aboveGate == 0) return null
            var sum = 0f
            for (v in hueHist) sum += v
            if (sum <= 0f) return null
            for (i in hueHist.indices) hueHist[i] /= sum

            var peak = 0
            for (i in hueHist.indices) if (hueHist[i] > hueHist[peak]) peak = i
            val peakDeg = (peak + 0.5f) * BIN_DEG
            val bandDeg = bandBins(hueHist, peak) * BIN_DEG
            // 占比闸用**固定口径**（aboveFixed），与 PC 端 10 页标定可比；
            // 闸门是相对本页的，用它的占比判"整页色调"会随管线漂移。
            val frac = aboveFixed.toFloat() / total
            val delta = angDiff(ref.hueDeg, peakDeg)
            val why = when {
                frac > MAX_HI_FRAC -> "整页色调 ${(frac * 100).toInt()}%"
                bandDeg > MAX_BAND_DEG -> "主峰段太宽 ${bandDeg.toInt()}°"
                abs(delta) < MIN_DELTA_DEG -> "色差只有 ${delta.toInt()}°"
                else -> ""
            }
            return Stats(peakDeg, bandDeg, frac, delta, why.isEmpty(), why, p99v, loV)
        }
    }

    /** YCbCr 色相角（度，0..360）。**口径与 `tools/hue_ref.py` 完全一致**：
     *  Cb+ 为 0°（蓝）、Cr+ 为 90°（红）、Cb− 为 180°（黄）、Cr− 为 270°（青）。 */
    fun degOf(cb: Float, cr: Float): Float {
        val d = Math.toDegrees(atan2(cr.toDouble(), cb.toDouble())).toFloat()
        return if (d < 0f) d + 360f else d
    }

    /** a − b 折算到 (−180, 180]。 */
    fun angDiff(a: Float, b: Float): Float {
        var d = (a - b) % 360f
        if (d > 180f) d -= 360f
        if (d <= -180f) d += 360f
        return d
    }

    fun cbOf(c: Int) =
        (-0.168736f * ((c shr 16) and 0xFF) - 0.331264f * ((c shr 8) and 0xFF) +
            0.5f * (c and 0xFF)) / 255f

    fun crOf(c: Int) =
        (0.5f * ((c shr 16) and 0xFF) - 0.418688f * ((c shr 8) and 0xFF) -
            0.081312f * (c and 0xFF)) / 255f

    fun chromaOf(c: Int): Float = hypot(cbOf(c), crOf(c))

    fun lumOf(c: Int): Float =
        0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)

    /**
     * 从一张（彩）页的像素里取参考色。
     *
     * 取高彩像素的**彩度加权**均值：高彩度像素（发/衣）说话更有分量，
     * 低彩度的灰边、白纸几乎不影响方向。
     *
     * @return 不是彩页（高彩像素太少/占比太低）时返回 null —— 调用方据此关闭本功能
     */
    fun refFrom(px: IntArray): Ref? {
        if (px.isEmpty()) return null
        var n = 0
        var wSum = 0.0
        var sCb = 0.0
        var sCr = 0.0
        var sR = 0.0
        var sG = 0.0
        var sB = 0.0
        for (c in px) {
            if ((c ushr 24) < 0xFF) continue          // 半透明像素不是页面内容
            val cb = cbOf(c)
            val cr = crOf(c)
            val ch = hypot(cb, cr)
            if (ch < HI_LO) continue
            n++
            val w = ch.toDouble()
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            sCb += cb * w; sCr += cr * w
            sR += r * w; sG += g * w; sB += b * w
            wSum += w
        }
        if (n < MIN_REF_PIXELS || wSum <= 0.0) return null
        if (n.toFloat() / px.size < MIN_REF_FRAC) return null
        var cbf = (sCb / wSum).toFloat()
        var crf = (sCr / wSum).toFloat()
        val m = hypot(cbf, crf)
        if (m > MAX_CH) {
            cbf *= MAX_CH / m
            crf *= MAX_CH / m
        }
        val rgb = argbOf((sR / wSum).toInt(), (sG / wSum).toInt(), (sB / wSum).toInt())
        return Ref(cbf, crf, rgb)
    }

    /** 从存下来的 ARGB 反推色度向量（持久化只存一个 Int，省得存两份浮点还要防格式漂移）。 */
    fun refFromRgb(rgb: Int): Ref = Ref(cbOf(rgb), crOf(rgb), rgb)

    /**
     * 一次算完（单数组版本，给单测和离线工具用）。
     *
     * @param lo 闸门下界；null = 按本页 p99 自适应（与 App 管线一致）
     */
    fun analyze(px: IntArray, ref: Ref, lo: Float? = null): Stats? {
        val acc = PageAcc()
        acc.addChroma(px)
        acc.decideGate(lo)
        acc.addHue(px)
        return acc.stats(ref)
    }

    /** 闸门只由 p99 决定：`clamp(GATE_REL × p99, GATE_MIN, GATE_MAX)`。 */
    fun gateLoFor(p99: Float): Float = (GATE_REL * p99).coerceIn(GATE_MIN, GATE_MAX)

    /** 从峰桶向两侧扩张出连续且 ≥ [BAND_REL]×峰高的一段，返回桶数。 */
    private fun bandBins(hist: FloatArray, peak: Int): Int {
        val thr = BAND_REL * hist[peak]
        val n = hist.size
        var l = peak
        for (k in 1..n / 2) {
            val j = (peak - k + n) % n
            if (hist[j] >= thr) l = j else break
        }
        var r = peak
        for (k in 1..n / 2) {
            val j = (peak + k) % n
            if (hist[j] >= thr) r = j else break
        }
        return ((r - l + n) % n) + 1
    }

    /**
     * 就地涂一行：把彩度 ≥ `lo` 的像素的色度向量换成 [ref] 的，亮度保持原样。
     *
     * 逐行而不是整页：整页 `IntArray` 是 10 MB（1080×2388），和 `composeKeepLuma`
     * 的全页位图叠在一起就是内存尖峰。逐行只多一行（几 KB）。
     *
     * @param lo 闸门下界（来自 [PageAcc.gateLo]）；默认取 [HI_LO] 便于单测
     * @param hi 闸门上沿；默认 `lo + GATE_SPAN`
     * @return 改动的像素数（排障用：0 说明彩度闸一个都没放过）
     */
    fun paintRow(px: IntArray, ref: Ref, lo: Float = HI_LO, hi: Float = lo + GATE_SPAN): Int {
        val span = if (hi - lo <= 1e-4f) 1e-4f else hi - lo
        var n = 0
        for (i in px.indices) {
            val c = px[i]
            if ((c ushr 24) < 0xFF) continue
            val ch = chromaOf(c)
            if (ch <= lo) continue
            var t = (ch - lo) / span
            if (t > 1f) t = 1f
            val w = t * t * (3f - 2f * t)
            if (w <= 0f) continue
            val cb = cbOf(c)
            val cr = crOf(c)
            val ncb = cb * (1f - w) + ref.cb * w
            val ncr = cr * (1f - w) + ref.cr * w
            val y = lumOf(c)
            val nr = (y + 1.402f * ncr * 255f + 0.5f).toInt().coerceIn(0, 255)
            val ng = (y - 0.344136f * ncb * 255f - 0.714136f * ncr * 255f + 0.5f)
                .toInt().coerceIn(0, 255)
            val nb = (y + 1.772f * ncb * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            n++
        }
        return n
    }

    private fun argbOf(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    // ------------------------------------------------------------------
    //  彩度校准（2026-11-01）。评测闭环（tools/eval_colorize.py）发现：模型输出
    //  的高彩区平均彩度一致比作者真色低 23~51% —— 这是"上色淡/廉价感"的直接
    //  来源，而且**色相类方法治不了它**。彩度缩放是色相中性的（cb/cr 同乘，
    //  atan2 不变），所以可以放心全量提。
    // ------------------------------------------------------------------

    /** 彩度目标的统计口径下限（与 tools/eval_colorize.py 的 CH_HI 一致）。 */
    const val CH_TARGET_LO = 0.10f

    /** 增益上限。评测实测缺口 ×1.23~1.51，1.6 留了余量；再大容易出妖色。 */
    const val GAIN_CAP = 1.6f

    /** 增益低于它当无事发生：省一趟全页写回，也免得"看起来什么都没改"。 */
    const val GAIN_SKIP = 1.05f

    /** 单像素彩度的绝对提升上限：无论增益多大，一个像素最多加这么多。
     *  防的是模型偶发的过艳像素（ch≈0.25）被乘成 0.40 的霓虹色。 */
    const val CH_BOOST_MAX = 0.10f

    /**
     * 彩页的"作者鲜艳度"：高彩区（ch≥[CH_TARGET_LO]、Y 40..250）的平均彩度。
     *
     * 与 [refFrom] 同一份像素各算各的：refFrom 管"往哪个色相靠"，这里管
     * "该有多艳"。像素少于 50 视为不是彩页（与 refFrom 的门槛同向，略宽）。
     */
    fun chromaTargetFrom(px: IntArray): Float? {
        var n = 0
        var sum = 0.0
        for (c in px) {
            if ((c ushr 24) < 0xFF) continue
            val y = lumOf(c)
            if (y < 40f || y > 250f) continue
            val ch = chromaOf(c)
            if (ch < CH_TARGET_LO) continue
            sum += ch
            n++
        }
        return if (n >= 50) (sum / n).toFloat() else null
    }

    /** 彩度校准的判定结果。`ok == false` 时 `why` 说明为什么不动。 */
    data class ChromaStats(
        val gain: Float,
        val pageChroma: Float,
        val target: Float,
        val ok: Boolean,
        val why: String,
    )

    fun chromaStatsOf(pageChroma: Float, target: Float): ChromaStats {
        if (pageChroma <= 1e-4f) {
            return ChromaStats(1f, pageChroma, target, false, "本页高彩区太小")
        }
        val gain = (target / pageChroma).coerceIn(1f, GAIN_CAP)
        if (gain < GAIN_SKIP) {
            return ChromaStats(gain, pageChroma, target, false,
                "彩度只差 %.0f%%".format((target / pageChroma - 1f) * 100f))
        }
        return ChromaStats(gain, pageChroma, target, true, "")
    }

    /**
     * 整行彩度 ×[gain]（色相中性），返回改动像素数。
     *
     * 两道保险：
     * - **平滑底**：ch 0.01→0.04 渐入 —— 纸白/黑线的残余噪声（<0.01）一点不动，
     *   灰边浅色上不做硬台阶；
     * - **绝对上限** [CH_BOOST_MAX]：任何像素的彩度最多加这么多，防霓虹。
     */
    fun gainRow(px: IntArray, gain: Float): Int {
        var n = 0
        for (i in px.indices) {
            val c = px[i]
            if ((c ushr 24) < 0xFF) continue
            val y = lumOf(c)
            val cb = cbOf(c)
            val cr = crOf(c)
            val ch = hypot(cb, cr)
            if (ch < 0.01f) continue
            val t = ((ch - 0.01f) / 0.03f).coerceIn(0f, 1f)
            val w = t * t * (3f - 2f * t)
            var nch = ch * (1f + (gain - 1f) * w)
            if (nch > ch + CH_BOOST_MAX) nch = ch + CH_BOOST_MAX
            val s = nch / ch
            val ncb = cb * s
            val ncr = cr * s
            val nr = (y + 1.402f * ncr * 255f + 0.5f).toInt().coerceIn(0, 255)
            val ng = (y - 0.344136f * ncb * 255f - 0.714136f * ncr * 255f + 0.5f)
                .toInt().coerceIn(0, 255)
            val nb = (y + 1.772f * ncb * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            n++
        }
        return n
    }
}
