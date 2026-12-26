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

    fun load(ctx: Context, novel: Novel, reqW: Int, reqH: Int): Bitmap? {
        if (!novel.hasCover) return null
        val key = "${novel.id}@${reqW}x${reqH}"
        cache.get(key)?.let { if (!it.isRecycled) return it }
        val f = NovelStore.coverFile(ctx, novel.id)
        if (!f.exists()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        val sample = sampleSize(opts.outWidth, opts.outHeight, maxOf(reqW, reqH))
        val decode = BitmapFactory.Options().apply { inSampleSize = sample }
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
