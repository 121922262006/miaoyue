package com.dsh.comic.novel

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache

/**
 * 小说封面加载器：内存 LRU + 磁盘 `files/novels/covers/<id>.png`。
 *
 * 刻意不复用漫画的 `CoverLoader`：漫画封面目录 `files/covers/` 会被磁盘统计/清理全量枚举，
 * 小说封面必须完全隔离。缓存键带目标尺寸，避免网格/详情不同尺寸互相挤变形。
 */
object NovelCoverLoader {

    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private fun keyOf(id: String, reqW: Int, reqH: Int): String = "${id}@${reqW}x${reqH}"

    /** R12：只查内存缓存、不解码；供列表同步命中走快路径，避免已缓存还排队跑后台线程。 */
    fun cached(id: String, reqW: Int, reqH: Int): Bitmap? {
        val key = keyOf(id, reqW, reqH)
        val bmp = synchronized(cache) { cache.get(key) } ?: return null
        if (bmp.isRecycled) {
            synchronized(cache) { cache.remove(key) }
            return null
        }
        return bmp
    }

    fun load(ctx: Context, novel: Novel, reqW: Int, reqH: Int): Bitmap? {
        if (!novel.hasCover) return null
        cached(novel.id, reqW, reqH)?.let { return it }
        val key = keyOf(novel.id, reqW, reqH)
        val f = NovelStore.coverFile(ctx, novel.id)
        if (!f.exists()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        val sample = sampleSize(opts.outWidth, opts.outHeight, maxOf(reqW, reqH))
        // R12：封面是不透明 PNG，RGB_565 可将 16 MB 内存池实际可容纳的封面数翻倍，渲染肉眼看不出差别。
        val decode = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
            inDither = false
        }
        val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath, decode) }.getOrNull() ?: return null
        synchronized(cache) { cache.put(key, bmp) }
        return bmp
    }

    private fun sampleSize(w: Int, h: Int, req: Int): Int {
        var s = 1
        var lw = maxOf(w, h)
        val target = req.coerceAtLeast(1)
        while (lw / 2 >= target) { lw /= 2; s *= 2 }
        return s
    }

    /** 按书摘掉内存里的全部尺寸档（删除书籍 / 重导前调用，避免同 id 命中旧位图）。 */
    fun remove(id: String) {
        val prefix = "$id@"
        synchronized(cache) {
            for (k in cache.snapshot().keys.toList()) {
                if (k.startsWith(prefix)) cache.remove(k)
            }
        }
    }

    fun clearMemory() {
        synchronized(cache) { cache.evictAll() }
    }
}
