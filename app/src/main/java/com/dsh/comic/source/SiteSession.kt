package com.dsh.comic.source

/**
 * R61 / B-04：站点会话模型（纯 JVM，先于 WebView 试点落地）。
 *
 * 只负责「会话长什么样、怎么编解码、并发写入怎么防覆盖、什么时候该清」——
 * 不碰 Android / WebView / Keystore；落盘由调用方交给 `SecretStore`（设备绑定 AES-GCM），
 * 明文绝不进 SharedPreferences，也绝不进备份 JSON。
 *
 * - [generation]：同一源多标签 / 多 WebView 并发拿会话时，只接受更大的一代，旧回调不能覆盖新会话；
 * - [isExpired]：按保存时间做本地过期判断（服务端 401 仍是最终裁决）；
 * - [SiteSessionGuard.accept]：合并决策（新源 / 新代接受，旧代/同代丢弃）；
 * - [SiteSessionGuard.onHttp401]：401 清会话并提示重登。
 */
data class SiteSession(
    val sourceId: String,
    val token: String = "",
    val cookies: Map<String, String> = emptyMap(),
    val userId: String = "",
    val savedAt: Long = 0L,
    val generation: Long = 0L,
) {
    /** 是否带有可用的登录态（token / cookie / userId 至少一项）。 */
    fun hasAuth(): Boolean = token.isNotEmpty() || cookies.isNotEmpty() || userId.isNotEmpty()

    /** 本地过期判断：savedAt <= 0 或 ttl <= 0 视为不过期；否则超过 ttl 即过期。 */
    fun isExpired(now: Long, ttlMs: Long = DEFAULT_TTL_MS): Boolean {
        if (savedAt <= 0L || ttlMs <= 0L) return false
        return now - savedAt > ttlMs
    }

    fun withGeneration(gen: Long): SiteSession = copy(generation = gen)

    companion object {
        /** 默认本地过期：7 天（仅作本地兜底；服务端说 401 立即清）。 */
        const val DEFAULT_TTL_MS: Long = 7L * 24 * 3600 * 1000

        /** 落盘键前缀（完整键 = 前缀 + sourceId，值为 SecretStore 密文）。 */
        const val STORAGE_KEY_PREFIX: String = "site_session_"
    }
}

/** 会话 JSON 编解码（纯逻辑，可单测；密文由 SecretStore 包在外面）。 */
object SiteSessionCodec {

    fun encode(s: SiteSession): String {
        val m = LinkedHashMap<String, Any?>()
        m["sourceId"] = s.sourceId
        if (s.token.isNotEmpty()) m["token"] = s.token
        if (s.cookies.isNotEmpty()) m["cookies"] = s.cookies
        if (s.userId.isNotEmpty()) m["userId"] = s.userId
        if (s.savedAt != 0L) m["savedAt"] = s.savedAt
        if (s.generation != 0L) m["generation"] = s.generation
        return Json.encode(m)
    }

    /** 容错解码：空串 / 损坏 / 缺 sourceId 返回 null；字段错型按缺省值。 */
    fun decode(text: String?): SiteSession? {
        if (text.isNullOrBlank()) return null
        val j = runCatching { Json.decode(text) }.getOrNull() as? Map<*, *> ?: return null
        val sourceId = (j["sourceId"] as? String)?.trim().orEmpty()
        if (sourceId.isEmpty()) return null
        val cookies = LinkedHashMap<String, String>()
        (j["cookies"] as? Map<*, *>)?.forEach { (k, v) ->
            if (k != null && v != null) cookies[k.toString()] = v.toString()
        }
        return SiteSession(
            sourceId = sourceId,
            token = j["token"] as? String ?: "",
            cookies = cookies,
            userId = j["userId"] as? String ?: "",
            savedAt = (j["savedAt"] as? Number)?.toLong() ?: 0L,
            generation = (j["generation"] as? Number)?.toLong() ?: 0L,
        )
    }
}

/** 会话写入的并发守卫与安全口径（纯逻辑）。 */
object SiteSessionGuard {

    /** 落盘键：`site_session_<sourceId>`（值应为 SecretStore.encrypt 后的密文）。 */
    fun storageKey(sourceId: String): String = SiteSession.STORAGE_KEY_PREFIX + sourceId.trim()

    /**
     * 是否接受 [incoming] 覆盖 [current]：
     * - incoming 无 sourceId → 不接受（null）；
     * - 无旧会话 / 旧会话不同源 → 接受；
     * - 同源：generation 必须严格更大才接受，旧代/同代（并发迟到回调）丢弃返回 null。
     */
    fun accept(current: SiteSession?, incoming: SiteSession): SiteSession? {
        if (incoming.sourceId.trim().isEmpty()) return null
        if (current == null || current.sourceId != incoming.sourceId) return incoming
        if (incoming.generation <= current.generation) return null
        return incoming
    }

    /** 服务端 401 才是登录态失效的最终裁决：清会话并提示重登。 */
    fun onHttp401(code: Int): Boolean = code == 401

    /** 日志 / 报错用脱敏摘要：绝不输出 token / cookie 原值。 */
    fun redact(s: SiteSession?): String {
        if (s == null) return "session=none"
        return "source=${s.sourceId} hasToken=${s.token.isNotEmpty()} cookies=${s.cookies.size} " +
            "userId=${if (s.userId.isEmpty()) "-" else "***"} gen=${s.generation}"
    }
}
