package com.dsh.comic

/**
 * 书架元数据（合集/标签/显示标题/作者）在两个 key 之间的合并。
 *
 * 背景：`ShelfMeta` 按 `Comic.key` 存，而**同一个书在不同形态下 key 不同**：
 * · 扫描态 key = SAF documentId（`primary:Comics/x.cbz`）
 * · 缓存态 key = `ComicCache.toComic` 算出的 `<md5>.cbz`
 * 于是「缓存到本地」和「删除离线副本」这两条路径都会让 key 发生切换 ——
 * 不把标签/合集搬过去，用户在切换后就会发现**分组"消失"了**（书还在）。
 *
 * 规则（与 `ProgressMerge` 同一套思路：两边都有值时不能盲目覆盖）：
 * 1. 合集名：`to` 非空就保留 `to` 的，否则用 `from` 的（就近原则，别把用户刚设的冲掉）；
 * 2. 标签：取**并集**去重（标签没有互斥性，合起来最不容易丢信息）；
 * 3. 显示标题 / 作者：`to` 非空优先，否则取 `from` 的；
 * 4. 私密标记 / 置顶：任一边为真就保留（宁可继续隐藏、继续置顶，也不能因 key 迁移意外公开或掉出置顶）；
 * 5. 合并后全空 → 两个键都不留（避免在文件里堆空记录）。
 *
 * **纯逻辑，可单测**（不碰 Context / 文件）。
 */
object ShelfMetaMerge {

    data class Result(
        /** 合并后的条目；为 null 表示"两个键都该删掉" */
        val merged: ShelfMeta.Meta?,
        /** 是否发生了实际变化（false = 不用写盘） */
        val changed: Boolean,
    )

    fun decide(from: ShelfMeta.Meta?, to: ShelfMeta.Meta?): Result {
        if (from == null) return Result(to, false)          // 源头没有，什么也不用搬
        val dst = to ?: ShelfMeta.Meta()
        val merged = ShelfMeta.Meta(
            collection = dst.collection.ifEmpty { from.collection },
            tags = (dst.tags + from.tags).distinct(),
            title = dst.title.ifEmpty { from.title },
            author = dst.author.ifEmpty { from.author },
            privateBook = dst.privateBook || from.privateBook,
            pinned = dst.pinned || from.pinned,
        )
        val isEmpty = merged.collection.isEmpty() && merged.tags.isEmpty() &&
            merged.title.isEmpty() && merged.author.isEmpty() &&
            !merged.privateBook && !merged.pinned
        return Result(if (isEmpty) null else merged, true)
    }
}
