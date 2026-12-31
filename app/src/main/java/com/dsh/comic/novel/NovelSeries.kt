package com.dsh.comic.novel

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.util.Locale

/**
 * R65 / D-08 一期：小说系列元数据解析 + 手动归组数据模型。
 *
 * - 自动归组只读 EPUB（calibre / EPUB3 belongs-to-collection）与 FB2（sequence）元数据；
 * - 手动归组（合并 / 移出 / 组内卷序）独立存 JSON，损坏记录整条拒绝、不影响阅读数据；
 * - 进度 / 书签仍按单本 `novel.id`，归组只是展示层覆盖。
 */
object NovelSeries {

    data class Meta(val name: String, val index: Double = 0.0)

    const val MAX_NAME_LEN = 80

    /** 清洗系列名：去控制字符、压缩空白、去首尾空白、截断 80 字；空串表示无系列。 */
    fun cleanName(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder()
        var prevSpace = false
        for (ch in raw) {
            val c = if (ch.code < 0x20 || ch.code == 0x7F) ' ' else ch
            val space = c.isWhitespace()
            if (space) {
                if (sb.isNotEmpty() && !prevSpace) sb.append(' ')
                prevSpace = true
            } else {
                sb.append(c)
                prevSpace = false
            }
        }
        val s = sb.toString().trim()
        return if (s.length > MAX_NAME_LEN) s.substring(0, MAX_NAME_LEN).trim() else s
    }

    /** 卷序：解析为非负有限数，失败回退 0.0（表示未提供卷序，排序时排在同系列末尾）。 */
    fun cleanIndex(raw: String?): Double {
        val v = raw?.trim()?.toDoubleOrNull() ?: return 0.0
        return if (v.isFinite() && v >= 0.0) v else 0.0
    }

    fun groupKey(name: String): String = cleanName(name).lowercase(Locale.ROOT)

    /** EPUB OPF 元数据：优先 calibre:series / calibre:series_index，其次 EPUB3 belongs-to-collection + group-position。 */
    fun parseEpub(opf: Element): Meta? {
        val metas = NovelXml.allByLocal(opf, "meta")
        var name = ""
        var index = 0.0
        for (m in metas) {
            when (NovelXml.attr(m, "name")?.lowercase(Locale.ROOT)) {
                "calibre:series" -> name = cleanName(NovelXml.attr(m, "content"))
                "calibre:series_index" -> index = cleanIndex(NovelXml.attr(m, "content"))
            }
        }
        if (name.isEmpty()) {
            val coll = metas.firstOrNull {
                NovelXml.attr(it, "property")?.equals("belongs-to-collection", ignoreCase = true) == true
            }
            if (coll != null) {
                name = cleanName(coll.text())
                val id = NovelXml.attr(coll, "id")
                if (!id.isNullOrBlank()) {
                    val pos = metas.firstOrNull {
                        NovelXml.attr(it, "refines") == "#$id" &&
                            NovelXml.attr(it, "property")?.equals("group-position", ignoreCase = true) == true
                    }?.text()
                    if (pos != null) index = cleanIndex(pos)
                }
            }
        }
        return if (name.isEmpty()) null else Meta(name, index)
    }

    /** FB2：`<title-info><sequence name="系列" number="卷序"/>`。 */
    fun parseFb2(ti: Element?): Meta? {
        val seq = ti?.let { NovelXml.firstByLocal(it, "sequence") } ?: return null
        val name = cleanName(NovelXml.attr(seq, "name"))
        if (name.isEmpty()) return null
        return Meta(name, cleanIndex(NovelXml.attr(seq, "number")))
    }

    /** 一本小说在书架归组视图中的一行。 */
    data class Entry(
        val novel: Novel,
        val group: String,
        val order: Double,
        val manual: Boolean,
    )

    /**
     * 计算展示顺序：同一组（自动系列名或手动归组名）内按卷序升序（缺卷序排后、同序按标题/ID），
     * 组按名称聚合后按「组内最小卷序 / 组名」排序；未归组书籍按原顺序排在最后。
     */
    fun arrange(novels: List<Novel>, grouping: Grouping = Grouping.EMPTY): List<Entry> {
        val out = ArrayList<Entry>(novels.size)
        val ungrouped = ArrayList<Entry>()
        for (n in novels) {
            val manual = grouping.groupFor(n.id)
            val auto = cleanName(n.series)
            if (manual != null) {
                out.add(Entry(n, manual, n.seriesIndex, true))
            } else if (auto.isNotEmpty()) {
                out.add(Entry(n, auto, n.seriesIndex, false))
            } else {
                ungrouped.add(Entry(n, "", 0.0, false))
            }
        }
        val grouped = out.groupBy { groupKey(it.group) }
            .values
            .sortedWith(compareBy(
                { g -> g.minOfOrNull { it.order } ?: Double.MAX_VALUE },
                { g -> groupKey(g.first().group) },
            ))
            .flatMap { g ->
                g.sortedWith(compareBy(
                    { e -> if (e.order > 0.0) 0 else 1 },
                    { e -> e.order },
                    { e -> e.novel.title },
                    { e -> e.novel.id },
                ))
            }
        return grouped + ungrouped
    }

    /** 手动归组表（展示层覆盖，不改单本文件/进度）。 */
    class Grouping(groups: Map<String, List<String>>) {
        private val byBook: Map<String, String>
        private val groupsMap: Map<String, List<String>>

        init {
            val norm = LinkedHashMap<String, List<String>>()
            val book = HashMap<String, String>()
            for ((rawName, rawIds) in groups) {
                val name = cleanName(rawName)
                if (name.isEmpty()) continue
                val ids = rawIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (ids.isEmpty()) continue
                val kept = ids.filter { book.put(it, name) == null }
                if (kept.isNotEmpty()) norm[name] = kept
            }
            groupsMap = norm
            byBook = book
        }

        val size: Int get() = groupsMap.size
        fun names(): List<String> = groupsMap.keys.toList()
        fun idsOf(name: String): List<String> = groupsMap[cleanName(name)].orEmpty()
        fun groupFor(bookId: String): String? = byBook[bookId]
        fun toMap(): Map<String, List<String>> = groupsMap

        /** 把 [ids] 合并进 [name] 组（从原组移出；重复 id 去重）；空名或空 ids 返回原表。 */
        fun assign(name: String, ids: List<String>): Grouping {
            val clean = cleanName(name)
            val list = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (clean.isEmpty() || list.isEmpty()) return this
            val next = LinkedHashMap<String, List<String>>()
            for ((k, v) in groupsMap) next[k] = v
            val set = list.toHashSet()
            // 先从其他组移除
            for (k in next.keys.toList()) {
                val remain = next[k].orEmpty().filter { it !in set }
                if (remain.isEmpty()) next.remove(k) else next[k] = remain
            }
            val cur = next[clean].orEmpty().toMutableList()
            for (id in list) if (id !in cur) cur.add(id)
            next[clean] = cur
            return Grouping(next)
        }

        /** 移出若干本书；空组自动删除。 */
        fun remove(ids: List<String>): Grouping {
            if (ids.isEmpty()) return this
            val drop = ids.toHashSet()
            val next = LinkedHashMap<String, List<String>>()
            for ((k, v) in groupsMap) {
                val remain = v.filter { it !in drop }
                if (remain.isNotEmpty()) next[k] = remain
            }
            return Grouping(next)
        }

        companion object {
            val EMPTY = Grouping(emptyMap())
            fun of(vararg groups: Pair<String, List<String>>): Grouping = Grouping(mapOf(*groups))
        }
    }

    /** 手动归组表 JSON 编解码：根损坏返回 null（调用方回退单本），单条坏记录跳过而不清空其他组。 */
    object GroupingCodec {
        const val VERSION = 1

        fun encode(g: Grouping): String {
            val arr = JSONArray()
            for ((name, ids) in g.toMap()) {
                arr.put(JSONObject().apply {
                    put("name", name)
                    put("ids", JSONArray(ids))
                })
            }
            return JSONObject().apply {
                put("version", VERSION)
                put("groups", arr)
            }.toString()
        }

        fun decode(text: String?): Grouping? {
            if (text.isNullOrBlank()) return Grouping.EMPTY
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
            if (root.optInt("version", 0) != VERSION) return null
            val arr = root.optJSONArray("groups") ?: return null
            val map = LinkedHashMap<String, List<String>>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = cleanName(o.optString("name"))
                val idsArr = o.optJSONArray("ids") ?: continue
                if (name.isEmpty()) continue
                val ids = ArrayList<String>(idsArr.length())
                for (j in 0 until idsArr.length()) {
                    val id = idsArr.optString(j).trim()
                    if (id.isNotEmpty()) ids.add(id)
                }
                if (ids.isNotEmpty()) map[name] = ids
            }
            return Grouping(map)
        }
    }
}
