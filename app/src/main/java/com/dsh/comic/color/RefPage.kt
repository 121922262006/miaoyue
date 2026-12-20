package com.dsh.comic.color

import kotlin.math.sqrt

/**
 * ★★ 准则一（第一条准则， 定稿）★★
 *
 * **所有上色都必须以漫画内自带的彩页为第一标准。**
 *
 * - 参考色来自「本书内的彩色页」（通常是封面/卷首彩页），**不是**通用参考图、**不是**风格库、
 * **不是**上色模型自己在这一页猜出来的颜色（那是「以错为准」）。
 * - 冲突取舍顺序：**彩页配色 > 逐页自然度 > 鲜艳度 > 笔触质感**。
 * 宁可整本偏彩页色调，也不要「自然但与设定不符」的配色。
 * - 一本只用一份基准，全书共用，不逐页更新。
 * - 书内没有合格彩页 → 校准静默关闭并在日志明示，**绝不退回通用参考图**。
 *
 * ## 这个文件做什么
 *
 * 把 PC 侧 PC 侧脚本::auto_ref` 的两条核心判据原样搬到端侧（参数一个不改）：
 *
 * 1. **真彩页筛选**：饱和度口径 `s = (max(R,G,B) − min(R,G,B)) / 255`，中位 `s ≥ 0.15`
 * 才算彩页。红印版权页、扉页、灰度线稿页整体不饱和，会被这一条挡掉。
 * 2. **主体裁切**：`s > 0.5` 的高饱和像素做 5×5 闭运算 → 连通域 → 按
 * `区域内平均饱和 × √面积` 评分取最大者（人物主体），外接框外扩 6%，
 * 只在框内统计参考色。封面大标题字同样是高饱和，但面积小、评分低，抢不过人物。
 * 外扩只给 6%（不是 12%）—— 12% 会把左侧竖排标题字吃进参考图。
 * 主体太小（< 4% 页面）就退回整页。
 *
 * 为什么必须裁主体：`HueRef.refFrom` 取的是高彩像素的彩度加权均值。整页统计时，
 * 红发会被大片肤色、衣服、背景色中和成一个说不清的中间色 —— 用户反馈的
 * 「彩页女主角的头发是红色的，现在还是黑色」，基准被稀释是第一个失守点。
 *
 * ## 与 PC 侧的差异（端侧折中，必须知道）
 *
 * PC 扫**整本**彩页并按 `sat × col × 面积 × 位置` 选最佳页；端侧只在
 * [PaletteStore.REF_PAGES] 页窗口内择优（打分见 `PaletteStore.refQuality`：
 * `medianS × hiFrac × subjectScore`；位置只做平手裁决）。2026-12-20 之前是
 * 「找到第一张合格彩页就停」—— 封面通常最先合格，但带人物主体的卷头彩页才是更好的
 * 参考（`tools/ref_audit.py` 的「无人物 / 海报风」都算警告）。代价是窗口里每页都要
 * 裁一遍（只看 preview 低清位图，且只在本书第一次找参考页时发生一次）。
 * 规格筛选（PC 的严档/宽档靠「与正文同面积/画幅」）在端侧用「主体连通域面积下限」
 * 近似 —— 端侧拿到的是单页 Bitmap，没有整本页尺寸中位数可比。
 *
 * 纯 JVM 实现，不依赖 android.* —— 单测可以直接造 IntArray 跑，不用 Robolectric。
 */
object RefPage {

    /** 真彩页的中位饱和下界，与 PC `auto_ref` 的 `sat < 0.15 → continue` 一致。 */
    const val MEDIAN_S_MIN = 0.15f

    /** 主体掩膜的高饱和阈值，与 PC `m = (s > 0.5)` 一致。 */
    const val SUBJECT_S_MIN = 0.50f

    /** 连通域至少要占全页 1%，与 PC `area < 0.01 * m.size → continue` 一致。 */
    const val SUBJECT_AREA_MIN_FRAC = 0.01f

    /** 裁切框小于全页 4% 就用整页，与 PC 一致。 */
    const val BOX_MIN_FRAC = 0.04f

    /** 主体外接框外扩比例，与 PC 定稿的 6% 一致。 */
    const val EXPAND_FRAC = 0.06f

    /**
     * 闭运算半径。PC 在长边 512 的图上用 7×7；端侧统计图画幅更小
     * （[PaletteStore] 降到长边 384），按尺度折算取 5×5（r=2）。
     */
    private const val CLOSE_R = 2

    /**
     * 主体裁切结果。
     *
     * @param px 裁切区域内的像素（[w]×[h]，行优先）；整页回退时就是入参数组本身，不拷贝
     * @param box 裁切框 `[x0, y0, x1, y1)`；null = 没裁（找不到主体 / 主体太小）
     * @param medianS 全页中位饱和度，日志/排障用
     * @param hiFrac 全页 `s > 0.2` 的占比，与 PC 的 `col` 同口径
     * @param subjectScore 主体连通域的「平均饱和 × √面积」（就是下面选主体用的那个分数）。
     *   没裁到合格主体（整页回退）时为 0 —— [PaletteStore] 的窗口择优把它当「人物」一项用：
     *   有角色的彩页应该赢过无人物的纯场景页（ref_audit 的「无人物」警告）。
     */
    data class Crop(
        val px: IntArray,
        val w: Int,
        val h: Int,
        val box: IntArray?,
        val medianS: Float,
        val hiFrac: Float,
        val subjectScore: Float = 0f,
    ) {
        val cropped: Boolean get() = box != null
    }

    /**
     * 判定 + 裁切。
     *
     * @return null = **这一页不是真彩页**，调用方必须跳过它继续找下一页，
     * 绝不能拿它当基准，更不能退回通用参考图。
     */
    fun crop(px: IntArray, w: Int, h: Int): Crop? {
        if (w <= 0 || h <= 0 || px.size < w * h) return null
        val n = w * h

        // ① 饱和度直方图 + 中位饱和（256 桶，O(n)，不排序）
        val s = FloatArray(n)
        val hist = IntArray(256)
        var hi = 0
        for (i in 0 until n) {
            val c = px[i]
            val sv = if ((c ushr 24) < 0xFF) {
                0f                       // 半透明像素不是页面内容，按纸白处理
            } else {
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val mx = if (r > g) { if (r > b) r else b } else { if (g > b) g else b }
                val mn = if (r < g) { if (r < b) r else b } else { if (g < b) g else b }
                (mx - mn) / 255f
            }
            s[i] = sv
            hist[(sv * 255f).toInt().coerceIn(0, 255)]++
            if (sv > 0.2f) hi++
        }
        var acc = 0
        var medianS = 0f
        val half = n / 2
        for (k in 0..255) {
            acc += hist[k]
            if (acc > half) { medianS = k / 255f; break }
        }
        if (medianS < MEDIAN_S_MIN) return null
        val hiFrac = hi.toFloat() / n

        // ② 高饱和掩膜 + 闭运算（把发丝/衣块内部的小空洞补上，连成一片）
        val raw = ByteArray(n)
        for (i in 0 until n) if (s[i] > SUBJECT_S_MIN) raw[i] = 1.toByte()
        val mask = close(raw, w, h, CLOSE_R)

        // ③ 8 连通域 → 取「平均饱和 × √面积」最大的那块当人物主体
        val labels = IntArray(n)
        val stack = IntArray(n)
        var bestScore = -1f
        var bestBox: IntArray? = null
        val areaMin = (SUBJECT_AREA_MIN_FRAC * n).toInt().coerceAtLeast(1)
        var label = 0
        for (start in 0 until n) {
            if (mask[start].toInt() == 0 || labels[start] != 0) continue
            label++
            var sp = 0
            stack[sp++] = start
            labels[start] = label
            var area = 0
            var sumS = 0.0
            var x0 = w
            var y0 = h
            var x1 = 0
            var y1 = 0
            while (sp > 0) {
                val idx = stack[--sp]
                val x = idx % w
                val y = idx / w
                area++
                sumS += s[idx]
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                if (y > y1) y1 = y
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        if (nx < 0 || nx >= w) continue
                        val ni = ny * w + nx
                        if (mask[ni].toInt() != 0 && labels[ni] == 0) {
                            labels[ni] = label
                            stack[sp++] = ni
                        }
                    }
                }
            }
            if (area < areaMin) continue
            val score = (sumS.toFloat() / area) * sqrt(area.toFloat())
            if (score > bestScore) {
                bestScore = score
                bestBox = intArrayOf(x0, y0, x1 + 1, y1 + 1)
            }
        }

        if (bestBox == null) return Crop(px, w, h, null, medianS, hiFrac)

        // ④ 外扩 6%，钳到页内；主体太小就整页
        val bw = bestBox[2] - bestBox[0]
        val bh = bestBox[3] - bestBox[1]
        val mx = (bw * EXPAND_FRAC).toInt()
        val my = (bh * EXPAND_FRAC).toInt()
        val x0 = (bestBox[0] - mx).coerceIn(0, w - 1)
        val y0 = (bestBox[1] - my).coerceIn(0, h - 1)
        val x1 = (bestBox[2] + mx).coerceIn(x0 + 1, w)
        val y1 = (bestBox[3] + my).coerceIn(y0 + 1, h)
        if ((x1 - x0) * (y1 - y0) < BOX_MIN_FRAC * n) {
            return Crop(px, w, h, null, medianS, hiFrac)
        }

        val cw = x1 - x0
        val ch = y1 - y0
        val sub = IntArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(px, (y0 + y) * w + x0, sub, y * cw, cw)
        }
        return Crop(sub, cw, ch, intArrayOf(x0, y0, x1, y1), medianS, hiFrac, subjectScore = bestScore)
    }

    /** 5×5 闭运算：先膨胀后腐蚀，横纵分离，各 O(n·r)。全程用 Int 局部变量，避免 Byte/Int 转换坑。 */
    private fun close(src: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        val tmp = IntArray(w * h)
        val dil = IntArray(w * h)
        val out = ByteArray(w * h)

        // dilate: 横
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var v = 0
                for (d in -r..r) {
                    val xx = x + d
                    if (xx in 0 until w && src[row + xx].toInt() != 0) { v = 1; break }
                }
                tmp[row + x] = v
            }
        }
        // dilate: 纵
        for (y in 0 until h) {
            for (x in 0 until w) {
                var v = 0
                for (d in -r..r) {
                    val yy = y + d
                    if (yy in 0 until h && tmp[yy * w + x] != 0) { v = 1; break }
                }
                dil[y * w + x] = v
            }
        }
        // erode: 横（窗口越界视作 0，贴边主体不会被无端吃掉）
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var v = 1
                for (d in -r..r) {
                    val xx = x + d
                    if (xx < 0 || xx >= w || dil[row + xx] == 0) { v = 0; break }
                }
                tmp[row + x] = v
            }
        }
        // erode: 纵
        for (y in 0 until h) {
            for (x in 0 until w) {
                var v = 1
                for (d in -r..r) {
                    val yy = y + d
                    if (yy < 0 || yy >= h || tmp[yy * w + x] == 0) { v = 0; break }
                }
                out[y * w + x] = v.toByte()
            }
        }
        return out
    }
}
