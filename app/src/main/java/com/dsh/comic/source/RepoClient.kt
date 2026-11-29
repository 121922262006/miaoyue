package com.dsh.comic.source

/**
 * 源仓库订阅客户端。
 *
 * 移植自 comic-forge `engine/lib/src/store/repo_client.dart`（MIT）。
 *
 * 兼容两种入口：
 * - 明文仓库（`meta.json` + `store.json`）；
 * - 直接的源列表 URL。
 * 找不到可识别的 store.json 时明确报错，不静默返回空。
 */
class RepoRef private constructor(
    val host: String,
    val user: String,
    val repo: String,
    val branch: String = "master",
    val listUrl: String? = null,
) {
    val isListUrl: Boolean get() = !listUrl.isNullOrEmpty()

    /** 一个仓库的多个 raw 候选地址（按优先级；GitHub 直连不通时会落到 jsdelivr）。 */
    fun rawCandidates(file: String): List<String> = when (host) {
        "github" -> listOf(
            "https://raw.githubusercontent.com/$user/$repo/$branch/$file",
            "https://cdn.jsdelivr.net/gh/$user/$repo@$branch/$file",
            "https://raw.githubusercontent.com/$user/$repo/main/$file",
            "https://cdn.jsdelivr.net/gh/$user/$repo@main/$file",
        )
        "gitee" -> listOf(
            "https://gitee.com/$user/$repo/raw/$branch/$file",
            "https://gitee.com/$user/$repo/raw/main/$file",
        )
        else -> emptyList()
    }

    val canonical: String get() = if (isListUrl) listUrl!! else "$host.com/$user/$repo"

    companion object {
        private val HOST_PREFIX = Regex("""^(?:www\.)?(?:gitee|github)\.com(?:/|$)""", RegexOption.IGNORE_CASE)
        private val SHORT = Regex("""^[\w.\-]+/[\w.\-]+/?$""")
        private val NAME = Regex("""^[\w.\-]+$""")

        /** 解析用户输入：`github.com/u/r`、`u/r`、`gitee.com/u/r`，或 http(s) 源列表 URL。 */
        fun parse(input: String): RepoRef? {
            var s = input.trim()
            if (s.isEmpty()) return null
            if (HOST_PREFIX.containsMatchIn(s)) {
                s = "https://$s"
            } else if (!s.contains("://")) {
                if (!SHORT.matches(s)) return null
                s = "https://github.com/$s"
            }
            val uri = try {
                java.net.URI(s)
            } catch (_: Throwable) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (!uri.userInfo.isNullOrEmpty()) return null
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            if (host == "github.com" || host == "gitee.com") {
                val segs = uri.path?.trim('/')?.split('/')?.filter { it.isNotEmpty() } ?: return null
                if (segs.size < 2) return null
                val user = segs[0]
                val repo = segs[1].removeSuffix(".git")
                if (!NAME.matches(user) || !NAME.matches(repo)) return null
                return RepoRef(host.substringBefore('.'), user, repo)
            }
            return RepoRef.list(uri.toString())
        }

        /** 直接订阅一个明文源列表 URL。 */
        fun list(url: String): RepoRef = RepoRef("url", "", "", listUrl = url)
    }
}

/** 仓库 meta（键名沿用常见源仓库格式）。 */
class StoreMeta(
    val ruleId: String = "0",
    val ruleVersion: Long = 0,
    val ruleContent: String = "",
    val ruleAuto: Boolean = true,
) {
    companion object {
        fun fromJson(j: Map<String, Any?>): StoreMeta = StoreMeta(
            ruleId = (j["ruleId"] as? String) ?: "0",
            ruleVersion = when (val v = j["ruleVersion"]) {
                is Number -> v.toLong()
                is String -> v.toLongOrNull() ?: 0L
                else -> 0L
            },
            ruleContent = (j["ruleContent"] as? String) ?: "",
            ruleAuto = (j["ruleAuto"] as? Boolean) ?: true,
        )
    }
}

/** 拉取结果：meta + 源列表。 */
class StoreBundle(
    val ref: RepoRef,
    val meta: StoreMeta,
    val sources: List<ComicSource>,
    /** `A` = 明文 JSON。 */
    val track: String? = null,
)

class RepoClient(private val fetcher: Fetcher) {

    /**
     * 订阅仓库或远程源列表：读取明文 store.json 并解析。
     */
    suspend fun subscribe(repoInput: String): StoreBundle {
        val ref = RepoRef.parse(repoInput)
            ?: throw IllegalArgumentException(UNRECOGNIZED)
        if (ref.isListUrl) {
            val text = fetcher.getString(ref.listUrl!!)
            val sources = parsePlainStore(text)
                ?: throw FetchException("源列表 ${ref.listUrl} 不是可识别的明文 store.json / 源数组 JSON")
            return StoreBundle(ref, StoreMeta(), sources, "A")
        }
        val meta = fetchMetaOf(ref)
        val sources = fetchStore(ref)
        return StoreBundle(ref, meta, sources, "A")
    }

    /** 轻量版本检查：只拉 meta（不拉全量 store）。 */
    suspend fun fetchMeta(repoInput: String): StoreMeta {
        val ref = RepoRef.parse(repoInput) ?: throw IllegalArgumentException(UNRECOGNIZED)
        if (ref.isListUrl) return StoreMeta()
        return fetchMetaOf(ref)
    }

    private suspend fun fetchMetaOf(ref: RepoRef): StoreMeta {
        for (name in listOf("meta.json", "meta")) {
            for (url in ref.rawCandidates(name)) {
                try {
                    val text = fetcher.getString(url)
                    val m = Json.decode(text) as? Map<*, *> ?: continue
                    return StoreMeta.fromJson(m.entries.associate { it.key.toString() to it.value })
                } catch (_: Exception) {
                    // 试下一个候选
                }
            }
        }
        return StoreMeta() // 仓库没有 meta = 版本 0
    }

    private suspend fun fetchStore(ref: RepoRef): List<ComicSource> {
        // 只认明文 store.json
        for (url in ref.rawCandidates("store.json")) {
            try {
                val text = fetcher.getString(url)
                parsePlainStore(text)?.let { return it }
            } catch (_: Exception) {
                // 试下一个候选
            }
        }
        throw FetchException("仓库 ${ref.canonical} 未找到可识别的 store.json")
    }

    companion object {
        const val UNRECOGNIZED =
            "无法识别的订阅地址（支持 github.com/用户/仓库、gitee.com/用户/仓库，或 http(s) 源列表 URL）"

        /**
         * 明文 store.json → 源列表。结构宽松：顶层数组、`{sources:[…]}`、`{data:[…]}`、
         * 单条源对象都认；条目兼容嵌套与平铺两种形态。
         */
        fun parsePlainStore(text: String): List<ComicSource>? {
            val j = try {
                Json.decode(text)
            } catch (_: Throwable) {
                return null
            }
            val raw: List<*>? = when (j) {
                is List<*> -> j
                is Map<*, *> -> {
                    val nested = (j["sources"] ?: j["data"]) as? List<*>
                    if (nested != null) nested
                    else if (looksLikeSource(j)) listOf(j)
                    else null
                }
                else -> null
            }
            raw ?: return null
            return raw.mapNotNull { m ->
                (m as? Map<*, *>)?.let { toSource(it) }
            }
        }

        private fun toSource(m: Map<*, *>): ComicSource {
            val j = m.entries.associate { it.key.toString() to it.value }
            val flat = j.containsKey("ruleSearchList") || j.containsKey("ruleFindList") ||
                j.containsKey("ruleId") || j.containsKey("bookSourceName")
            return if (flat) ComicSource.fromFlatJson(j) else ComicSource.fromJson(j)
        }

        private fun looksLikeSource(m: Map<*, *>): Boolean {
            val name = (m["name"] ?: m["bookSourceName"] ?: "").toString().trim()
            val id = (m["id"] ?: m["url"] ?: m["bookSourceUrl"] ?: "").toString().trim()
            return name.isNotEmpty() && id.isNotEmpty()
        }
    }
}
