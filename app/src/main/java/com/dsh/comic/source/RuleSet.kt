package com.dsh.comic.source

/**
 * 漫画源的一组规则（嵌套视图）。
 * 平铺格式的 JSON 里规则是平铺键（如 `ruleSearchList`），载入时由
 * [ComicSource.fromFlatJson] 归一到本模型；引擎只认嵌套视图。
 */
class RuleSet {
    var searchUrl = ""
    var exploreUrl = ""

    var searchList = ""
    var searchName = ""
    var searchAuthor = ""
    var searchCoverUrl = ""
    var searchIntroduce = ""
    var searchKind = ""
    var searchLastChapter = ""
    var searchUpdateTime = ""
    var searchBookUrl = ""
    var searchUrlNext = ""

    var findList = ""
    var findName = ""
    var findAuthor = ""
    var findCoverUrl = ""
    var findIntroduce = ""
    var findKind = ""
    var findLastChapter = ""
    var findUpdateTime = ""
    var findBookUrl = ""
    var findUrl = ""

    var bookInit = ""
    var bookName = ""
    var bookAuthor = ""
    var bookKind = ""
    var bookCoverUrl = ""
    var bookLastChapter = ""
    var bookIntroduce = ""
    var bookUpdateTime = ""

    var chapterList = ""
    var chapterName = ""
    var chapterCoverUrl = ""
    var chapterTime = ""
    var chapterGroup = ""
    var chapterUrl = ""
    var chapterUrlNext = ""
    var chapterInit = ""

    var contentInit = ""
    var contentUrl = ""
    var contentUrlNext = ""
    var contentWebUrl = ""

    /** 取字段值（供导出/调试）。 */
    fun get(key: String): String = when (key) {
        "searchUrl" -> searchUrl
        "exploreUrl" -> exploreUrl
        "searchList" -> searchList
        "searchName" -> searchName
        "searchAuthor" -> searchAuthor
        "searchCoverUrl" -> searchCoverUrl
        "searchIntroduce" -> searchIntroduce
        "searchKind" -> searchKind
        "searchLastChapter" -> searchLastChapter
        "searchUpdateTime" -> searchUpdateTime
        "searchBookUrl" -> searchBookUrl
        "searchUrlNext" -> searchUrlNext
        "findList" -> findList
        "findName" -> findName
        "findAuthor" -> findAuthor
        "findCoverUrl" -> findCoverUrl
        "findIntroduce" -> findIntroduce
        "findKind" -> findKind
        "findLastChapter" -> findLastChapter
        "findUpdateTime" -> findUpdateTime
        "findBookUrl" -> findBookUrl
        "findUrl" -> findUrl
        "bookInit" -> bookInit
        "bookName" -> bookName
        "bookAuthor" -> bookAuthor
        "bookKind" -> bookKind
        "bookCoverUrl" -> bookCoverUrl
        "bookLastChapter" -> bookLastChapter
        "bookIntroduce" -> bookIntroduce
        "bookUpdateTime" -> bookUpdateTime
        "chapterList" -> chapterList
        "chapterName" -> chapterName
        "chapterCoverUrl" -> chapterCoverUrl
        "chapterTime" -> chapterTime
        "chapterGroup" -> chapterGroup
        "chapterUrl" -> chapterUrl
        "chapterUrlNext" -> chapterUrlNext
        "chapterInit" -> chapterInit
        "contentInit" -> contentInit
        "contentUrl" -> contentUrl
        "contentUrlNext" -> contentUrlNext
        "contentWebUrl" -> contentWebUrl
        else -> ""
    }

    /** 设字段值；未知键忽略，空值忽略（与 旧版 apply 语义一致）。 */
    fun apply(fields: Map<String, String>) {
        for ((k, v) in fields) {
            if (v.isEmpty()) continue
            set(k, v)
        }
    }

    private fun set(k: String, v: String) {
        when (k) {
            "searchUrl" -> searchUrl = v
            "exploreUrl" -> exploreUrl = v
            "searchList" -> searchList = v
            "searchName" -> searchName = v
            "searchAuthor" -> searchAuthor = v
            "searchCoverUrl" -> searchCoverUrl = v
            "searchIntroduce" -> searchIntroduce = v
            "searchKind" -> searchKind = v
            "searchLastChapter" -> searchLastChapter = v
            "searchUpdateTime" -> searchUpdateTime = v
            "searchBookUrl" -> searchBookUrl = v
            "searchUrlNext" -> searchUrlNext = v
            "findList" -> findList = v
            "findName" -> findName = v
            "findAuthor" -> findAuthor = v
            "findCoverUrl" -> findCoverUrl = v
            "findIntroduce" -> findIntroduce = v
            "findKind" -> findKind = v
            "findLastChapter" -> findLastChapter = v
            "findUpdateTime" -> findUpdateTime = v
            "findBookUrl" -> findBookUrl = v
            "findUrl" -> findUrl = v
            "bookInit" -> bookInit = v
            "bookName" -> bookName = v
            "bookAuthor" -> bookAuthor = v
            "bookKind" -> bookKind = v
            "bookCoverUrl" -> bookCoverUrl = v
            "bookLastChapter" -> bookLastChapter = v
            "bookIntroduce" -> bookIntroduce = v
            "bookUpdateTime" -> bookUpdateTime = v
            "chapterList" -> chapterList = v
            "chapterName" -> chapterName = v
            "chapterCoverUrl" -> chapterCoverUrl = v
            "chapterTime" -> chapterTime = v
            "chapterGroup" -> chapterGroup = v
            "chapterUrl" -> chapterUrl = v
            "chapterUrlNext" -> chapterUrlNext = v
            "chapterInit" -> chapterInit = v
            "contentInit" -> contentInit = v
            "contentUrl" -> contentUrl = v
            "contentUrlNext" -> contentUrlNext = v
            "contentWebUrl" -> contentWebUrl = v
        }
    }

    /** 非空字段导出（与 旧版 toJson 一致，只写非空）。 */
    fun toJson(): MutableMap<String, Any> {
        val m = mutableMapOf<String, Any>()
        for (key in ALL_KEYS) {
            val v = get(key)
            if (v.isNotEmpty()) m[key] = v
        }
        return m
    }

    companion object {
        val ALL_KEYS = listOf(
            "searchUrl", "exploreUrl",
            "searchList", "searchName", "searchAuthor", "searchCoverUrl",
            "searchIntroduce", "searchKind", "searchLastChapter", "searchUpdateTime",
            "searchBookUrl", "searchUrlNext",
            "findList", "findName", "findAuthor", "findCoverUrl",
            "findIntroduce", "findKind", "findLastChapter", "findUpdateTime",
            "findBookUrl", "findUrl",
            "bookInit", "bookName", "bookAuthor", "bookKind",
            "bookCoverUrl", "bookLastChapter", "bookIntroduce", "bookUpdateTime",
            "chapterList", "chapterName", "chapterCoverUrl", "chapterTime",
            "chapterGroup", "chapterUrl", "chapterUrlNext", "chapterInit",
            "contentInit", "contentUrl", "contentUrlNext", "contentWebUrl",
        )

        /**
         * 平铺键名 → 本模型字段名 的映射（按真实 .mh_rules 样本校准，2026-09）。
         *
         * 注意：ruleBookContent 是取图规则（CSS 或 `$js`），ruleContentUrl 是
         * 章节链接规则；ruleChapterUrl 仅在 chapterUrl 仍为空时兼容回填。
         */
        @JvmField
        val flatRuleKeys: Map<String, String> = mapOf(
            // 平铺源用 ruleSearchUrl；嵌套源用 searchUrl。
            // 两者都映射到嵌套 searchUrl，缺一则聚合搜索会滤掉整源。
            "ruleSearchUrl" to "searchUrl",
            "searchUrl" to "searchUrl",
            "exploreUrl" to "exploreUrl",
            "ruleExploreUrl" to "exploreUrl",
            "ruleSearchBookUrl" to "searchBookUrl",
            "ruleFindBookUrl" to "findBookUrl",
            "ruleSearchList" to "searchList",
            "ruleSearchName" to "searchName",
            "ruleSearchAuthor" to "searchAuthor",
            "ruleSearchCoverUrl" to "searchCoverUrl",
            "ruleSearchIntroduce" to "searchIntroduce",
            "ruleSearchIntro" to "searchIntroduce",
            "ruleSearchKind" to "searchKind",
            "ruleSearchLastChapter" to "searchLastChapter",
            "ruleSearchUpdateTime" to "searchUpdateTime",
            "ruleSearchNoteUrl" to "searchBookUrl",
            "ruleSearchUrlNext" to "searchUrlNext",
            "ruleFindList" to "findList",
            "ruleFindName" to "findName",
            "ruleFindAuthor" to "findAuthor",
            "ruleFindCoverUrl" to "findCoverUrl",
            "ruleFindIntroduce" to "findIntroduce",
            "ruleFindKind" to "findKind",
            "ruleFindLastChapter" to "findLastChapter",
            "ruleFindUpdateTime" to "findUpdateTime",
            "ruleFindNoteUrl" to "findBookUrl",
            "ruleFindUrl" to "findUrl",
            "ruleBookInit" to "bookInit",
            "ruleBookName" to "bookName",
            "ruleBookAuthor" to "bookAuthor",
            "ruleBookKind" to "bookKind",
            "ruleCoverUrl" to "bookCoverUrl",
            "ruleBookCoverUrl" to "bookCoverUrl",
            "ruleBookLastChapter" to "bookLastChapter",
            "ruleIntroduce" to "bookIntroduce",
            "ruleBookIntroduce" to "bookIntroduce",
            "ruleBookUpdateTime" to "bookUpdateTime",
            "ruleBookLastChapterName" to "bookLastChapter",
            "ruleChapterList" to "chapterList",
            "ruleChapterName" to "chapterName",
            "ruleChapterCoverUrl" to "chapterCoverUrl",
            "ruleChapterTime" to "chapterTime",
            "ruleChapterGroup" to "chapterGroup",
            "ruleContentUrl" to "chapterUrl",
            "ruleChapterUrlNext" to "chapterUrlNext",
            "ruleChapterInit" to "chapterInit",
            "ruleContentInit" to "contentInit",
            "ruleBookContent" to "contentUrl",
            "ruleContentUrlNext" to "contentUrlNext",
            "ruleContentWebUrl" to "contentWebUrl",
        )
    }
}
