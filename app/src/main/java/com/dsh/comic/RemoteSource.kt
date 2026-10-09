package com.dsh.comic

/**
 * 网络来源：用户**自己的**服务器（群晖 WebDAV、Alist、nginx 目录…）。
 *
 * 这里不做任何"抓取规则"——只是按标准协议列目录、取文件。
 * 与皮皮猫那种指向盗版站的「书源」在性质和风险上都不同。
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

    /** 把用户填的地址规范化：补协议、去掉结尾斜杠 */
    fun normalize(url: String): String {
        var u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        while (u.endsWith("/")) u = u.dropLast(1)
        return u
    }

    fun guessType(url: String): RemoteSource.Type =
        if (url.contains("dav", true) || url.contains("webdav", true)) RemoteSource.Type.WEBDAV
        else RemoteSource.Type.WEBDAV      // 默认按 WebDAV 试，失败可手动切
}
