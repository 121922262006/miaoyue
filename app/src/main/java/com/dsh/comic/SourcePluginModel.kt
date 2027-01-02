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

    // ---------------------------------------------------------------------
    // R118：书源插件内页请求门控与网格增量渲染纯逻辑（纯 JVM，零 Android 依赖）
    // ---------------------------------------------------------------------

    /**
     * 请求代际门控：切 Tab / 下拉刷新 / 搜索统一走 [requestFirstPage]，加载更多走 [requestAppend]。
     *
     * 解决的问题：
     * - 旧版 `if (loading) return` 把「第 1 页未回时切 Tab」的新首屏静默丢弃；
     * - 慢请求晚到后无校验地清空 books 并渲染，串台覆盖新 Tab / 新关键词；
     * - 搜索中下拉刷新直接 return 却没 finishRefresh，导致 refreshing 永久卡 true。
     *
     * 规则：
     * - 不同 key（换 Tab / 换关键词）或当前是加载更多在途：立即打断旧请求（START + cancelPrevious）并递增代际；
     * - 同 key 首屏已在途：合并（COALESCE）不另起请求，由在途请求收尾 finishRefresh，绝不卡刷新态也不重复并发；
     * - 回调落地前必须先过 [complete]（或 [isCurrent]）：旧代际回调返回 false，不能清空新请求 books 或提前关掉新 loading。
     */
    class RequestGate {
        enum class Action { START, COALESCE }

        data class Decision(
            val action: Action,
            val generation: Long,
            val cancelPrevious: Boolean = false,
        )

        data class InFlight(
            val generation: Long,
            val key: String,
            val append: Boolean,
        )

        var generation: Long = 0L
            private set
        var inFlight: InFlight? = null
            private set

        val loading: Boolean get() = inFlight != null

        fun requestFirstPage(key: String): Decision {
            val cur = inFlight
            if (cur != null && !cur.append && cur.key == key) {
                return Decision(Action.COALESCE, cur.generation, cancelPrevious = false)
            }
            generation += 1
            inFlight = InFlight(generation, key, append = false)
            return Decision(Action.START, generation, cancelPrevious = cur != null)
        }

        /** 加载更多只在空闲时发起；沿用当前代际（之后首屏/搜索会递增代际使其失效）。 */
        fun requestAppend(key: String): Decision {
            val cur = inFlight
            if (cur != null) return Decision(Action.COALESCE, cur.generation, cancelPrevious = false)
            inFlight = InFlight(generation, key, append = true)
            return Decision(Action.START, generation, cancelPrevious = false)
        }

        fun isCurrent(token: Long): Boolean {
            val cur = inFlight
            return token == generation && cur != null && cur.generation == token
        }

        /** 当前请求完成时结算：只有代际匹配才清空 inFlight 并返回 true（允许调用方收尾 UI）。 */
        fun complete(token: Long): Boolean {
            if (!isCurrent(token)) return false
            inFlight = null
            return true
        }

        /** 销毁时取消全部在途资格并递增代际，所有晚到回调随即失效。 */
        fun cancelAll() {
            generation += 1
            inFlight = null
        }
    }

    /**
     * 网格增量追加计划：[keepRows] 个已满行原样保留不重建，从 [rebuildFromRow] 行起移除旧尾行/底部 footer
     * 并按 [newRows] 的闭区间下标重建；[rebuildFromRow] == -1 表示没有新格子要画，只需刷新 footer。
     */
    data class GridAppendPlan(
        val keepRows: Int,
        val rebuildFromRow: Int,
        val newRows: List<IntRange>,
    )

    fun gridAppendPlan(renderedCount: Int, totalCount: Int, cols: Int): GridAppendPlan? {
        if (cols <= 0 || renderedCount < 0 || totalCount < renderedCount) return null
        if (totalCount == 0) return GridAppendPlan(0, 0, emptyList())
        val keepRows = renderedCount / cols
        if (totalCount <= renderedCount) {
            return GridAppendPlan(keepRows, -1, emptyList())
        }
        val startIndex = keepRows * cols
        val slices = (startIndex until totalCount step cols).map { start ->
            start..minOf(start + cols, totalCount) - 1
        }
        return GridAppendPlan(keepRows, keepRows, slices)
    }

    /** 选中 Tab 胶囊居中目标滚动位置（夹在 0..最大可滚距离之间，内容不足一屏不滚）。 */
    fun tabCenterScrollX(tabLeft: Int, tabWidth: Int, viewportWidth: Int, contentWidth: Int): Int {
        val maxScroll = (contentWidth - viewportWidth).coerceAtLeast(0)
        val raw = tabLeft - (viewportWidth - tabWidth) / 2
        return raw.coerceIn(0, maxScroll)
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


    // ---------------------------------------------------------------------
    // R120：发现页书源插件栅格与「书源插件管理」弹窗纯逻辑
    // ---------------------------------------------------------------------

    const val QUICK_GRID_COLS = 4
    const val QUICK_GRID_MAX = 12

    /** 发现页栅格标题：直接展示当前可见插件数，避免只显示前 12 个时让用户误以为源丢了。 */
    fun quickGridTitle(visibleCount: Int): String = "书源插件（${visibleCount.coerceAtLeast(0)}）"

    /** 末行需要补的空占位 View 数，保证 4 列等分 weight 不被拉伸错位。 */
    fun quickGridTrailingSpacers(chunkSize: Int, cols: Int = QUICK_GRID_COLS): Int {
        if (cols <= 0) return 0
        return (cols - chunkSize).coerceAtLeast(0)
    }

    /**
     * 管理弹窗搜索过滤：按 `name` / `id` 忽略大小写包含匹配；空白查询原样返回全部。
     * 不过滤隐藏 / 停用源（这正是管理列表需要恢复的对象），且不改变入参排序（`allSourceRows` 口径）。
     */
    fun filterManageRows(rows: List<PluginCard>, query: String): List<PluginCard> {
        val q = query.trim()
        if (q.isEmpty()) return rows
        return rows.filter { c ->
            c.source.name.contains(q, ignoreCase = true) || c.source.id.contains(q, ignoreCase = true)
        }
    }

    /** 管理弹窗顶部统计：显示 X / 共 N 个书源 · 置顶 P · 隐藏 H（P/H 按完整列表口径统计）。 */
    fun manageSummaryText(allRows: List<PluginCard>, shownRows: List<PluginCard>): String =
        "显示 ${shownRows.size} / 共 ${allRows.size} 个书源 · 置顶 ${allRows.count { it.pinned }} · 隐藏 ${allRows.count { it.hidden }}"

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
