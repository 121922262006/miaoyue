package com.dsh.comic

import com.dsh.comic.source.ComicSource
import java.text.Normalizer
import java.util.Locale

/** URL 模板里的页码占位：`{{page}}`、`{{searchPage}}`、`{{48*(page-1)}}` 都算可翻页。 */
private val PAGE_VAR = Regex("\\{\\{[^}]*\\b(?:page|searchPage)\\b[^}]*\\}\\}")

/**
 * R67：书源插件（皮皮喵式入口 + 源内 Tab 页）纯逻辑。
 *
 * - 标签清洗：去掉 emoji / 装饰符号 / 前后分隔符；
 * - 归类排序：最新/最近更新 → 推荐 → 日榜/排行/人气/热门 → 其余分类，同义标签去重；
 * - 默认 Tab：优先「最新」，没有则「推荐」，再没有就第一个；
 * - 插件卡片排序：置顶 > 常用次数 > 体检健康度，隐藏源从插件区剔除（管理列表仍可见）。
 */
object SourcePluginModel {

    const val CAT_LATEST = 0
    const val CAT_RECOMMEND = 1
    const val CAT_RANK = 2
    const val CAT_OTHER = 3

    data class PluginTab(
        val label: String,
        val rawLabel: String,
        val url: String,
        val category: Int,
        val order: Int,
    ) {
        /** 是否支持模板翻页（与 `UrlTemplate.render` 同一口径：`{{page}}` / `{{searchPage}}` 及 `{{48*(page-1)}}` 这类算术式）。 */
        val templatePaged: Boolean get() = PAGE_VAR.containsMatchIn(url)
    }

    data class PluginCard(
        val source: ComicSource,
        val usage: Int,
        val pinned: Boolean,
        val hidden: Boolean,
        val healthPct: Int,
    ) {
        val enabled: Boolean get() = source.enabled
    }

    /** 标签清洗：NFKC 归一 → 仅保留字母/数字/汉字/假名等，压缩空白；空标签回落「发现」。 */
    fun cleanLabel(raw: String): String {
        val nfkc = runCatching { Normalizer.normalize(raw, Normalizer.Form.NFKC) }.getOrDefault(raw)
        val sb = StringBuilder()
        var lastSpace = true
        for (ch in nfkc) {
            when {
                Character.isLetterOrDigit(ch) -> {
                    sb.append(ch)
                    lastSpace = false
                }
                Character.isWhitespace(ch) && !lastSpace -> {
                    sb.append(' ')
                    lastSpace = true
                }
            }
        }
        val out = sb.toString().trim()
        return out.ifEmpty { "发现" }
    }

    fun categoryOf(clean: String): Int {
        val l = clean.lowercase(Locale.ROOT)
        return when {
            l.contains("最新") || l.contains("最近更新") || l.contains("更新") -> CAT_LATEST
            l.contains("推荐") || l.contains("精选") -> CAT_RECOMMEND
            l.contains("日榜") || l.contains("排行") || l.contains("人气") ||
                l.contains("热门") || l.endsWith("榜") -> CAT_RANK
            else -> CAT_OTHER
        }
    }

    /** 同义标签归一 key：最近更新/最新更新等都视为「最新」，其余按清洗后小写去重。 */
    fun synonymKey(clean: String): String {
        val l = clean.lowercase(Locale.ROOT)
        return when {
            l.contains("最新") || l.contains("最近更新") || l == "今日更新" || l == "更新" -> "最新"
            l == "推荐" || l == "今日推荐" || l == "编辑推荐" || l == "精选推荐" -> "推荐"
            else -> l
        }
    }

    /** 从 exploreEntries 生成排序、去重、清洗后的 Tab；空 URL 跳过。 */
    fun buildTabs(entries: List<Pair<String, String>>): List<PluginTab> {
        val seen = HashSet<String>()
        val out = ArrayList<PluginTab>(entries.size)
        var order = 0
        for ((rawLabel, url) in entries) {
            if (url.isBlank()) continue
            val label = cleanLabel(rawLabel)
            val key = synonymKey(label)
            if (!seen.add(key)) continue
            val cat = categoryOf(label)
            out.add(PluginTab(label = label, rawLabel = rawLabel, url = url, category = cat, order = order++))
        }
        // 稳定排序：先类别，再原始顺序；同义去重已保留第一次出现的 label/url。
        return out.sortedWith(compareBy<PluginTab> { it.category }.thenBy { it.order })
    }

    /** 默认 Tab 下标：最新（0）→ 推荐（1）→ 第一个；空列表返回 -1。 */
    fun defaultTabIndex(tabs: List<PluginTab>): Int {
        if (tabs.isEmpty()) return -1
        tabs.indexOfFirst { it.category == CAT_LATEST }.let { if (it >= 0) return it }
        tabs.indexOfFirst { it.category == CAT_RECOMMEND }.let { if (it >= 0) return it }
        return 0
    }

    fun healthPct(src: ComicSource): Int =
        if (src.healthTotal > 0) (src.healthScore * 100 / src.healthTotal).coerceIn(0, 100) else -1

    fun healthLabel(card: PluginCard): String = when {
        card.healthPct < 0 -> "未体检"
        card.healthPct >= 100 -> "健康"
        card.healthPct > 0 -> "部分可用 ${card.healthPct}%"
        else -> "待修复"
    }

    private fun toCard(src: ComicSource, usage: Map<String, Int>, pinned: Set<String>, hidden: Set<String>): PluginCard =
        PluginCard(
            source = src,
            usage = usage[src.id] ?: 0,
            pinned = src.id in pinned,
            hidden = src.id in hidden,
            healthPct = healthPct(src),
        )

    private fun cardComparator(): Comparator<PluginCard> =
        compareByDescending<PluginCard> { it.pinned }
            .thenByDescending { it.usage }
            .thenByDescending { it.healthPct }
            .thenBy { it.source.name.lowercase(Locale.ROOT) }
            .thenBy { it.source.id }

    /** 发现页「书源插件」栅格：只显示启用且未隐藏的源，常用源优先。 */
    fun pluginCards(
        sources: List<ComicSource>,
        usage: Map<String, Int>,
        pinned: Set<String>,
        hidden: Set<String>,
    ): List<PluginCard> =
        sources.asSequence()
            .filter { it.enabled && it.id !in hidden }
            .map { toCard(it, usage, pinned, hidden) }
            .sortedWith(cardComparator())
            .toList()

    /** 管理 / 更多列表：全部源都列出（含隐藏 / 停用），置顶优先，隐藏沉底，方便恢复。 */
    fun allSourceRows(
        sources: List<ComicSource>,
        usage: Map<String, Int>,
        pinned: Set<String>,
        hidden: Set<String>,
    ): List<PluginCard> =
        sources.map { toCard(it, usage, pinned, hidden) }
            .sortedWith(
                compareBy<PluginCard> { it.hidden }
                    .thenByDescending { it.pinned }
                    .thenByDescending { it.usage }
                    .thenBy { it.source.name.lowercase(Locale.ROOT) }
                    .thenBy { it.source.id }
            )
}
