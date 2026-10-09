package com.dsh.comic

/**
 * 解码尺寸策略（纯逻辑，可单测）。
 *
 * 背景（压测实测，模拟器 512 MB 堆）：
 * | 档位 | 解出尺寸 | native heap |
 * |---|---|---|
 * | 省流量 1× | 2000×3000 | 41 MB |
 * | 高清 3× | 4000×6000 | 140 MB |
 * | 原图 100× | 8000×12000 | **414 MB** |
 *
 * 原因：原来的 `inSampleSize` 只盯着"别低于屏幕预算"，而这个预算是**用户可调的**
 * （「原图」档把目标设成 100×屏幕）。一张 8000×12000 的扫描页 ARGB_8888 就是 384 MB，
 * 在 192 MB 堆增长上限的真机上必被 LMK 杀掉。
 *
 * 所以规则改成两步：
 * 1. **不高于屏幕预算**（原有行为，保证不浪费内存与时间）；
 * 2. **再加一道内存上限**：解出来的字节数不许超过 [budget]。
 *    普通页（≤2× 屏幕）永远碰不到这道上限，行为不变；只有超大页会被降级。
 */
object DecodeSizing {

    /** ARGB_8888 = 4 字节/像素 */
    const val BYTES_ARGB = 4

    /**
     * 单张解码位图的内存预算。
     *
     * 取堆上限的 1/8 并夹在 16~64 MB 之间：
     * - 小内存机（192 MB 堆）→ 24 MB，宁可糊一点也不能 OOM；
     * - 大内存机（512 MB 堆）→ 64 MB，能保住更多细节。
     * 为什么不是 1/4 或 1/2：阅读器同时要放**当前页 + 预取页 + 裁边副本**，
     * 单页吃掉一半堆，剩下的操作（裁边要再复制一份）就会撞墙。
     */
    fun budget(heapMaxBytes: Long): Int {
        val b = heapMaxBytes / 8
        return b.coerceIn(16L * 1024 * 1024, 64L * 1024 * 1024).toInt()
    }

    /** 按采样率解出来会占多少字节 */
    fun decodedBytes(w: Int, h: Int, sample: Int, bpp: Int = BYTES_ARGB): Long {
        val s = sample.coerceAtLeast(1)
        return (w / s).toLong() * (h / s).toLong() * bpp
    }

    /**
     * 求 `inSampleSize`（2 的幂）。
     *
     * @param targetW/targetH 屏幕预算（屏幕尺寸 × 分辨率档位倍率）
     * @param byteCap 单页内存上限（见 [budget]）
     */
    fun sampleSize(
        w: Int,
        h: Int,
        targetW: Int,
        targetH: Int,
        byteCap: Int,
        bpp: Int = BYTES_ARGB,
    ): Int {
        if (w <= 0 || h <= 0) return 1
        var s = 1
        var hw = w
        var hh = h
        // 第一步：不低于屏幕预算（照搬 Android 官方 calculateInSampleSize 的思路）
        val tw = targetW.coerceAtLeast(1)
        val th = targetH.coerceAtLeast(1)
        while (hw / 2 >= tw && hh / 2 >= th) {
            hw /= 2; hh /= 2; s *= 2
        }
        // 第二步：内存守卫——继续减半直到装得下
        // （上限 32 是防止极端输入把循环拖长；实际上 2^32 早已降到 1 像素）
        while (s < 32 && decodedBytes(w, h, s, bpp) > byteCap) {
            s *= 2
        }
        return s
    }

    /** 命中内存守卫了吗（用于日志/UI 提示：说明这张图被降级显示了） */
    fun guarded(w: Int, h: Int, targetW: Int, targetH: Int, byteCap: Int, bpp: Int = BYTES_ARGB): Boolean {
        if (w <= 0 || h <= 0) return false
        var s = 1
        var hw = w
        var hh = h
        val tw = targetW.coerceAtLeast(1)
        val th = targetH.coerceAtLeast(1)
        while (hw / 2 >= tw && hh / 2 >= th) {
            hw /= 2; hh /= 2; s *= 2
        }
        return decodedBytes(w, h, s, bpp) > byteCap
    }
}

// gate hook test (will be reverted)
