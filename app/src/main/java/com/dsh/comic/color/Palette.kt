package com.dsh.comic.color

import java.util.Random
import kotlin.math.sqrt

/**
 * 调色板纯算法：KMeans 聚主色 + 颜色吸附。
 *
 * ## 为什么是纯 JVM 对象
 * 聚类和吸附都是纯 `IntArray` 运算，不碰 Bitmap 内部 —— 这样测试可以跑在
 * 纯 JVM 上（不需要 Robolectric/真机），Bitmap 的取像素/回写交给 [PaletteStore]。
 *
 * ## 距离为什么用加权 RGB（redmean）而不是 Lab
 * 吸附和聚类内层要算几十万次距离（k=10、20 轮、上万像素），Lab 转换每色
 * 都要乘系数 + 开立方根，手机上不划算。redmean（Compuphase 的低成本近似）
 * 按人眼敏感度给通道加权（绿 ×4、红蓝随亮度调权），对我们「找最近主色」
 * 的用途精度足够，成本只有几次乘加。
 *
 * ## 确定性
 * 同一本书两次提取必须得到同一个调色板，否则用户会觉得功能不稳定。
 * 所以随机源用**固定种子**的 [Random]（java.util.Random 的算法是 JVM 规范
 * 固定的 LCG，同种子跨平台序列一致），所有并列比较都带确定性的打破规则。
 */
object Palette {

    /**
     * 迭代上限。为什么需要：手机上不能无限迭代；实际漫画页的色块几轮就收敛，
     * 20 轮是「最坏情况也停」的保险丝。
     */
    private const val MAX_ITER = 20

    /** 收敛阈值：一轮里所有中心的最大移动量小于它就停（RGB 单位，肉眼不可辨）。 */
    private const val CONVERGE = 0.5f

    /** 两个主色距离小于它视为同一色，合并（权重相加、颜色取加权均值）—— 避免输出重复色。 */
    private const val MERGE_DIST = 8f

    /** 固定种子：同一输入 → 同一随机序列 → 同一结果。 */
    private const val SEED = 20261019L

    /**
     * 从像素样本里聚出 k 个主色。
     *
     * @param pixels ARGB 像素（已降采样，调用方负责；alpha 被忽略，输出一律不透明）
     * @param k 期望色数，建议 8~12
     * @return 主色列表，按「出现权重」降序；不足 k 个时返回实际数量
     */
    fun cluster(pixels: IntArray, k: Int): List<Int> {
        if (pixels.isEmpty() || k <= 0) return emptyList()
        val n = pixels.size
        val kk = minOf(k, n)

        // - ----- ---- k-means++ 初始化（固定种子 → 确定性） - ----- ----
        // 比「随机撒点」好在：新中心按「离已有中心越远越可能」挑，天然分散，
        // 少走弯路；并列/退路都有确定性行为。
        val rng = Random(SEED)
        val cx = FloatArray(kk)
        val cy = FloatArray(kk)
        val cz = FloatArray(kk)
        val dist2 = FloatArray(n)          // 每个像素到「最近已有中心」的距离平方
        var m = 0                          // 实际初始化出的中心数
        run {
            val p = pixels[rng.nextInt(n)]
            cx[0] = rOf(p); cy[0] = gOf(p); cz[0] = bOf(p)
            m = 1
            for (i in 0 until n) dist2[i] = d2(pixels[i], cx[0], cy[0], cz[0])
        }
        while (m < kk) {
            var sum = 0.0
            for (v in dist2) sum += v
            // 所有像素都已被中心覆盖（如单色输入）：再加中心只会造出重复色，停
            if (sum <= 0.0) break
            val target = rng.nextDouble() * sum
            var acc = 0.0
            var idx = n - 1                // 浮点兜底：没走满就用最后一个（行为仍确定）
            for (i in 0 until n) {
                acc += dist2[i]
                if (acc >= target) { idx = i; break }
            }
            val p = pixels[idx]
            cx[m] = rOf(p); cy[m] = gOf(p); cz[m] = bOf(p)
            for (i in 0 until n) {
                val d = d2(pixels[i], cx[m], cy[m], cz[m])
                if (d < dist2[i]) dist2[i] = d
            }
            m++
        }

        // - ----- ---- Lloyd 迭代 - ----- ----
        val assign = IntArray(n)
        val sumR = DoubleArray(m)
        val sumG = DoubleArray(m)
        val sumB = DoubleArray(m)
        val cnt = IntArray(m)
        var iter = 0
        while (iter < MAX_ITER) {
            for (i in 0 until n) assign[i] = nearestIdx(pixels[i], m, cx, cy, cz)

            java.util.Arrays.fill(sumR, 0.0)
            java.util.Arrays.fill(sumG, 0.0)
            java.util.Arrays.fill(sumB, 0.0)
            java.util.Arrays.fill(cnt, 0)
            for (i in 0 until n) {
                val j = assign[i]
                val p = pixels[i]
                // 显式 set：Float 累加到 DoubleArray 时 `+=` 的运算符解析不成立
                sumR[j] = sumR[j] + rOf(p)
                sumG[j] = sumG[j] + gOf(p)
                sumB[j] = sumB[j] + bOf(p)
                cnt[j]++
            }

            var maxMove = 0f
            for (j in 0 until m) {
                if (cnt[j] == 0) {
                    // 空簇：重播到「离自己被指派的中心最远」的像素上（并列取最小下标，确定性）。
                    // 为什么需要：初始化可能两个中心落进同一色块，不处理会一直空转。
                    var far = -1
                    var farD = -1f
                    for (i in 0 until n) {
                        val c = pixels[i]
                        val d = d2(c, cx[assign[i]], cy[assign[i]], cz[assign[i]])
                        if (d > farD) { farD = d; far = i }
                    }
                    if (far >= 0) {
                        cx[j] = rOf(pixels[far]); cy[j] = gOf(pixels[far]); cz[j] = bOf(pixels[far])
                        maxMove = Float.MAX_VALUE      // 中心被动过了，至少再来一轮
                    }
                } else {
                    val nr = (sumR[j] / cnt[j]).toFloat()
                    val ng = (sumG[j] / cnt[j]).toFloat()
                    val nb = (sumB[j] / cnt[j]).toFloat()
                    val move = maxOf(kotlin.math.abs(nr - cx[j]), kotlin.math.abs(ng - cy[j]), kotlin.math.abs(nb - cz[j]))
                    cx[j] = nr; cy[j] = ng; cz[j] = nb
                    if (move > maxMove) maxMove = move
                }
            }
            iter++
            if (maxMove < CONVERGE) break
        }

        // - ----- ---- 最终分配：拿权重（最后一轮更新后中心可能没被重新分配过） - ----- ----
        java.util.Arrays.fill(cnt, 0)
        for (i in 0 until n) cnt[nearestIdx(pixels[i], m, cx, cy, cz)]++

        // - ----- ---- 按权重降序输出；并列按颜色值升序（输出顺序也确定） - ----- ----
        // var：合并近邻主色时要原位改写
        class C(var r: Float, var g: Float, var b: Float, var w: Int)
        val ordered = (0 until m).filter { cnt[it] > 0 }
            .map { C(cx[it], cy[it], cz[it], cnt[it]) }
            .sortedWith(compareByDescending<C> { it.w }.thenBy { it.r }.thenBy { it.g }.thenBy { it.b })

        // 合并过近的主色：k 给大了不该吐出肉眼看不出区别的重复色
        val merged = ArrayList<C>(ordered.size)
        val mergeD2 = MERGE_DIST * MERGE_DIST
        for (c in ordered) {
            val hit = merged.firstOrNull {
                redmean2(it.r, it.g, it.b, c.r, c.g, c.b) < mergeD2
            }
            if (hit == null) merged += c
            else {
                val tw = hit.w + c.w
                // 加权均值：合并后的颜色仍以大簇为主，不引入凭空的新色
                val nr = ((hit.r * hit.w + c.r * c.w) / tw).toFloat()
                val ng = ((hit.g * hit.w + c.g * c.w) / tw).toFloat()
                val nb = ((hit.b * hit.w + c.b * c.w) / tw).toFloat()
                hit.w = tw
                hit.r = nr; hit.g = ng; hit.b = nb
            }
        }
        return merged.map { pack(it.r, it.g, it.b) }
    }

    /**
     * 把一个颜色吸附到调色板里最近的一个。
     *
     * @param strength 0f = 原色不动，1f = 完全替换为最近主色；
     * 中间值按通道线性混合。为什么线性而不是直接替换：整页替换会把
     * 亮度/层次一起抹平，「向调色板拉近」才能既统一色又保住画面细节。
     */
    fun snap(color: Int, palette: List<Int>, strength: Float): Int {
        if (palette.isEmpty()) return color          // 没有调色板：原样返回，绝不崩
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0f) return color
        var near = palette[0]
        var bestD = Float.MAX_VALUE
        for (p in palette) {
            val d = distance(color, p)
            if (d < bestD) { bestD = d; near = p }   // 并列取先出现的，确定性
        }
        if (s >= 1f) return near
        val r = blend((color shr 16) and 0xFF, (near shr 16) and 0xFF, s)
        val g = blend((color shr 8) and 0xFF, (near shr 8) and 0xFF, s)
        val b = blend(color and 0xFF, near and 0xFF, s)
        // alpha 保留原色的：吸附只该动颜色，不该动透明度
        return (color and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
    }

    /**
     * 两个颜色的感知距离（redmean 加权 RGB，见类注释的选择理由）。
     * 返回欧氏量纲（开方后），供「找最近」和阈值判断直接使用。
     */
    fun distance(c1: Int, c2: Int): Float {
        val r1 = rOf(c1); val g1 = gOf(c1); val b1 = bOf(c1)
        val r2 = rOf(c2); val g2 = gOf(c2); val b2 = bOf(c2)
        return sqrt(redmean2(r1, g1, b1, r2, g2, b2))
    }

    // - ----- ---- 内部工具 - ----- ----

    /** redmean 距离平方（内层循环用，免开方）。 */
    private fun redmean2(r1: Float, g1: Float, b1: Float, r2: Float, g2: Float, b2: Float): Float {
        val dr = r1 - r2
        val dg = g1 - g2
        val db = b1 - b2
        val rbar = (r1 + r2) / 2f
        return (2f + rbar / 256f) * dr * dr + 4f * dg * dg + (2f + (255f - rbar) / 256f) * db * db
    }

    private fun d2(c: Int, cr: Float, cg: Float, cb: Float): Float =
        redmean2(rOf(c), gOf(c), bOf(c), cr, cg, cb)

    private fun nearestIdx(c: Int, m: Int, cx: FloatArray, cy: FloatArray, cz: FloatArray): Int {
        var best = 0
        var bestD = Float.MAX_VALUE
        for (j in 0 until m) {
            val d = d2(c, cx[j], cy[j], cz[j])
            if (d < bestD) { bestD = d; best = j }
        }
        return best
    }

    /** 通道线性混合 + 0.5 取整。 */
    private fun blend(a: Int, b: Int, s: Float): Int = (a + (b - a) * s + 0.5f).toInt()

    private fun pack(r: Float, g: Float, b: Float): Int {
        val ri = (r + 0.5f).toInt().coerceIn(0, 255)
        val gi = (g + 0.5f).toInt().coerceIn(0, 255)
        val bi = (b + 0.5f).toInt().coerceIn(0, 255)
        return 0xFF000000.toInt() or (ri shl 16) or (gi shl 8) or bi
    }

    private fun rOf(c: Int): Float = ((c shr 16) and 0xFF).toFloat()
    private fun gOf(c: Int): Float = ((c shr 8) and 0xFF).toFloat()
    private fun bOf(c: Int): Float = (c and 0xFF).toFloat()
}
