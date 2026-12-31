package com.dsh.comic

/**
 * R75 / E-01：书架「有更新」独立筛选（纯判定 / 纯函数，不碰 Context，便于 JVM 单测）。
 *
 * 背景（喵阅的数据形状）：
 * - 「有更新」只对**在线追更书**成立 —— [OnlineBooks] 登记册里 `lastCount > cachedCount`
 *   表示「源站比上次见到多了几章、本地还没抓」（[OnlineBooks.Item.freshCount] 同口径）；
 * - 书架网格里没有"在线书"这种条目：登记册里的书在书架上只以**已缓存的章节**出现
 *   （每章一条 [ComicCache.Entry]，`originUri = "online:<sourceId>:<chapterUrl>"`，
 *   `title = "书名 · 章名"`，新条目还带 `bookTitle`）。
 *
 * 所以「有更新」筛选 = 先把登记册里有更新的 `(sourceId, 书名)` 找出来，再把书架里
 * 属于这些书的缓存章条目收成键集合（[updatedKeys]），由书架按键过滤。
 *
 * 纪律：
 * - `lastCount < 0`（还没检查过，只记基线）**永远不算**有更新 —— 否则首次登记会把整本报成"新章"；
 * - 标签命中里「未读」与「有更新」取**并集**（有新章但之前读过旧章的书也要在「未读」里露出来）。
 */
object ShelfUpdates {

    /** 标签编号与 `LibraryActivity.FILTER_*` 一一对应（这里独立定义，纯逻辑不依赖 Activity）。 */
    const val TAB_ALL = 0
    const val TAB_RECENT = 1
    const val TAB_UNREAD = 2
    const val TAB_PRIVATE = 3
    const val TAB_UPDATED = 4

    /** 标签合法范围上限（持久化读回时钳位用）。 */
    const val TAB_MAX = TAB_UPDATED

    /** 这本书比本地多了几章（0 = 没有新章 / 还没检查过）。唯一口径。 */
    fun fresh(item: OnlineBooks.Item): Int =
        if (item.lastCount >= 0 && item.lastCount > item.cachedCount) item.lastCount - item.cachedCount else 0

    /** 这本在线书是否有更新（新章未抓）。 */
    fun hasUpdate(item: OnlineBooks.Item): Boolean = fresh(item) > 0

    /** 有更新的在线书，新章多的在前；同数时最近发现更新的在前；再按书名。 */
    fun pick(items: List<OnlineBooks.Item>): List<OnlineBooks.Item> =
        items.filter(::hasUpdate).sortedWith(
            compareByDescending<OnlineBooks.Item> { fresh(it) }
                .thenByDescending { it.lastNewAt }
                .thenBy { it.title }
        )

    /** 有更新的在线书数量。 */
    fun count(items: List<OnlineBooks.Item>): Int = pick(items).size

    /** 有更新书的新章总数。 */
    fun totalFresh(items: List<OnlineBooks.Item>): Int = pick(items).sumOf { fresh(it) }

    /** 合集行尾 chip 文案；没有更新时返回空串（调用方据此不显示 chip）。 */
    fun badge(items: List<OnlineBooks.Item>): String {
        val n = count(items)
        return if (n == 0) "" else "🌐 $n 本有新章"
    }

    /** 名单里一行的文案：「书名（新 N 章）」。 */
    fun rowLabel(item: OnlineBooks.Item): String = "${item.title}（新 ${fresh(item)} 章）"

    /**
     * 从在线章缓存条目的 `originUri`（`online:<sourceId>:<chapterUrl>`）里取源 id；
     * 不是在线条目返回空串（本地扫描 / 导入的缓存条目 originUri 不是这个前缀）。
     */
    fun onlineSourceId(originUri: String): String {
        if (!originUri.startsWith("online:")) return ""
        val rest = originUri.removePrefix("online:")
        val i = rest.indexOf(':')
        return if (i <= 0) "" else rest.substring(0, i)
    }

    /**
     * 在线章缓存条目所属的书名：优先条目自带的 `bookTitle`（新条目）；
     * 老条目没有时回退到「书名 · 章名」的前缀；都没有返回空串（无法归属任何在线书）。
     */
    fun onlineBookTitle(bookTitle: String, entryTitle: String): String {
        if (bookTitle.isNotBlank()) return bookTitle.trim()
        val t = entryTitle.trim()
        val i = t.indexOf(" · ")
        return if (i > 0) t.substring(0, i).trim() else ""
    }

    /** 在线章缓存条目里与"归属哪本在线书"有关的三项 + 书架键（从 [ComicCache.Entry] 抽取，纯数据）。 */
    data class EntryRef(val originUri: String, val bookTitle: String, val title: String, val key: String)

    /**
     * 有更新的在线书 → 书架键集合：把 [entries] 中 `(sourceId, 书名)` 命中 [updated] 的条目键收进来。
     * [updated] 传入登记册全量即可（内部仍按 [hasUpdate] 过滤，调用方不必先挑）。
     */
    fun updatedKeys(updated: List<OnlineBooks.Item>, entries: List<EntryRef>): Set<String> {
        val targets = updated.filter(::hasUpdate).map { it.sourceId to it.title.trim() }.toHashSet()
        if (targets.isEmpty()) return emptySet()
        val out = HashSet<String>()
        for (e in entries) {
            val sid = onlineSourceId(e.originUri)
            if (sid.isEmpty()) continue
            val bt = onlineBookTitle(e.bookTitle, e.title)
            if (bt.isEmpty()) continue
            if ((sid to bt) in targets && e.key.isNotEmpty()) out.add(e.key)
        }
        return out
    }

    /**
     * 书架标签命中判定（唯一口径，`LibraryActivity.applyFilter` 直接用）：
     * - 全部：恒真；
     * - 最近：打开过（`openedAt > 0`）；
     * - 未读：没读过 **或** 有更新（并集）；
     * - 私密：私密书；
     * - 有更新：属于有更新的在线书；
     * - 未知编号按「全部」处理。
     */
    fun tabHit(tab: Int, opened: Boolean, unread: Boolean, isPrivate: Boolean, updated: Boolean): Boolean =
        when (tab) {
            TAB_RECENT -> opened
            TAB_UNREAD -> unread || updated
            TAB_PRIVATE -> isPrivate
            TAB_UPDATED -> updated
            else -> true
        }

    /** 标签文案（书架副标题 / 空态用）。 */
    fun tabLabel(tab: Int): String = when (tab) {
        TAB_RECENT -> "最近"
        TAB_UNREAD -> "未读"
        TAB_PRIVATE -> "私密"
        TAB_UPDATED -> "有更新"
        else -> "全部"
    }

    /** 标签筛选后为空时的空态标题。 */
    fun emptyTitle(tab: Int): String = when (tab) {
        TAB_RECENT -> "还没有最近看过的"
        TAB_UNREAD -> "全都看过了 🎉"
        TAB_UPDATED -> "书架上没有待续的新章"
        else -> "这里没有漫画"
    }

    /**
     * 进入「有更新」筛选时要不要顺手触发一次在线书检查（最小刷新策略）：
     * - 在线书检查开关 [enabled] 开着；
     * - 间隔 [intervalHours] > 0；
     * - 上一次检查距今已满间隔（从没检查过 `lastCheckAt <= 0` 也算）；
     * 仅触发一次 OneTimeWork，不弹提示、不阻塞界面（去抖由调用方按间隔保证）。
     */
    fun shouldKickRefresh(lastCheckAt: Long, now: Long, intervalHours: Int, enabled: Boolean): Boolean {
        if (!enabled || intervalHours <= 0) return false
        if (lastCheckAt <= 0L) return true
        return now - lastCheckAt >= intervalHours * 3600_000L
    }

    /** 登记册里最近一次检查时间（没有记录返回 0）。 */
    fun latestCheckAt(items: List<OnlineBooks.Item>): Long = items.maxOfOrNull { it.lastCheckAt } ?: 0L
}
