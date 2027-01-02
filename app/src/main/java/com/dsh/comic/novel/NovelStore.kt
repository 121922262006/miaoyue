package com.dsh.comic.novel

import android.content.Context
import com.dsh.comic.AtomicWrite
import com.dsh.comic.AutoPageTurn
import com.dsh.comic.Hex
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 小说数据层（N1 / v0.13.461）。
 *
 * 存储布局（全部在应用私有目录 `files/novels/`，与漫画 `files/` 根目录、`covers/` 完全隔离）：
 * ```
 *   index.json              索引（version=1，原子写）
 *   books/<id>.<ext>        导入即复制的私有副本
 *   covers/<id>.png         封面（EPUB 等原图或 Canvas 文字封面）
 *   meta/<id>.toc.json      章节目录与懒加载引用
 *   cache/<id>/<idx>.txt    非 TXT 格式解析出的章节正文缓存
 * ```
 * 索引损坏 / 版本不符时 [list] 返回空列表且**不删文件**；任何写索引都走 [AtomicWrite]。
 */
object NovelStore {

    const val INDEX_VERSION = 1
    const val NOVEL_PREFS = "comic_reader"
    private const val DIR_NAME = "novels"

    private const val K_PROGRESS = "novel_progress_"
    private const val K_BOOKMARKS = "novel_bookmarks_"
    private const val K_ANNOTATIONS = "novel_annotations_"
    private const val K_OPENED = "novel_opened_at_"

    /** 目录级缓存：小说列表小且变动少，但章节绑定会反复读目录（按 id 缓存，删除/导入时失效）。 */
    private val tocCache = ConcurrentHashMap<String, List<ChapterToc>>()

    /**
     * 按书 ID 的缓存回填锁（N3 / v0.13.463）。
     *
     * 为什么需要：阅读页改异步读章后，滚动模式一次布局会同时请求多章，缓存缺失时
     * 多个线程会各自 `repopulateCache` 整本重解析 —— 重复解析整本 EPUB/MOBI（慢、耗内存），
     * 还会往同一批 `cache/<id>/<idx>.txt` 互相写。加锁 + 等锁后复查，保证一本书只回填一次。
     */
    private val cacheLocks = ConcurrentHashMap<String, Any>()

    /**
     * 索引读-改-写互斥锁（R7 / v0.13.472）。
     *
     * 为什么需要：`upsert` / `update` / `remove` / 备份恢复合并都是 `list(ctx) → 改列表 → saveIndex`，
     * 没有互斥时两个线程交错会后写覆盖先写，中间条目从索引消失（私有副本还在但书架看不到）。
     * JVM `synchronized` 可重入，`saveIndex` 内层再取同一把锁不会自锁。
     */
    private val indexLock = Any()

    fun dir(ctx: Context): File = File(ctx.filesDir, DIR_NAME)
    fun booksDir(ctx: Context): File = File(dir(ctx), "books")
    fun coversDir(ctx: Context): File = File(dir(ctx), "covers")
    fun metaDir(ctx: Context): File = File(dir(ctx), "meta")
    fun cacheDir(ctx: Context): File = File(dir(ctx), "cache")
    fun indexFile(ctx: Context): File = File(dir(ctx), "index.json")

    fun localFile(ctx: Context, novel: Novel): File = File(booksDir(ctx), novel.localFile)
    fun coverFile(ctx: Context, id: String): File = File(coversDir(ctx), "$id.png")
    fun metaFile(ctx: Context, id: String): File = File(metaDir(ctx), "$id.toc.json")
    fun chapterCacheFile(ctx: Context, id: String, index: Int): File =
        File(cacheDir(ctx), id).let { File(it, "$index.txt") }

    /** 小说 ID：来源 URI 加命名空间后 md5，与漫画 `ComicCache.idOf` 防撞。 */
    fun idOf(originKey: String): String = Hex.md5("novel:$originKey")

    // ------------------------------------------------------------------
    // 索引
    // ------------------------------------------------------------------

    fun list(ctx: Context): List<Novel> {
        val f = indexFile(ctx)
        if (!f.exists()) return emptyList()
        val text = runCatching { f.readText() }.getOrNull() ?: return emptyList()
        return decodeIndex(text)
    }

    /** 原子写索引（先写 tmp 再替换）。返回是否成功。 */
    fun saveIndex(ctx: Context, novels: List<Novel>): Boolean = synchronized(indexLock) {
        AtomicWrite.write(indexFile(ctx), encodeIndex(novels))
    }

    /** 新增或覆盖一条索引（按 id 替换），其它条目保留。与其它索引写操作互斥。 */
    fun upsert(ctx: Context, novel: Novel): Boolean = synchronized(indexLock) {
        val all = list(ctx).filter { it.id != novel.id } + novel
        saveIndex(ctx, all)
    }

    /** 只改索引里的某条（标题/打开时间等），找不到返回 false。 */
    fun update(ctx: Context, id: String, transform: (Novel) -> Novel): Boolean = synchronized(indexLock) {
        val all = list(ctx)
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        val next = all.toMutableList()
        next[idx] = transform(next[idx])
        saveIndex(ctx, next)
    }

    /**
     * 合并一批索引条目（备份恢复等）：本机已有条目保留，同 id 以 [incoming] 覆盖，
     * 整个「读-合并-写」在同一把锁内完成，不会与并发导入/删除互相覆盖。
     */
    fun merge(ctx: Context, incoming: List<Novel>): Boolean = synchronized(indexLock) {
        val merged = LinkedHashMap<String, Novel>()
        list(ctx).forEach { merged[it.id] = it }
        incoming.forEach { merged[it.id] = it }
        saveIndex(ctx, merged.values.toList())
    }

    internal fun encodeIndex(novels: List<Novel>): String {
        val arr = JSONArray()
        for (n in novels) {
            arr.put(
                JSONObject().apply {
                    put("id", n.id)
                    put("title", n.title)
                    put("author", n.author)
                    put("format", n.format.name)
                    put("localFile", n.localFile)
                    put("sizeBytes", n.sizeBytes)
                    put("chapterCount", n.chapterCount)
                    put("totalChars", n.totalChars)
                    if (n.encoding != null) put("encoding", n.encoding)
                    put("addedAt", n.addedAt)
                    put("originUri", n.originUri)
                    put("hasCover", n.hasCover)
                    if (n.series.isNotEmpty()) put("series", n.series)
                    if (n.seriesIndex > 0.0) put("seriesIndex", n.seriesIndex)
                }
            )
        }
        return JSONObject().apply {
            put("version", INDEX_VERSION)
            put("novels", arr)
        }.toString()
    }

    internal fun decodeIndex(text: String): List<Novel> {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        if (root.optInt("version", 0) != INDEX_VERSION) return emptyList()
        val arr = root.optJSONArray("novels") ?: return emptyList()
        val out = ArrayList<Novel>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val local = o.optString("localFile")
            if (id.isEmpty() || local.isEmpty() || local.contains('/') || local.contains('\\')) continue
            val fmt = runCatching { NovelFormat.valueOf(o.optString("format")) }.getOrNull() ?: continue
            out.add(
                Novel(
                    id = id,
                    title = o.optString("title"),
                    author = o.optString("author"),
                    format = fmt,
                    localFile = local,
                    sizeBytes = o.optLong("sizeBytes"),
                    chapterCount = o.optInt("chapterCount"),
                    totalChars = o.optInt("totalChars"),
                    encoding = o.optString("encoding").takeIf { it.isNotEmpty() },
                    addedAt = o.optLong("addedAt"),
                    originUri = o.optString("originUri"),
                    hasCover = o.optBoolean("hasCover", false),
                    series = NovelSeries.cleanName(o.optString("series")),
                    seriesIndex = NovelSeries.cleanIndex(o.opt("seriesIndex")?.toString()),
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------------
    // 目录（meta/<id>.toc.json）
    // ------------------------------------------------------------------

    fun saveToc(ctx: Context, id: String, chapters: List<ChapterToc>): Boolean {
        val ok = AtomicWrite.write(metaFile(ctx, id), encodeToc(chapters))
        if (ok) tocCache[id] = chapters else tocCache.remove(id)
        return ok
    }

    fun loadToc(ctx: Context, id: String): List<ChapterToc> {
        tocCache[id]?.let { return it }
        val f = metaFile(ctx, id)
        if (!f.exists()) return emptyList()
        val text = runCatching { f.readText() }.getOrNull() ?: return emptyList()
        val list = decodeToc(text)
        if (list.isNotEmpty()) tocCache[id] = list
        return list
    }

    internal fun encodeToc(chapters: List<ChapterToc>): String {
        val arr = JSONArray()
        for (c in chapters) {
            val ref = JSONObject()
            when (val r = c.ref) {
                is ChapterRef.TextOffset -> { ref.put("t", "text"); ref.put("start", r.start); ref.put("end", r.end) }
                is ChapterRef.ZipEntry -> { ref.put("t", "zip"); ref.put("entry", r.entry) }
                is ChapterRef.RecordRange -> { ref.put("t", "rec"); ref.put("start", r.recordStart); ref.put("end", r.recordEnd) }
                is ChapterRef.InlineRange -> { ref.put("t", "inline"); ref.put("start", r.start); ref.put("end", r.end) }
            }
            arr.put(
                JSONObject().apply {
                    put("i", c.index)
                    put("title", c.title)
                    put("chars", c.charCount)
                    put("ref", ref)
                }
            )
        }
        return JSONObject().apply {
            put("version", INDEX_VERSION)
            put("chapters", arr)
        }.toString()
    }

    internal fun decodeToc(text: String): List<ChapterToc> {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        if (root.optInt("version", 0) != INDEX_VERSION) return emptyList()
        val arr = root.optJSONArray("chapters") ?: return emptyList()
        val out = ArrayList<ChapterToc>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val refObj = o.optJSONObject("ref") ?: continue
            val ref: ChapterRef = (when (refObj.optString("t")) {
                "text" -> ChapterRef.TextOffset(refObj.optLong("start"), refObj.optLong("end"))
                "zip" -> ChapterRef.ZipEntry(refObj.optString("entry"))
                "rec" -> ChapterRef.RecordRange(refObj.optInt("start"), refObj.optInt("end"))
                "inline" -> ChapterRef.InlineRange(refObj.optInt("start"), refObj.optInt("end"))
                else -> null
            }) ?: continue
            out.add(ChapterToc(i, o.optString("title"), o.optInt("chars"), ref))
        }
        return out
    }

    // ------------------------------------------------------------------
    // 章节正文（懒加载）
    // ------------------------------------------------------------------

    /**
     * 读某章正文：
     * - 非 TXT：优先读 `cache/<id>/<idx>.txt`；缓存被清时重解析一次重新落盘再读；
     * - TXT：按 `TextOffset` 直接 seek 读该段（不落缓存，1 MB 截断由解析器处理）。
     *
     * 返回空串可能是「本章确实没有文本」也可能是「读取失败」—— 阅读页要区分两者时用
     * [readChapterOrNull]。本方法保留为兼容入口（`?: ""`）。
     */
    fun readChapter(ctx: Context, novel: Novel, chapterIndex: Int): String =
        readChapterOrNull(ctx, novel, chapterIndex) ?: ""

    /**
     * 读某章正文，区分失败与空章（N3 / v0.13.463）：
     * - `null` = 读取失败（副本文件缺失 / IO 异常 / 缓存回填失败）→ 阅读页显示「读取失败，可重试」；
     * - 空串 = 本章确实没有文本 → 阅读页显示「本章没有可读文本」。
     */
    fun readChapterOrNull(ctx: Context, novel: Novel, chapterIndex: Int): String? {
        if (chapterIndex < 0) return null
        if (novel.format == NovelFormat.TXT) {
            val toc = loadToc(ctx, novel.id).getOrNull(chapterIndex) ?: return null
            val ref = toc.ref as? ChapterRef.TextOffset ?: return null
            val file = localFile(ctx, novel)
            if (!file.exists()) return null
            return runCatching {
                TxtNovelParser.readChapter(file, novel.encoding, ref.start, ref.end)
            }.getOrNull()
        }
        val cache = chapterCacheFile(ctx, novel.id, chapterIndex)
        if (cache.exists()) return runCatching { cache.readText() }.getOrNull()
        // 缓存被清（清理缓存/重装升级/恢复备份）：重解析一次回填，再读目标章
        if (!ensureCache(ctx, novel, chapterIndex)) return null
        return runCatching { cache.readText() }.getOrNull()
    }

    /** 确保 `cache/<id>/<idx>.txt` 存在：按书加锁 + 等锁后复查，避免多线程重复整本回填。 */
    private fun ensureCache(ctx: Context, novel: Novel, chapterIndex: Int): Boolean {
        val target = chapterCacheFile(ctx, novel.id, chapterIndex)
        if (target.exists()) return true
        val lock = cacheLocks.computeIfAbsent(novel.id) { Any() }
        synchronized(lock) {
            if (target.exists()) return true
            return repopulateCache(ctx, novel, chapterIndex)
        }
    }

    /**
     * 重解析整本并回填章节缓存（调用方已持 [cacheLocks] 锁）。
     * 返回目标章缓存是否真的落盘 —— 只信 `parse` 不抛异常是不够的：
     * 写失败（磁盘满 / 缓存目录被同名文件占住）会被 sink 静默吞掉。
     */
    private fun repopulateCache(ctx: Context, novel: Novel, chapterIndex: Int): Boolean {
        val file = localFile(ctx, novel)
        if (!file.exists()) return false
        val parser = NovelParsers.byFormat(novel.format) ?: return false
        val dir = File(cacheDir(ctx), novel.id)
        if (!dir.exists() && !dir.mkdirs()) return false
        val sink = object : ChapterSink {
            override fun write(index: Int, text: String) {
                runCatching { AtomicWrite.write(File(dir, "$index.txt"), text) }
            }

            override fun image(index: Int, ordinal: Int, bytes: ByteArray) {
                NovelImages.save(dir, index, ordinal, bytes)
            }
        }
        val parsed = runCatching { parser.parse(file, sink) }.isSuccess
        if (!parsed) return false
        return chapterCacheFile(ctx, novel.id, chapterIndex).exists()
    }

    /**
     * 目录丢失 / 损坏时自愈重建（R7 / v0.13.472）：用私有副本重新解析整本，写出 `meta/<id>.toc.json`。
     *
     * - 调用方应在 IO 线程调用（整本解析）；与 [repopulateCache] 共用同一把按书锁，避免并发整本解析；
     * - 目录本来就有（内存或磁盘可读）直接返回，不重复解析；
     * - 非 TXT 顺带把章节缓存一起回填（同一次解析），避免重建完目录再为读章解析一遍；
     * - 私有副本缺失 / 解析失败 / 空书返回空列表，**不覆盖**已有文件，由调用方提示重新导入。
     */
    fun rebuildToc(ctx: Context, novel: Novel): List<ChapterToc> {
        val lock = cacheLocks.computeIfAbsent(novel.id) { Any() }
        synchronized(lock) {
            val cached = loadToc(ctx, novel.id)
            if (cached.isNotEmpty()) return cached
            val file = localFile(ctx, novel)
            if (!file.exists()) return emptyList()
            val parser = NovelParsers.byFormat(novel.format) ?: return emptyList()
            val sink: ChapterSink = if (novel.format == NovelFormat.TXT) {
                object : ChapterSink {
                    override fun write(index: Int, text: String) = Unit
                }
            } else {
                val dir = File(cacheDir(ctx), novel.id)
                if (!dir.exists() && !dir.mkdirs()) return emptyList()
                object : ChapterSink {
                    override fun write(index: Int, text: String) {
                        runCatching { AtomicWrite.write(File(dir, "$index.txt"), text) }
                    }

                    override fun image(index: Int, ordinal: Int, bytes: ByteArray) {
                        NovelImages.save(dir, index, ordinal, bytes)
                    }
                }
            }
            val chapters = runCatching { parser.parse(file, sink).chapters }.getOrNull() ?: return emptyList()
            if (chapters.isEmpty()) return emptyList()
            // 写盘失败也让本次阅读继续（内存里已有目录）；下次进入会再尝试重建
            saveToc(ctx, novel.id, chapters)
            return chapters
        }
    }

    /** 删一本书：私有副本、封面、目录、缓存与全部 `novel_*` 键（不碰漫画目录）。 */
    fun remove(ctx: Context, novel: Novel) {
        synchronized(indexLock) {
            val ctx2 = ctx
            runCatching { localFile(ctx2, novel).delete() }
            runCatching { coverFile(ctx2, novel.id).delete() }
            runCatching { metaFile(ctx2, novel.id).delete() }
            runCatching { File(cacheDir(ctx2), novel.id).deleteRecursively() }
            tocCache.remove(novel.id)
            cacheLocks.remove(novel.id)
            // 内存里的封面位图按 id 摘掉：否则同 URI 重导（id 相同）后短窗口内可能错显旧封面
            NovelCoverLoader.remove(novel.id)
            val sp = ctx2.getSharedPreferences(NOVEL_PREFS, Context.MODE_PRIVATE)
            sp.edit()
                .remove(K_PROGRESS + novel.id)
                .remove(K_BOOKMARKS + novel.id)
                .remove(K_ANNOTATIONS + novel.id)
                .remove(K_OPENED + novel.id)
                .apply()
            saveIndex(ctx2, list(ctx2).filter { it.id != novel.id })
        }
    }

    // ------------------------------------------------------------------
    // 进度 / 书签 / 最近打开
    // ------------------------------------------------------------------

    data class NovelProgress(val ch: Int, val off: Int, val updatedAt: Long, val percent: Int)

    data class NovelBookmark(
        val ch: Int,
        val off: Int,
        val chapterTitle: String,
        val excerpt: String,
        val createdAt: Long,
    )

    /**
     * 书内标注（R57 / D-04）：UTF-16 字符区间 `[start, end)` + 原文快照 [quote]（重排 / 改文后回搜用）
     * + 样式（见 [NovelAnnotations.STYLE_*]）+ 批注文字。与书签分键：`novel_annotations_<书 id>`。
     */
    data class NovelAnnotation(
        val id: String,
        val ch: Int,
        val start: Int,
        val end: Int,
        val quote: String,
        val style: Int = NovelAnnotations.STYLE_HIGHLIGHT,
        val note: String = "",
        val createdAt: Long = 0L,
    )

    private fun sp(ctx: Context) = ctx.getSharedPreferences(NOVEL_PREFS, Context.MODE_PRIVATE)

    fun progress(ctx: Context, id: String): NovelProgress? {
        val raw = sp(ctx).getString(K_PROGRESS + id, null) ?: return null
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return NovelProgress(
            ch = o.optInt("ch", 0).coerceAtLeast(0),
            off = o.optInt("off", 0).coerceAtLeast(0),
            updatedAt = o.optLong("updatedAt", 0L),
            percent = o.optInt("percent", 0).coerceIn(0, 100),
        )
    }

    fun saveProgress(ctx: Context, id: String, ch: Int, off: Int, percent: Int) {
        val o = JSONObject().apply {
            put("ch", ch)
            put("off", off)
            put("updatedAt", System.currentTimeMillis())
            put("percent", percent.coerceIn(0, 100))
        }
        sp(ctx).edit().putString(K_PROGRESS + id, o.toString()).apply()
    }

    fun bookmarks(ctx: Context, id: String): List<NovelBookmark> {
        val raw = sp(ctx).getString(K_BOOKMARKS + id, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<NovelBookmark>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                NovelBookmark(
                    ch = o.optInt("ch", 0),
                    off = o.optInt("off", 0),
                    chapterTitle = o.optString("chapterTitle"),
                    excerpt = o.optString("excerpt"),
                    createdAt = o.optLong("createdAt"),
                )
            )
        }
        return out
    }

    fun saveBookmarks(ctx: Context, id: String, list: List<NovelBookmark>) {
        val arr = JSONArray()
        for (b in list) {
            arr.put(
                JSONObject().apply {
                    put("ch", b.ch)
                    put("off", b.off)
                    put("chapterTitle", b.chapterTitle)
                    put("excerpt", b.excerpt)
                    put("createdAt", b.createdAt)
                }
            )
        }
        sp(ctx).edit().putString(K_BOOKMARKS + id, arr.toString()).apply()
    }

    /** 书内标注（R57 / D-04）：与书签分键 `novel_annotations_<书 id>`，坏数据逐条跳过不炸。 */
    fun annotations(ctx: Context, id: String): List<NovelAnnotation> {
        val raw = sp(ctx).getString(K_ANNOTATIONS + id, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<NovelAnnotation>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val aid = o.optString("id")
            val quote = o.optString("quote")
            if (aid.isEmpty() || quote.isEmpty()) continue
            val s = o.optInt("start", -1)
            val e = o.optInt("end", -1)
            if (s < 0 || e <= s) continue
            out.add(
                NovelAnnotation(
                    id = aid,
                    ch = o.optInt("ch", 0).coerceAtLeast(0),
                    start = s,
                    end = e,
                    quote = quote,
                    style = o.optInt("style", NovelAnnotations.STYLE_HIGHLIGHT)
                        .coerceIn(NovelAnnotations.STYLE_HIGHLIGHT, NovelAnnotations.STYLE_SOFT),
                    note = o.optString("note"),
                    createdAt = o.optLong("createdAt", 0L),
                )
            )
        }
        return out
    }

    fun saveAnnotations(ctx: Context, id: String, list: List<NovelAnnotation>) {
        val arr = JSONArray()
        for (a in list) {
            arr.put(
                JSONObject().apply {
                    put("id", a.id)
                    put("ch", a.ch)
                    put("start", a.start)
                    put("end", a.end)
                    put("quote", a.quote)
                    put("style", a.style)
                    put("note", a.note)
                    put("createdAt", a.createdAt)
                }
            )
        }
        sp(ctx).edit().putString(K_ANNOTATIONS + id, arr.toString()).apply()
    }

    fun openedAt(ctx: Context, id: String): Long = sp(ctx).getLong(K_OPENED + id, 0L)

    fun markOpened(ctx: Context, id: String, at: Long = System.currentTimeMillis()) {
        sp(ctx).edit().putLong(K_OPENED + id, at).apply()
    }

    /** 全书进度百分比：按「已读字符 / 全书字数」口径。 */
    fun percentOf(toc: List<ChapterToc>, chapter: Int, offsetInChapter: Int): Int {
        var done = 0
        var total = 0
        for ((i, c) in toc.withIndex()) {
            total += c.charCount
            if (i < chapter) done += c.charCount
            else if (i == chapter) done += offsetInChapter.coerceIn(0, c.charCount)
        }
        return NovelText.percentOf(done, total)
    }

    /** 清空小说内存里的目录缓存（测试/恢复备份后调用）。 */
    fun clearMemory() {
        tocCache.clear()
    }
}

/** 小说阅读设置（独立 `novel_reader_*` 键，落同一个 `comic_reader` SP 随备份走）。 */
object NovelReaderPrefs {

    const val K_FONT = "novel_reader_font_size"
    const val K_LINE_GAP = "novel_reader_line_gap"
    const val K_PARA_GAP = "novel_reader_para_gap"
    const val K_MARGIN = "novel_reader_margin"
    const val K_BG = "novel_reader_bg"
    const val K_MODE = "novel_reader_mode"
    const val K_VOLKEY = "novel_reader_volkey"
    const val K_SHELF_SORT = "novel_shelf_sort"
    const val K_SHELF_FILTER = "novel_shelf_filter"

    const val FONT_MIN = 14
    const val FONT_MAX = 30
    const val DEFAULT_FONT = 18
    const val LINE_GAP_MIN = 100
    const val LINE_GAP_MAX = 200
    const val DEFAULT_LINE_GAP = 130
    const val DEFAULT_PARA_GAP = 10
    const val DEFAULT_MARGIN = 20

    /** 背景：0 跟随日夜 / 1 纸张 1 / 2 纸张 2 / 3 夜间 / 4 自定义（R55） */
    const val BG_FOLLOW = 0
    const val BG_PAPER1 = 1
    const val BG_PAPER2 = 2
    const val BG_NIGHT = 3

    /** 翻页方式：0 上下滚动 / 1 左右翻页 */
    const val MODE_SCROLL = 0
    const val MODE_PAGE = 1

    /** 书架排序：0 按加入时间（新→旧）/ 1 按书名 / 2 按最近阅读 / 3 按进度 */
    const val SORT_ADDED = 0
    const val SORT_TITLE = 1
    const val SORT_RECENT = 2
    const val SORT_PROGRESS = 3

    private fun sp(c: Context) = c.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE)

    fun fontSp(c: Context): Int = sp(c).getInt(K_FONT, DEFAULT_FONT).coerceIn(FONT_MIN, FONT_MAX)
    fun setFontSp(c: Context, v: Int) = sp(c).edit().putInt(K_FONT, v.coerceIn(FONT_MIN, FONT_MAX)).apply()

    fun lineGapPercent(c: Context): Int =
        sp(c).getInt(K_LINE_GAP, DEFAULT_LINE_GAP).coerceIn(LINE_GAP_MIN, LINE_GAP_MAX)

    fun setLineGapPercent(c: Context, v: Int) =
        sp(c).edit().putInt(K_LINE_GAP, v.coerceIn(LINE_GAP_MIN, LINE_GAP_MAX)).apply()

    fun paraGapDp(c: Context): Int = sp(c).getInt(K_PARA_GAP, DEFAULT_PARA_GAP).coerceIn(0, 32)
    fun setParaGapDp(c: Context, v: Int) = sp(c).edit().putInt(K_PARA_GAP, v.coerceIn(0, 32)).apply()

    fun marginDp(c: Context): Int = sp(c).getInt(K_MARGIN, DEFAULT_MARGIN).coerceIn(8, 40)
    fun setMarginDp(c: Context, v: Int) = sp(c).edit().putInt(K_MARGIN, v.coerceIn(8, 40)).apply()

    fun bgMode(c: Context): Int = sp(c).getInt(K_BG, BG_FOLLOW).coerceIn(BG_FOLLOW, BG_CUSTOM)
    fun setBgMode(c: Context, v: Int) = sp(c).edit().putInt(K_BG, v.coerceIn(BG_FOLLOW, BG_CUSTOM)).apply()

    fun pageMode(c: Context): Int = sp(c).getInt(K_MODE, MODE_SCROLL).coerceIn(0, 1)
    fun setPageMode(c: Context, v: Int) = sp(c).edit().putInt(K_MODE, v.coerceIn(0, 1)).apply()

    fun volKey(c: Context): Boolean = sp(c).getBoolean(K_VOLKEY, true)
    fun setVolKey(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_VOLKEY, v).apply()

    /**
     * R113：左右翻页模式定时自动翻页间隔档位（0=关闭，1~4 = 3/5/8/12 秒；默认关）。
     * 档位口径直接复用漫画 [AutoPageTurn]（键独立 `novel_reader_auto_turn_level`，与漫画互不影响）；
     * 非法 / 越界存储值一律当关闭，不在设置页之外悄悄开自动翻页。
     */
    const val K_AUTO_TURN = "novel_reader_auto_turn_level"

    fun autoTurnLevel(c: Context): Int =
        sp(c).getInt(K_AUTO_TURN, 0).let { if (AutoPageTurn.isValidLevel(it)) it else 0 }

    fun setAutoTurnLevel(c: Context, v: Int) =
        sp(c).edit().putInt(K_AUTO_TURN, if (AutoPageTurn.isValidLevel(v)) v else 0).apply()

    fun shelfSort(c: Context): Int = sp(c).getInt(K_SHELF_SORT, SORT_ADDED).coerceIn(0, 3)
    fun setShelfSort(c: Context, v: Int) = sp(c).edit().putInt(K_SHELF_SORT, v.coerceIn(0, 3)).apply()

    /** 书架阅读状态筛选（默认 0 全部，与 [NovelShelfFilter] 档位一致）。 */
    fun shelfFilter(c: Context): Int =
        NovelShelfFilter.coerceFilter(sp(c).getInt(K_SHELF_FILTER, NovelShelfFilter.FILTER_ALL))

    fun setShelfFilter(c: Context, v: Int) =
        sp(c).edit().putInt(K_SHELF_FILTER, NovelShelfFilter.coerceFilter(v)).apply()

    // ---- R55 / D-02 排版增强（字体族 / 字重 / 内容宽度 / 隐藏空行 / 分栏 / 常亮 / 自定义配色） ----

    const val K_FONT_FAMILY = "novel_reader_font_family"
    const val K_FONT_WEIGHT = "novel_reader_font_weight"
    const val K_CONTENT_WIDTH = "novel_reader_content_width"
    const val K_HIDE_BLANK = "novel_reader_hide_blank"
    const val K_COLUMNS = "novel_reader_columns"
    const val K_KEEP_ON = "novel_reader_keep_screen_on"
    const val K_THEME_CUSTOM = "novel_reader_theme_custom"

    /** 背景「自定义」档（与 [NovelReaderStyle.BG_CUSTOM] 同值） */
    const val BG_CUSTOM = 4

    const val FAMILY_SYSTEM = 0
    const val FAMILY_SERIF = 1
    const val FAMILY_SANS = 2
    const val FAMILY_COUNT = 3

    const val WEIGHT_NORMAL = 0
    const val WEIGHT_BOLD = 1

    /** 内容宽度：0 = 自动（跟随边距）；否则钳到 [280, 720] dp */
    const val WIDTH_AUTO = 0
    const val WIDTH_MIN = 280
    const val WIDTH_MAX = 720

    const val COL_AUTO = 0
    const val COL_SINGLE = 1
    const val COL_DOUBLE = 2

    fun normalizeFamily(v: Int): Int = v.coerceIn(FAMILY_SYSTEM, FAMILY_SANS)
    fun normalizeWeight(v: Int): Int = if (v == WEIGHT_BOLD) WEIGHT_BOLD else WEIGHT_NORMAL
    fun normalizeWidth(v: Int): Int = if (v <= 0) WIDTH_AUTO else v.coerceIn(WIDTH_MIN, WIDTH_MAX)
    fun normalizeColumns(v: Int): Int = v.coerceIn(COL_AUTO, COL_DOUBLE)

    fun fontFamily(c: Context): Int = normalizeFamily(sp(c).getInt(K_FONT_FAMILY, FAMILY_SERIF))
    fun setFontFamily(c: Context, v: Int) =
        sp(c).edit().putInt(K_FONT_FAMILY, normalizeFamily(v)).apply()

    fun fontWeight(c: Context): Int = normalizeWeight(sp(c).getInt(K_FONT_WEIGHT, WEIGHT_NORMAL))
    fun setFontWeight(c: Context, v: Int) =
        sp(c).edit().putInt(K_FONT_WEIGHT, normalizeWeight(v)).apply()

    fun contentWidthDp(c: Context): Int = normalizeWidth(sp(c).getInt(K_CONTENT_WIDTH, WIDTH_AUTO))
    fun setContentWidthDp(c: Context, v: Int) =
        sp(c).edit().putInt(K_CONTENT_WIDTH, normalizeWidth(v)).apply()

    fun hideBlank(c: Context): Boolean = sp(c).getBoolean(K_HIDE_BLANK, false)
    fun setHideBlank(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_HIDE_BLANK, v).apply()

    /** R85 / D-12：繁体正文转简体显示（只影响显示层，默认关；不改原文缓存 / 搜索 / 进度下标）。 */
    const val K_ZH_CONVERT = "novel_reader_zh_convert"
    fun zhConvert(c: Context): Boolean = sp(c).getBoolean(K_ZH_CONVERT, false)
    fun setZhConvert(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_ZH_CONVERT, v).apply()

    fun columns(c: Context): Int = normalizeColumns(sp(c).getInt(K_COLUMNS, COL_AUTO))
    fun setColumns(c: Context, v: Int) =
        sp(c).edit().putInt(K_COLUMNS, normalizeColumns(v)).apply()

    fun keepScreenOn(c: Context): Boolean = sp(c).getBoolean(K_KEEP_ON, false)
    fun setKeepScreenOn(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_KEEP_ON, v).apply()

    /** 自定义配色（规范化的 "bg,text,link" 十进制串；非法 / 未设置为空串）。 */
    fun themeCustom(c: Context): String =
        NovelReaderStyle.normalizeTheme(sp(c).getString(K_THEME_CUSTOM, "") ?: "")

    fun setThemeCustom(c: Context, v: String) =
        sp(c).edit().putString(K_THEME_CUSTOM, NovelReaderStyle.normalizeTheme(v)).apply()

    // ---- R58 / D-05 朗读（语速 / 自动续读 / 睡眠定时） ----

    const val K_TTS_SPEED = "novel_tts_speed"
    const val K_TTS_AUTO_CONTINUE = "novel_tts_auto_continue"
    const val K_TTS_SLEEP = "novel_tts_sleep"

    fun ttsSpeed(c: Context): Int =
        NovelTts.normalizeSpeed(sp(c).getInt(K_TTS_SPEED, NovelTts.SPEED_DEFAULT))

    fun setTtsSpeed(c: Context, v: Int) =
        sp(c).edit().putInt(K_TTS_SPEED, NovelTts.normalizeSpeed(v)).apply()

    fun ttsAutoContinue(c: Context): Boolean = sp(c).getBoolean(K_TTS_AUTO_CONTINUE, true)

    fun setTtsAutoContinue(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_TTS_AUTO_CONTINUE, v).apply()

    fun ttsSleep(c: Context): Int =
        NovelTts.normalizeSleep(sp(c).getInt(K_TTS_SLEEP, NovelTts.SLEEP_OFF))

    fun setTtsSleep(c: Context, v: Int) =
        sp(c).edit().putInt(K_TTS_SLEEP, NovelTts.normalizeSleep(v)).apply()

    // ---- R62 / D-06 对白样式（引号配对高亮 + 引号集） ----

    const val K_DIALOGUE_STYLE = "novel_dialogue_style"
    const val K_DIALOGUE_QUOTES = "novel_dialogue_quotes"

    fun dialogueStyle(c: Context): Boolean = sp(c).getBoolean(K_DIALOGUE_STYLE, true)
    fun setDialogueStyle(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_DIALOGUE_STYLE, v).apply()

    /** 引号集（两两一组，默认「」『』“”）；非法/空回退默认。 */
    fun dialogueQuotes(c: Context): String {
        val raw = sp(c).getString(K_DIALOGUE_QUOTES, "") ?: ""
        return if (NovelDialogue.pairs(raw).isEmpty()) NovelDialogue.DEFAULT_QUOTES else raw.trim()
    }

    fun setDialogueQuotes(c: Context, v: String) =
        sp(c).edit().putString(K_DIALOGUE_QUOTES, NovelDialogue.pairs(v).let { if (it.isEmpty()) NovelDialogue.DEFAULT_QUOTES else v.trim() }).apply()

    // ---- R73 / D-11 专注模式（上下遮罩压暗，边界比例 0..45% 且两层之和 ≤ 80%） ----

    const val K_FOCUS_ON = "novel_focus_on"
    const val K_FOCUS_TOP = "novel_focus_top"
    const val K_FOCUS_BOTTOM = "novel_focus_bottom"

    fun focusEnabled(c: Context): Boolean = sp(c).getBoolean(K_FOCUS_ON, false)
    fun setFocusEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_FOCUS_ON, v).apply()

    /** 上遮罩比例（%）：与下遮罩成对钳位后返回（单侧 ≤45%，两层之和 ≤80%）。 */
    fun focusTopPercent(c: Context): Int = focusBands(c).first

    /** 下遮罩比例（%）。 */
    fun focusBottomPercent(c: Context): Int = focusBands(c).second

    /** 当前生效的 (上, 下) 遮罩比例 —— 存储值越界 / 之和过大时在这里统一夹回。 */
    fun focusBands(c: Context): Pair<Int, Int> {
        val s = sp(c)
        return NovelFocusMask.clampPair(
            s.getInt(K_FOCUS_TOP, NovelFocusMask.DEFAULT_TOP),
            s.getInt(K_FOCUS_BOTTOM, NovelFocusMask.DEFAULT_BOTTOM),
        )
    }

    /** 写上遮罩比例（会把下遮罩一起钳位进合法区间，两键同一次 commit）。 */
    fun setFocusTopPercent(c: Context, v: Int) {
        val b = focusBands(c).second
        val (t, nb) = NovelFocusMask.clampPair(v, b)
        sp(c).edit().putInt(K_FOCUS_TOP, t).putInt(K_FOCUS_BOTTOM, nb).apply()
    }

    /** 写下遮罩比例（同上，连带钳位上遮罩）。 */
    fun setFocusBottomPercent(c: Context, v: Int) {
        val t = focusBands(c).first
        val (nt, b) = NovelFocusMask.clampPair(t, v)
        sp(c).edit().putInt(K_FOCUS_TOP, nt).putInt(K_FOCUS_BOTTOM, b).apply()
    }

    /** 拖动边界后一次写入最终 (上, 下) 比例（各自钳位后落盘）。 */
    fun setFocusBands(c: Context, top: Int, bottom: Int) {
        val (t, b) = NovelFocusMask.clampPair(top, bottom)
        sp(c).edit().putInt(K_FOCUS_TOP, t).putInt(K_FOCUS_BOTTOM, b).apply()
    }
}
