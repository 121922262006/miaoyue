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
 * 普通页（≤2× 屏幕）永远碰不到这道上限，行为不变；只有超大页会被降级。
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

    /**
     * 已解码页的 LruCache 容量（R8 弱机自适应）。
     *
     * 此前是写死的 `堆 / 6`：在低内存设备（`ActivityManager.isLowRamDevice`，典型 512 MB~1 GB
     * 整机、128~192 MB 堆）上，分母没变、但**系统杀后台更积极**——阅读器切出去回条微信
     * 就可能被 LMK 收走，回来整本书重解码。低内存档把比例降到 1/10、上限收到 48 MB，
     * 用"少缓存一页"换"进程活得久"。
     *
     * 普通设备也不再无限随堆放大：上限 96 MB（1 GB 堆的机器没有必要为翻页缓存留 170 MB）。
     *
     * @param heapMaxBytes `Runtime.getRuntime.maxMemory`
     * @param lowRam [UiKit.isLowRam] 的结果
     */
    fun cacheBudget(heapMaxBytes: Long, lowRam: Boolean): Int {
        val m = 1024L * 1024
        val div = if (lowRam) 10 else 6
        val lo = if (lowRam) 8L else 16L
        val hi = if (lowRam) 48L else 96L
        return (heapMaxBytes / div).coerceIn(lo * m, hi * m).toInt()
    }

    /**
     * 邻页预取跨度（R8 弱机自适应）：低内存机 1，普通机 2。
     *
     * 与 [cacheBudget] 共用同一套 lowRam 信号（系统 `ActivityManager.isLowRamDevice`，
     * 见 `UiKit.isLowRam`），本函数不另按堆大小造阈值。跨度每多一页就多一张几十 MB
     * 的位图压在缓存里，弱机上宁可翻页时现解。返回值恒在 1..2；调用方再按既有
     * 60% 缓存守卫与边界裁剪兜底，不要据此加大预取。
     */
    fun prefetchSpan(lowRam: Boolean): Int = if (lowRam) 1 else 2

    /**
     * 解码目标宽：屏幕宽 × 分辨率档位倍率（给缩放留余量），下限 720。
     * 分辨率档位是运行时可改的（阅读设置里切换），目标尺寸必须跟着重算，
     * 不能在 PageLoader 构造时算一次就冻结。
     */
    fun targetWidth(screenWidth: Int, scale: Int): Int =
        (screenWidth * scale.coerceAtLeast(1)).coerceAtLeast(720)

    /** 解码目标高：屏幕高 × 档位倍率，下限 1280（同 [targetWidth]）。 */
    fun targetHeight(screenHeight: Int, scale: Int): Int =
        (screenHeight * scale.coerceAtLeast(1)).coerceAtLeast(1280)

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
        // 第一步：不低于屏幕预算（按 Android 官方 calculateInSampleSize 的思路）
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

    // - ----- ----- ----- F2：快速滑动时的两段式解码 - ----- ----- -----

    /** 低清预览的最低采样率（4 = 每边 1/4，像素量 1/16）。 */
    const val PREVIEW_MIN_SAMPLE = 4

    /**
     * 预览采样率：**不比正式采样率更细**，并保证至少粗到 [PREVIEW_MIN_SAMPLE]。
     *
     * 小页（正式 sample=1，比如 2000px 宽按屏幕宽解）预览时降到 1/4 → 500px，出图快得多；
     * 本来就很大的页（正式 sample 已 ≥4）预览不改变采样率，但那种页本身就慢，预览也不亏。
     */
    fun previewSample(fullSample: Int): Int =
        fullSample.coerceAtLeast(1).coerceAtLeast(PREVIEW_MIN_SAMPLE)

    /**
     * 要不要先上低清预览（两段式解码）。
     *
     * @param scrolling 用户**正在快速滚动**：此刻他要的是"看得见"而不是"看得清"，
     * 先给一张粗图能消掉整屏黑。
     * @param alreadyFull 该页全清**已在内存缓存**里：直接用就行，再做一遍预览纯属浪费。
     */
    fun shouldPreview(scrolling: Boolean, alreadyFull: Boolean): Boolean =
        scrolling && !alreadyFull
}

