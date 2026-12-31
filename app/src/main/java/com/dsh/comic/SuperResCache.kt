package com.dsh.comic

import android.util.LruCache
import java.util.concurrent.atomic.AtomicLong

/**
 * 超分增强结果的 LRU 缓存（B1）。
 *
 * ## 解决什么
 * `09-超分与翻译` 文档 B1：翻回去（或回收后重绑）同一页要**重算**一遍超分，
 * 白烧算力与显存；AI 档（GPU CNN）尤其贵。这里把算好的 `Enhanced` 按
 * 「内容 key + 档位 + 倍率分桶」缓存住，翻回来直接复用。
 *
 * ## 所有权约定（★ 关键，别绕开）
 * - **缓存持有位图**：凡进入本缓存的位图，`ZoomImageView` **不得 recycle**。
 * 用一个对象可能同时被缓存与某个视图引用；视图回收它会让缓存里的那份变成"已回收"。
 * - **逐出不 recycle**：LRU 淘汰时只丢引用，不调 `recycle`。
 * Android 8.0+ 位图的像素在 native 堆，随 Bitmap 被 GC 时释放；
 * 而"淘汰瞬间正好还在被某个视图绘制"是真实发生的（翻页过程中），
 * 回收它就会画出已回收位图/崩溃。宁可让 GC 晚一点收，也不冒 use-after-recycle。
 *
 * ## 键
 * 由 [SuperRes.cacheKey] 构造（纯函数、有单测）：`命名空间#页号|档位|倍率分桶`。
 * 命名空间由 [newNamespace] 生成，保证不同阅读会话（不同书）互不串味。
 */
object SuperResCache {

    private val namespaceSeq = AtomicLong(0)

    /** 一次阅读会话独占的命名空间（`PageAdapter` 构造时取一个）。 */
    fun newNamespace(): String = "n${namespaceSeq.incrementAndGet()}"

    /**
     * 容量：堆的 1/12，夹在 6~24 MB。
     *
     * 与其它缓冲**分摊同一块堆**：页解码缓存（1/6，≤96 MB）+ 低清预览缓存（1/32，≤8 MB）
     * 已经在用，这里再取 1/8 的话，小内存机（192 MB 堆）三项合计会到 ~36%。
     * 增强图是**可重算的**（命中省事，不命中只是慢一点），所以这里取更保守的 1/12。
     */
    private fun budgetBytes(): Int = SuperResBudget.cacheBudgetBytes(Runtime.getRuntime().maxMemory())

    private val cache = object : LruCache<String, SuperResRenderer.Enhanced>(budgetBytes()) {
        override fun sizeOf(key: String, value: SuperResRenderer.Enhanced): Int =
            value.bitmap.byteCount.coerceAtLeast(1)
    }

    /** 取缓存结果；已回收的条目视为未命中并剔除。R53 / C-05：键含锐化强度（5% 分档）。 */
    fun get(
        contentKey: String, level: Int, gain: Float,
        sharpenPct: Int = SuperRes.SHARPEN_PCT_DEFAULT,
    ): SuperResRenderer.Enhanced? {
        val k = SuperRes.cacheKey(contentKey, level, gain, sharpenPct)
        val e = cache.get(k) ?: return null
        if (e.bitmap.isRecycled) {
            cache.remove(k)
            return null
        }
        return e
    }

    /** 放入缓存。已回收的位图不入（应当由调用方丢弃）。R53 / C-05：键含锐化强度。 */
    fun put(
        contentKey: String, level: Int, gain: Float, result: SuperResRenderer.Enhanced,
        sharpenPct: Int = SuperRes.SHARPEN_PCT_DEFAULT,
    ) {
        if (result.bitmap.isRecycled) return
        // R50 / C-04：单张结果超过整块 LRU 预算就不入（进来会把别的热页全挤掉还占不住预算）
        if (result.bitmap.byteCount > cache.maxSize()) return
        cache.put(SuperRes.cacheKey(contentKey, level, gain, sharpenPct), result)
    }

    /**
     * R50 / C-04：只保留 [keepPrefixes] 命中的条目（当前屏与相邻槽位的 `ns#页号|` 前缀），
     * 其余（翻远的历史页、上一本书的旧命名空间）一次性逐出。
     * @return 逐出的条目数（诊断用）
     */
    fun retainPrefixes(keepPrefixes: Collection<String>): Int {
        val snapshot = cache.snapshot()
        val evict = SuperResBudget.keysToEvict(snapshot.keys, keepPrefixes)
        for (k in evict) cache.remove(k)
        return evict.size
    }

    /** 已占用字节（测试/诊断用）。 */
    fun sizeBytes(): Int = cache.size()

    fun clear() = cache.evictAll()
}
