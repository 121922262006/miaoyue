package com.dsh.comic

import com.dsh.comic.source.Json
import java.util.Locale

/**
 * 元数据刮削（P2-⑲）：从公开 API 取书名/作者/简介/标签/封面。
 *
 * 本文件只做**纯逻辑**（解析 + 标题匹配 + 排序），网络在 [Scraper] 里。
 * 这样解析规则可以拿真实响应样例做单测——刮削的坑几乎全在"响应字段长什么样"上。
 *
 * 支持两个源：
 * - **Bangumi**：中文条目全，对国漫/汉化本最友好（首选）；
 * - **AniList**：罗马字/英文条目全，Bangumi 搜不到时的补充。
 */
object Metadata {

    data class Candidate(
        val source: String,          // "bangumi" / "anilist"
        val id: String,
        /** 展示用标题（中文优先） */
        val title: String,
        /** 原名（日文/罗马字） */
        val originalTitle: String = "",
        val author: String = "",
        val summary: String = "",
        val tags: List<String> = emptyList(),
        val coverUrl: String = "",
        val year: Int = 0,
        val score: Double = 0.0,
        /** 详情页地址，给用户点开核对 */
        val url: String = "",
    )

    /**
     * 清洗本地文件名 → 搜索关键词。
     *
     * 本地文件名长这样：`[汉化组] 漫画名 第01话 (C99) [作者].cbz`，
     * 直接拿去搜全是噪声。这里去掉：扩展名、括号块、卷/话号、长数字 id。
     */
    fun cleanTitle(raw: String): String = postClean(stripBrackets(dropExtension(raw)))

    /**
     * 一次生成**多个搜索候选**（按优先级）。
     *
     * 为什么不能只删括号：`994173 [Kunkakunka Teikoku] Cosplay Taimashi...` 这种文件名里，
     * 方括号里装的是**系列名**而不是汉化组。只删括号会把最有辨识度的词丢掉。
     * 所以给出几个变体，由调用方依次尝试（命中就停）：
     *   ① 去括号版（最干净）② 保留括号内容的版本 ③「不像噪声组名」的括号内容本身。
     */
    fun queryVariants(raw: String): List<String> {
        val base = dropExtension(raw)
        val out = LinkedHashSet<String>()
        cleanTitle(raw).takeIf { it.length >= 2 }?.let { out.add(it) }
        postClean(unwrapMeaningfulBrackets(base)).takeIf { it.length >= 2 }?.let { out.add(it) }
        bracketContents(base)
            .firstOrNull { it.length >= 2 && !isNoiseGroup(it) }
            ?.let { out.add(postClean(it)) }
        return out.toList()
    }

    /** 括号块整体删掉 */
    private fun stripBrackets(s: String): String =
        s.replace(Regex("""[\[\(（【][^\]\)）】]*[\]\)）】]"""), " ")

    private val KNOWN_EXT = setOf(
        "cbz", "zip", "cbr", "rar", "7z", "pdf", "epub", "mobi", "azw3",
        "jpg", "jpeg", "png", "webp", "avif", "bmp", "gif",
    )

    /**
     * 只在**确实是扩展名**时才去掉最后一段。
     *
     * ⚠ 踩过的坑：无脑 `substringBeforeLast('.')` 会把 `Berserk vol.1` 变成 `Berserk vol`，
     * 于是卷号规则匹配不到（它要 `vol` 后面跟数字），最后搜索词里留一个孤立的 "vol"，
     * 两个源都返回 0 条——**看似"刮不到"，其实是查询词被自己弄坏了**。
     */
    private fun dropExtension(s: String): String {
        val i = s.lastIndexOf('.')
        if (i <= 0) return s
        val ext = s.substring(i + 1).lowercase(Locale.ROOT)
        return if (ext in KNOWN_EXT) s.substring(0, i) else s
    }

    /**
     * **有意义的括号解开（保留内容）、噪声组整块删掉**。
     *
     * `[Kunkakunka Teikoku]` 是系列名 → 保留内容；`[某汉化组]`/`(C99)` 是噪声 → 整块删。
     */
    private fun unwrapMeaningfulBrackets(s: String): String =
        Regex("""[\[\(（【]([^\]\)）】]*)[\]\)）】]""").replace(s) { m ->
            if (isNoiseGroup(m.groupValues[1])) " " else " " + m.groupValues[1] + " "
        }

    private fun bracketContents(s: String): List<String> =
        Regex("""[\[\(（【]([^\]\)）】]*)[\]\)）】]""").findAll(s).map { it.groupValues[1] }.toList()

    /** 常见的汉化/扫图组名特征——这类括号内容拿来搜是纯噪声 */
    private fun isNoiseGroup(s: String): Boolean {
        val t = s.lowercase(Locale.ROOT)
        return listOf(
            "汉化", "漢化", "扫图", "掃圖", "嵌字", "翻译", "翻譯", "校对", "校對",
            "无修", "無修", "个人", "個人", "自翻", "机翻", "機翻", "首发", "首發",
            "chinese", "english", "japanese", "translated", "scan", "raw", "digital",
        ).any { t.contains(it) } || t.matches(Regex("""[a-z]{1,3}\d{1,3}"""))   // c99 / c100 这类展会码
    }

    /** 去掉卷话号、编号、长数字 id 之后的收尾清理 */
    private fun postClean(s: String): String {
        var x = s
        x = x.replace(Regex("""(?i)\b(vol|volume|ch|chapter|ep|episode)\.?\s*\d+"""), " ")
        x = x.replace(Regex("""第\s*\d+\s*[话話回卷册集]"""), " ")
        x = x.replace(Regex("""\b\d{1,4}\s*[-~]\s*\d{1,4}\b"""), " ")   // 编号区间
        x = x.replace(Regex("""\b\d{4,}\b"""), " ")                    // 长数字（来源站 id）
        // 光秃秃的单位词（数字已被上面吃掉）留在查询里会让搜索结果归零
        x = x.replace(Regex("""(?i)\s+\b(vol|volume|ch|chapter|ep|episode)\.?\s*$"""), " ")
        x = x.replace(Regex("""[_\-.·]+"""), " ")
        return x.replace(Regex("""\s+"""), " ").trim()
    }

    /**
     * 标题相似度 0~100：用「共同词 / 较长标题词数」的粗口径 + 完全包含加成。
     *
     * 为什么不用编辑距离：中英日混排时编辑距离对"少一个词"和"错一个字"区分度很差，
     * 而刮削真正需要判断的是「是不是同一部作品」，按词覆盖更贴近这个语义。
     */
    fun similarity(a: String, b: String): Int {
        val x = normalize(a)
        val y = normalize(b)
        if (x.isEmpty() || y.isEmpty()) return 0
        if (x == y) return 100
        if (x.contains(y) || y.contains(x)) return 88
        val tx = x.split(' ').filter { it.isNotEmpty() }.toSet()
        val ty = y.split(' ').filter { it.isNotEmpty() }.toSet()
        if (tx.isEmpty() || ty.isEmpty()) return 0
        val common = tx.intersect(ty).size
        val denom = maxOf(tx.size, ty.size)
        return (common * 100) / denom
    }

    /** 归一化：小写、全角转半角、去标点、日文片假名保留原样、压缩空格 */
    private fun normalize(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s.lowercase(Locale.ROOT)) {
            when {
                ch.code in 0xFF01..0xFF5E -> sb.append((ch.code - 0xFEE0).toChar())  // 全角→半角
                ch.isLetterOrDigit() -> sb.append(ch)
                ch == 'ー' || ch == '・' -> sb.append(ch)                              // 日文长音符/中点
                else -> sb.append(' ')
            }
        }
        return sb.toString().replace(Regex("""\s+"""), " ").trim()
    }

    /** 按与查询词的相关度排序，并把同一作品的多源结果去重（保留分高的）。 */
    fun rank(query: String, list: List<Candidate>): List<Candidate> =
        list.map { it to similarity(query, it.title).coerceAtLeast(similarity(query, it.originalTitle)) }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { normalize(it.title).take(24) }

    // ---------------- 响应解析 ----------------

    /**
     * Bangumi 旧版搜索：`GET https://api.bgm.tv/search/subject/{kw}?type=2&responseGroup=large`
     * 形如 `{"results":3,"list":[{"id":..,"name":"..","name_cn":"..","images":{"large":".."},
     * "summary":"..","air_date":"2004-01-01","rating":{"score":8.1},
     * "tags":[{"name":"漫画"}],"infobox":[{"key":"作者","value":"..."}]}]}`
     */
    fun parseBangumi(text: String?): List<Candidate> {
        val root = asMap(text) ?: return emptyList()
        val list = root["list"] as? List<*> ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (v in list) {
            val m = v as? Map<*, *> ?: continue
            val id = (m["id"] as? Number)?.toInt()?.toString() ?: continue
            val nameCn = m["name_cn"]?.toString()?.trim().orEmpty()
            val name = m["name"]?.toString()?.trim().orEmpty()
            val images = m["images"] as? Map<*, *>
            val rating = m["rating"] as? Map<*, *>
            val tags = (m["tags"] as? List<*>)
                ?.mapNotNull { (it as? Map<*, *>)?.get("name")?.toString() }
                ?.take(8) ?: emptyList()
            out.add(
                Candidate(
                    source = "bangumi",
                    id = id,
                    title = nameCn.ifEmpty { name },
                    originalTitle = name,
                    author = infoboxValue(m, "作者").ifEmpty { infoboxValue(m, "出版社") },
                    summary = m["summary"]?.toString()?.trim().orEmpty(),
                    tags = tags,
                    coverUrl = images?.get("large")?.toString()
                        ?: images?.get("common")?.toString().orEmpty(),
                    year = (m["air_date"]?.toString() ?: "").take(4).toIntOrNull() ?: 0,
                    score = (rating?.get("score") as? Number)?.toDouble() ?: 0.0,
                    url = "https://bgm.tv/subject/$id",
                )
            )
        }
        return out
    }

    private fun infoboxValue(m: Map<*, *>, key: String): String {
        val box = m["infobox"] as? List<*> ?: return ""
        for (v in box) {
            val o = v as? Map<*, *> ?: continue
            if (o["key"]?.toString() == key) {
                val raw = o["value"]
                // value 可能是字符串，也可能是 [{v:".."}] 这种列表
                if (raw is List<*>) {
                    return raw.mapNotNull { (it as? Map<*, *>)?.get("v")?.toString() }
                        .joinToString(" / ")
                }
                return raw?.toString().orEmpty()
            }
        }
        return ""
    }

    /**
     * AniList GraphQL 响应：
     * `{"data":{"Page":{"media":[{"id":1,"title":{"romaji":..,"native":..,"english":..},
     * "description":"..","coverImage":{"large":".."},"startDate":{"year":2004},
     * "averageScore":81,"genres":["Action"],"staff":{"edges":[{"node":{"name":{"full":".."}}}]}}]}}}`
     */
    fun parseAniList(text: String?): List<Candidate> {
        val root = asMap(text) ?: return emptyList()
        val data = root["data"] as? Map<*, *> ?: return emptyList()
        val page = data["Page"] as? Map<*, *> ?: return emptyList()
        val media = page["media"] as? List<*> ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (v in media) {
            val m = v as? Map<*, *> ?: continue
            val id = (m["id"] as? Number)?.toInt()?.toString() ?: continue
            val title = m["title"] as? Map<*, *>
            val native = title?.get("native")?.toString().orEmpty()
            val romaji = title?.get("romaji")?.toString().orEmpty()
            val english = title?.get("english")?.toString().orEmpty()
            val cover = (m["coverImage"] as? Map<*, *>)?.get("large")?.toString().orEmpty()
            val start = m["startDate"] as? Map<*, *>
            val staffEdges = ((m["staff"] as? Map<*, *>)?.get("edges") as? List<*>)
            val author = staffEdges?.firstOrNull()
                ?.let { it as? Map<*, *> }
                ?.let { it["node"] as? Map<*, *> }
                ?.let { it["name"] as? Map<*, *> }
                ?.get("full")?.toString().orEmpty()
            out.add(
                Candidate(
                    source = "anilist",
                    id = id,
                    title = english.ifEmpty { romaji }.ifEmpty { native },
                    originalTitle = native,
                    author = author,
                    // 简介可能带 <br> 之类标签，粗洗一下
                    summary = (m["description"]?.toString() ?: "")
                        .replace(Regex("""<[^>]+>"""), " ").trim(),
                    tags = (m["genres"] as? List<*>)?.mapNotNull { it?.toString() }?.take(8) ?: emptyList(),
                    coverUrl = cover,
                    year = (start?.get("year") as? Number)?.toInt() ?: 0,
                    score = ((m["averageScore"] as? Number)?.toDouble() ?: 0.0) / 10.0,
                    url = "https://anilist.co/manga/$id",
                )
            )
        }
        return out
    }

    private fun asMap(text: String?): Map<*, *>? =
        runCatching { Json.decode(text ?: "") as? Map<*, *> }.getOrNull()
}
