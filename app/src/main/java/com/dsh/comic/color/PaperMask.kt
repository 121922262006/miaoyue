package com.dsh.comic.color

import android.graphics.Bitmap
import android.graphics.Rect

/**
 * 纸白保护的**空间**掩膜：把「纸」和「纯白皮肤」分开。
 *
 * ## 要解决的是什么
 *
 * 现状的纸白保护只看亮度：`k = 1 − smoothstep(0.95, 1.0, Y)`。
 * 它假设「接近纯白 = 纸」，但**纯白填充的皮肤/白衬衫在数值上就是纸**（都是 255）。
 * 于是大面积纯白的页（数字线稿、webtoon、干净的电子版）会**整页被抹平**。
 *
 * PC 实测（16 页数字线稿，`tools/paper_cc.py`）：
 *
 * | 口径 | 现状 | 本类 |
 * |---|---|---|
 * | `retain`（最终彩度 / 纸白前彩度） | 0.275 | **0.320** |
 * | `enclosed`（被围住的纯白 = 皮肤/白衣服） | 0.0031 | **0.0113**（×3.6） |
 * | `纸环`（外圈 5% 边框彩度，越低越干净） | 0.0022 | **0.0015** |
 *
 * ## 为什么只有「位置」这一维能用
 *
 * 试过并否掉的两条：
 *
 * - **按本页 p99 自适应 `PAPER_LO`**：数字线稿 p99 = 255，阈值抬到 0.98 后
 *   纸和皮肤**一起**逃出保护 → 纸被染色。纸和皮肤同值，亮度维上无解。
 * - **彩度感知** `k = 1 − pw·(1 − smoothstep(cLo,cHi,C))`：数字线稿上 retain 能到 0.386，
 *   但真扫描页上模型在纸上涂的彩度（纸环 0.048~0.076）跟脸上一个量级，
 *   阈值一放纸就整片泛粉（`bench_out/cmp_paper_20.png` 第 3 列）。**作废**。
 *
 * 剩下能分开它们的只有位置：纸是**从页边连通**的一大片，皮肤是**被线条围住**的封闭块。
 *
 * ## 页面级开关（关键：必须不伤真扫描页）
 *
 * 真扫描页的皮肤带网点灰，本来就不在「纯白」里 —— 这套机制对它毫无用处，
 * 硬启用只会让气泡/高光染色（实测亮平区涨 31%）。所以只在**数字线稿指纹**上启用：
 *
 *     whiteFrac > 0.85      // 纯白（Y≥246）占内容区的比例
 *
 * 实测分布完全分开：真书 5 页 0.357~0.679，数字线稿 0.796~0.943。
 * 关闭时 [build] 返回 null，调用方逐位退回现状（真书上输出与改动前**完全相同**）。
 *
 * ## 三个实现坑
 *
 * 1. **纯 Python/Java 的逐像素 BFS 在全分辨率上太慢**，所以降到 1/[DOWN] 分辨率跑。
 * 2. 下采样必须用 **min-pool**（块内任一像素非白 → 该格非白），不能用均值：
 *    均值会把线条稀释成灰、消失，纸就从断口渗进皮肤区。
 * 3. 「被围住的白」要过一次 **3×3 开运算**，否则**网点纸**的白点（直径 2~6 px）
 *    每个都会被当成独立的内容块 → 纸环彩度涨 3 倍（真书 31 页实测 0.0138→0.0341）。
 *
 * ## 已知边界
 *
 * - **格子内的空白纸**也被边框围住，会一并被放过。数字线稿上表现为整页轻微偏色
 *   （`亮平区` 0.0029 → 0.0039，255 刻度上约 0.25）。加上彩度判据可以压到 0.0038，
 *   收益太小、代码翻倍，没有采纳。
 * - 模型给**整页**都涂了色的页（纸本身的彩度 > 0.015），会退化成"部分生效"，
 *   背景略带色调。这是模型的判断，不是判据失效。
 */
internal class PaperMask(
    /**
     * 内容区 `width × height` 的三态掩膜，取值见 [OTHER] / [PAPER] / [CONTENT]。
     *
     * 用 `ByteArray` 而不是两个 `BooleanArray`：1080×2388 的页上省一半内存（2.5 MB vs 5 MB）。
     */
    val state: ByteArray,
    val width: Int,
    val height: Int,
    /** 纯白像素占内容区的比例，落盘到日志用于回归对比。 */
    val whiteFrac: Float,
) {
    companion object {
        /** 不是纯白（或白但既不连通、也没通过面积门）：走原来的亮度阈值。 */
        const val OTHER: Byte = 0

        /** 从页边连通的纯白：判定为纸，**削干净**。 */
        const val PAPER: Byte = 1

        /** 被围住、且面积够大的纯白：判定为内容（皮肤/白衬衫），**完全不削**。 */
        const val CONTENT: Byte = 2

        /**
         * 连通域下采样倍数。
         *
         * 1/4 是在「精度」和「防渗漏」之间选的：倍数越大线条被 min-pool 加粗得越狠、
         * 断口补得越严，但围住区域也被侵蚀得越多。实测 16 页数字线稿的
         * `enclosed` 面积：down=2 → 0.250、down=4 → 0.215、down=8 → 0.149。
         * 再小（down=2）在 2.5 M 像素上 BFS 要多走 4 倍格子，不值。
         */
        const val DOWN = 4

        /** 候选「白」的亮度阈值（0..255）。与 PC 端 `paper` 指标同口径。 */
        const val WHITE_LUM = 246

        /** 页面级开关：纯白占比超过它才启用。真书 0.357~0.679，数字线稿 0.796~0.943。 */
        const val GATE_WHITE = 0.85f

        /**
         * 构建掩膜。返回 `null` 表示本页不启用（调用方按现状处理）。
         *
         * 只读一遍 `src`（`getPixels` 逐行），因为后面主循环还要再读一遍 ——
         * 合成一个循环会让 `composeKeepLuma` 的结构乱掉，不值得。
         */
        fun build(src: Bitmap, rect: Rect): PaperMask? {
            val w = src.width
            val h = src.height
            val left = rect.left.coerceIn(0, w)
            val right = rect.right.coerceIn(0, w)
            val top = rect.top.coerceIn(0, h)
            val bottom = rect.bottom.coerceIn(0, h)
            val rw = right - left
            val rh = bottom - top
            if (rw <= 0 || rh <= 0) return null

            // ① 全分辨率白掩膜 + 白占比
            val white = BooleanArray(rw * rh)
            val row = IntArray(rw)
            var cnt = 0
            for (y in 0 until rh) {
                src.getPixels(row, 0, rw, left, top + y, rw, 1)
                val off = y * rw
                for (x in 0 until rw) {
                    if (lumOf(row[x]) >= WHITE_LUM) {
                        white[off + x] = true
                        cnt++
                    }
                }
            }
            val whiteFrac = cnt.toFloat() / (rw * rh)
            if (whiteFrac <= GATE_WHITE) return null

            // ② min-pool 下采样：块内**全部**是白才留（见类注释坑 2）
            val gw = rw / DOWN
            val gh = rh / DOWN
            if (gw < 8 || gh < 8) return null
            val grid = BooleanArray(gw * gh)
            for (y in 0 until gh) {
                val base = y * DOWN * rw
                val goff = y * gw
                for (x in 0 until gw) {
                    val x0 = x * DOWN
                    var all = true
                    for (dy in 0 until DOWN) {
                        val o = base + dy * rw + x0
                        for (dx in 0 until DOWN) {
                            if (!white[o + dx]) {
                                all = false
                                break
                            }
                        }
                        if (!all) break
                    }
                    grid[goff + x] = all
                }
            }

            // ③ 从四条边做 BFS 连通（每个格子最多入队一次，所以是 O(格子数)）
            val cc = BooleanArray(gw * gh)
            val queue = IntArray(gw * gh)
            var head = 0
            var tail = 0
            for (x in 0 until gw) {
                if (grid[x] && !cc[x]) { cc[x] = true; queue[tail++] = x }
                val i = (gh - 1) * gw + x
                if (grid[i] && !cc[i]) { cc[i] = true; queue[tail++] = i }
            }
            for (y in 0 until gh) {
                val a = y * gw
                if (grid[a] && !cc[a]) { cc[a] = true; queue[tail++] = a }
                val b = y * gw + gw - 1
                if (grid[b] && !cc[b]) { cc[b] = true; queue[tail++] = b }
            }
            while (head < tail) {
                val i = queue[head++]
                val x = i % gw
                val y = i / gw
                if (x > 0) {
                    val j = i - 1
                    if (grid[j] && !cc[j]) { cc[j] = true; queue[tail++] = j }
                }
                if (x < gw - 1) {
                    val j = i + 1
                    if (grid[j] && !cc[j]) { cc[j] = true; queue[tail++] = j }
                }
                if (y > 0) {
                    val j = i - gw
                    if (grid[j] && !cc[j]) { cc[j] = true; queue[tail++] = j }
                }
                if (y < gh - 1) {
                    val j = i + gw
                    if (grid[j] && !cc[j]) { cc[j] = true; queue[tail++] = j }
                }
            }

            // ④ 被围住的白 → 3×3 开运算（见类注释坑 3）
            val en = BooleanArray(gw * gh)
            for (i in 0 until gw * gh) en[i] = grid[i] && !cc[i]
            val er = BooleanArray(gw * gh)
            for (y in 1 until gh - 1) {
                for (x in 1 until gw - 1) {
                    val i = y * gw + x
                    if (!en[i]) continue
                    var ok = true
                    for (dy in -1..1) {
                        val o = i + dy * gw
                        for (dx in -1..1) {
                            if (!en[o + dx]) {
                                ok = false
                                break
                            }
                        }
                        if (!ok) break
                    }
                    er[i] = ok
                }
            }
            val content = BooleanArray(gw * gh)
            for (y in 1 until gh - 1) {
                for (x in 1 until gw - 1) {
                    val i = y * gw + x
                    if (!er[i]) continue
                    for (dy in -1..1) {
                        val o = i + dy * gw
                        for (dx in -1..1) content[o + dx] = true
                    }
                }
            }

            // ⑤ 上采样回全分辨率，编码成三态
            //   ★ 必须再 `&& white[...]`：grid 上采样是"每格 4×4 全填"，
            //     一个格子里只要有一个非白像素，它也会被填成白，那就削到线条上了。
            val state = ByteArray(rw * rh)
            for (y in 0 until rh) {
                val gy = y / DOWN
                if (gy >= gh) continue
                val goff = gy * gw
                val off = y * rw
                for (x in 0 until rw) {
                    val i = off + x
                    if (!white[i]) continue
                    val gx = x / DOWN
                    if (gx >= gw) continue
                    val gi = goff + gx
                    state[i] = when {
                        cc[gi] -> PAPER
                        content[gi] -> CONTENT
                        else -> OTHER
                    }
                }
            }
            return PaperMask(state, rw, rh, whiteFrac)
        }

        /** 与 `ColorizeBackend.lumOf` **逐位一致**的亮度（浮点算完再截断，别用整数近似）。 */
        private fun lumOf(c: Int): Int =
            (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) +
                0.114f * (c and 0xFF)).toInt()
    }
}
