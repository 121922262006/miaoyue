package com.dsh.comic

import android.content.Context
import java.util.Locale

/**
 * 页级书签。
 *
 * 与「阅读进度」的区别：进度只有一个位置；书签是一册书内**多个书签点**，
 * 例如给「伏笔/名场面/想回看」标 12 个点。
 *
 * 存储沿用 [Prefs] 里的 SharedPreferences，键按章 key 分册；整库备份本来就导出
 * 全部 SharedPreferences，所以换机备份自然包含书签，不另建同步格式。
 * 页索引 0-based（与 ReaderActivity.current / 进度一致），展示时统一 +1。
 *
 * R48 / C-03：书签条目升级为 `{page, fraction}` —— 条漫一页等于多屏，只记页号只能回到页首；
 * `fraction` 为页内偏移比例（0..[PageProgress.MAX_RATIO]，缺省 0 = 页首）。编码格式：
 * `页号@两位小数比例`（fraction==0 时只写页号，与旧格式完全一致）：
 * `3,12@0.35,20`。旧版纯页号串（`3,5,9`）仍可直接读，缺省 fraction=0；新格式旧版读时
 * 取 `@` 前的页号（[decode] 已兼容）。
 *
 * ⚠ 本类的键是 `page_bookmarks_<comicKey>` 前缀键，按设计不进 `Backup.ALL_GLOBAL_PREFS_KEYS`；
 * 若将来在本类新增确切全局键，须登记该清单并由 `BackupSnapshotKeysTest` 核对。
 */
object PageBookmarks {

    private const val PREFS = "comic_reader"
    private const val PREFIX = "page_bookmarks_"

    /** 一条页级书签：页号（0-based）+ 页内偏移比例（缺省 0）。 */
    data class Entry(val page: Int, val fraction: Float = 0f)

    /** 页面索引编码/解码抽纯逻辑供单测（旧格式，保留兼容）。 */
    fun encode(pages: Collection<Int>): String =
        pages.asSequence().filter { it >= 0 }.distinct().sorted().joinToString(",")

    fun decode(raw: String?): List<Int> = raw.orEmpty()
        .split(',')
        .mapNotNull { tok -> tok.trim().substringBefore('@').toIntOrNull() }
        .filter { it >= 0 }
        .distinct()
        .sorted()

    /** 书签条目编码：`page` 或 `page@0.35`，按页号去重排序（同页后来者覆盖比例）。 */
    fun encodeEntries(entries: Collection<Entry>): String = entries
        .filter { it.page >= 0 }
        .associateBy { it.page }
        .values
        .sortedBy { it.page }
        .joinToString(",") { e ->
            val f = normalizeFraction(e.fraction)
            if (f < 0.01f) e.page.toString()
            else e.page.toString() + "@" + String.format(Locale.US, "%.2f", f)
        }

    /** 书签条目解码：兼容旧纯页号串；非法 token / 负页号丢弃；同页保留比例更靠后的（不重复）。 */
    fun decodeEntries(raw: String?): List<Entry> {
        if (raw.isNullOrBlank()) return emptyList()
        val byPage = LinkedHashMap<Int, Entry>()
        for (tok in raw.split(',')) {
            val t = tok.trim()
            if (t.isEmpty()) continue
            val page = t.substringBefore('@').toIntOrNull() ?: continue
            if (page < 0) continue
            val fracRaw = if (t.contains('@')) t.substringAfter('@').toFloatOrNull() else 0f
            val frac = normalizeFraction(fracRaw ?: 0f)
            val old = byPage[page]
            if (old == null || frac > old.fraction) byPage[page] = Entry(page, frac)
        }
        return byPage.values.sortedBy { it.page }
    }

    /** 比例规范化：夹到 0..[PageProgress.MAX_RATIO]，NaN → 0，保留两位小数避免浮点噪声。 */
    private fun normalizeFraction(f: Float): Float {
        if (f.isNaN()) return 0f
        val clamped = f.coerceIn(0f, PageProgress.MAX_RATIO)
        return (kotlin.math.round(clamped * 100f) / 100f)
    }

    private fun key(comicKey: String) = PREFIX + comicKey

    /** 章内全部书签条目（含页内比例）。 */
    fun entries(ctx: Context, comicKey: String): List<Entry> = decodeEntries(
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key(comicKey), null)
    )

    fun list(ctx: Context, comicKey: String): List<Int> = entries(ctx, comicKey).map { it.page }

    fun contains(ctx: Context, comicKey: String, page: Int): Boolean =
        page >= 0 && entries(ctx, comicKey).any { it.page == page }

    /** 取某页书签的页内比例；没有该书签返回 null。 */
    fun fractionAt(ctx: Context, comicKey: String, page: Int): Float? =
        entries(ctx, comicKey).firstOrNull { it.page == page }?.fraction

    /** 加页书签（页首）；已存在则原样返回，不产生重复项。 */
    fun add(ctx: Context, comicKey: String, page: Int): List<Int> = addAt(ctx, comicKey, page, 0f)

    /** 加页书签并记录页内偏移比例；同页已存在则更新为新的（更靠后的）比例。 */
    fun addAt(ctx: Context, comicKey: String, page: Int, fraction: Float): List<Int> {
        if (page < 0) return list(ctx, comicKey)
        val cur = entries(ctx, comicKey).associateBy { it.page }.toMutableMap()
        val old = cur[page]
        val f = normalizeFraction(fraction)
        if (old == null || f > old.fraction) cur[page] = Entry(page, f)
        save(ctx, comicKey, cur.values.toList())
        return cur.values.map { it.page }.sorted()
    }

    /** 删除页书签；若原本不存在就不写盘。 */
    fun remove(ctx: Context, comicKey: String, page: Int): List<Int> {
        val old = entries(ctx, comicKey)
        val updated = old.filterNot { it.page == page }
        if (updated != old) save(ctx, comicKey, updated)
        return updated.map { it.page }
    }

    /** 切换书签（页首）；返回切换后的状态（true=已加入，false=已移除）。 */
    fun toggle(ctx: Context, comicKey: String, page: Int): Boolean = toggleAt(ctx, comicKey, page, 0f)

    /** 切换书签并携带页内比例；返回切换后的状态（true=已加入，false=已移除）。 */
    fun toggleAt(ctx: Context, comicKey: String, page: Int, fraction: Float): Boolean {
        if (page < 0) return false
        val had = contains(ctx, comicKey, page)
        if (had) remove(ctx, comicKey, page) else addAt(ctx, comicKey, page, fraction)
        return !had
    }

    fun clear(ctx: Context, comicKey: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key(comicKey)).apply()
    }

    private fun save(ctx: Context, comicKey: String, entries: List<Entry>) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = prefs.edit()
        val encoded = encodeEntries(entries)
        if (encoded.isEmpty()) e.remove(key(comicKey))
        else e.putString(key(comicKey), encoded)
        e.apply()
    }
}