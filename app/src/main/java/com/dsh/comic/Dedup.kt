package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap

/**
 * 重复书检测（P1-⑬）。
 *
 * 思路：用**首图的感知哈希**判断「是不是同一本」。
 * 为什么不用文件名/体积：同一本漫画在不同来源下的文件名五花八门（`[汉化组] 第01话.cbz`
 * vs `vol01.zip`），而体积也会因为重新打包而不同；首图指纹能跨命名对上。
 *
 * ⚠ 0L 是「无效」：退化输入（尺寸不合法）与**纯色页**都会算出 0，
 * 拿它比较会让所有空白页互相配成一对。所以 [hashOf] 对纯色/空白返回 0L，
 * 调用方（[findGroups]）必须跳过 0。
 */
object Dedup {

    /** 距离 ≤ 此值判为同一本（经验值：同源扰动 ≤6，结构不同 ≥16） */
    const val THRESHOLD = 8

    /** 位图 → 灰度数组（每像素 0..255）。取亮度近似：0.299R+0.587G+0.114B。 */
    fun grayOf(bmp: Bitmap): IntArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            out[i] = (r * 299 + g * 587 + b * 114) / 1000
        }
        return out
    }

    /**
     * 一张图的感知哈希；**纯色/空白页返回 0L**（表示「指纹无效，别拿去配对」）。
     */
    fun hashOf(bmp: Bitmap): Long {
        val gray = grayOf(bmp)
        val h = PerceptualHash.dHash(gray, bmp.width, bmp.height)
        // 全 0 说明每行相邻像素都一样 → 纯色/空白页，指纹没有区分度
        return if (h == 0L) 0L else h
    }

    /** 首图哈希（走封面加载器，拿到的是小图，正好适合 dHash）。失败返回 0L。 */
    fun firstPageHash(ctx: Context, comic: Comic): Long {
        val bmp = runCatching { CoverLoader.load(ctx, comic, CoverLoader.HASH_COVER_SIZE) }.getOrNull()
            ?: return 0L
        return runCatching { hashOf(bmp) }.getOrDefault(0L)
    }

    data class Group(
        /** 保留的那本（最早导入的） */
        val keep: ComicCache.Entry,
        /** 判定为重复的 */
        val dups: List<Pair<ComicCache.Entry, Int>>,
    )

    /**
     * 给还没有指纹的缓存条目补算（已算过的跳过）。
     *
     * @param only 只处理这些条目（传 null = 全部）。私密库审计（2026-10-17 残留②）：
     *   调用方在锁定态传 [PrivateShelf.visibleEntries] —— 否则进度条的 `done/total`
     *   和「本次新算 N 本指纹」的 N 会把隐藏副本算进去，和可见书架数对不上，
     *   等于从侧面报出"还有几本看不见的书"。报数口径与动作集合必须一致。
     * @param onProgress 已处理数量回调（给 UI 显示进度用）
     * @return 本次新算了几本
     */
    fun ensureHashes(ctx: Context, only: List<ComicCache.Entry>? = null, onProgress: ((Int, Int) -> Unit)? = null): Int {
        val all = only ?: ComicCache.list(ctx)
        val todo = all.filter { it.dhash.isEmpty() }
        var done = 0
        for (e in todo) {
            val comic = ComicCache.toComic(ctx, e)
            val h = firstPageHash(ctx, comic)
            if (h != 0L) ComicCache.updateMeta(ctx, e.id, dhash = PerceptualHash.toHex(h))
            done++
            onProgress?.invoke(done, todo.size)
        }
        return done
    }

    /**
     * 找重复组：同一组里保留**最早导入**的那本，其余列为可删。
     *
     * 只比对指纹有效的条目（0 跳过）。同一组内按「页数是否接近」排序：
     * ⚠ 首图指纹有个已知局限——**两本不同的书可能共用同一张封面**
     * （出版社通用封面、样张、我的合成测试图就是这种情况）。
     * 所以这里把页数差也带出来给用户判断，页数接近的排在前面（更可能是真重复）。
     */
    fun findGroups(ctx: Context): List<Group> {
        val entries = ComicCache.list(ctx).mapNotNull { e ->
            val h = PerceptualHash.fromHex(e.dhash)
            if (h == null || h == 0L) null else e to h
        }.sortedBy { it.first.addedAt }

        val groups = ArrayList<Group>()
        val used = HashSet<String>()
        for ((e, h) in entries) {
            if (e.id in used) continue
            val dups = ArrayList<Pair<ComicCache.Entry, Int>>()
            for ((o, oh) in entries) {
                if (o.id == e.id || o.id in used) continue
                val d = PerceptualHash.hamming(h, oh)
                if (d <= THRESHOLD) {
                    dups.add(o to d)
                    used.add(o.id)
                }
            }
            if (dups.isNotEmpty()) {
                used.add(e.id)
                groups.add(Group(e, dups.sortedBy { pageCountGap(e, it.first) }))
            }
        }
        return groups
    }

    /** 页数差（相对值）；页数未知（0）时给一个中间值，不参与排序歧视 */
    private fun pageCountGap(a: ComicCache.Entry, b: ComicCache.Entry): Int {
        if (a.pageCount <= 0 || b.pageCount <= 0) return 100
        // ⚠ 用整数乘法比较、不要先除再截断：`abs*100/max` 截断后会把 26% 算成 20%，
        //   白白放宽"页数接近"的窗口 —— 而这个窗口直接决定"要不要问用户"，
        //   放宽的方向恰好是危险的那一侧（少问一次 = 可能误删）。
        val diff = kotlin.math.abs(a.pageCount - b.pageCount).toLong() * 100
        return (diff / maxOf(a.pageCount, b.pageCount)).toInt()
    }

    /** 精确版（不截断）：给出"是否在 [percent]% 以内"的判定，供 [pagesLookSame] 使用 */
    private fun gapWithin(a: ComicCache.Entry, b: ComicCache.Entry, percent: Int): Boolean {
        if (a.pageCount <= 0 || b.pageCount <= 0) return false
        val diff = kotlin.math.abs(a.pageCount - b.pageCount).toLong() * 100
        return diff <= percent.toLong() * maxOf(a.pageCount, b.pageCount)
    }

    /** 页数是否接近（差距 ≤20%）——用来提醒用户「这个大概率是真重复」 */
    fun pagesLookSame(a: ComicCache.Entry, b: ComicCache.Entry): Boolean = gapWithin(a, b, 20)

    /**
     * 组内**页数接近**的那些 dup（这些才是可以放心批量删的）。
     *
     * 为什么不要求"整组都接近"：一本共用封面的假重复会连累同组里真正的重复本，
     * 让用户连"确认过的真重复"都删不掉。改成按本判定后，
     * 批量删除只删高置信度的那些，剩下的明确告诉用户"已跳过，请逐个看"。
     */
    fun confidentDups(g: Group): List<Pair<ComicCache.Entry, Int>> =
        g.dups.filter { pagesLookSame(g.keep, it.first) }

    /**
     * 这一组是不是**高置信度**的重复（组内每一本都与"保留的那本"页数接近）。'
     *
     * 用途：批量删除时**只默认勾选高置信度的组**。
     * 原因：首图指纹有个已知局限 —— 两本不同的书可能共用同一张封面/扉页
     * （出版社通用封面、汉化组扉页、样张）。这类假重复一旦被批量删掉，
     * 应用私有目录里的离线副本就没了；如果原来源已经不在线（网盘/授权被回收），
     * 那就是**永久丢失**。所以低置信度的组必须让用户逐个确认。
     */
    fun confident(g: Group): Boolean = g.dups.all { pagesLookSame(g.keep, it.first) }

    /** 重复组摘要文本（给对话框用）。带上页数，让用户能分辨「共用封面」的假重复。 */
    fun describe(g: Group): String {
        val names = g.dups.joinToString("\n") { (e, d) ->
            val pages = if (e.pageCount > 0) "${e.pageCount} 页" else "页数未知"
            val same = if (pagesLookSame(g.keep, e)) "页数接近" else "⚠ 页数差很多"
            "　• ${e.title}（封面差异 $d · $pages · $same）"
        }
        val keepPages = if (g.keep.pageCount > 0) "${g.keep.pageCount} 页" else "页数未知"
        return "保留：${g.keep.title}（$keepPages）\n疑似同一本：\n$names"
    }
}
