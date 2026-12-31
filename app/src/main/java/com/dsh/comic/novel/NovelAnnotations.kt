package com.dsh.comic.novel

import com.dsh.comic.novel.NovelStore.NovelAnnotation
import kotlin.math.abs

/**
 * 书内标注纯逻辑（R57 / D-04）：原文片段回搜定位、添加去重（区间重叠替换）、编辑 / 删除、样式常量。
 *
 * - 定位口径：优先「原 `[start, end)` 区间上的原文仍等于 quote」；否则在整章正文里回搜 quote，
 *   多处命中取离原 start 最近的一处；彻底找不到 → `orphan = true`（位置待校正），**不删除**；
 * - 纯函数无 Android 依赖，JVM 可直接单测。
 */
object NovelAnnotations {

    /** 样式：0 高亮底色 / 1 下划线 / 2 淡蓝底 + 下划线 */
    const val STYLE_HIGHLIGHT = 0
    const val STYLE_UNDERLINE = 1
    const val STYLE_SOFT = 2

    /** 高亮底色（半透明琥珀，日 / 夜底色上都可读） */
    const val HIGHLIGHT_COLOR = 0x66FFD54F

    /** 淡蓝底（样式 2） */
    const val SOFT_COLOR = 0x3381D4FA

    /** 标注锚定结果：`[start, end)` 为当前章正文内的可用区间；[orphan] = 原文片段已找不到（位置待校正）。 */
    data class Anchor(val start: Int, val end: Int, val orphan: Boolean)

    /** 某条标注锚定在指定章后的结果。 */
    data class Anchored(val ann: NovelAnnotation, val start: Int, val end: Int, val orphan: Boolean)

    /**
     * 把一条标注锚定到 [chapterText]：
     * - 原区间内文本仍等于 quote → 原位有效；
     * - 否则全章回搜 quote，多处取离原 start 最近的一处 → 迁移到新位置；
     * - 找不到 → orphan（区间夹回正文范围，保留记录待校正）。
     */
    fun anchor(ann: NovelAnnotation, chapterText: String): Anchor {
        val len = chapterText.length
        val q = ann.quote
        if (q.isEmpty()) {
            return Anchor(ann.start.coerceIn(0, len), ann.end.coerceIn(0, len), true)
        }
        if (ann.start >= 0 && ann.end <= len && ann.end - ann.start == q.length &&
            chapterText.regionMatches(ann.start, q, 0, q.length)
        ) {
            return Anchor(ann.start, ann.end, false)
        }
        var best = -1
        var from = 0
        while (from <= len - q.length) {
            val idx = chapterText.indexOf(q, from)
            if (idx < 0) break
            if (best < 0 || abs(idx - ann.start) < abs(best - ann.start)) best = idx
            from = idx + 1
        }
        if (best >= 0) return Anchor(best, best + q.length, false)
        return Anchor(ann.start.coerceIn(0, len), ann.end.coerceIn(0, len), true)
    }

    /** 锚定 [chapter] 这一章的全部标注（其他章的过滤掉）。 */
    fun anchorAll(list: List<NovelAnnotation>, chapter: Int, chapterText: String): List<Anchored> =
        list.filter { it.ch == chapter }.map { a ->
            val r = anchor(a, chapterText)
            Anchored(a, r.start, r.end, r.orphan)
        }

    /** 区间归一：夹回 `[0, textLength]`；空 / 反向区间返回 null。 */
    fun normalizeRange(textLength: Int, start: Int, end: Int): IntRange? {
        val s = start.coerceIn(0, textLength)
        val e = end.coerceIn(0, textLength)
        return if (e > s) s until e else null
    }

    /**
     * 添加标注：同 id 的旧记录先摘掉（不重复），同章内与新区间重叠的旧标注被替换，
     * 结果按 章 → start → end 排序。
     */
    fun mergeAdd(existing: List<NovelAnnotation>, new: NovelAnnotation): List<NovelAnnotation> {
        val kept = existing.filterNot { a ->
            a.id == new.id || (a.ch == new.ch && a.start < new.end && new.start < a.end)
        }
        return (kept + new).sortedWith(compareBy({ it.ch }, { it.start }, { it.end }))
    }

    /** 删除标注（按 id）。 */
    fun remove(existing: List<NovelAnnotation>, id: String): List<NovelAnnotation> =
        existing.filterNot { it.id == id }

    /** 编辑标注的批注文字与样式；id 不存在时原样返回。[style] 不在 0..2 时保持原样式。 */
    fun edit(existing: List<NovelAnnotation>, id: String, note: String, style: Int = -1): List<NovelAnnotation> =
        existing.map { a ->
            if (a.id != id) a
            else a.copy(note = note, style = if (style in STYLE_HIGHLIGHT..STYLE_SOFT) style else a.style)
        }
}
