package com.dsh.comic

import com.dsh.comic.source.Chapter

/**
 * 章节过渡页的纯逻辑。
 *
 * ## 要解决的问题
 * 现在"读完一章"只有一句「已经是最后一页了」，想继续只能退到详情页、找下一章、
 * 再点一次（还要等抓取）——追更场景里这条链路每章都要走一遍。
 *
 * ## 为什么不做"无缝跨章滚动"
 * 那是架构级改动（阅读器会话/进度/书签全按"单一文件"建索引），
 * 本轮做的是**过渡卡**：读到本章末尾弹一张卡，「上一章/下一章」一键切换（没缓存就先抓）。
 * 语义边界清晰，不动阅读器的会话模型。
 *
 * ## 这里管什么
 * 目录与当前章位置 → 前后邻居；以及过渡卡上的文案。**不碰网络、不碰 Android**，
 * 抓章/打开下一章由 ReaderActivity 做，于是这套判断能直接单测。
 */
object ChapterNav {

    /** 阅读器只需要"标题 + 定位 url"，封面/时间/分组不进 Intent（Intent 有 1MB 事务上限）。 */
    data class Ch(val title: String, val url: String)

    /** 当前章在目录里的位置与前后邻居；[index] < 0 表示"不知道在哪儿"（目录对不上）。 */
    data class Nav(val index: Int, val total: Int, val prev: Ch?, val next: Ch?)

    fun nav(list: List<Ch>, index: Int): Nav {
        if (list.isEmpty()) return Nav(-1, 0, null, null)
        val i = index.coerceIn(0, list.size - 1)
        return Nav(
            index = i,
            total = list.size,
            prev = if (i > 0) list[i - 1] else null,
            next = if (i < list.size - 1) list[i + 1] else null,
        )
    }

    /** 目录 → Intent 里的紧凑 JSON。 */
    fun toJson(list: List<Ch>): String {
        val arr = org.json.JSONArray()
        for (c in list) {
            arr.put(org.json.JSONObject().apply {
                put("t", c.title)
                put("u", c.url)
            })
        }
        return arr.toString()
    }

    /** 坏数据返回空表：阅读器宁可没有过渡卡，也不能因为 Intent 里一段脏 JSON 起不来。 */
    fun parse(json: String?): List<Ch> {
        if (json.isNullOrBlank()) return emptyList()
        val out = ArrayList<Ch>()
        runCatching {
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("u")
                if (url.isBlank()) continue
                out.add(Ch(o.optString("t"), url))
            }
        }
        return out
    }

    fun fromChapters(chapters: List<Chapter>): List<Ch> = chapters.map { Ch(it.title, it.url) }

    /** 过渡卡主文案。 */
    fun cardLine(nav: Nav): String = when {
        nav.index < 0 || nav.total <= 0 -> "本章已读完"
        else -> "第 ${nav.index + 1}/${nav.total} 章 · 已读完"
    }

    /** 按钮文案：带邻居标题（太长截断，按钮宽度有限）；邻居标题为空时只留前缀，不挂冒号。 */
    fun buttonLabel(prefix: String, ch: Ch?): String {
        val title = if (ch == null) "" else ellipsis(ch.title)
        return if (title.isBlank()) prefix else "$prefix：$title"
    }

    /** 标题截断（按字符数，中文场景够用；不做省略号对齐那种花活）。 */
    fun ellipsis(title: String, max: Int = 12): String {
        val t = title.trim()
        return if (t.length <= max) t else t.take(max) + "…"
    }
}
