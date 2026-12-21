package com.dsh.comic

/**
 * 网络来源：用户**自己的**服务器（群晖 WebDAV、Alist、nginx 目录…）。
 *
 * 这里不做任何"抓取规则"——只是按标准协议列目录、取文件。
 * 与指向具体站点的抓取规则「书源」在性质和风险上都不同。
 */
data class RemoteSource(
    val id: String,
    val name: String,
    val type: Type,
    val baseUrl: String,
    val user: String = "",
    val pass: String = ""
) {
    enum class Type {
        /** 标准 WebDAV（PROPFIND 列目录） */
        WEBDAV,
        /** 普通 HTTP 目录（解析 nginx/Alist 的 autoindex HTML） */
        HTTP_DIR
    }

    val display: String get() = baseUrl
}

object RemoteSources {

    /**
     * 把用户填的地址规范化：补协议、去掉结尾斜杠。
     *
     * 修：原来 `while (u.endsWith("/")) u = u.dropLast(1)` 会**把协议本身削掉** ——
     * `"https://"` → `"https:/"` → `"https:"`（`"https:"` 不再以 `/` 结尾，循环才停）。
     * 用户只填了 `https://` 这种半截地址时，存下去的是一个连 URI 都解析不了的串，
     * 之后每次列目录都失败，报错还看不出是地址的问题。
     * 现在下限锁在协议长度（`https://` = 8 / `http://` = 7），不再往下削。
     */
    fun normalize(url: String): String {
        var u = url.trim()
        if (u.isEmpty()) return ""
        // scheme 大小写不敏感（HTTP 规范）：大写 HTTPS:// 归一为小写，
        // 否则会拼成 https://HTTPS://host 这种不可解析的串，之后列目录必失败。
        val scheme = when {
            u.startsWith("https://", ignoreCase = true) -> "https://"
            u.startsWith("http://", ignoreCase = true) -> "http://"
            else -> null
        }
        if (scheme == null) {
            u = "https://$u"
        } else if (!u.startsWith(scheme)) {
            u = scheme + u.substring(scheme.length)
        }
        val minLen = if (u.startsWith("https://")) 8 else 7
        while (u.length > minLen && u.endsWith("/")) u = u.dropLast(1)
        return u
    }

    /**
     * 按地址猜类型。
     *
     * 删除：原来这里是
     * ```
     * if (url.contains("dav", true) || url.contains("webdav", true)) WEBDAV
     * else WEBDAV // 默认按 WebDAV 试
     * ```
     * 两个分支返回同一个值 —— 读起来像"会识别类型"，实际永远不识别。
     * 而且**全仓库没有任何调用点**（`RemoteAddActivity` 的类型由用户点分段按钮决定）。
     *
     * 留着这种函数比删掉更危险：下一个人会以为"已经有自动识别了"，
     * 于是不去实现它，也没人发现它没生效。
     * 真要做自动识别，得看服务器响应头（`DAV:` / `Allow: PROPFIND`），
     * 那是**发一次请求**才知道的事，靠 URL 字符串猜不出来。
     */
}
