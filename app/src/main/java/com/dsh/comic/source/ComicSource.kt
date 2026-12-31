package com.dsh.comic.source

/**
 * 一个漫画源。
 */
class ComicSource(
    var id: String,
    var name: String = "",
    var group: String = "",
    var icon: String = "",
    var url: String = "",
    var comment: String = "",
    var enabled: Boolean = true,
    var weight: Int = 0,
    var headers: MutableMap<String, String> = mutableMapOf(),
    var rules: RuleSet = RuleSet(),
) {
    /** R60 / B-03：可选镜像基址（单站多域名 failover）；为空 = 只有主域。 */
    var mirrors: MutableList<String> = mutableListOf()

    /** R60 / B-03：手动钉住的基址（非空 = 只用它、不再自动切；空 = 自动）。 */
    var pinnedMirror: String = ""

    /** R60 / B-03：最近一次可用的非主域镜像（快照持久化，重启后仍优先走它）。 */
    var lastMirror: String = ""

    /** 源健康（app 侧回报，随源持久化） ---- */
    /** 最近一次失败原因（成功时清空）。 */
    var lastError: String = ""

    /**
     * 锁定：锁定后批量删除会跳过、单个删除会被拦下。
     * 与 RSS 订阅源的 `locked` 同义（用户自己常用的源别被误删）。
     */
    var locked: Boolean = false

    /** 最近失败时间（epoch 毫秒；0 = 从未失败）。 */
    var lastFailedAt: Long = 0

    /** 连续失败计数（成功清零；>=3 视为失效候选，可一键禁用）。 */
    var failCount: Int = 0

    /** 最近成功时间（epoch 毫秒；0 = 从未成功）。 */
    var lastOkAt: Long = 0

    // ---- 源体检（三档探针，见 SourceEngine.probe） ----
    /** 最近一次体检得分（0..[healthTotal]）。 */
    var healthScore: Int = 0

    /** 最近一次体检的总档数：1 = 快速体检（只探搜索），3 = 深度体检（搜索/目录/取图）。 */
    var healthTotal: Int = 0

    /** 体检时间（epoch 毫秒；0 = 从未体检）。 */
    var healthCheckedAt: Long = 0

    /** 失效候选：连续失败 >= 3 次。 */
    val isUnhealthy: Boolean get() = failCount >= 3

    /** 原始 JSON（保持往返保真，未知键不丢）。 */
    var raw: MutableMap<String, Any?> = mutableMapOf()

    fun toJson(): MutableMap<String, Any> {
        val m = mutableMapOf<String, Any>()
        m["id"] = id
        if (name.isNotEmpty()) m["name"] = name
        if (group.isNotEmpty()) m["group"] = group
        if (icon.isNotEmpty()) m["icon"] = icon
        if (url.isNotEmpty()) m["url"] = url
        if (comment.isNotEmpty()) m["comment"] = comment
        m["enabled"] = enabled
        if (locked) m["locked"] = true
        if (weight != 0) m["weight"] = weight
        if (headers.isNotEmpty()) m["headers"] = headers
        if (mirrors.isNotEmpty()) m["mirrors"] = mirrors.toList()
        if (pinnedMirror.isNotEmpty()) m["pinnedMirror"] = pinnedMirror
        if (lastMirror.isNotEmpty()) m["lastMirror"] = lastMirror
        m["rules"] = rules.toJson()
        if (lastError.isNotEmpty()) m["lastError"] = lastError
        if (lastFailedAt != 0L) m["lastFailedAt"] = lastFailedAt
        if (failCount != 0) m["failCount"] = failCount
        if (lastOkAt != 0L) m["lastOkAt"] = lastOkAt
        if (healthCheckedAt != 0L) {
            m["healthScore"] = healthScore
            m["healthTotal"] = healthTotal
            m["healthCheckedAt"] = healthCheckedAt
        }
        return m
    }

    /**
     * 复制/导出前判断：这个源是否**可能带明文凭据**（Cookie / Authorization / token /
     * 密码类请求头，或 URL 内嵌的 `user:pass@host`）。命中只代表"可能含敏感信息"，
     * 这里不做脱敏，也不替代用户自己核对。
     *
     * 覆盖的是导出 JSON 里实际落盘的字段（[headers] / [url]）；未导出的 `raw` 不参与。
     *
     * 口径：请求头名归一化（trim + 小写）后**精确匹配**已知凭据头白名单，不再用「包含
     * token/secret/password」之类子串判定——`csrf-token`、`x-token-count` 这类头名只是
     * 名字里带了 token，本身不是凭据，子串匹配会误报。
     */
    fun hasSensitiveCredential(): Boolean {
        if (headers.any { (k, v) ->
                k.trim().lowercase() in SENSITIVE_HEADER_KEYS && v.isNotEmpty()
            }) return true
        val u = url.trim()
        if (u.startsWith("http://", true) || u.startsWith("https://", true)) {
            val hostPart = u.substringAfter("://").substringBefore('/')
            if (hostPart.contains('@')) {
                val userInfo = hostPart.substringBefore('@')
                if (userInfo.contains(':')) return true
            }
        }
        return false
    }

    /**
     * 凭据类请求头名白名单（归一化后**全等**匹配，小写）。
     * 收录常见书源头实际用到的 Cookie / Authorization / API key / token / 口令类头；
     * 非凭据头（如 `csrf-token`、`x-token-count`、`Referer`、`User-Agent`）不进名单。
     */
    private val SENSITIVE_HEADER_KEYS = setOf(
        "cookie", "authorization", "proxy-authorization",
        "x-api-key", "api-key", "apikey",
        "x-auth-token", "auth-token", "x-access-token", "x-token", "token",
        "x-secret", "secret",
        "x-password", "password", "passwd",
    )

    companion object {
        private fun str(j: Map<String, Any?>, vararg keys: String): String {
            for (k in keys) {
                val v = j[k]
                if (v is String && v.isNotEmpty()) return v
            }
            return ""
        }

        /** 从明文仓库（Track A）JSON 构建。 */
        fun fromJson(j: Map<String, Any?>): ComicSource {
            val s = ComicSource(
                id = str(j, "id", "sourceUrl", "url", "sourceName"),
                name = str(j, "name", "sourceName"),
                group = str(j, "group", "sourceGroup"),
                icon = str(j, "icon", "sourceIcon"),
                url = str(j, "url", "sourceUrl"),
                comment = str(j, "comment", "sourceComment"),
                enabled = (j["enabled"] as? Boolean) ?: true,
                weight = (j["weight"] as? Number)?.toInt() ?: 0,
            )
            (j["headers"] as? Map<*, *>)?.forEach { (k, v) ->
                if (k != null && v != null) s.headers[k.toString()] = v.toString()
            }
            (j["mirrors"] as? List<*>)?.forEach { v ->
                if (v is String) {
                    val n = MirrorFailover.normalizeBase(v)
                    if (n.isNotEmpty() && n !in s.mirrors) s.mirrors.add(n)
                }
            }
            s.pinnedMirror = MirrorFailover.normalizeBase(j["pinnedMirror"] as? String ?: "")
            s.lastMirror = MirrorFailover.normalizeBase(j["lastMirror"] as? String ?: "")
            // 源健康（容错：老快照 / 手改 JSON 里可能是错型）
            s.lastError = j["lastError"] as? String ?: ""
            s.locked = (j["locked"] as? Boolean) ?: false
            s.lastFailedAt = (j["lastFailedAt"] as? Number)?.toLong() ?: 0L
            s.failCount = (j["failCount"] as? Number)?.toInt() ?: 0
            s.lastOkAt = (j["lastOkAt"] as? Number)?.toLong() ?: 0L
            s.healthScore = (j["healthScore"] as? Number)?.toInt() ?: 0
            s.healthTotal = (j["healthTotal"] as? Number)?.toInt() ?: 0
            s.healthCheckedAt = (j["healthCheckedAt"] as? Number)?.toLong() ?: 0L
            s.raw = j.toMutableMap()

            (j["rules"] as? Map<*, *>)?.forEach { (k, v) ->
                if (k != null && v is String) s.setRule(k.toString(), v)
            }
            // 也允许规则直接平铺在源 JSON 顶层（嵌套 rules 缺省时）
            j.forEach { (k, v) ->
                if (v is String) {
                    RuleSet.flatRuleKeys[k]?.let { s.setRule(it, v) }
                }
            }
            s.applyChapterUrlFallback(j)
            return s
        }

        /**
         * 从平铺键 JSON 构建（兼容导入，含 bookSource* 头部字段）。
         */
        fun fromFlatJson(j: Map<String, Any?>): ComicSource {
            val head = mutableMapOf<String, Any?>(
                "id" to (j["ruleId"] ?: j["bookSourceUrl"] ?: j["sourceUrl"] ?: ""),
                "name" to (j["sourceName"] ?: j["bookSourceName"] ?: j["name"] ?: ""),
                "group" to (j["sourceGroup"] ?: j["bookSourceGroup"] ?: ""),
                "icon" to (j["sourceIcon"] ?: j["bookSourceIcon"] ?: ""),
                "url" to (j["sourceUrl"] ?: j["bookSourceUrl"] ?: ""),
                "comment" to (j["sourceComment"] ?: j["bookSourceComment"] ?: ""),
                "enabled" to (j["enabled"] ?: true),
                "weight" to (j["weight"] ?: 0),
                "mirrors" to j["mirrors"],
                "pinnedMirror" to j["pinnedMirror"],
                "lastMirror" to j["lastMirror"],
            )
            val s = fromJson(head)
            (j["httpUserAgent"] as? String)?.let { if (it.isNotEmpty()) s.headers["User-Agent"] = it }
            (j["headers"] as? Map<*, *>)?.forEach { (k, v) ->
                if (k == null || v == null) return@forEach
                val key = k.toString()
                val value = v.toString()
                if (key.isNotEmpty() && value.isNotEmpty()) s.headers[key] = value
            }
            val fields = mutableMapOf<String, String>()
            RuleSet.flatRuleKeys.forEach { (flat, nested) ->
                val v = j[flat]
                if (v is String && v.isNotEmpty()) fields[nested] = v
            }
            s.rules.apply(fields)
            s.applyChapterUrlFallback(j)
            // raw 保存原始平铺 JSON（导出/分享要保真）
            s.raw = j.toMutableMap()
            return s
        }
    }

    private fun applyChapterUrlFallback(j: Map<String, Any?>) {
        // 双字段源的 ruleChapterUrl 可能是展开目录入口，不能覆盖逐章链接。
        val fallback = j["ruleChapterUrl"]
        if (rules.chapterUrl.isEmpty() && fallback is String) {
            setRule("chapterUrl", fallback)
        }
    }

    private fun setRule(nestedKey: String, value: String) {
        rules.apply(mapOf(nestedKey to value))
    }
}
