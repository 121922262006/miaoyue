package com.dsh.comic.source

/**
 * 引擎产出/消费的内容模型。
 *
 * 移植自 comic-forge `engine/lib/src/models/content.dart`（MIT）。
 */

/** 搜索/发现结果条目或书籍详情。 */
data class Book(
    var sourceId: String? = null,
    var name: String = "",
    var author: String = "",
    var kind: String = "",
    var coverUrl: String = "",
    var introduce: String = "",
    var lastChapter: String = "",
    var updateTime: String = "",
    var bookUrl: String = "",
) {
    fun toJson(): MutableMap<String, Any> {
        val m = mutableMapOf<String, Any>()
        sourceId?.let { m["sourceId"] = it }
        m["name"] = name
        if (author.isNotEmpty()) m["author"] = author
        if (kind.isNotEmpty()) m["kind"] = kind
        if (coverUrl.isNotEmpty()) m["coverUrl"] = coverUrl
        if (introduce.isNotEmpty()) m["introduce"] = introduce
        if (lastChapter.isNotEmpty()) m["lastChapter"] = lastChapter
        if (updateTime.isNotEmpty()) m["updateTime"] = updateTime
        if (bookUrl.isNotEmpty()) m["bookUrl"] = bookUrl
        return m
    }

    companion object {
        fun fromJson(j: Map<String, Any?>): Book = Book(
            sourceId = j["sourceId"] as? String,
            name = j["name"] as? String ?: "",
            author = j["author"] as? String ?: "",
            kind = j["kind"] as? String ?: "",
            coverUrl = j["coverUrl"] as? String ?: "",
            introduce = j["introduce"] as? String ?: "",
            lastChapter = j["lastChapter"] as? String ?: "",
            updateTime = j["updateTime"] as? String ?: "",
            bookUrl = j["bookUrl"] as? String ?: "",
        )
    }
}

/** 章节。 */
data class Chapter(
    var title: String = "",
    var url: String = "",
    var coverUrl: String = "",
    var time: String = "",
    var group: String = "",
) {
    fun toJson(): MutableMap<String, Any> {
        val m = mutableMapOf<String, Any>()
        m["title"] = title
        if (url.isNotEmpty()) m["url"] = url
        if (coverUrl.isNotEmpty()) m["coverUrl"] = coverUrl
        if (time.isNotEmpty()) m["time"] = time
        if (group.isNotEmpty()) m["group"] = group
        return m
    }

    companion object {
        fun fromJson(j: Map<String, Any?>): Chapter = Chapter(
            title = j["title"] as? String ?: "",
            url = j["url"] as? String ?: "",
            coverUrl = j["coverUrl"] as? String ?: "",
            time = j["time"] as? String ?: "",
            group = j["group"] as? String ?: "",
        )
    }
}

/**
 * 一次搜索/发现的分页结果。
 *
 * @param nextPage 下一页 URL（源规则给出 UrlNext 时使用），null 表示无更多。
 */
class Paged<T>(val items: List<T>, val nextPage: String? = null)
