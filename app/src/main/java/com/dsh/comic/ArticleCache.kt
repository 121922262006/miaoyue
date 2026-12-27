package com.dsh.comic

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * 文章正文的离线缓存。
 *
 * 缓存的是**订阅源自己发布出来的内容**（RSS/Atom 的 content 或 description），
 * 不去抓取原站页面 —— 所以离线能看的，就是订阅源本来愿意给的内容。
 */
object ArticleCache {

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, "articles").apply { if (!exists()) mkdirs() }

    private fun key(guid: String): String = Hex.md5(guid)

    fun file(ctx: Context, guid: String) = File(dir(ctx), key(guid) + ".html")

    fun has(ctx: Context, guid: String): Boolean =
        guid.isNotEmpty() && file(ctx, guid).let { it.exists() && it.length() > 0 }

    /** 保存前置判定：guid 为空或正文是空白则不写。 */
    internal fun shouldSkipSave(guid: String, html: String): Boolean =
        guid.isEmpty() || html.isBlank()

    /** 已存在非空文件不算新写入；返回是否本次新落盘。 */
    internal fun isNewWrite(existed: Boolean): Boolean = !existed

    /** 保存正文；内容为空则不写。返回是否新写入 */
    fun save(ctx: Context, guid: String, html: String): Boolean = saveIn(dir(ctx), guid, html)

    /** 保存正文到指定目录（与 Context 解耦，便于 JVM 临时目录桩测试）。 */
    internal fun saveIn(dir: File, guid: String, html: String): Boolean {
        if (shouldSkipSave(guid, html)) return false
        val f = File(dir, key(guid) + ".html")
        val existed = f.exists() && f.length() > 0
        // R27：旧实现忽略 AtomicWrite 的返回值，写盘失败（如目标是目录/IO 错）也报"新落盘"，
        // 调用方据此以为已缓存。只有真正写入成功且此前不是非空文件才算新写入。
        val ok = runCatching { AtomicWrite.write(f, html) }.getOrDefault(false)
        return ok && isNewWrite(existed)
    }

    fun load(ctx: Context, guid: String): String? = loadIn(dir(ctx), guid)

    /** 从指定目录读正文（与 Context 解耦）；缺失 / 空文件 / 读坏返 null。 */
    internal fun loadIn(dir: File, guid: String): String? {
        // R27：与 has()/save 对齐，空 guid 不参与哈希查缓存
        if (guid.isEmpty()) return null
        val f = File(dir, key(guid) + ".html")
        if (!f.exists() || f.length() == 0L) return null
        return runCatching { f.readText() }.getOrNull()
    }

    fun count(ctx: Context): Int = dir(ctx).listFiles()?.count { it.name.endsWith(".html") } ?: 0

    fun bytes(ctx: Context): Long = dir(ctx).listFiles()?.sumOf { it.length() } ?: 0L

    fun clear(ctx: Context): Long {
        var total = 0L
        dir(ctx).listFiles()?.forEach { total += it.length(); it.delete() }
        return total
    }

    /**
     * 清理截止毫秒：`days <= 0` 返回 null（不清理）；否则按 `now - days 天` 计算。
     * 抽成纯函数便于 JVM 断言截止点，文件 IO 仍留在 [deleteOlderThan]。
     */
    internal fun cutoffMillis(days: Int, now: Long = System.currentTimeMillis()): Long? =
        if (days <= 0) null else now - days * 86_400_000L

    /** 删除超过 days 天的正文缓存，返回删除篇数 */
    fun deleteOlderThan(ctx: Context, days: Int): Int = deleteOlderThanIn(dir(ctx), days)

    /** 清理指定目录下超龄条目（与 Context 解耦）；`days <= 0` 不删，缺失目录不崩。 */
    internal fun deleteOlderThanIn(dir: File, days: Int, now: Long = System.currentTimeMillis()): Int {
        val cutoff = cutoffMillis(days, now) ?: return 0
        var n = 0
        dir.listFiles()?.forEach {
            // R27：只处理普通文件，且只在真正删除成功时计数（目录/占用文件删除失败不再虚报）
            if (it.isFile && it.lastModified() < cutoff && it.delete()) n++
        }
        return n
    }
}
