package com.dsh.comic

import android.content.Context
import android.net.Uri

/**
 * 私密书在「锁定态」下的统一可见性判定（2026-10-17 P0 审计）。
 *
 * 与 [PrivateShelfLock] 的分工：那边管 PIN 与进程内解锁态，这边只回答一个问题——
 * **这一条记录现在该不该出现在界面上**（书名 / 封面 / 数量 / 最近阅读都算）。
 *
 * 为什么必须收口到一个对象：私密书的「隐藏」原先只有书架列表做了，
 * 于是**计数、合集名、缓存页、重复检测、同步冲突**这些二级入口全部照常显示，
 * 等于把「书架藏了」的私密书从侧面又漏出来。这些过滤规则完全相同
 * （`锁定态 && privateBook`），散落在各处就一定会漏——收进这里，写一处、测一处。
 *
 * 边界提醒：这只是**界面隐藏**，不加密原文件。root / ADB / 文件管理器
 * 仍能看到文件本体（与 [PrivateShelfLock] 文件头同一条安全定位）。
 */
object PrivateShelf {

    /**
     * 按 `Comic.key` 判定是否应隐藏。
     *
     * ⚠ 解锁态一律返回 false：私密标记不影响解锁后的任何展示，
     * 否则用户解锁完发现有些地方还是按"私密"过滤的，体验上像坏了。
     */
    fun isHidden(ctx: Context, key: String): Boolean =
        !PrivateShelfLock.isUnlocked() && ShelfMeta.isPrivate(ctx, key)

    /**
     * 按离线副本条目判定是否应隐藏。
     *
     * ⚠ 要**同时**看两个 key：副本 key（`<md5>.cbz`）与来源 key（SAF documentId）。
     * 同一本私密书的标记可能只落在其中一个上——
     * `ComicCache.import` 时 [ShelfMeta.mergeKeys] 会把标记搬到副本 key，
     * 但"先缓存、后标记私密"只写来源 key；删除副本时又会搬回来源 key。
     * 只查一边就会出现"缓存页里还躺着私密书"的漏洞。
     */
    fun isHidden(ctx: Context, e: ComicCache.Entry): Boolean =
        !PrivateShelfLock.isUnlocked() && isPrivateEntry(ctx, e)

    /**
     * 与锁态无关的判定：这条副本是否属于私密书（两个 key 任一命中即算）。
     *
     * 给「后台静默动作」用（见 [trimSafeEntries]）：后台任务**不能**依赖锁态——
     * 同一个任务在解锁/锁定下行为不同，用户永远复现不了，也没法预测删了什么。
     */
    fun isPrivateEntry(ctx: Context, e: ComicCache.Entry): Boolean {
        if (ShelfMeta.isPrivate(ctx, ComicCache.toComic(ctx, e).key)) return true
        val originKey = runCatching { Uri.parse(e.originUri).lastPathSegment }.getOrNull()
        return !originKey.isNullOrEmpty() && ShelfMeta.isPrivate(ctx, originKey)
    }

    /** 当前可见（未隐藏）的离线副本条目。缓存页的计数 / 清理 / 上限计算都用它。 */
    fun visibleEntries(ctx: Context): List<ComicCache.Entry> =
        ComicCache.list(ctx).filter { !isHidden(ctx, it) }

    /**
     * 后台自动清理（[OfflineTrim]）的候选集合：**永远排除私密书的副本，不看锁态**。
     *
     * 为什么不复用 [visibleEntries]：那个是"锁态相关"的（解锁时私密书也算可见），
     * 而自动清理有两个硬要求——
     * 1. **确定性**：它跑在下载结束后的后台，用户没在看。若按锁态过滤，删哪些副本
     *    取决于用户当时有没有解锁（同一本公开书可能这次被删、下次不被删）；
     * 2. **宁可少删**：私密副本是用户刻意藏起来的，源不在线的书删了就永久没了，
     *    而用户甚至看不到"它被删了"（书架里没有它）。多占点空间远比静默丢数据轻。
     *
     * 用户想清理私密副本时，解锁后在缓存页手动清理——那里有清单、看得见、可撤销认知。
     */
    fun trimSafeEntries(ctx: Context): List<ComicCache.Entry> =
        ComicCache.list(ctx).filter { !isPrivateEntry(ctx, it) }

    /**
     * 当前可见的合集名：**至少含一本可见书**的合集才出现。
     *
     * 否则「只装了私密书的合集」会把合集名连同"这个合集存在"这一事实一起漏出去，
     * 而合集名往往就是书名的缩写（用户建合集时图省事）。
     */
    fun visibleCollections(ctx: Context): List<String> {
        // ★ 2026-10-31：`declaredCollections(ctx)` 是**读文件 + 解析**，原来写在
        //   filter 里 —— 每个合集名都读一遍同一个 shelf_collections.json。
        //   提到循环外只读一次（合集通常十几个，文件小，但这是纯浪费）。
        val declared = ShelfMeta.declaredCollections(ctx).toSet()
        return ShelfMeta.collections(ctx).filter { name ->
            // 声明式合集（可能一本都没有）始终显示；派生合集只要有任一非私密书就显示
            name in declared || ShelfMeta.keysIn(ctx, name).any { !isHidden(ctx, it) }
        }
    }

    /** 合集里可见书的数量（"管理合集"对话框那个「（N 本）」）。 */
    fun visibleCountIn(ctx: Context, collection: String): Int =
        ShelfMeta.keysIn(ctx, collection).count { !isHidden(ctx, it) }

    /**
     * 重复检测结果按可见性过滤。
     *
     * 规则：保留项（keep）本身隐藏 → **整组丢弃**（组描述里会写 keep 的书名，
     * 留着就等于把私密书名印在对话框上，哪怕它的重复项是公开书）；
     * 重复项里隐藏的逐条剔除。返回的组可以直接拿去展示与删除——
     * 删除只作用于可见条目，不会顺手删掉隐藏副本。
     */
    fun visibleGroups(ctx: Context, groups: List<Dedup.Group>): List<Dedup.Group> =
        groups.mapNotNull { g ->
            if (isHidden(ctx, g.keep)) return@mapNotNull null
            val dups = g.dups.filter { !isHidden(ctx, it.first) }
            if (dups.isEmpty()) null else g.copy(dups = dups)
        }

    /** 跨设备同步的冲突明细按可见性过滤（冲突行会显示书名）。 */
    fun visibleConflicts(ctx: Context, conflicts: List<ProgressSync.Conflict>): List<ProgressSync.Conflict> =
        conflicts.filter { !isHidden(ctx, it.key) }

    /**
     * 锁定态下**应当隐藏的显示标题**集合。
     *
     * 给「只有书名、拿不到 key」的入口兜底用——典型是**下载队列**：那里的任务只存了
     * `bookTitle`（在线书的书名），没有书架 key，没法按 key 过滤；而队列对话框会把书名
     * 直接印出来（2026-10-17 P0 审计发现）。解锁态返回空集（解锁后不藏任何东西）。
     */
    fun hiddenTitles(ctx: Context): Set<String> =
        if (PrivateShelfLock.isUnlocked()) emptySet()
        else ShelfMeta.privateKeys(ctx)
            .mapNotNull { ShelfMeta.get(ctx, it).title.takeIf { t -> t.isNotEmpty() } }
            .toSet()
}
