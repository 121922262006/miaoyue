package com.dsh.comic

/**
 * 在线详情页书籍信息头部卡纯规格（R128 / v0.14.91「UI 画的好看点」）。
 *
 * 零 Android 依赖：把详情头部「五个展示开关 → 元信息项列表 / 原 Row.Info 拼接摘要」、
 * 标题兜底、简介显隐判定与展开/收起无障碍文案抽成纯函数，配纯 JVM 单测
 * `OnlineDetailHeaderSpecTest` 直接验证。
 */
object OnlineDetailHeaderSpec {

    const val COVER_WIDTH_DP: Int = 88
    const val COVER_HEIGHT_DP: Int = 118
    const val COVER_RADIUS_DP: Int = 10
    const val INTRO_COLLAPSED_LINES: Int = 3

    /** 单行元信息：label 如「作者」，value 已 trim 且非空白；[singleLine] 为 true 时限 1 行省略。 */
    data class MetaItem(
        val label: String,
        val value: String,
        val singleLine: Boolean = false,
    ) {
        val displayText: String get() = "$label：$value"
    }

    data class HeaderModel(
        val title: String,
        val coverUrl: String,
        val meta: List<MetaItem>,
        /** 原 `Row.Info` 的 ` · ` 拼接摘要（全关时回退书名），兼作卡片整体摘要。 */
        val infoSummary: String,
        /** 已 trim 的简介正文；[showIntroduce] 为 false 时为空串。 */
        val introduce: String,
        val showIntroduce: Boolean,
    )

    /** 与 `OnlineActivity.detailTitle` 同口径：书名优先、退源名、再退「未命名」。 */
    fun fallbackTitle(bookName: String, sourceName: String): String =
        listOf(bookName, sourceName).firstOrNull { it.isNotBlank() }?.trim() ?: "未命名"

    /**
     * 五个「详情页展示」开关对应的元信息项，顺序固定为作者/类型/最新/更新/来源；
     * 开关关闭或值纯空白时不产出该项，来源项固定 `singleLine = true`。
     */
    fun metaItems(
        author: String,
        kind: String,
        lastChapter: String,
        updateTime: String,
        sourceName: String,
        showAuthor: Boolean,
        showKind: Boolean,
        showLast: Boolean,
        showUpdate: Boolean,
        showSource: Boolean,
    ): List<MetaItem> {
        val out = ArrayList<MetaItem>(5)
        if (showAuthor && author.isNotBlank()) out.add(MetaItem("作者", author.trim()))
        if (showKind && kind.isNotBlank()) out.add(MetaItem("类型", kind.trim()))
        if (showLast && lastChapter.isNotBlank()) out.add(MetaItem("最新", lastChapter.trim()))
        if (showUpdate && updateTime.isNotBlank()) out.add(MetaItem("更新", updateTime.trim()))
        if (showSource && sourceName.isNotBlank()) {
            out.add(MetaItem("来源", sourceName.trim(), singleLine = true))
        }
        return out
    }

    /** 原 `renderDetail` 给 `Row.Info` 的拼接逻辑（纯空白字段同样跳过），全空回退书名。 */
    fun infoSummary(
        author: String,
        kind: String,
        lastChapter: String,
        updateTime: String,
        sourceName: String,
        bookName: String,
        showAuthor: Boolean,
        showKind: Boolean,
        showLast: Boolean,
        showUpdate: Boolean,
        showSource: Boolean,
    ): String {
        val parts = ArrayList<String>(5)
        if (showAuthor && author.isNotBlank()) parts += author.trim()
        if (showKind && kind.isNotBlank()) parts += kind.trim()
        if (showLast && lastChapter.isNotBlank()) parts += lastChapter.trim()
        if (showUpdate && updateTime.isNotBlank()) parts += updateTime.trim()
        if (showSource && sourceName.isNotBlank()) parts += sourceName.trim()
        val joined = parts.joinToString(" · ")
        return if (joined.isEmpty()) fallbackTitle(bookName, sourceName) else joined
    }

    /** 简介仅按非空白判定展示，不受五个详情字段开关影响。 */
    fun hasIntroduce(introduce: String): Boolean = introduce.isNotBlank()

    fun introContentDescription(introduce: String, expanded: Boolean): String =
        if (expanded) "简介（已展开，点按收起）：$introduce" else "简介（已收起，点按展开）：$introduce"

    fun build(
        bookName: String,
        author: String,
        kind: String,
        lastChapter: String,
        updateTime: String,
        sourceName: String,
        coverUrl: String,
        introduce: String,
        showAuthor: Boolean,
        showKind: Boolean,
        showLast: Boolean,
        showUpdate: Boolean,
        showSource: Boolean,
    ): HeaderModel {
        val showIntro = hasIntroduce(introduce)
        return HeaderModel(
            title = fallbackTitle(bookName, sourceName),
            coverUrl = coverUrl.trim(),
            meta = metaItems(
                author, kind, lastChapter, updateTime, sourceName,
                showAuthor, showKind, showLast, showUpdate, showSource,
            ),
            infoSummary = infoSummary(
                author, kind, lastChapter, updateTime, sourceName, bookName,
                showAuthor, showKind, showLast, showUpdate, showSource,
            ),
            introduce = if (showIntro) introduce.trim() else "",
            showIntroduce = showIntro,
        )
    }
}
