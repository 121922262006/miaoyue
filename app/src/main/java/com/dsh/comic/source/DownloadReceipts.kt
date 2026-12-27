package com.dsh.comic.source

import android.content.Context
import com.dsh.comic.AtomicWrite
import java.io.File
import java.security.MessageDigest

/**
 * 下载回执（A-05）：每章一份，记录**每页图片 URL 摘要 + 落盘字节长度**，以及整章是否已收齐。
 *
 * 为什么只存摘要不存原始 URL：规则源的取图地址常带时效签名（token/expire），
 * 落盘原始 URL 既没用又可能泄露凭据；摘要取稳定身份（`sha256(url)`）。
 *
 * 存储位置：`filesDir/download_receipts/<chapterId>.json`，**不放进章节目录内** ——
 * 章节目录的文件数会被 [com.dsh.comic.ComicCache.registerDir] 当作页数统计，放进去会多算一页。
 *
 * 兼容：旧版无回执的章节目录照旧可读（读取链路不看回执）；只是下次重下时不会被判为「已完整」。
 */
object DownloadReceipts {

    private const val VERSION = 1
    private const val DIR = "download_receipts"

    data class Page(val name: String, val urlHash: String, val size: Long)

    data class Book(val complete: Boolean = false, val pages: List<Page> = emptyList())

    fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { if (!exists()) mkdirs() }

    fun file(ctx: Context, chapterId: String): File = File(dir(ctx), "$chapterId.json")

    /** 稳定身份摘要：`sha256(url)` 小写十六进制。 */
    fun urlHash(url: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    /**
     * 现存文件是否与回执匹配、可复用（跳过重新下载）：
     * 文件名、URL 摘要、字节长度三者全对且文件确实存在、长度 > 0。
     */
    fun matches(file: File, receipt: Page?, url: String): Boolean {
        if (receipt == null) return false
        if (receipt.name != file.name) return false
        if (receipt.urlHash != urlHash(url)) return false
        if (!file.isFile || file.length() <= 0L) return false
        return file.length() == receipt.size
    }

    fun encode(book: Book): String {
        val pages = book.pages.map {
            mapOf("name" to it.name, "urlHash" to it.urlHash, "size" to it.size)
        }
        return Json.encode(
            mapOf(
                "version" to VERSION,
                "complete" to book.complete,
                "pages" to pages,
            )
        )
    }

    /** 解析回执文本；坏 JSON / 缺字段一律丢弃，绝不抛。 */
    fun decode(json: String): Book {
        val root = Json.decodeMap(json) ?: return Book()
        val complete = root["complete"] == true
        val arr = root["pages"] as? List<*> ?: emptyList<Any>()
        val pages = ArrayList<Page>()
        for (v in arr) {
            val m = v as? Map<*, *> ?: continue
            val name = m["name"]?.toString().orEmpty()
            val hash = m["urlHash"]?.toString().orEmpty()
            val size = (m["size"] as? Number)?.toLong() ?: 0L
            if (name.isEmpty() || hash.isEmpty() || size <= 0L) continue
            pages.add(Page(name, hash, size))
        }
        return Book(complete, pages)
    }

    fun load(ctx: Context, chapterId: String): Book = runCatching {
        val f = file(ctx, chapterId)
        if (!f.exists()) return@runCatching Book()
        decode(f.readText())
    }.getOrDefault(Book())

    fun save(ctx: Context, chapterId: String, book: Book) {
        runCatching { AtomicWrite.write(file(ctx, chapterId), encode(book)) }
    }

    fun remove(ctx: Context, chapterId: String) {
        runCatching { file(ctx, chapterId).delete() }
    }
}