package com.dsh.comic.novel

/**
 * R107：EPUB 封面候选挑选与封面页图片提取（纯逻辑，可 JVM 单测）。
 *
 * 背景：不少 EPUB2（老 Calibre / Sigil / 自制合集）只写
 * `<guide><reference type="cover" href="cover.xhtml"/></guide>`，既没有 EPUB3
 * `properties="cover-image"`，也没有 `<meta name="cover">`，封面图文件名还可能是
 * `images/00001.jpg` 这种流水名 —— 旧的三级回退（prop → meta → 文件名含 cover）
 * 全部落空，封面只能退成文字封面。
 *
 * 本类只做「候选定位」：清单内图片候选顺序（cover-image → meta → guide 图片项）、
 * 文件名回退，以及从 guide 指向的 XHTML 封面页里取首张图并按页面路径解析。
 * 实际读盘 / 解压仍在 [EpubNovelParser]。
 */
object EpubCover {

    /** 清单项（href 已按 OPF 目录解析成包内路径）。 */
    data class Item(val id: String, val href: String, val mediaType: String, val properties: String)

    /** `properties` 按任意空白分词（有的打包器写多个空格或换行）。 */
    private fun props(raw: String): List<String> =
        raw.split(' ', '\t', '\n', '\r', '\u000C').filter { it.isNotEmpty() }

    /** EPUB3 `properties` 是否含 `cover-image`。 */
    fun isCoverImage(item: Item): Boolean = props(item.properties).contains("cover-image")

    fun isImage(item: Item): Boolean = item.mediaType.startsWith("image/", ignoreCase = true)

    /**
     * 清单里可直接当封面的候选（按优先级，去重保序）：
     * 1. `properties` 含 `cover-image`（同类按清单顺序）；
     * 2. `<meta name="cover" content="id">` 指向的项（保持旧行为，不限 media-type）；
     * 3. [guideHref] 指向清单内的图片项（`<guide><reference type="cover">` 直接指图）。
     */
    fun directCandidates(items: Collection<Item>, manifestCoverId: String?, guideHref: String?): List<String> {
        val out = LinkedHashSet<String>()
        for (it in items) if (isCoverImage(it)) out.add(it.href)
        if (!manifestCoverId.isNullOrEmpty()) {
            items.firstOrNull { it.id == manifestCoverId }?.let { out.add(it.href) }
        }
        if (!guideHref.isNullOrEmpty()) {
            items.firstOrNull { it.href == guideHref && isImage(it) }?.let { out.add(it.href) }
        }
        return out.toList()
    }

    /** 文件名回退：media-type 以 `image/` 开头的图片且文件名末段含 `cover`（忽略大小写）。 */
    fun nameCandidates(items: Collection<Item>): List<String> =
        items.filter { isImage(it) && it.href.substringAfterLast('/').contains("cover", ignoreCase = true) }
            .map { it.href }

    /** guide 指向的是否是清单内图片项（false 时按 XHTML 封面页处理）。 */
    fun isGuideImage(items: Collection<Item>, guideHref: String?): Boolean =
        !guideHref.isNullOrEmpty() && items.any { it.href == guideHref && isImage(it) }

    /**
     * 从 XHTML（或 SVG 包装的）封面页里取首张图片的原始 href：
     * 支持 `<img src>` 与 SVG 封面 `<image xlink:href>` / `<image href>`；空值跳过。
     */
    fun firstImageSrc(html: String): String? {
        if (html.isBlank()) return null
        val doc = runCatching { org.jsoup.Jsoup.parse(html) }.getOrNull() ?: return null
        for (el in doc.select("img, image")) {
            val src = el.attr("src").trim()
                .ifEmpty { el.attr("xlink:href").trim() }
                .ifEmpty { el.attr("href").trim() }
            if (src.isNotEmpty()) return src
        }
        return null
    }

    /**
     * 封面页（[pageHref] 为包内路径）里的首张本地图片，解析成包内路径；
     * 外链（http / https / 协议相对 / data:）与空路径返回 null。
     */
    fun pageImageHref(pageHref: String, html: String): String? {
        val src = firstImageSrc(html) ?: return null
        val low = src.lowercase()
        if (low.startsWith("data:") || low.startsWith("http://") ||
            low.startsWith("https://") || low.startsWith("//")
        ) return null
        val dir = if (pageHref.contains('/')) pageHref.substringBeforeLast('/') else ""
        return NovelXml.resolvePath(dir, src).takeIf { it.isNotEmpty() }
    }
}
