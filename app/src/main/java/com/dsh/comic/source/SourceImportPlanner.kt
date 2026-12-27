package com.dsh.comic.source

import java.util.Locale

/**
 * R39：统一书源导入的识别与兼容分析（纯解析，不执行任何脚本/代码）。
 *
 * 支持识别：喵阅快照/单源/源数组、legado/ppcat 平铺书源、明文 store 列表、
 * 以及 Mihon 扩展仓库索引（只识别类型，提示走扩展仓库而不是当书源导入）。
 */
object SourceImportPlanner {

    enum class Kind { MIAOYUE_SNAPSHOT, MIAOYUE_SOURCE, LEGADO_FLAT, SOURCE_LIST, MIHON_REPO_INDEX, UNKNOWN }

    data class ParsedSource(
        val source: ComicSource,
        val unsupportedFields: List<String> = emptyList(),
        val missingCore: List<String> = emptyList(),
    ) {
        val partial: Boolean get() = unsupportedFields.isNotEmpty() || missingCore.isNotEmpty()
    }

    data class Plan(
        val kind: Kind,
        val items: List<ParsedSource> = emptyList(),
        val rejected: List<String> = emptyList(),
        val error: String? = null,
    ) {
        val partialItems: List<ParsedSource> get() = items.filter { it.partial }
        val isMihonRepo: Boolean get() = kind == Kind.MIHON_REPO_INDEX
    }

    private val TOP_UNSUPPORTED = setOf(
        "loginUrl", "jsLib", "ruleToc", "ruleReview", "ruleLogin", "ruleBookInfo", "ruleTocUrl",
    )

    /** 粘贴/文件文本的统一分析入口。 */
    fun analyzeText(raw: String): Plan {
        val text = raw.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return Plan(Kind.UNKNOWN, error = "内容是空的。可以粘贴书源 JSON 或输入网址/仓库地址。")
        val first = text.firstOrNull()
        if (first != '{' && first != '[') {
            return Plan(
                Kind.UNKNOWN,
                error = "没认出这是什么：不是 JSON 书源，也不是可下载的仓库地址。\n" +
                    "书源示例：{\"bookSourceName\":\"我的源\",\"bookSourceUrl\":\"https://…\",\"ruleSearchUrl\":\"/search?q={{key}}\"}\n" +
                    "仓库示例：https://github.com/用户/仓库",
            )
        }
        val root = runCatching { Json.decode(text) }.getOrNull()
            ?: return Plan(Kind.UNKNOWN, error = "JSON 格式不完整或有语法错误（比如少了逗号/引号），请检查后再试。")
        if (looksLikeMihonIndex(root)) {
            return Plan(
                Kind.MIHON_REPO_INDEX,
                error = "这是 Mihon/Tachiyomi 扩展仓库索引（里面是 APK 扩展，不是书源 JSON）。" +
                    "请到「Mihon 扩展 → 扩展仓库」里管理，不要当书源导入。",
            )
        }
        val maps: List<Map<*, *>> = when (root) {
            is List<*> -> root.filterIsInstance<Map<*, *>>()
            is Map<*, *> -> {
                val nested = (root["sources"] ?: root["data"]) as? List<*>
                if (nested != null) nested.filterIsInstance<Map<*, *>>()
                else if (root.isNotEmpty()) listOf(root)
                else emptyList()
            }
            else -> emptyList()
        }
        if (maps.isEmpty()) {
            return Plan(Kind.UNKNOWN, error = "JSON 里没有找到书源列表（需要单个源、源数组，或 {\"sources\":[…]}）。")
        }

        val out = ArrayList<ParsedSource>()
        val rejected = ArrayList<String>()
        var snapshot = root is Map<*, *> && (root.containsKey("version") || root.containsKey("exportedAt"))
        var anyFlat = false
        var anyList = root is List<*>
        for ((idx, m) in maps.withIndex()) {
            val j = m.entries.associate { it.key.toString() to it.value }
            val nestedRules = j["rules"] is Map<*, *>
            val hasFlatKeys = j.keys.any { it.startsWith("rule") || it.startsWith("bookSource") }
            val flat = !nestedRules && hasFlatKeys
            if (flat) anyFlat = true
            val s = runCatching { if (nestedRules || !flat) ComicSource.fromJson(j) else ComicSource.fromFlatJson(j) }.getOrNull()
            if (s == null) {
                rejected.add("第 ${idx + 1} 条：字段类型不对，无法解析")
                continue
            }
            val usable = s.rules.searchUrl.isNotEmpty() || s.rules.findUrl.isNotEmpty() ||
                s.rules.searchList.isNotEmpty() || s.rules.findList.isNotEmpty()
            if (s.id.isEmpty() || !usable) {
                val label = s.name.ifBlank { "第 ${idx + 1} 条" }
                rejected.add("$label：缺少可执行规则（至少要有 searchUrl/searchList 或 findUrl/findList）")
                continue
            }
            val unsupported = if (flat) {
                j.keys.filter { k ->
                    (k.startsWith("rule") && k !in RuleSet.flatRuleKeys && k != "ruleChapterUrl") ||
                        k in TOP_UNSUPPORTED
                }.sorted()
            } else emptyList()
            val missing = ArrayList<String>()
            if (s.rules.chapterList.isEmpty() && s.rules.chapterUrl.isEmpty()) missing += "章节目录规则"
            if (s.rules.contentUrl.isEmpty() && s.rules.contentInit.isEmpty() && s.rules.contentWebUrl.isEmpty()) {
                missing += "取图规则"
            }
            out += ParsedSource(s, unsupported, missing)
        }
        if (out.isEmpty()) {
            return Plan(
                Kind.UNKNOWN,
                rejected = rejected,
                error = "没解析出可用的书源。" + rejected.take(3).joinToString("；"),
            )
        }
        val kind = when {
            anyFlat -> Kind.LEGADO_FLAT
            snapshot -> Kind.MIAOYUE_SNAPSHOT
            anyList -> Kind.SOURCE_LIST
            else -> Kind.MIAOYUE_SOURCE
        }
        return Plan(kind, out, rejected)
    }

    /** 已有解析结果（例如仓库订阅返回的源）包装成统一 Plan，供结果统计/提示复用。 */
    fun fromParsed(sources: List<ComicSource>, kind: Kind = Kind.SOURCE_LIST): Plan =
        Plan(kind, sources.map { ParsedSource(it) }, emptyList(), null)

    /** 判断是否为 Mihon 扩展仓库索引（对象根 extensionList.extensions 或顶层数组含 pkg/apk）。 */
    internal fun looksLikeMihonIndex(root: Any?): Boolean {
        val arr: List<*> = when (root) {
            is Map<*, *> -> {
                val ext = root["extensionList"] as? Map<*, *>
                val list = ext?.get("extensions") ?: root["extensions"]
                list as? List<*> ?: return false
            }
            is List<*> -> root as? List<*> ?: return false
            else -> return false
        }
        val first = arr.firstOrNull { it is Map<*, *> } as? Map<*, *> ?: return false
        return isMihonEntry(first)
    }

    private fun isMihonEntry(m: Map<*, *>): Boolean {
        val keys = m.keys.map { it.toString() }
        if (keys.any { it.startsWith("rule") || it.startsWith("bookSource") || it == "rules" }) return false
        val pkg = m["packageName"] ?: m["pkg"]
        val res = m["resources"] as? Map<*, *>
        val apk = m["apkUrl"] ?: m["apk"] ?: res?.get("apkUrl") ?: res?.get("apk")
        return pkg is String && pkg.isNotBlank() && apk is String && apk.isNotBlank()
    }

    enum class UrlKind { REPO_ADDRESS, DIRECT_URL, INVALID }

    data class UrlDecision(val kind: UrlKind, val url: String, val error: String? = null)

    private val REPO_ROOT = Regex(
        "^(?:https?://)?(?:www\\.)?(?:github|gitee)\\.com/([\\w.\\-]+)/([\\w.\\-]+?)(?:\\.git)?/?$",
        RegexOption.IGNORE_CASE,
    )
    private val BLOB = Regex(
        "^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$",
        RegexOption.IGNORE_CASE,
    )
    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

    /** 单行文本是否更像网址/仓库地址而不是 JSON。 */
    fun looksLikeUrl(raw: String): Boolean {
        val s = raw.trim()
        if (s.isEmpty() || s.contains('\n') || s.startsWith("{") || s.startsWith("[")) return false
        if (s.startsWith("http://") || s.startsWith("https://", ignoreCase = true)) return true
        if (REPO_ROOT.matches(s)) return true
        return Regex("^[\\w.-]+\\.[a-zA-Z]{2,}/\\S+$").matches(s)
    }

    /** URL 规范化与安全校验：只接受 http/https，或 github/gitee 仓库简写。 */
    fun classifyUrl(raw: String): UrlDecision {
        var s = raw.trim().trim('"', '\'', '`')
        if (s.isEmpty()) return UrlDecision(UrlKind.INVALID, "", "地址是空的")
        if (s.startsWith("github.com/") || s.startsWith("gitee.com/") ||
            s.startsWith("www.github.com/") || s.startsWith("www.gitee.com/")
        ) s = "https://$s"
        if (!s.contains("://")) {
            if (REPO_ROOT.matches(s)) s = "https://$s"
            else if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(s)) {
                return UrlDecision(UrlKind.INVALID, "", "不支持这种地址协议：只接受 http/https 或 GitHub/Gitee 仓库地址")
            } else if (Regex("^[\\w.-]+\\.[a-zA-Z]{2,}(/.*)?$").matches(s)) s = "https://$s"
            else return UrlDecision(UrlKind.INVALID, "", "这不是有效网址")
        }
        val lower = s.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return UrlDecision(UrlKind.INVALID, "", "不支持这种地址协议：只接受 http/https")
        }
        val b = BLOB.matchEntire(s)
        if (b != null) {
            val rawUrl = "https://raw.githubusercontent.com/${b.groupValues[1]}/${b.groupValues[2]}/${b.groupValues[3]}/${b.groupValues[4]}"
            return UrlDecision(UrlKind.DIRECT_URL, rawUrl)
        }
        if (REPO_ROOT.matches(s)) return UrlDecision(UrlKind.REPO_ADDRESS, s)
        return UrlDecision(UrlKind.DIRECT_URL, s)
    }

    /** 网络文本的下载候选：GitHub 系直连失败时用 gh-proxy 兜底。 */
    fun fetchCandidates(url: String): List<String> = MihonUrlFallback.candidates(url)

    /** 独立小工具，避免 planner 依赖 android 包；测试可单测。 */
    internal object MihonUrlFallback {
        fun candidates(url: String): List<String> {
            val host = runCatching { java.net.URI(url).host?.lowercase(Locale.ROOT) }.getOrNull()
            val github = host != null && (
                host == "github.com" || host.endsWith(".githubusercontent.com") ||
                    host == "githubusercontent.com"
                )
            return if (github) listOf(url, "https://gh-proxy.com/$url") else listOf(url)
        }
    }
}