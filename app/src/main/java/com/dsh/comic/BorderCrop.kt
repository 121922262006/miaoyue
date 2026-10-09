package com.dsh.comic

/**
 * 自动裁边（裁掉扫描件四周的白边/黑边）。
 *
 * 思路参考 [tachiyomiorg/tachimage](https://github.com/tachiyomiorg/tachimage)（Apache-2.0，
 * Mihon 的 crop borders 就移植自它），**实现自研**：按「行/列是否几乎全为背景色」逐边收缩。
 *
 * 设计要点（都是踩过的坑）：
 * - **纯 IntArray 运算**，不碰 `android.graphics.Bitmap` → 可以在 JVM 单测里验证算法本身；
 * - 取**四角**的多数色作为背景参考色（单取左上角容易被封面/网点带偏）；
 * - 单边最多裁 [Options.maxCropRatio]（默认 30%），避免把全出血画面误裁成一条；
 * - 二次采样（[Options.step]）：调用方在缩略图上跑，小图快、结果按比例放大回去。
 */
object BorderCrop {

    /** 裁剪区域（相对原图坐标系；`width/height` 为裁后尺寸）。 */
    data class Rect(val left: Int, val top: Int, val width: Int, val height: Int) {
        val right: Int get() = left + width
        val bottom: Int get() = top + height
    }

    /**
     * 裁剪方向。
     *
     * ★ 2026-10-10（钉子）：**长条页只裁左右**。
     *   检测是在缩略图（最长边 ≤256）上做的，再把矩形按比例映射回原图：
     *   一张 800×6000 的条漫页，纵向 1 个缩略图像素 ≈ 23 个真实像素 ——
     *   上下多裁一点点，切掉的就是画面。而条漫的留白本来也主要在左右。
     */
    enum class Axes { BOTH, HORIZONTAL_ONLY }

    data class Options(
        /** 每通道允许的颜色差（0~255）。扫描件的白边通常不纯白，24 比较稳。 */
        val tolerance: Int = 24,
        /** 一行/一列里达到这个比例的像素算「背景」才认定该行/列可裁。 */
        val uniformity: Double = 0.98,
        /** 单边最多裁掉的比例（防止吃掉画面）。 */
        val maxCropRatio: Double = 0.30,
        /** 采样步长（像素）。 */
        val step: Int = 1,
        /** 裁哪些方向（长条页传 [Axes.HORIZONTAL_ONLY]）。 */
        val axes: Axes = Axes.BOTH,
    )

    /** 检测可裁剪区域；不需要裁时返回整图。 */
    fun detect(pixels: IntArray, width: Int, height: Int, options: Options = Options()): Rect {
        val full = Rect(0, 0, width, height)
        if (width < 16 || height < 16) return full
        if (pixels.size < width * height) return full

        val step = options.step.coerceAtLeast(1)
        val ref = backgroundReference(pixels, width, height)

        fun isBg(c: Int): Boolean = close(c, ref, options.tolerance)

        fun rowIsBg(y: Int): Boolean {
            var hit = 0
            var n = 0
            var x = 0
            while (x < width) {
                n++
                if (isBg(pixels[y * width + x])) hit++
                x += step
            }
            return n > 0 && hit.toDouble() / n >= options.uniformity
        }

        fun colIsBg(x: Int): Boolean {
            var hit = 0
            var n = 0
            var y = 0
            while (y < height) {
                n++
                if (isBg(pixels[y * width + x])) hit++
                y += step
            }
            return n > 0 && hit.toDouble() / n >= options.uniformity
        }

        val maxY = (height * options.maxCropRatio).toInt()
        val maxX = (width * options.maxCropRatio).toInt()

        var top = 0
        var bottom = 0
        if (options.axes == Axes.BOTH) {
            while (top < maxY && rowIsBg(top)) top++
            while (bottom < maxY && rowIsBg(height - 1 - bottom)) bottom++
        }
        var left = 0
        while (left < maxX && colIsBg(left)) left++
        var right = 0
        while (right < maxX && colIsBg(width - 1 - right)) right++

        // 裁完至少要有 1/3 的画面，否则宁可不动（多为「整页就是纯色」的坏图/占位图）
        val w = width - left - right
        val h = height - top - bottom
        if (w < width / 3 || h < height / 3) return full

        // 内容区**仍然是背景色** → 这一页本身就是空白/占位图（整页同色），
        // 单纯按「行/列全是背景」会把空白页裁成一个方块，那不是用户要的。
        val rect = Rect(left, top, w, h)
        if (regionIsUniform(pixels, width, rect, ref, options)) return full
        return rect
    }

    /** 区域内是否几乎全是 [ref] 色（抽样统计）。 */
    private fun regionIsUniform(
        pixels: IntArray,
        width: Int,
        rect: Rect,
        ref: Int,
        options: Options,
    ): Boolean {
        val step = maxOf(1, minOf(rect.width, rect.height) / 64)
        var hit = 0
        var n = 0
        var y = rect.top
        while (y < rect.bottom) {
            var x = rect.left
            while (x < rect.right) {
                n++
                if (close(pixels[y * width + x], ref, options.tolerance)) hit++
                x += step
            }
            y += step
        }
        return n > 0 && hit.toDouble() / n >= options.uniformity
    }

    /** 四角像素的「多数色」（两两接近就归为一类，取票数最高者）。 */
    private fun backgroundReference(pixels: IntArray, width: Int, height: Int): Int {
        val corners = intArrayOf(
            pixels[0],
            pixels[width - 1],
            pixels[(height - 1) * width],
            pixels[height * width - 1],
        )
        var best = corners[0]
        var bestVotes = -1
        for (c in corners) {
            val votes = corners.count { close(it, c, 24) }
            if (votes > bestVotes) {
                bestVotes = votes
                best = c
            }
        }
        return best
    }

    /** 两个 ARGB 颜色是否「接近」（逐通道差 ≤ tolerance，忽略 alpha）。 */
    fun close(a: Int, b: Int, tolerance: Int): Boolean {
        val dr = kotlin.math.abs(((a shr 16) and 0xff) - ((b shr 16) and 0xff))
        val dg = kotlin.math.abs(((a shr 8) and 0xff) - ((b shr 8) and 0xff))
        val db = kotlin.math.abs((a and 0xff) - (b and 0xff))
        return dr <= tolerance && dg <= tolerance && db <= tolerance
    }
}
