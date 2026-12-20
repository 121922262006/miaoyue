package com.dsh.comic

import android.content.Context

/**
 * 页级书签。
 *
 * 与「阅读进度」的区别：进度只有一个位置；书签是一册书内**多个页索引**，
 * 例如给「伏笔/名场面/想回看」标 12 个点。
 *
 * 存储沿用 [Prefs] 里的 SharedPreferences，键按 comic key 分册；整库备份本来就导出
 * 全部 SharedPreferences，所以换机备份自然包含书签，不另建同步格式。
 * 页索引 0-based（与 ReaderActivity.current / 进度一致），展示时统一 +1。
 *
 * ⚠ 本类的键是 `page_bookmarks_<comicKey>` 前缀键，按设计不进 `Backup.ALL_GLOBAL_PREFS_KEYS`；
 * 若将来在本类新增确切全局键，须登记该清单并由 `BackupSnapshotKeysTest` 核对。
 */
object PageBookmarks {

    private const val PREFS = "comic_reader"
    private const val PREFIX = "page_bookmarks_"

    /** 页面索引编码/解码抽纯逻辑供单测。 */
    fun encode(pages: Collection<Int>): String =
        pages.asSequence().filter { it >= 0 }.distinct().sorted().joinToString(",")

    fun decode(raw: String?): List<Int> = raw.orEmpty()
        .split(',')
        .mapNotNull { it.trim().toIntOrNull() }
        .filter { it >= 0 }
        .distinct()
        .sorted()

    private fun key(comicKey: String) = PREFIX + comicKey

    fun list(ctx: Context, comicKey: String): List<Int> = decode(
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key(comicKey), null)
    )

    fun contains(ctx: Context, comicKey: String, page: Int): Boolean =
        page >= 0 && list(ctx, comicKey).binarySearch(page) >= 0

    /** 加页书签；已存在则原样返回，不产生重复项。 */
    fun add(ctx: Context, comicKey: String, page: Int): List<Int> {
        if (page < 0) return list(ctx, comicKey)
        val updated = (list(ctx, comicKey) + page).distinct().sorted()
        save(ctx, comicKey, updated)
        return updated
    }

    /** 删除页书签；若原本不存在就不写盘。 */
    fun remove(ctx: Context, comicKey: String, page: Int): List<Int> {
        val old = list(ctx, comicKey)
        val updated = old.filterNot { it == page }
        if (updated != old) save(ctx, comicKey, updated)
        return updated
    }

    /** 切换书签；返回切换后的状态（true=已加入，false=已移除）。 */
    fun toggle(ctx: Context, comicKey: String, page: Int): Boolean {
        if (page < 0) return false
        val had = contains(ctx, comicKey, page)
        if (had) remove(ctx, comicKey, page) else add(ctx, comicKey, page)
        return !had
    }

    fun clear(ctx: Context, comicKey: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key(comicKey)).apply()
    }

    private fun save(ctx: Context, comicKey: String, pages: List<Int>) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = prefs.edit()
        if (pages.isEmpty()) e.remove(key(comicKey))
        else e.putString(key(comicKey), encode(pages))
        e.apply()
    }
}
