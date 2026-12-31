package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Book
import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.DownloadReceipts
import com.dsh.comic.source.FetchException
import com.dsh.comic.source.HttpFetcher
import com.dsh.comic.source.ImageIntegrity
import com.dsh.comic.source.Paged
import com.dsh.comic.source.RetryPolicy
import com.dsh.comic.source.SourceRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 把规则引擎接到喵阅的「本地仓储」上。
 *
 * 设计取舍（与）：**先落地再看**。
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

    /**
     * R70 / C-13：把「图片加载」偏好（重试次数 / 请求超时秒数）同步进 [RetryPolicy]，
     * 并重建 HTTP 客户端缓存，让新的超时档位在图片档（在线源取图 / 下载）立刻生效。
     *
     * 调用点：`App.onCreate`（进程启动按已存偏好恢复）、阅读设置页改完这两项或「恢复默认阅读设置」后。
     * 默认值（2 次重试 / 15 秒）与调优前逐项一致：15s 连接 / 30s 读取 / 60s 整通 / 最多 3 次尝试。
     */
    fun applyImageTuning(ctx: Context) {
        RetryPolicy.applyImageTuning(Prefs.imageRetries(ctx), Prefs.imageTimeoutSec(ctx))
        HttpFetcher.rebuildClients()
    }

    /** 章节落地后的书名（书架显示）。 */
    fun titleOf(bookTitle: String, chapterTitle: String): String {
        val book = bookTitle.trim()
        val chapter = chapterTitle.trim()
        return when {
            chapter.isEmpty() -> book
            book.isEmpty() -> chapter
            else -> "$book · $chapter"
        }
    }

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
        // R60 / B-03：镜像 failover 后 Referer 要与实际取页的基址对齐；最近可用镜像回写源快照
        val pageRef = rt.rebase(chapter.url)
        runCatching { SourceStore.recordLastMirror(ctx, src.id, src.lastMirror) }

        // 防盗链：规则里 `@Header:{...}` 优先；没写 Referer 时按 规则源习惯带页面地址
        // （规则里显式写 "none" 的会在 imageRequestHeaders 里被剔除，这里不会补回来）。
        // ★ 取图请求必须带上**源自己的**头（UA 等）。之前只用规则里的 @Header:{...} + Referer，
        // 而 OkHttp 默认 UA 是 `okhttp/4.x` —— 站点对图片单独校验 UA 时会 403：
        // 现象是"能搜到、目录也正常，但阅读/下载时图是空的"。快照里 38.8% 的源带自定义 UA/头。
        val headers = ImageHeaders.merge(rt.headers, rt.imageRequestHeaders, pageRef)

        val id = ComicCache.remoteId(origin)
        val dir = File(ComicCache.dir(ctx), id).apply { mkdirs() }
        val http = HttpFetcher(HttpFetcher.defaultClient(RetryPolicy.Purpose.IMAGE), purpose = RetryPolicy.Purpose.IMAGE)
        val old = DownloadReceipts.load(ctx, id)
        val kept = LinkedHashMap<String, DownloadReceipts.Page>()
        var bytes = 0L
        try {
            imgs.forEachIndexed { i, url ->
                // 取消 / 暂停后不再继续写页（A-06：避免旧协程迟到继续落盘）
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val name = pageName(i)
                val dst = File(dir, name)
                val prev = old.pages.firstOrNull { it.name == name }
                // 回执命中（同名 + URL 摘要 + 字节长度全对）：整章中断后重下时直接复用完整页
                if (DownloadReceipts.matches(dst, prev, url)) {
                    kept[name] = prev!!
                    bytes += dst.length()
                    onProgress("第 ${i + 1}/${imgs.size} 页已完整，跳过\n$title")
                    return@forEachIndexed
                }
                if (dst.exists()) runCatching { dst.delete() }
                onProgress("正在下载 ${i + 1}/${imgs.size}\n$title")
                val b = http.getBytes(url, headers)
                // 单页大小上限：规则写错（指向视频/整包）时不要把它当图片吃进内存与磁盘。
                // 漫画单页正常几十 KB~几 MB，64MB 已经极其宽裕。
                if (b.size > MAX_PAGE_BYTES) {
                    throw IllegalStateException(
                        "第 ${i + 1} 页异常大（${b.size / 1024 / 1024} MB），疑似源规则指向了非图片地址"
                    )
                }
                // 落盘前完整性校验：截断 / 非图片（错误页）直接判失败，不把坏图写进缓存
                val verdict = ImageIntegrity.check(b)
                if (verdict != ImageIntegrity.Verdict.OK) {
                    throw IllegalStateException("第 ${i + 1} 页图片不完整（${verdictText(verdict)}）")
                }
                // 临时文件 → 校验通过 → 原子替换（AtomicWrite 内部 tmp + rename）
                if (!AtomicWrite.writeBytes(dst, b)) {
                    throw java.io.IOException("第 ${i + 1} 页写入失败")
                }
                kept[name] = DownloadReceipts.Page(name, DownloadReceipts.urlHash(url), b.size.toLong())
                // 每页完成即落回执：中途被杀进程后，下次可跳过已确认的完整页
                DownloadReceipts.save(ctx, id, DownloadReceipts.Book(complete = false, pages = kept.values.toList()))
                bytes += b.size
            }
        } catch (e: Exception) {
            // 半成品不能进书架：删掉没有回执确认的文件；已通过校验的完整页保留，下次重试复用
            runCatching {
                dir.listFiles()?.forEach { f -> if (f.isFile && f.name !in kept) f.delete() }
            }
            if (kept.isEmpty()) {
                runCatching { dir.deleteRecursively() }
                DownloadReceipts.remove(ctx, id)
            } else {
                DownloadReceipts.save(ctx, id, DownloadReceipts.Book(complete = false, pages = kept.values.toList()))
            }
            throw e
        }
        // 完成回执：整章每页都有回执确认
        DownloadReceipts.save(ctx, id, DownloadReceipts.Book(complete = true, pages = kept.values.toList()))
        // bookTitle 一起落盘：「清除本书译文」只有书级 key，靠它精确区分
        // 《X》与《X · 番外》这类书名互为前缀的两本书（真机复现误删）。
        return ComicCache.registerDir(ctx, id, title, imgs.size, bytes, origin, bookTitle = bookTitle)
    }

    /** 章节目录内页文件名（与旧口径 `%05d.jpg` 一致，保证旧无回执副本照旧可读）。 */
    internal fun pageName(index: Int): String = String.format(java.util.Locale.US, "%05d.jpg", index)

    /** 不完整图片的判定原因文案（内部诊断用，不直接进用户界面）。 */
    internal fun verdictText(v: ImageIntegrity.Verdict): String = when (v) {
        ImageIntegrity.Verdict.EMPTY -> "空文件"
        ImageIntegrity.Verdict.UNKNOWN_FORMAT -> "不是可识别的图片"
        ImageIntegrity.Verdict.TRUNCATED -> "数据被截断"
        ImageIntegrity.Verdict.BAD_DIMENSIONS -> "尺寸解析失败"
        ImageIntegrity.Verdict.OK -> "完整"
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

    // - ----- ---- 发现页（分类浏览） ----- -----

    /**
     * 源的发现页入口：`名称 to url` 列表。
     *
     * 规则形态（规则源通用约定，见 `RuleSet.findUrl` / `exploreUrl`）：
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

    // - ----- ---- 源体检（三档探针） ----- -----

    /**
     * 体检结果。[total] = 本次考察了几档：
     * - [quick] = true → 1 档（只探搜索）；
     * - 深度 → 3 档（搜索命中 → 详情/目录 → 取图规则能拿到图片地址，并真实取回第一张图）。
     */
    /**
     * 体检结果。
     *
     * [unreachable] = 「这次没测出来，但**不是源的问题**」（断网/超时/DNS）。
     * 调用方必须据此**跳过**这个源 —— 既不禁用，也不算失败。
     * 详见 [isTransportFailure]。
     */
    data class Probe(
        val score: Int,
        val total: Int,
        val note: String,
        val unreachable: Boolean = false,
    )

    /**
     * 对一个源做可用性体检。
     *
     * 为什么分档：社区里现有的「书源检测」工具**只判 HTTP 200**，用户实测
     * 「3500 个源只有 20 个能搜到」「同一文件同一网络测出三种结果」——因为
     * 「能连上」和「能搜到、能翻目录、能取到图」是三件不同的事。
     * 这里逐档探测并把失败**定位到具体环节**，这也是 现有阅读器生态里少见的能力。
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
            // **传输层失败（断网/超时/DNS/TLS）不等于「源坏了」**。
            // 原来一律 `Probe(0, …)`，而调用方（runHealthCheck）把 score==0 的源
            // 直接 `setEnabledMany(…, false)` **永久禁用**。于是「在飞机上点了一次体检」
            // 就能把用户整个源库全禁掉 —— 而且提示写的是「已自动禁用」，
            // 用户很难想到要重新启用。
            // 这里把「网络不可达」标成 **UNREACHABLE**，交调用方跳过（不禁用、不计失败）。
            if (isTransportFailure(e)) return Probe(0, if (quick) 1 else 3, "网络不可达，未判定", true)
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
            val headers = ImageHeaders.merge(rt.headers, rt.imageRequestHeaders, chapters.first().url)
            val bytes = HttpFetcher(HttpFetcher.defaultClient(RetryPolicy.Purpose.IMAGE), purpose = RetryPolicy.Purpose.IMAGE).getBytes(imgs.first(), headers)
            if (bytes.isEmpty()) Probe(2, 3, "第一张图是空文件") else Probe(3, 3, "搜索/目录/取图均正常")
        } catch (e: Exception) {
            Probe(2, 3, "首图下载失败：${e.message?.take(60) ?: e.javaClass.simpleName}")
        }
    }

    /**
     * R74 / B-05：解析「这个源用当前体检关键词能拿到的第一张图」—— 搜索首个结果 → 详情 → 第一章 →
     * 首图地址 + 按 [ImageHeaders.merge] 口径合并好的取图头（含 Referer / UA / 规则 `@Header`）。
     *
     * 供 `ImageProbe.run` 做范围探测（Range 0-31 双 Referer）使用；任何一步拿不到都返回 null（不抛）。
     */
    suspend fun firstImageTarget(src: ComicSource, keyword: String): FirstImageTarget? {
        return try {
            val rt = runtime(src)
            val book = rt.search(keyword).items.firstOrNull() ?: return null
            val (_, chapters) = rt.detail(book.bookUrl)
            val ch = chapters.firstOrNull() ?: return null
            val imgs = rt.images(ch.url, maxPages = 1)
            val url = imgs.firstOrNull() ?: return null
            val pageRef = rt.rebase(ch.url)
            val headers = ImageHeaders.merge(rt.headers, rt.imageRequestHeaders, pageRef)
            FirstImageTarget(url, headers, book.name, ch.title)
        } catch (e: Exception) {
            null
        } catch (e: Error) {
            null
        }
    }

    /** [firstImageTarget] 的结果：首图地址、取图头（与真实取图一致）、书名与章节名（报告展示用）。 */
    data class FirstImageTarget(
        val url: String,
        val headers: Map<String, String>,
        val bookName: String,
        val chapterTitle: String,
    )

    /**
     * 这次失败是不是「网络本身到不了」。
     *
     * 判据：IOException 家族（`SocketTimeoutException` / `UnknownHostException` /
     * `ConnectException` / `SSLException` …）以及 OkHttp 的 `InterruptedIOException`。
     * 这些属于**环境问题**，不是源站规则的问题 —— 不能据此禁用用户的源。
     *
     * ⚠ 注意区分：**HTTP 层**错误（404/403/500）在 Fetcher 里已被翻成
     * `FetchException`，那说明连接是通的、是源站/规则的问题，**不算**传输失败，
     * 应当照旧判为源的问题。
     */
    private fun isTransportFailure(e: Throwable): Boolean {
        // 有些实现会把 IO 异常包一层，往下挖两三层
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 4) {
            when (t) {
                is java.net.UnknownHostException,
                is java.net.ConnectException,
                is java.net.SocketTimeoutException,
                is java.net.NoRouteToHostException,
                is java.net.PortUnreachableException,
                is javax.net.ssl.SSLException,
                is java.io.InterruptedIOException -> return true
            }
            if (t is FetchException) return false   // 已到 HTTP 层 → 不是传输失败
            t = t.cause
            depth++
        }
        // 兜底：直接的 IOException（且没被包成 FetchException）也算
        return e is java.io.IOException
    }
}
