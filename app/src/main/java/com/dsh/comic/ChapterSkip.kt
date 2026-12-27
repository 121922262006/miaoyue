package com.dsh.comic

import java.util.Locale

import com.dsh.comic.source.Chapter

/**
 * 章节级跳过规则。
 *
 * ## 为什么需要
 * 「下载全部」在追更场景里很浪费：一本 300 话的漫画，用户已经读到 250 话，
 * 再点一次"下载全部/重下"会重新排队 300 个任务——**已读完的那 250 话白抓**；
 * 有些源章节列表里有"公告/番外/重复上传"这类条目，混在下载列表里纯属噪音。
 *
 * ## 三条规则（可分别关闭）
 * - **已读**：判据是「该章已缓存 **且** 本地进度到了最后一页」（[Rules.skipRead]）。
 * 只按 URL 记录"打开过"不算——点开看一眼就退出不该让整章永远不再下载。
 * - **重复**：按章节标题归一化后判等，**保留列表里第一个**（源通常把最新/正式版本排在前面）。
 * - **关键词**：标题命中任一关键词就跳过（"公告""应援""活动"之类）。
 *
 * 纯 Kotlin/JVM：不碰 Android、不碰网络，规则本身能直接单测。
 */
object ChapterSkip {

    // R35：归一化正则预编译复用，小写固定 Locale.ROOT（土耳其区域 I→ı 会让相同标题判不成重复）
    private val PUNCT = Regex("[\\s\\u3000\\u00A0\\p{Punct}·—－–_~～、。！？「」『』【】（）()《》]+")

    enum class Reason { READ, DUPLICATE, KEYWORD }

    data class Rules(
        val skipRead: Boolean = true,
        val skipDuplicate: Boolean = true,
        val keywords: List<String> = emptyList(),
    )

    data class Skipped(val chapter: Chapter, val reason: Reason)

    data class Plan(val todo: List<Chapter>, val skipped: List<Skipped>) {
        val skippedCount: Int get() = skipped.size
    }

    /**
     * 标题归一化：小写、去空白、去常见标点/装饰符。
     *
     * 目的只有一个——让「第12话」「第 12 话」「第12话！」判成同一章。
     * 刻意**不做**"去掉话数/繁简转换"之类的深加工：前者会把「第12话」和
     * 「第12.5话」合并（把真正不同的章节当重复删掉），比少判一个重复严重得多；
     * 后者要带一张转换表，为这点收益不值得。
     */
    fun normTitle(t: String): String =
        t.lowercase(Locale.ROOT).replace(PUNCT, "")

    fun plan(chapters: List<Chapter>, readUrls: Set<String>, rules: Rules): Plan {
        if (chapters.isEmpty()) return Plan(emptyList(), emptyList())
        val kw = rules.keywords.map { normTitle(it) }.filter { it.isNotEmpty() }
        val seen = HashSet<String>()
        val keep = ArrayList<Chapter>(chapters.size)
        val skipped = ArrayList<Skipped>()
        for (c in chapters) {
            val norm = normTitle(c.title)
            // 注意：重复登记是**无条件**做的——第一章即使因"已读"被跳过，
            // 它的同名副本仍应算"重复"，而不是因为第一章没进 keep 就成了漏网之鱼。
            val dup = norm.isNotEmpty() && !seen.add(norm)
            val reason = when {
                rules.skipRead && c.url in readUrls -> Reason.READ
                rules.skipDuplicate && dup -> Reason.DUPLICATE
                kw.any { norm.contains(it) } -> Reason.KEYWORD
                else -> null
            }
            if (reason == null) keep.add(c) else skipped.add(Skipped(c, reason))
        }
        return Plan(keep, skipped)
    }

    /** 给用户看的一句话；没跳过任何东西时返回空串（别弹"已跳过 0 章"这种废话）。 */
    fun summary(plan: Plan): String {
        if (plan.skipped.isEmpty()) return ""
        val read = plan.skipped.count { it.reason == Reason.READ }
        val dup = plan.skipped.count { it.reason == Reason.DUPLICATE }
        val kw = plan.skipped.count { it.reason == Reason.KEYWORD }
        val parts = ArrayList<String>(3)
        if (read > 0) parts.add("已读 $read")
        if (dup > 0) parts.add("重复 $dup")
        if (kw > 0) parts.add("关键词 $kw")
        return "已跳过 ${plan.skipped.size} 章（${parts.joinToString(" · ")}）"
    }
}
