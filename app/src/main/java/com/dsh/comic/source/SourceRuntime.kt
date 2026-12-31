package com.dsh.comic.source

import org.jsoup.Jsoup

/**
 * JS 取图钩子：由应用层注入 JS 执行环境（如 WebView / QuickJS），引擎保持纯 Kotlin。
 *
 * [code] 为 JS 源码；[env] 预置变量（html/result = 页面文本、baseUrl 等）。
 * 返回 JS 求值结果（图片 URL 列表：换行分隔或 JSON 数组）；失败返回 null。
 */
typealias JsHook = suspend (code: String, env: Map<String, String>) -> String?

/**
 * 源运行时：把一个 [ComicSource] + [Fetcher] 变成可搜索、可阅读的接口。
 */
class SourceRuntime(
    private val source: ComicSource,
    private val fetcher: Fetcher,
    private val jsHook: JsHook? = null,
) {
    private val eval = RuleEvaluator()

    /** R60 / B-03：本次运行时最近一次成功的基址（页面 / 图片地址按它 rebase）。 */
    private var activeBase: String = ""

    private val primaryBase: String get() = MirrorFailover.normalizeBase(source.url)

    /** 候选基址：钉住 → 最近可用镜像 → 主域 → 其余镜像；无 mirror 配置时就是主域一项。 */
    private fun candidateBases(): List<String> {
        val mem = MirrorFailover.lastGood(source.id).ifEmpty { source.lastMirror }
        return MirrorFailover.candidates(source.url, source.mirrors, source.pinnedMirror, mem)
    }

    /** 按已知站点基址把 [url] 的 origin 换到本次成功的基址（外部图床原样返回）。 */
    fun rebase(url: String): String {
        val target = activeBase.ifEmpty { primaryBase }
        return MirrorFailover.rebase(url, MirrorFailover.knownBases(source.url, source.mirrors), target)
    }

    /**
     * R60 / B-03：带镜像 failover 的发送。按候选基址顺序重写 origin 后尝试；
     * 传输层 / 网关类失败换下一个，成功后记住选择（主域成功清掉最近镜像）。
     * 4xx（除 408/429）直接抛出，不换镜像。
     */
    private suspend fun sendWithFailover(req: SourceRequest): ByteArray {
        val bases = candidateBases()
        if (bases.isEmpty()) {
            activeBase = ""
            return fetcher.send(req)
        }
        val known = MirrorFailover.knownBases(source.url, source.mirrors)
        var lastErr: Throwable? = null
        for (base in bases) {
            val target = MirrorFailover.rebase(req.url, known, base)
            val outReq = SourceRequest(target, req.method, req.body, req.headers)
            try {
                val bytes = fetcher.send(outReq)
                activeBase = base
                if (base != primaryBase) {
                    source.lastMirror = base
                    MirrorFailover.rememberGood(source.id, base)
                } else {
                    source.lastMirror = ""
                    MirrorFailover.clearGood(source.id)
                }
                return bytes
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                lastErr = e
                if (!MirrorFailover.isReachableError(e)) throw e
            }
        }
        throw lastErr ?: java.io.IOException("所有镜像都不可达")
    }

    /** 默认 UA：多数漫画站对桌面 UA 直接 403，统一伪装成移动端 Chrome。 */
    val headers: Map<String, String>
        get() {
            val h = LinkedHashMap<String, String>()
            h["User-Agent"] = DEFAULT_UA
            h.putAll(source.headers)
            return h
        }

    // - ----- ---- 搜索 - ----- ----

    /**
     * 搜索。返回分页结果（含源规则给的下一页链接，若有）。
     *
     * @throws IllegalStateException 源未配置 searchUrl
     */
    suspend fun search(keyword: String, page: Int = 1, nextUrl: String? = null): Paged<Book> {
        if (source.rules.searchUrl.isEmpty() && nextUrl == null) {
            throw IllegalStateException("源 ${source.name} 未配置 searchUrl")
        }
        val key = encodeComponent(keyword)
        val req = if (nextUrl != null) {
            request(nextUrl)
        } else {
            request(
                UrlTemplate.render(
                    source.rules.searchUrl,
                    mapOf(
                        "key" to key,
                        "keyword" to key,
                        "searchKey" to key,
                        "page" to page.toString(),
                        "searchPage" to page.toString(),
                        "pageSize" to "20",
                    )
                )
            )
        }
        val r = source.rules
        return fetchBooks(
            req,
            listRule = r.searchList,
            nameRule = r.searchName,
            authorRule = r.searchAuthor,
            coverRule = r.searchCoverUrl,
            introduceRule = r.searchIntroduce,
            kindRule = r.searchKind,
            lastChapterRule = r.searchLastChapter,
            updateTimeRule = r.searchUpdateTime,
            bookUrlRule = r.searchBookUrl,
            nextRule = r.searchUrlNext,
        )
    }

    // - ----- ---- 发现 - ----- ----

    /** 发现页入口（`findUrl` / `exploreUrl`；支持多入口 `名称::url\n` 行格式）。 */
    fun exploreEntries(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        var raw = source.rules.findUrl
        if (raw.isEmpty()) raw = source.rules.exploreUrl
        if (raw.isEmpty()) return out
        for (line in raw.split("\n")) {
            val l = line.trim()
            if (l.isEmpty()) continue
            val sep = l.indexOf("::")
            if (sep > 0) {
                out.add(l.substring(0, sep).trim() to l.substring(sep + 2).trim())
            } else {
                out.add("发现" to l)
            }
        }
        return out
    }

    /** 发现页一页（规则源约定：无独立 find* 规则时复用 search* 规则）。 */
    suspend fun explore(entryUrl: String, page: Int = 1, nextUrl: String? = null): Paged<Book> {
        val req = if (nextUrl != null) {
            request(nextUrl)
        } else {
            request(
                UrlTemplate.render(
                    entryUrl,
                    mapOf("page" to page.toString(), "searchPage" to page.toString()),
                )
            )
        }
        val r = source.rules
        val useFind = r.findList.isNotEmpty()
        return fetchBooks(
            req,
            listRule = if (useFind) r.findList else r.searchList,
            nameRule = if (useFind) r.findName else r.searchName,
            authorRule = if (useFind) r.findAuthor else r.searchAuthor,
            coverRule = if (useFind) r.findCoverUrl else r.searchCoverUrl,
            introduceRule = if (useFind) r.findIntroduce else r.searchIntroduce,
            kindRule = if (useFind) r.findKind else r.searchKind,
            lastChapterRule = if (useFind) r.findLastChapter else r.searchLastChapter,
            updateTimeRule = if (useFind) r.findUpdateTime else r.searchUpdateTime,
            bookUrlRule = if (useFind) r.findBookUrl else r.searchBookUrl,
            nextRule = "",
        )
    }

    // - ----- ---- 详情 + 章节 - ----- ----

    /** 详情 + 章节列表（`chapterUrlNext` 逐页追加并按链接去重，最多 20 页）。 */
    suspend fun detail(bookUrl: String): Pair<Book, List<Chapter>> {
        var doc: Any? = fetchDoc(request(bookUrl))
        val r = source.rules

        fun evalFirst(rule: String, fallbackRule: String): String? {
            if (rule.isNotEmpty()) return eval.evalFirst(doc, RuleAnalyzer(rule).parse())
            if (fallbackRule.isNotEmpty()) return eval.evalFirst(doc, RuleAnalyzer(fallbackRule).parse())
            return null
        }

        val book = Book(
            sourceId = source.id,
            name = evalFirst(r.bookName, r.searchName) ?: "",
            author = evalFirst(r.bookAuthor, r.searchAuthor) ?: "",
            kind = evalFirst(r.bookKind, r.searchKind) ?: "",
            coverUrl = absUrl(bookUrl, evalFirst(r.bookCoverUrl, r.searchCoverUrl) ?: ""),
            introduce = evalFirst(r.bookIntroduce, r.searchIntroduce) ?: "",
            lastChapter = evalFirst(r.bookLastChapter, r.searchLastChapter) ?: "",
            updateTime = evalFirst(r.bookUpdateTime, r.searchUpdateTime) ?: "",
            bookUrl = bookUrl,
        )

        val chapters = mutableListOf<Chapter>()
        if (r.chapterList.isNotEmpty()) {
            var pageUrl = bookUrl
            val seen = mutableSetOf<String>()
            // 首页复用详情 doc，避免重复抓取
            for (page in 0 until 20) {
                if (pageUrl.isEmpty()) break
                if (page > 0) doc = fetchDoc(request(pageUrl))
                val items = eval.evalNodes(doc, RuleAnalyzer(r.chapterList).parse())
                var added = 0
                for (item in items) {
                    fun pick(rule: String): String =
                        if (rule.isEmpty()) "" else (eval.evalFirst(item, RuleAnalyzer(rule).parse()) ?: "")
                    val chUrl = absUrl(pageUrl, pick(r.chapterUrl))
                    if (chUrl.isEmpty() || !seen.add(chUrl)) continue
                    chapters.add(
                        Chapter(
                            title = pick(r.chapterName),
                            url = chUrl,
                            coverUrl = absUrl(pageUrl, pick(r.chapterCoverUrl)),
                            time = pick(r.chapterTime),
                            group = pick(r.chapterGroup),
                        )
                    )
                    added++
                }
                if (r.chapterUrlNext.isEmpty() || (added == 0 && page > 0)) break
                val next = eval.evalFirst(doc, RuleAnalyzer(r.chapterUrlNext).parse()) ?: ""
                val absNext = absUrl(pageUrl, next.trim())
                if (absNext.isEmpty() || absNext == pageUrl) break
                pageUrl = absNext
            }
        }
        return book to chapters
    }

    // - ----- ---- 章节图片 - ----- ----

    /**
     * 章节图片列表（跟随 `contentUrlNext` 翻页）。
     * 内容规则为 JS 形态且注入了 [jsHook] 时，规则求值失败会回退 JS 执行。
     */
    suspend fun images(chapterUrl: String, maxPages: Int = 10): List<String> {
        val r = source.rules
        if (r.contentUrl.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var url = chapterUrl
        var i = 0
        while (i < maxPages && url.isNotEmpty()) {
            i++
            val req = request(url)
            val bytes = sendWithFailover(req)
            val text = String(bytes, Charsets.UTF_8)
            val doc = parseDoc(text)
            val contentRule = RuleAnalyzer(r.contentUrl).parse()
            var page = eval.eval(doc, contentRule).map { rebase(absUrl(url, it)) }
            if (page.isEmpty() && jsHook != null && looksLikeJs(r.contentUrl)) {
                page = evalJsImages(r.contentUrl, text, url).map { rebase(it) }
            }
            out.addAll(page)
            if (r.contentUrlNext.isEmpty()) break
            val next = eval.evalFirst(doc, RuleAnalyzer(r.contentUrlNext).parse()) ?: ""
            url = absUrl(url, next.trim())
        }
        return out
    }

    // - ----- ---- 内容规则的 JS 回退 - ----- ----

    /** 内容规则是否为 JS 形态（`$` 前缀、getImgList、@js: 尾缀）。 */
    private fun looksLikeJs(rule: String): Boolean {
        val r = rule.trim()
        if (r.startsWith("$.") || r.startsWith("\${")) return false
        return r.startsWith("$") || r.contains("getImgList") ||
            r.startsWith("@js:") || r.startsWith("{{")
    }

    /**
     * 执行 JS 取图规则：剥掉 `$`/`@js:` 前缀与 `@Header:{...}` 尾缀后交给钩子；
     * 规则源契约：全局变量 `html`/`result` 为页面文本，若定义了 getImgList
     * 但代码未显式调用，则补 `getImgList(html)` 调用；结果按换行/JSON 数组解析。
     */
    private suspend fun evalJsImages(rule: String, pageText: String, baseUrl: String): List<String> {
        var code = rule.trim()
        if (code.startsWith("@js:")) code = code.substring(4)
        if (code.startsWith("$") && !code.startsWith("$.") && !code.startsWith("\${")) {
            code = code.substring(1)
        }
        val headerM = Regex("""@Header:\s*(\{[\s\S]*\})\s*$""").find(code)
        if (headerM != null) code = code.substring(0, headerM.range.first).trim()
        if (Regex("""function\s+getImgList\s*\(""").containsMatchIn(code) &&
            !Regex("""getImgList\s*\([^)]*\)\s*;?\s*$""").containsMatchIn(code)
        ) {
            code = "$code\ngetImgList(html);"
        }
        val hook = jsHook ?: return emptyList()
        val result = try {
            hook(code, mapOf("html" to pageText, "result" to pageText, "baseUrl" to baseUrl, "key" to "", "page" to ""))
        } catch (_: Throwable) {
            return emptyList()
        }
        if (result.isNullOrBlank()) return emptyList()
        val s = result.trim()
        val raw = mutableListOf<String>()
        if (s.startsWith("[") || s.startsWith("{")) {
            val j = Json.decode(s)
            if (j is List<*>) {
                for (e in j) {
                    raw.add(if (e is Map<*, *>) (e["url"] ?: e["src"] ?: "").toString() else e.toString())
                }
            } else if (j is Map<*, *>) {
                raw.add((j["url"] ?: j["src"] ?: "").toString())
            }
        }
        if (raw.isEmpty()) {
            raw.addAll(s.split(Regex("""[\n\r]+""")).map { it.trim() }.filter { it.isNotEmpty() })
        }
        return raw.map { absUrl(baseUrl, it) }.filter { it.isNotEmpty() }
    }

    /**
     * 内容规则尾部 `@Header:{...}` 解析出的图片请求头（防盗链源用）。
     * 空表 = 未指定；`Referer:none` 语义为不带 Referer，交给调用方处理。
     */
    val imageRequestHeaders: Map<String, String>
        get() {
            val m = Regex("""@Header:\s*(\{[\s\S]*\})\s*$""").find(source.rules.contentUrl) ?: return emptyMap()
            val h = LinkedHashMap(RuleAnalyzer.lenientJsonMap(m.groupValues[1]))
            h.entries.removeAll { it.value.lowercase() == "none" }
            return h
        }

    // - ----- ---- 内部工具 - ----- ----

    private fun request(ruleUrl: String): SourceRequest {
        val req = SourceRequest.parse(ruleUrl, headers)
        val abs = absUrl(source.url, req.url)
        return SourceRequest(abs, req.method, req.body, req.headers)
    }

    private suspend fun fetchDoc(req: SourceRequest): Any? {
        val bytes = sendWithFailover(req)
        return parseDoc(String(bytes, Charsets.UTF_8))
    }

    /** JSON 响应（`{`/`[` 开头）走 [Json]，其余按 HTML 解析。 */
    private fun parseDoc(text: String): Any? {
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return Json.decode(text)
        return Jsoup.parse(text)
    }

    private fun absUrl(base: String, v: String): String {
        val u = v.trim()
        if (u.isEmpty()) return ""
        if (u.startsWith("http://") || u.startsWith("https://")) return u
        return Urls.resolve(base, u)
    }

    private val tplHole = Regex("""\{\$([^{}]+)\}""")

    /** `https://host/topic/{$.id}/` 形式的字面模板：逐洞对条目求 jsonpath 并代入。 */
    private fun evalTemplateRule(rule: String, item: Any?): String =
        tplHole.replace(rule) { m ->
            val inner = m.groupValues[1].trim()
            val holeRule = RuleAnalyzer(if (inner.startsWith("$")) inner else "\$$inner").parse()
            eval.evalFirst(item, holeRule) ?: ""
        }

    private suspend fun fetchBooks(
        req: SourceRequest,
        listRule: String,
        nameRule: String,
        authorRule: String?,
        coverRule: String?,
        introduceRule: String?,
        kindRule: String?,
        lastChapterRule: String?,
        updateTimeRule: String?,
        bookUrlRule: String?,
        nextRule: String,
    ): Paged<Book> {
        if (listRule.isEmpty()) throw IllegalStateException("源 ${source.name} 未配置列表规则")
        val url = req.url
        val doc = fetchDoc(req)

        // `-` 前缀 = 倒序（规则源语义）
        var ruleStr = listRule
        var reverse = false
        if (ruleStr.startsWith("-")) {
            reverse = true
            ruleStr = ruleStr.substring(1)
        }
        val items = eval.evalNodes(doc, RuleAnalyzer(ruleStr).parse())
        val ordered = if (reverse) items.reversed() else items

        fun pick(item: Any?, r: String?, abs: Boolean = false): String {
            if (r.isNullOrEmpty() || item is String) return if (item is String) item else ""
            // 字面模板内嵌 jsonpath（`{$.id}` → https://host/topic/3095/）
            var v = if (r.contains("{\$")) {
                evalTemplateRule(r, item)
            } else {
                eval.evalFirst(item, RuleAnalyzer(r).parse()) ?: ""
            }
            if (abs) v = absUrl(url, v)
            return v
        }

        val books = ordered.map { item ->
            Book(
                sourceId = source.id,
                name = pick(item, nameRule),
                author = pick(item, authorRule),
                coverUrl = pick(item, coverRule, abs = true),
                introduce = pick(item, introduceRule),
                kind = pick(item, kindRule),
                lastChapter = pick(item, lastChapterRule),
                updateTime = pick(item, updateTimeRule),
                bookUrl = pick(item, bookUrlRule, abs = true),
            )
        }.filter { it.name.isNotEmpty() || it.bookUrl.isNotEmpty() }

        var next: String? = null
        if (nextRule.isNotEmpty()) {
            val n = eval.evalFirst(doc, RuleAnalyzer(nextRule).parse()) ?: ""
            val abs = absUrl(url, n.trim())
            if (abs.isNotEmpty() && abs != url) next = abs
        }
        return Paged(books, nextPage = next)
    }

    companion object {
        const val DEFAULT_UA: String =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Mobile Safari/537.36"

        /** URL 编码：空格编码为 %20，不是 `+`。 */
        fun encodeComponent(s: String): String =
            java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
