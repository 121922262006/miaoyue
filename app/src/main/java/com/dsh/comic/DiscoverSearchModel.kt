package com.dsh.comic

import com.dsh.comic.source.Book
import com.dsh.comic.source.ComicSource
import java.text.Normalizer
import java.util.Locale

/**
 * R67：发现页「搜漫画」的聚合搜索 + 常用源优先纯逻辑。
 *
 * - 跨源搜索结果按归一化书名合并为一张作品卡，保留每个来源的原始 Book；
 * - 作品内主来源 / 卡片排序都优先常用源（手动置顶 > 使用次数 > 体检健康度）；
 * - 搜索调度把常用源划入「优先通道」（先查、独立并发额度、更宽超时）。
 */
object DiscoverSearchModel {

    data class SourceHit(
        val sourceId: String,
        val sourceName: String,
        val book: Book,
        val score: Double,
    )

    data class AggregatedBook(
        val key: String,
        val title: String,
        val author: String,
        val hits: List<SourceHit>,
        val primary: SourceHit,
        val score: Double,
    ) {
        /** 来源数：按源去重（同一源重复返回同一本书只算一个来源）。 */
        val sourceCount: Int get() = hits.map { it.sourceId }.distinct().size
    }

    /** 只认这些「版本括注」：尾部 `（全本）` / `[完结]` 这类差异不拆作品；`（番外）` 等不在表内，不合并。 */
    private val VERSION_TAGS = setOf(
        "全本", "全集", "完整版", "完结", "已完结", "连载", "连载中", "高清",
        "无删减", "未删减", "精校版", "校对版", "单行本", "合集"
    )

    private val CLOSE_TO_OPEN = mapOf('）' to '（', ')' to '(', '】' to '【', ']' to '[', '》' to '《')

    /** 循环剥掉尾部白名单括注（`书名（全本）[完结]` → `书名`）；括号内不是白名单词时原样保留。 */
    private fun stripVersionTags(s: String): String {
        var cur = s.trim()
        while (cur.isNotEmpty()) {
            val open = CLOSE_TO_OPEN[cur.last()] ?: break
            val idx = cur.lastIndexOf(open)
            if (idx <= 0) break
            val inner = cur.substring(idx + 1, cur.length - 1).replace(" ", "").trim()
            if (inner !in VERSION_TAGS) break
            cur = cur.substring(0, idx).trim()
        }
        return cur
    }

    /**
     * 归一化书名：NFKC → 去尾部版本括注（全本/完结…）→ 只留字母与数字并转小写。
     * 同一作品在不同源常见的「（全本）」「·」「：」「　」差异都会落到同一个 key。
     */
    fun normalizeTitle(raw: String): String {
        val nfkc = runCatching { Normalizer.normalize(raw, Normalizer.Form.NFKC) }.getOrDefault(raw)
        val base = stripVersionTags(nfkc)
        val sb = StringBuilder()
        for (ch in base.lowercase(Locale.ROOT)) {
            if (Character.isLetterOrDigit(ch)) sb.append(ch)
        }
        val out = sb.toString()
        // 书名全是标点/空白时退回 NFKC + 去空白的小写形态，避免不同书被空 key 合并。
        return out.ifEmpty { nfkc.trim().lowercase(Locale.ROOT) }
    }

    /** 体检健康度（0..1）；没体检过返回 0（排在有体检记录且健康的源之后）。 */
    fun healthRatio(src: ComicSource): Double =
        if (src.healthTotal > 0) (src.healthScore.toDouble() / src.healthTotal).coerceIn(0.0, 1.0) else 0.0

    /** 源优先级分：置顶 > 常用次数 > 健康度。 */
    fun sourceAffinity(src: ComicSource, usage: Map<String, Int>, pinned: Set<String>): Double {
        val pinBonus = if (src.id in pinned) 1000.0 else 0.0
        return pinBonus + (usage[src.id] ?: 0) * 5.0 + healthRatio(src) * 3.0
    }

    private fun hitScore(
        s: ComicSource,
        b: Book,
        usage: Map<String, Int>,
        pinned: Set<String>,
    ): Double {
        var sc = sourceAffinity(s, usage, pinned)
        if (b.coverUrl.isNotBlank()) sc += 0.5
        if (b.lastChapter.isNotBlank()) sc += 0.5
        if (b.author.isNotBlank()) sc += 0.2
        return sc
    }

    /**
     * 聚合跨源结果：同归一化书名合并；空书名不跨条合并。
     * 作品内 hit 按 [hitScore] 降序、同分按源名；主来源取第一条。
     * 聚合分 = 主来源分 + (来源数-1)*0.25（多源印证略加分；不会压过置顶/常用源差距）。
     */
    fun aggregate(
        results: List<Pair<ComicSource, Book>>,
        usage: Map<String, Int> = emptyMap(),
        pinned: Set<String> = emptySet(),
    ): List<AggregatedBook> {
        if (results.isEmpty()) return emptyList()
        val groups = LinkedHashMap<String, MutableList<SourceHit>>()
        val seenHit = HashSet<String>()
        var anonymous = 0
        for ((s, b) in results) {
            val norm = normalizeTitle(b.name)
            val key = if (norm.isBlank() || b.name.isBlank()) "anon:${anonymous++}" else norm
            // 同一源返回的重复条目（同 bookUrl，或没有 URL 时同书名）只留第一条，避免来源数虚高。
            val hitKey = s.id + "\u0000" + b.bookUrl.ifBlank { b.name }
            if (s.id.isNotBlank() && !seenHit.add(hitKey)) continue
            groups.getOrPut(key) { mutableListOf() }.add(
                SourceHit(
                    sourceId = s.id,
                    sourceName = s.name.ifBlank { s.id },
                    book = b,
                    score = hitScore(s, b, usage, pinned),
                )
            )
        }
        val out = groups.map { (key, list) ->
            val sorted = list.sortedWith(
                compareByDescending<SourceHit> { it.score }
                    .thenBy { it.sourceName }
                    .thenBy { it.sourceId }
            )
            val primary = sorted.first()
            val score = primary.score + (sorted.map { it.sourceId }.distinct().size - 1) * 0.25
            // 标题 / 作者取主来源（优先级最高那个源）的；主来源缺字段再往后找。
            val title = sorted.firstOrNull { it.book.name.isNotBlank() }?.book?.name ?: primary.book.name
            val author = sorted.firstOrNull { it.book.author.isNotBlank() }?.book?.author.orEmpty()
            AggregatedBook(key, title, author, sorted, primary, score)
        }
        return out.sortedWith(
            compareByDescending<AggregatedBook> { it.score }
                .thenBy { it.title.lowercase(Locale.ROOT) }
                .thenBy { it.key }
        )
    }

    /** 按某个来源筛选原始结果（保留原始顺序）。 */
    fun filterBySource(results: List<Pair<ComicSource, Book>>, sourceId: String): List<Pair<ComicSource, Book>> =
        results.filter { it.first.id == sourceId }

    /** 结果里出现过的来源（按首次出现顺序）及命中条数，用于「按源查看」筛选条。 */
    fun sourceFacets(results: List<Pair<ComicSource, Book>>): List<Pair<ComicSource, Int>> {
        val counts = LinkedHashMap<String, Pair<ComicSource, Int>>()
        for ((s, _) in results) {
            val old = counts[s.id]
            counts[s.id] = if (old == null) s to 1 else old.first to old.second + 1
        }
        return counts.values.toList()
    }

    data class SearchPlan(
        val common: List<ComicSource>,
        val normal: List<ComicSource>,
    )

    /** 常用源优先调度：置顶/有使用记录的源走优先通道（最多 [maxCommon] 个）。 */
    fun planSearch(
        sources: List<ComicSource>,
        usage: Map<String, Int>,
        pinned: Set<String>,
        maxCommon: Int = 6,
    ): SearchPlan {
        val common = sources
            .filter { it.id in pinned || (usage[it.id] ?: 0) > 0 }
            .sortedWith(
                compareByDescending<ComicSource> { it.id in pinned }
                    .thenByDescending { usage[it.id] ?: 0 }
                    .thenByDescending { healthRatio(it) }
                    .thenBy { it.name }
            )
            .take(maxCommon.coerceAtLeast(0))
        val commonIds = common.map { it.id }.toSet()
        val normal = sources.filter { it.id !in commonIds }
        return SearchPlan(common, normal)
    }
}
