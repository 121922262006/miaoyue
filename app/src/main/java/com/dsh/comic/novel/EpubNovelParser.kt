package com.dsh.comic.novel

import java.io.File

/**
 * EPUB 解析器：`META-INF/container.xml` → OPF（metadata / manifest / spine）→
 * 按 spine 顺序逐章解压 XHTML，用 jsoup 提取纯文本（`<img>` → `[图片]` 占位），
 * 封面按 `properties="cover-image"` → `<meta name="cover">` → `<guide><reference type="cover">`
 * （直指图片项，或指 XHTML 封面页时取页内首张本地图）→ 文件名含 cover 的图片 回退。
 */
object EpubNovelParser : NovelParser {

    override val format: NovelFormat = NovelFormat.EPUB

    private const val FAIL_BROKEN = "EPUB 已加密或文件损坏，暂不支持"
    private const val FAIL_EMPTY = "没有找到章节内容"

    override fun probe(ext: String, head: ByteArray): Boolean {
        if (ext != "epub") return false
        return head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
            head[2] == 3.toByte() && head[3] == 4.toByte()
    }

    override fun parse(file: File, sink: ChapterSink): NovelParseResult {
        val zip = try {
            NovelZip.open(file)
        } catch (e: Exception) {
            throw NovelParseException(FAIL_BROKEN)
        }
        zip.use { z ->
            if (z.find("META-INF/encryption.xml") != null) throw NovelParseException(FAIL_BROKEN)
            val container = z.read("META-INF/container.xml") ?: throw NovelParseException(FAIL_BROKEN)
            val cdoc = NovelXml.parse(NovelXml.decode(container))
            val rootfile = NovelXml.firstByLocal(cdoc, "rootfile") ?: throw NovelParseException(FAIL_BROKEN)
            val opfPath = NovelXml.attr(rootfile, "full-path") ?: throw NovelParseException(FAIL_BROKEN)
            val opfBytes = z.read(opfPath) ?: throw NovelParseException(FAIL_BROKEN)
            val opf = NovelXml.parse(NovelXml.decode(opfBytes))
            val opfDir = if (opfPath.contains('/')) opfPath.substringBeforeLast('/') else ""

            val title = NovelXml.firstByLocal(opf, "title")?.text()?.trim().orEmpty()
            val author = NovelXml.firstByLocal(opf, "creator")?.text()?.trim().orEmpty()
            // R65 / D-08：系列元数据（calibre / EPUB3）
            val seriesMeta = NovelSeries.parseEpub(opf)

            val items = HashMap<String, EpubCover.Item>()
            for (el in NovelXml.allByLocal(opf, "item")) {
                val id = NovelXml.attr(el, "id") ?: continue
                val href = NovelXml.attr(el, "href") ?: continue
                items[id] = EpubCover.Item(
                    id = id,
                    href = NovelXml.resolvePath(opfDir, href),
                    mediaType = NovelXml.attr(el, "media-type").orEmpty(),
                    properties = NovelXml.attr(el, "properties").orEmpty(),
                )
            }
            // `linear="no"` 是封面/扉页/装饰页等辅助内容：标准阅读器不进正文。若整本 spine 都标了 no（不规范但存在），退回全收避免空书。
            val refs = NovelXml.allByLocal(opf, "itemref")
            val linearRefs = refs.filter { !NovelXml.attr(it, "linear").equals("no", ignoreCase = true) }
            val spine = (linearRefs.ifEmpty { refs }).mapNotNull { NovelXml.attr(it, "idref") }
            if (spine.isEmpty()) throw NovelParseException(FAIL_EMPTY)

            val labels = parseTocLabels(z, items, opfDir)
            val manifestCoverId = NovelXml.allByLocal(opf, "meta")
                .firstOrNull { NovelXml.attr(it, "name")?.equals("cover", ignoreCase = true) == true }
                ?.let { NovelXml.attr(it, "content") }
            // R107：EPUB2 <guide><reference type="cover" href="..."/></guide>（相对 OPF 目录解析）
            val guideCoverHref = NovelXml.allByLocal(opf, "reference")
                .firstOrNull { NovelXml.attr(it, "type")?.equals("cover", ignoreCase = true) == true }
                ?.let { NovelXml.attr(it, "href") }
                ?.let { NovelXml.resolvePath(opfDir, it) }
                ?.takeIf { it.isNotEmpty() }

            val chapters = ArrayList<ChapterToc>()
            for (idref in spine) {
                val item = items[idref] ?: continue
                // 条目在 zip 里但解压/读取失败 = 文件损坏；以前 `z.read(href) ?: continue` 会把这一章
                // 静默跳过 —— 导入仍「成功」（只校验 0.txt），用户读的时候才发现缺章。
                // 只有「manifest 列了但 zip 里本就没这个文件」（部分书附导读页缺失）才跳过。
                val entry = z.find(item.href) ?: continue
                val bytes = runCatching { z.read(entry) }.getOrNull()
                    ?: throw NovelParseException(FAIL_BROKEN)
                val html = NovelXml.decode(bytes)
                val text = NovelText.htmlToText(html)
                if (text.isEmpty()) continue
                val doc = runCatching { org.jsoup.Jsoup.parse(html) }.getOrNull()
                val fallbackTitle = "第 ${chapters.size + 1} 章"
                val heading = doc?.selectFirst("h1, h2, h3")?.text()?.trim().orEmpty()
                val chapterTitle = labels[item.href]?.takeIf { it.isNotBlank() }
                    ?: heading.takeIf { it.isNotBlank() && it.length <= 40 }
                    ?: fallbackTitle
                val idx = chapters.size
                sink.write(idx, text)
                // R54 / D-01：内嵌图按 `<img>` 文档序 → `[图片]` 占位序号（与 NovelText.walkHtml 同序）
                if (doc != null) emitChapterImages(z, doc, item.href, idx, sink)
                chapters.add(
                    ChapterToc(
                        index = idx,
                        title = chapterTitle,
                        charCount = NovelText.countChars(text),
                        ref = ChapterRef.ZipEntry(item.href),
                    )
                )
            }
            if (chapters.isEmpty()) throw NovelParseException(FAIL_EMPTY)

            val coverBytes = findCover(z, items, manifestCoverId, guideCoverHref)
            val total = chapters.sumOf { it.charCount }
            return NovelParseResult(
                meta = NovelMeta(
                    title = title,
                    author = author,
                    format = NovelFormat.EPUB,
                    sizeBytes = file.length(),
                    chapterCount = chapters.size,
                    totalChars = total,
                    encoding = null,
                    series = seriesMeta?.name.orEmpty(),
                    seriesIndex = seriesMeta?.index ?: 0.0,
                ),
                chapters = chapters,
                coverBytes = coverBytes,
            )
        }
    }

    /**
     * 章节内嵌插图（R54 / D-01）：把 body 里每个 `<img>` 解析成 zip 内图片字节并回调 [ChapterSink.image]。
     * 只收本地相对路径的图片（跳过 data: / http(s) 外链——离线阅读不联网抓图）；
     * 某张读不到 / 格式不支持 / 超上限时只跳过它，占位序号照常递增，后面的图不会错位。
     */
    private fun emitChapterImages(
        z: NovelZip,
        doc: org.jsoup.nodes.Document,
        chapterHref: String,
        index: Int,
        sink: ChapterSink,
    ) {
        val imgs = doc.body()?.select("img") ?: return
        if (imgs.isEmpty()) return
        val dir = if (chapterHref.contains('/')) chapterHref.substringBeforeLast('/') else ""
        var ordinal = 0
        for (img in imgs) {
            val ord = ordinal++
            if (ord >= NovelImages.MAX_IMAGES_PER_CHAPTER) break
            val raw = img.attr("src").trim()
            if (raw.isEmpty() || raw.startsWith("data:", ignoreCase = true) ||
                raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)
            ) continue
            val path = NovelXml.resolvePath(dir, raw)
            if (path.isEmpty()) continue
            val entry = z.find(path) ?: continue
            val b = runCatching { z.read(entry) }.getOrNull() ?: continue
            if (NovelImages.isSupported(b)) sink.image(index, ord, b)
        }
    }

    private fun parseTocLabels(z: NovelZip, items: Map<String, EpubCover.Item>, opfDir: String): Map<String, String> {
        val out = HashMap<String, String>()
        // EPUB3：properties 含 nav 的 XHTML
        items.values.firstOrNull { it.properties.split(' ').contains("nav") }?.let { nav ->
            val bytes = z.read(nav.href) ?: return@let
            val dir = if (nav.href.contains('/')) nav.href.substringBeforeLast('/') else ""
            runCatching {
                val doc = org.jsoup.Jsoup.parse(NovelXml.decode(bytes))
                // R106：只取目录型 <nav>（优先 epub:type=toc），避免 landmarks 等辅助导航覆盖章节标题
                for ((href, label) in EpubToc.links(doc)) {
                    out[NovelXml.resolvePath(dir, href)] = label
                }
            }
        }
        // EPUB2：NCX
        items.values.firstOrNull { it.mediaType.contains("dtbncx") || it.href.endsWith(".ncx", true) }?.let { ncx ->
            val bytes = z.read(ncx.href) ?: return@let
            val dir = if (ncx.href.contains('/')) ncx.href.substringBeforeLast('/') else ""
            runCatching {
                val doc = NovelXml.parse(NovelXml.decode(bytes))
                for (np in NovelXml.allByLocal(doc, "navpoint")) {
                    val src = NovelXml.firstByLocal(np, "content")?.let { NovelXml.attr(it, "src") } ?: continue
                    val label = NovelXml.firstByLocal(np, "text")?.text()?.trim().orEmpty()
                    if (label.isNotEmpty()) out[NovelXml.resolvePath(dir, src)] = label
                }
            }
        }
        return out
    }

    private fun findCover(
        z: NovelZip,
        items: Map<String, EpubCover.Item>,
        manifestCoverId: String?,
        guideHref: String?,
    ): ByteArray? {
        val list = items.values
        // 1) 清单直指图片：cover-image property → meta name=cover → guide 指向图片项（R107）
        for (href in EpubCover.directCandidates(list, manifestCoverId, guideHref)) {
            val b = z.read(href)
            if (b != null && b.isNotEmpty()) return b
        }
        // 2) R107：guide 指向 XHTML 封面页 → 取页内首张本地图（旧实现直接落入文件名回退）
        if (!guideHref.isNullOrEmpty() && !EpubCover.isGuideImage(list, guideHref)) {
            val html = z.read(guideHref)?.let { NovelXml.decode(it) }
            if (html != null) {
                val img = EpubCover.pageImageHref(guideHref, html)
                if (img != null) {
                    val b = z.read(img)
                    if (b != null && b.isNotEmpty()) return b
                }
            }
        }
        // 3) 文件名含 cover 的图片（旧回退）
        for (href in EpubCover.nameCandidates(list)) {
            val b = z.read(href)
            if (b != null && b.isNotEmpty()) return b
        }
        return null
    }
}
