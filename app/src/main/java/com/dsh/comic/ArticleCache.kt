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

    private fun key(guid: String): String =
        MessageDigest.getInstance("MD5").digest(guid.toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun file(ctx: Context, guid: String) = File(dir(ctx), key(guid) + ".html")

    fun has(ctx: Context, guid: String): Boolean =
        guid.isNotEmpty() && file(ctx, guid).let { it.exists() && it.length() > 0 }

    /** 保存正文；内容为空则不写。返回是否新写入 */
    fun save(ctx: Context, guid: String, html: String): Boolean {
        if (guid.isEmpty() || html.isBlank()) return false
        val f = file(ctx, guid)
        val existed = f.exists() && f.length() > 0
        runCatching { AtomicWrite.write(f, html) }
        return !existed
    }

    fun load(ctx: Context, guid: String): String? {
        val f = file(ctx, guid)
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

    /** 删除超过 days 天的正文缓存，返回删除篇数 */
    fun deleteOlderThan(ctx: Context, days: Int): Int {
        if (days <= 0) return 0
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        var n = 0
        dir(ctx).listFiles()?.forEach {
            if (it.lastModified() < cutoff) { it.delete(); n++ }
        }
        return n
    }
}
