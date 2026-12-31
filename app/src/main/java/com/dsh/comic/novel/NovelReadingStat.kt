package com.dsh.comic.novel

/**
 * R63 / D-07：小说阅读字数的「章 + 字符区间」去重纯逻辑（可单测）。
 *
 * 口径：同一自然日内，同一章已看过的字符区间不重复计数；隔天重新开始计。
 * 持久化按天存一份紧凑编码（[encode]/[decode]），坏数据容错不崩。
 */
object NovelReadingStat {

    /** 章内可见区间 `[start, end)`（原始正文字符下标）。 */
    data class Segment(val chapter: Int, val start: Int, val end: Int)

    /** [add] 结果：本次新增字数 + 合并后的区间列表（按章、起点升序）。 */
    data class Merged(val added: Int, val ranges: List<Segment>)

    private fun valid(s: Segment): Boolean = s.chapter >= 0 && s.start >= 0 && s.end > s.start

    private fun length(s: Segment): Int = if (valid(s)) s.end - s.start else 0

    /** 规范化：丢弃非法区间，同章内重叠或首尾相接的区间合并。 */
    fun normalize(ranges: List<Segment>): List<Segment> {
        val vs = ranges.filter { valid(it) }.sortedWith(compareBy({ it.chapter }, { it.start }, { it.end }))
        if (vs.isEmpty()) return emptyList()
        val out = ArrayList<Segment>(vs.size)
        var cur = vs[0]
        for (i in 1 until vs.size) {
            val n = vs[i]
            if (n.chapter == cur.chapter && n.start <= cur.end) {
                cur = Segment(cur.chapter, cur.start, maxOf(cur.end, n.end))
            } else {
                out.add(cur)
                cur = n
            }
        }
        out.add(cur)
        return out
    }

    /** 区间列表覆盖的总字数（去重后的并集长度）。 */
    fun totalChars(ranges: List<Segment>): Int = normalize(ranges).sumOf { it.end - it.start }

    /**
     * 记录一段可见区间：返回本次去重后真正新增的字数，以及合并后的完整区间列表。
     * 非法 / 空区间不产生新增，原样返回规范化后的旧区间。
     */
    fun add(ranges: List<Segment>, incoming: Segment): Merged {
        val before = normalize(ranges)
        if (!valid(incoming)) return Merged(0, before)
        val after = normalize(before + incoming)
        return Merged(totalChars(after) - totalChars(before), after)
    }

    /** 编码为 `章:起-止;章:起-止`（规范化、不保留非法项）；空列表返回空串。 */
    fun encode(ranges: List<Segment>): String =
        normalize(ranges).joinToString(";") { "${it.chapter}:${it.start}-${it.end}" }

    /** 解码：坏段 / 缺字段 / 负数 / 起止颠倒一律跳过，不抛异常。 */
    fun decode(raw: String?): List<Segment> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<Segment>()
        for (part in raw.split(';')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val colon = p.indexOf(':')
            if (colon <= 0) continue
            val dash = p.indexOf('-', colon + 1)
            if (dash <= colon + 1) continue
            val ch = p.substring(0, colon).toIntOrNull() ?: continue
            val s = p.substring(colon + 1, dash).toIntOrNull() ?: continue
            val e = p.substring(dash + 1).toIntOrNull() ?: continue
            val seg = Segment(ch, s, e)
            if (valid(seg)) out.add(seg)
        }
        return normalize(out)
    }
}
