package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Book
import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.HttpFetcher
import com.dsh.comic.source.Paged
import com.dsh.comic.source.SourceRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 把规则引擎接到喵阅的「本地仓储」上。
 *
 * 设计取舍（与 HANDOFF §「网络来源」一致）：**先落地再看**。
 * 在线章节抓下来的图片按 `filesDir/comics/<id>/` 目录落盘并登记进
 * [ComicCache]，于是它立刻变成一本「已收进喵阅」的本地书：
 * 书架能列、阅读器能翻、**断网也能看**，不用为在线源单独写一套阅读路径。
 */
object SourceEngine {

    /** 单页图片大小上限（防御规则写错指向大文件；正常漫画页远小于此） */
    private const val MAX_PAGE_BYTES = 64 * 1024 * 1024

    /**
     * 引擎运行时：OkHttp 抓取（源自带请求头由引擎合并 UA）+ Rhino 的 JS 钩子。
     *
     * JS 钩子必须在 IO 线程跑（Rhino 是同步解释执行，偶尔还会在 JS 里同步发请求），
     * 所以这里显式 `withContext(Dispatchers.IO)`——引擎侧是 suspend 调用，不阻塞 UI。
     */
    fun runtime(src: ComicSource): SourceRuntime =
        SourceRuntime(src, HttpFetcher(HttpFetcher.defaultClient()), jsHook = { code, env ->
            withContext(Dispatchers.IO) { RhinoJs.eval(code, env) }
        })

    /** 同一章只落一份：以章节 URL 作为去重键。 */
    fun originOf(src: ComicSource, chapterUrl: String): String = "online:${src.id}:$chapterUrl"

    /** 章节落地后的书名（书架显示）。 */
    fun titleOf(bookTitle: String, chapterTitle: String): String =
        if (chapterTitle.isEmpty()) bookTitle else "$bookTitle · $chapterTitle"

    /**
     * 抓一章的图片并落盘 + 登记索引。已缓存过则直接返回既有条目。
     *
     * @throws IllegalStateException 规则失效（一张图都没抓到）
     */
    suspend fun fetchChapter(
        ctx: Context,
        src: ComicSource,
        bookTitle: String,
        chapter: Chapter,
        onProgress: (String) -> Unit = {},
    ): ComicCache.Entry? {
        val origin = originOf(src, chapter.url)
        ComicCache.list(ctx).firstOrNull { it.originUri == origin }?.let { return it }

        val rt = runtime(src)
        val title = titleOf(bookTitle, chapter.title)
        onProgress("正在解析「$title」…")
        val imgs = rt.images(chapter.url)
        if (imgs.isEmpty()) {
            throw IllegalStateException("这一章没抓到图片（源规则可能已失效）")
        }

        // 防盗链：规则里 `@Header:{...}` 优先；没写 Referer 时按 legado 习惯带页面地址
        // （规则里显式写 "none" 的会在 imageRequestHeaders 里被剔除，这里不会补回来）。
        val headers = LinkedHashMap<String, String>()
        headers.putAll(rt.imageRequestHeaders)
        if (!headers.keys.any { it.equals("Referer", ignoreCase = true) }) {
            headers["Referer"] = chapter.url
        }

        val id = ComicCache.remoteId(origin)
        val dir = File(ComicCache.dir(ctx), id).apply { mkdirs() }
        val http = HttpFetcher(HttpFetcher.defaultClient())
        var bytes = 0L
        try {
            imgs.forEachIndexed { i, url ->
                onProgress("正在下载 ${i + 1}/${imgs.size}\n$title")
                val b = http.getBytes(url, headers)
                // 单页大小上限：规则写错（指向视频/整包）时不要把它当图片吃进内存与磁盘。
                // 漫画单页正常几十 KB~几 MB，64MB 已经极其宽裕。
                if (b.size > MAX_PAGE_BYTES) {
                    throw IllegalStateException(
                        "第 ${i + 1} 页异常大（${b.size / 1024 / 1024} MB），疑似源规则指向了非图片地址"
                    )
                }
                File(dir, String.format("%05d.jpg", i)).writeBytes(b)
                bytes += b.size
            }
        } catch (e: Exception) {
            // 半成品不能进书架，否则会读到残缺章节
            runCatching { dir.deleteRecursively() }
            throw e
        }
        return ComicCache.registerDir(ctx, id, title, imgs.size, bytes, origin)
    }

    /** 只探测图片数量（详情页里预估章节大小用；不落盘）。 */
    suspend fun peekChapter(src: ComicSource, chapter: Chapter): Int =
        runCatching { runtime(src).images(chapter.url).size }.getOrDefault(0)

    /** 搜索一本书（单源）。 */
    suspend fun search(src: ComicSource, keyword: String, page: Int = 1): List<Book> =
        runtime(src).search(keyword, page).items

    /** 详情 + 章节。 */
    suspend fun detail(src: ComicSource, book: Book): Pair<Book, List<Chapter>> =
        runtime(src).detail(book.bookUrl)

    // ---------- 发现页（对应皮皮猫「发现」里的分类浏览）----------

    /**
     * 源的发现页入口：`名称 to url` 列表。
     *
     * 规则形态（ppcat/legado 约定，见 `RuleSet.findUrl` / `exploreUrl`）：
     * ```
     * 连载::https://m.example.com/list/1?page={{page}}
     * 完结::https://m.example.com/list/2?page={{page}}
     * ```
     * 单行没有 `::` 时整行当 URL，名字为「发现」。
     */
    fun exploreEntries(src: ComicSource): List<Pair<String, String>> =
        runtime(src).exploreEntries()

    /** 这个源有没有配置发现页（不看网络，只看规则）。 */
    fun hasExplore(src: ComicSource): Boolean =
        (src.rules.findUrl.ifEmpty { src.rules.exploreUrl }).isNotBlank()

    /** 拉发现页的某一页（[nextUrl] 非空时走源规则给的下一页）。 */
    suspend fun explore(
        src: ComicSource,
        entryUrl: String,
        page: Int = 1,
        nextUrl: String? = null,
    ): Paged<Book> = runtime(src).explore(entryUrl, page, nextUrl)

    // ---------- 源体检（三档探针）----------

    /**
     * 体检结果。[total] = 本次考察了几档：
     * - [quick] = true → 1 档（只探搜索）；
     * - 深度 → 3 档（搜索命中 → 详情/目录 → 取图规则能拿到图片地址，并真实取回第一张图）。
     */
    data class Probe(val score: Int, val total: Int, val note: String)

    /**
     * 对一个源做可用性体检。
     *
     * 为什么分档：社区里现有的「书源检测」工具**只判 HTTP 200**，用户实测
     * 「3500 个源只有 20 个能搜到」「同一文件同一网络测出三种结果」——因为
     * 「能连上」和「能搜到、能翻目录、能取到图」是三件不同的事。
     * 这里逐档探测并把失败**定位到具体环节**，这也是 Mihon / legado 生态里没有的东西。
     *
     * 深度探针的最后一档会**真实取回第一张图**（防盗链、需要 Referer/Cookie 的源
     * 只有到这一步才会露馅），因此比快速体检多一次图片下载。
     */
    suspend fun probe(src: ComicSource, keyword: String, quick: Boolean = false): Probe {
        val rt = runtime(src)

        // ① 搜索命中
        val books = try {
            rt.search(keyword).items
        } catch (e: Exception) {
            return Probe(0, if (quick) 1 else 3, "搜索失败：${e.message?.take(60) ?: e.javaClass.simpleName}")
        }
        if (books.isEmpty()) return Probe(0, if (quick) 1 else 3, "搜索无结果（「$keyword」）")
        if (quick) return Probe(1, 1, "搜索可用（${books.size} 条）")

        // ② 详情 / 章节目录
        val (_, chapters) = try {
            rt.detail(books.first().bookUrl)
        } catch (e: Exception) {
            return Probe(1, 3, "详情失败：${e.message?.take(60) ?: e.javaClass.simpleName}")
        }
        if (chapters.isEmpty()) return Probe(1, 3, "目录解析不到章节")

        // ③ 取图规则能拿到地址（顺带验证第一章首页可解析）
        val imgs = try {
            rt.images(chapters.first().url, maxPages = 1)
        } catch (e: Exception) {
            return Probe(2, 3, "取图失败：${e.message?.take(60) ?: e.javaClass.simpleName}")
        }
        if (imgs.isEmpty()) return Probe(2, 3, "取图规则拿不到图片地址")

        // ③b 真实取回第一张图（防盗链/Cookie/Referer 问题只有这一步能发现）
        return try {
            val headers = LinkedHashMap<String, String>()
            headers.putAll(rt.imageRequestHeaders)
            if (!headers.keys.any { it.equals("Referer", ignoreCase = true) }) {
                headers["Referer"] = chapters.first().url
            }
            val bytes = HttpFetcher(HttpFetcher.defaultClient()).getBytes(imgs.first(), headers)
            if (bytes.isEmpty()) Probe(2, 3, "第一张图是空文件") else Probe(3, 3, "搜索/目录/取图均正常")
        } catch (e: Exception) {
            Probe(2, 3, "首图下载失败：${e.message?.take(60) ?: e.javaClass.simpleName}")
        }
    }
}
