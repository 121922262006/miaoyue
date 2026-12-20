package com.dsh.comic

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 订阅源抓取 + 磁盘缓存。
 * - 有缓存且未过期 → 直接读缓存
 * - 抓取失败但有缓存 → 用缓存兜底（离线可读）
 * - 成功后把原始 XML 落盘，供下次离线使用
 */
object FeedRepository {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) ComicReader/0.1"
    private const val TTL_MS = 15 * 60 * 1000L      // 15 分钟内不重复抓

    data class Loaded(
        val feed: Feed,
        val fromCache: Boolean,
        val fetchedAt: Long,
        val error: String? = null
    )

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, "feeds").apply { if (!exists()) mkdirs() }

    private fun hash(url: String): String = Hex.md5(url)

    fun cacheFile(ctx: Context, url: String) = File(dir(ctx), hash(url) + ".xml")
    fun timeFile(ctx: Context, url: String) = File(dir(ctx), hash(url) + ".time")

    fun cachedAt(ctx: Context, url: String): Long =
        timeFile(ctx, url).let { if (it.exists()) it.readText().trim().toLongOrNull() ?: 0L else 0L }

    fun hasCache(ctx: Context, url: String) = cacheFile(ctx, url).let { it.exists() && it.length() > 0 }

    /** 缓存新鲜度判定：有时间戳、不是未来时间戳，且距今未超 TTL（`<` 边界，过期/未来都不算新鲜）。纯函数，可 JVM 单测。 */
    internal fun isFresh(cachedAtMs: Long, now: Long, ttlMs: Long): Boolean =
        cachedAtMs > 0 && now >= cachedAtMs && now - cachedAtMs < ttlMs

    /** 清空全部订阅缓存，返回释放的字节数 */
    fun clearCache(ctx: Context): Long {
        var total = 0L
        dir(ctx).listFiles()?.forEach { total += it.length(); it.delete() }
        return total
    }

    fun cacheBytes(ctx: Context): Long =
        dir(ctx).listFiles()?.sumOf { it.length() } ?: 0L

    fun cacheCount(ctx: Context): Int =
        dir(ctx).listFiles()?.count { it.name.endsWith(".xml") } ?: 0

    suspend fun load(ctx: Context, url: String, force: Boolean = false): Loaded =
        withContext(Dispatchers.IO) {
            val f = cacheFile(ctx, url)
            val at = cachedAt(ctx, url)
            val fresh = isFresh(at, System.currentTimeMillis(), TTL_MS)

            if (!force && fresh && f.exists()) {
                runCatching { f.inputStream().use { RssParser.parse(it) } }.getOrNull()?.let {
                    return@withContext Loaded(it, true, at)
                }
            }

            try {
                val bytes = httpGet(url)
                // 原子写：中途被杀/断电会留下截断的坏 XML，下次 TTL 内命中 fresh 分支再 parse 就炸
                AtomicWrite.writeBytes(f, bytes)
                AtomicWrite.write(timeFile(ctx, url), System.currentTimeMillis().toString())
                val feed = bytes.inputStream().use { RssParser.parse(it) }
                Loaded(feed, false, System.currentTimeMillis())
            } catch (e: Exception) {
                // 抓取失败 → 有缓存就用缓存
                if (f.exists()) {
                    runCatching { f.inputStream().use { RssParser.parse(it) } }.getOrNull()?.let {
                        return@withContext Loaded(it, true, at, "网络失败，显示缓存：${e.message}")
                    }
                }
                Loaded(Feed("加载失败", url, "", emptyList()), false, 0, e.message ?: "网络错误")
            }
        }

    private fun httpGet(url: String): ByteArray {
        var u = url
        var redirects = 0
        while (true) {
            val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, */*")
                setRequestProperty("Accept-Encoding", "gzip")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrEmpty() || ++redirects > 5) throw Exception("重定向异常")
                u = if (loc.startsWith("http")) loc else URL(URL(u), loc).toString()
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw Exception("HTTP $code")
            }
            val raw = conn.inputStream.use { it.readBytes() }
            val enc = conn.getHeaderField("Content-Encoding") ?: ""
            conn.disconnect()
            return if (enc.contains("gzip", true)) gunzip(raw) else raw
        }
    }

    private fun gunzip(b: ByteArray): ByteArray =
        java.util.zip.GZIPInputStream(b.inputStream()).use { it.readBytes() }
}
