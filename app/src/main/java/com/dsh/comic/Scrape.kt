package com.dsh.comic

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 把刮削结果落到书架上（P2-⑲ 的"应用"这一半）。
 *
 * 一次刮削会动四个地方，顺序有讲究：
 * 1. **显示标题**（`ShelfMeta.title`）——文件名太乱，但不改用户文件，只存显示覆盖值；
 * 2. **作者/系列**（`ComicCache.Entry`）——缓存索引里的元数据字段；
 * 3. **ComicInfo.xml**——写进离线副本旁边（或可写的原目录），让 Komga 之类的工具也能读；
 * 4. **封面**——下载源站封面落盘；拿不到就保留原封面（第一页顶替），不算失败。
 *
 * 每一步都 best-effort：刮削是锦上添花，任何一步失败都不该影响阅读。
 */
object Scrape {

    data class Applied(val title: String, val source: String, val gotCover: Boolean)

    /**
     * 直接应用一个候选。
     *
     * ★ 2026-10-11：改成 `suspend`。原来它是普通函数、内部用 `runBlocking` 同步等封面下载，
     * 靠**注释**要求"调用方需在 IO 线程"——一旦谁在主线程直接调，就会静默阻塞 UI。
     * 现在整条链路（缓存写入 + 网络下载 + 落盘）都跑在 `Dispatchers.IO` 上，
     * 由编译器保证不会在主线程执行，不需要调用方记得包 `withContext`。
     *
     * @return 本可以返回 null 表示这本书**没有离线副本**——那种情况下只能改显示标题
     *         （缓存索引与 ComicInfo 都无处可写）。当前实现恒返回非 null，保留语义以备将来。
     */
    suspend fun apply(ctx: Context, comic: Comic, c: Metadata.Candidate): Applied = withContext(Dispatchers.IO) {
        // 1) 显示标题
        val display = c.title.trim()
        if (display.isNotEmpty()) {
            val old = ShelfMeta.get(ctx, comic.key)
            val merged = (old.tags + c.tags).distinct()
            ShelfMeta.put(ctx, comic.key, old.copy(title = display, tags = merged, author = c.author.ifEmpty { old.author }))
        }

        // 2~3) 缓存条目 + ComicInfo
        val e = ComicCache.list(ctx).firstOrNull { it.id == ComicCache.idOf(comic) }
        if (e != null) {
            runCatching { ComicCache.updateMeta(ctx, e.id, author = c.author, series = c.originalTitle) }
            runCatching {
                val info = ComicMeta.buildFor(ctx, e).apply {
                    if (display.isNotEmpty()) title = display
                    if (c.author.isNotEmpty()) writer = c.author
                    if (c.originalTitle.isNotEmpty()) series = c.originalTitle
                    if (c.summary.isNotEmpty()) summary = c.summary
                    if (c.tags.isNotEmpty()) tags = c.tags.joinToString(", ")
                    if (c.year > 0) year = c.year
                    if (pageCount <= 0) pageCount = e.pageCount
                }
                ComicMeta.writeComicInfo(ctx, comic, info)
            }
        }

        // 4) 封面
        val gotCover = runCatching { fetchCover(ctx, comic, c.coverUrl) }.getOrDefault(false)
        Applied(display.ifEmpty { comic.title }, c.source, gotCover)
    }

    /**
     * 下载封面并落进封面缓存。**只能在 [apply] 的 IO 上下文里调用**（[apply] 已保证）。
     *
     * 为什么要先落临时文件：`CoverLoader.putDisk` 接的是 File，而网络拿到的是字节；
     * 走一次临时文件比给它加一个 ByteArray 重载更省事（且它内部就是流拷贝）。
     */
    private suspend fun fetchCover(ctx: Context, comic: Comic, url: String): Boolean {
        if (url.isEmpty()) return false
        val bytes = Scraper.fetchCover(url) ?: return false
        if (bytes.size < 1024) return false          // 太小基本是错误页
        val tmp = File(ctx.cacheDir, "scrape_${System.nanoTime()}.jpg")
        return try {
            tmp.writeBytes(bytes)
            // 刮削拿到的是原图，落到「大横幅」那一档（480）；网格 320 档会各自
            // 采样解码一次后自行落盘，互不污染（见 CoverLoader.fileOf 的说明）。
            val ok = CoverLoader.putDisk(ctx, comic.key, tmp, CoverLoader.BANNER_COVER_SIZE)
            // 磁盘封面换了，内存里的旧封面也要失效，否则书架还显示旧的
            if (ok) CoverLoader.invalidate(comic.key)
            ok
        } finally {
            tmp.delete()
        }
    }
}
