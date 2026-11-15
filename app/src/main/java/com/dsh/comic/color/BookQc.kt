package com.dsh.comic.color

import android.graphics.Bitmap
import kotlin.math.hypot

/**
 * 出书自检（B5，2026-11-08）：PC `tools/book_qc.py` 三个**物理项**指标的端侧移植。
 *
 * ## 为什么只移植三项
 *
 * `book_qc` 有 8 个指标，但「肤色/覆盖率/锐度」是**风格项**——要么得和"本册中位数"
 * 比（需要先跑完全书才有基准），要么依赖墨线带统计。离线预增强是**逐页流式**的，
 * 手里永远只有当前页，算不了相对项。纸白/暗部/页边是物理项：纸面就该是中性白、
 * 黑就该不发褐、页边不该蒙滤镜——单页就能判，绝对阈值直接抄 PC：
 *
 * | 指标 | 定义（PC 口径） | 门槛 |
 * |---|---|---|
 * | 纸白 | 原页 g>240 且非肤色区的色度中位 | ≤ 10 |
 * | 暗部 | 原页 g<80 区的色度中位 | ≤ 14 |
 * | 暗部暖偏 | 同上区的 (Cr−128) 中位 | ≤ 6 |
 * | 页边 | 四边 10px 环带内 Y>200 像素的偏色 | ≤ 10 |
 *
 * ## 采样口径（性能）
 *
 * 全部在**长边 512** 的缩样上算（增强一页 12s，自检必须 <50ms 才不心疼）：
 * 中位数是稳健统计量，缩样不改变「有没有脏色」这个结论；PC 全分辨率的最小样本数
 * （150/200 px）按面积比折算成 32/48。掩膜对齐方式与 PC 相同——先各自缩到同一
 * 尺寸再取掩膜，不做逐像素重采样。
 *
 * ## 结果去哪
 *
 * 打日志（tag `BookQc`），并且**已经是门禁**（2026-11-16 起）：任一项超标 → 调用方不落盘，
 * 阅读端退回原图。这是"上色不影响阅读"唯一的硬保证，不是概率问题。
 *
 * 两个边界：
 * - 只对 `EnhanceBackend.changesColor` 为 true 的后端生效。超分/锐化不改色，量出来的偏色
 *   是原扫描件本来就有的，拦它等于把合格结果白白丢掉。
 * - 被拦的页由 `OfflineEnhanceStore.markRejected` 打标记，下一轮直接跳过 ——
 *   否则会重新增强再拦一次，白烧算力且永远跑不完。
 */
object BookQc {

    /** 总开关：出问题时一键关掉，不用摘调用点。 */
    const val ENABLED = true

    /** 缩样长边。512 = 0.37M 像素，单页全程 <50ms（1080p 页约为原像素数的 1/7）。 */
    const val QC_LONG_EDGE = 512

    // ---- 阈值（与 PC book_qc.TH 逐值对齐）----
    const val PAPER_TH = 10f
    const val DARK_TH = 14f
    const val DARK_WARM_TH = 6f
    const val EDGE_TH = 10f

    /** 中位数掩膜的最小样本数（PC 150 按面积比折算）；不足时指标为 NaN，判项跳过。 */
    private const val MIN_PIX = 32

    /** 页边环带的最小样本数（PC 200 折算）。 */
    private const val MIN_RING = 48

    /** 单页三项指标。NaN = 该掩膜样本不足（如纯文字页没有暗部），判项时跳过。 */
    class PageQc(
        val paper: Float,
        val dark: Float,
        val darkWarm: Float,
        val edge: Float,
    ) {
        /** 超标的中文描述（空 = 三项全过）。 */
        fun violations(): List<String> {
            val bad = mutableListOf<String>()
            if (!paper.isNaN() && paper > PAPER_TH) bad += "纸白发黄(${paper.toInt()}>${PAPER_TH.toInt()})"
            if (!dark.isNaN() && dark > DARK_TH) bad += "暗部发色(${dark.toInt()}>${DARK_TH.toInt()})"
            if (!darkWarm.isNaN() && darkWarm > DARK_WARM_TH) {
                bad += "暗部偏红褐(+${darkWarm.toInt()}>${DARK_WARM_TH.toInt()})"
            }
            if (!edge.isNaN() && edge > EDGE_TH) bad += "页边偏色(${edge.toInt()}>${EDGE_TH.toInt()})"
            return bad
        }

        /** 一行摘要：NaN 显示「—」。 */
        fun describe(): String =
            "纸白=${fmt(paper)} 暗部=${fmt(dark)} 暖偏=${fmt(darkWarm)} 页边=${fmt(edge)}"

        private fun fmt(v: Float): String = if (v.isNaN()) "—" else v.toInt().toString()
    }

    /**
     * 量一页。[out] 是增强后的成图，[src] 是**原页**——三个掩膜（纸白/暗部/环带 Y）
     * 全部取自原页的灰度，色度取自成图的 YCbCr，和 PC `measure(out_img, src_gray)` 同序。
     *
     * 两张图尺寸不必一致（超分会放大），内部先各自缩到长边 [QC_LONG_EDGE] 的同一尺寸。
     */
    fun measure(out: Bitmap, src: Bitmap): PageQc {
        val long = maxOf(out.width, out.height).coerceAtLeast(1)
        val scale = QC_LONG_EDGE.toFloat() / long
        val w = (out.width * scale).toInt().coerceIn(2, out.width)
        val h = (out.height * scale).toInt().coerceIn(2, out.height)

        val o = Bitmap.createScaledBitmap(out, w, h, true)
        val s = Bitmap.createScaledBitmap(src, w, h, true)
        val n = w * h
        val opx = IntArray(n)
        val spx = IntArray(n)
        o.getPixels(opx, 0, w, 0, 0, w, h)
        s.getPixels(spx, 0, w, 0, 0, w, h)
        if (o !== out) o.recycle()
        if (s !== src) s.recycle()

        val ringW = (10 * scale).toInt().coerceIn(2, w / 4)

        // 四个掩膜各一个采样缓冲（512 长边下约 3 MB）。
        // 原来这里还声明过一个 `scratch` 想"单块复用"，但四个指标是在同一轮循环里
        // 各自累积的，复用需要来回搬运，实际从未用上 —— 2026-11-16 删掉。
        val paperBuf = FloatArray(n)
        val darkBuf = FloatArray(n)
        val warmBuf = FloatArray(n)
        var paperN = 0
        var darkN = 0

        // 页边环带只存 Y>200 的 cb/cr（两个小数组，环带像素占比低）
        val ringCb = FloatArray(4 * (w + h) * ringW)
        val ringCr = FloatArray(ringCb.size)
        var ringN = 0

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                val c = opx[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                // ITU-R 601-2（与 PIL convert("YCbCr") 同一口径）
                val yy = 0.299f * r + 0.587f * g + 0.114f * b
                val cb = 128f + 0.564f * (b - yy)
                val cr = 128f + 0.713f * (r - yy)
                val cm = hypot(cb - 128f, cr - 128f)

                // 原页灰度（PIL convert("L") 同口径）
                val sp = spx[i]
                val sg = 0.299f * ((sp shr 16) and 0xFF) +
                    0.587f * ((sp shr 8) and 0xFF) +
                    0.114f * (sp and 0xFF)

                // 页边环带（先收，出去后再判样本数）
                val inRing = x < ringW || y < ringW || x >= w - ringW || y >= h - ringW
                if (inRing && yy > 200f && ringN < ringCb.size) {
                    ringCb[ringN] = cb
                    ringCr[ringN] = cr
                    ringN++
                }

                if (sg > 240f) {
                    // 肤色区间（PC 同值）：纸白里的脸不能当纸面脏色
                    val skin = cr > 130f && cr < 175f && cb > 90f && cb < 134f
                    if (!skin && paperN < n) paperBuf[paperN++] = cm
                }
                if (sg < 80f && darkN < n) {
                    darkBuf[darkN] = cm
                    warmBuf[darkN] = cr - 128f
                    darkN++
                }
            }
        }

        val edge = if (ringN >= MIN_RING) {
            hypot(median(ringCb, ringN) - 128f, median(ringCr, ringN) - 128f)
        } else Float.NaN

        return PageQc(
            paper = if (paperN >= MIN_PIX) median(paperBuf, paperN) else Float.NaN,
            dark = if (darkN >= MIN_PIX) median(darkBuf, darkN) else Float.NaN,
            darkWarm = if (darkN >= MIN_PIX) median(warmBuf, darkN) else Float.NaN,
            edge = edge,
        )
    }

    /** 就地排序取中位（偶数取两平均，与 np.median 一致）。破坏 [buf] 前 [n] 个元素。 */
    private fun median(buf: FloatArray, n: Int): Float {
        if (n <= 0) return Float.NaN
        java.util.Arrays.sort(buf, 0, n)
        return if (n % 2 == 1) buf[n / 2] else (buf[n / 2 - 1] + buf[n / 2]) * 0.5f
    }
}
