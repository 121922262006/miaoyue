package com.dsh.comic

import com.dsh.comic.source.Json
import org.json.JSONArray
import org.json.JSONObject

/**
 * 书架合集/标签的**编解码**（纯逻辑，抽出来好写单测）。
 *
 * 为什么要单独抽：这份数据在 `files/shelf_meta.json` 里长期存在，
 * 用户手改、跨版本升级、被备份恢复工具搬运都可能发生——
 * 解析必须对「缺字段/多字段/坏 JSON」全部容错，绝不能因为一条脏数据让整个书架崩掉。
 */
object ShelfMetaCodec {

    const val VERSION = 1

    fun decode(text: String?): Map<String, ShelfMeta.Meta> {
        if (text.isNullOrBlank()) return emptyMap()
        val root = runCatching { Json.decode(text) as? Map<*, *> }.getOrNull() ?: return emptyMap()
        val books = root["books"] as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, ShelfMeta.Meta>()
        for ((k, v) in books) {
            val key = k?.toString() ?: continue
            if (key.isEmpty()) continue
            val m = v as? Map<*, *> ?: continue
            val col = m["collection"]?.toString()?.trim() ?: ""
            val title = m["title"]?.toString()?.trim() ?: ""
            val author = m["author"]?.toString()?.trim() ?: ""
            val tags = (m["tags"] as? List<*>)
                ?.mapNotNull { it?.toString()?.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?: emptyList()
            // 两侧都空的条目直接丢掉：文件里不留「空记录」，避免越滚越大
            if (col.isNotEmpty() || tags.isNotEmpty() || title.isNotEmpty() || author.isNotEmpty()) {
                out[key] = ShelfMeta.Meta(col, tags, title, author)
            }
        }
        return out
    }

    fun encode(map: Map<String, ShelfMeta.Meta>): String {
        val books = JSONObject()
        for ((k, m) in map) {
            if (k.isEmpty()) continue
            if (m.collection.isEmpty() && m.tags.isEmpty() && m.title.isEmpty() && m.author.isEmpty()) continue
            books.put(
                k,
                JSONObject().apply {
                    if (m.collection.isNotEmpty()) put("collection", m.collection)
                    if (m.tags.isNotEmpty()) put("tags", JSONArray(m.tags))
                    if (m.title.isNotEmpty()) put("title", m.title)
                    if (m.author.isNotEmpty()) put("author", m.author)
                }
            )
        }
        return JSONObject().apply {
            put("version", VERSION)
            put("books", books)
        }.toString()
    }
}
