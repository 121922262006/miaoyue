package com.dsh.comic

/**
 * 画质增强（超分）的**资源预算与缓存裁剪策略**（纯逻辑，可 JVM 单测）。R50 / C-04。
 *
 * 负责三件事（都不碰 Android 视图，方便单测钉死）：
 * 1. **输出预算**：增强后的位图必须装得进 [SuperResCache] 的 LRU 预算（堆的 1/12，夹 6~24 MB）。
 *    放大的输出超过预算时直接返回原图 —— 算出来也缓存不住，还要在低内存机上冒 OOM 的险。
 * 2. **缓存裁剪**：退后台只保留当前屏与相邻槽位（`ns#章前缀页号|` 前缀）的热结果，
 *    其余（翻远了的历史页、上一本书的旧命名空间）一次性逐出；进入内存紧张时整表清空。
 * 3. **设置去抖**：改增强档位 / 触发倍率后，等 [SETTLE_MS] 再提交后台增强，
 *    避免返回设置页连改几档时把单线程增强执行器刷满。
 */
object SuperResBudget {

    /** 输出预算下限（字节）：小内存机也别低到连一页普通漫画都增强不了。 */
    const val MIN_BUDGET_BYTES = 6L * 1024 * 1024

    /** 输出预算上限（字节）：与 [SuperResCache] 的 LRU 上限保持一致。 */
    const val MAX_BUDGET_BYTES = 24L * 1024 * 1024

    /** 档位 / 触发倍率调整后的去抖窗口（毫秒）。 */
    const val SETTLE_MS = 150L

    /** 增强结果缓存 / 单张增强输出的预算：堆的 1/12，夹 6~24 MB。 */
    fun budgetBytes(heapMaxBytes: Long): Long {
        if (heapMaxBytes <= 0L) return MIN_BUDGET_BYTES
        return (heapMaxBytes / 12).coerceIn(MIN_BUDGET_BYTES, MAX_BUDGET_BYTES)
    }

    /** 给 `LruCache(maxSize)` 用的 Int 预算。 */
    fun cacheBudgetBytes(heapMaxBytes: Long): Int = budgetBytes(heapMaxBytes).toInt()

    /**
     * 预估一次增强的**输出位图字节数**（ARGB_8888 = 4 字节/像素）。
     *
     * - 档位为关 / 尺寸非法 → 0（不做增强）。
     * - AI 档（GPU）：按 [SuperRes.gpuWantsAnotherRound] 逐轮 2× 模拟到收手；
     *   一轮都跑不了时实际会回落 CPU 增强档，这里同样按 CPU 口径估算（不低估）。
     * - 其余档：按 [SuperRes.upscaleFor] 的放大倍率估算输出尺寸（已含像素上限钳位）。
     *
     * @param srcW / srcH 参与增强的源图（或裁剪后工作图）像素尺寸
     * @param gain 当前显示倍率
     * @param maxPixels [SuperRes.maxPixels] 的输出像素上限
     */
    fun estimateOutputBytes(srcW: Int, srcH: Int, gain: Float, level: Int, maxPixels: Int): Long {
        if (level == SuperRes.LEVEL_OFF) return 0L
        if (srcW <= 0 || srcH <= 0) return 0L
        if (SuperRes.isGpuLevel(level)) {
            val gpu = estimateGpuBytes(srcW, srcH, gain, maxPixels)
            if (gpu > 0L) return gpu
        }
        val k = SuperRes.upscaleFor(srcW, srcH, gain, maxPixels)
        val dw = (srcW * k).toInt().coerceAtLeast(1).toLong()
        val dh = (srcH * k).toInt().coerceAtLeast(1).toLong()
        return dw * dh * 4L
    }

    /** GPU 档模拟逐轮 2× 后的输出字节；一轮都跑不了返回 0（调用方转 CPU 口径估算）。 */
    private fun estimateGpuBytes(srcW: Int, srcH: Int, gain: Float, maxPixels: Int): Long {
        val target = if (gain.isFinite() && gain > 0f) minOf(gain, SuperRes.MAX_UPSCALE) else 1f
        var w = srcW
        var h = srcH
        var scale = 1f
        while (SuperRes.gpuWantsAnotherRound(scale, target, w, h, maxPixels)) {
            w *= 2
            h *= 2
            scale *= 2f
        }
        return if (scale <= 1f) 0L else w.toLong() * h.toLong() * 4L
    }

    /** 预估输出是否在预算内（超出 → 保原图，不做增强）。 */
    fun fitsBudget(estimatedBytes: Long, heapMaxBytes: Long): Boolean =
        estimatedBytes <= budgetBytes(heapMaxBytes)

    /** 距去抖窗口结束还差多少毫秒（已过窗口或从未调整 → 0）。 */
    fun settleRemainingMs(nowMs: Long, readyAtMs: Long): Long =
        (readyAtMs - nowMs).coerceAtLeast(0L)

    /**
     * 给定现有缓存键与要保留的键前缀（`ns#页号|` 或 `ns#章前缀#页号|`），返回应逐出的键。
     * 前缀集合为空 = 全部逐出。
     */
    fun keysToEvict(keys: Collection<String>, keepPrefixes: Collection<String>): List<String> {
        if (keepPrefixes.isEmpty()) return keys.toList()
        return keys.filter { k -> keepPrefixes.none { p -> p.isNotEmpty() && k.startsWith(p) } }
    }
}