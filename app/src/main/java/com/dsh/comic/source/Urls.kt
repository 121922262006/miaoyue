package com.dsh.comic.source

/**
 * URL 解析工具（RFC 3986 语义，对齐 Dart 的 `Uri.resolve`）。
 *
 * ⚠ 为什么不用 `java.net.URI.resolve`：它按 **RFC 2396** 实现，引用里
 * **只有 query / fragment、路径为空**时会把 base 的最后一段当成文件名砍掉：
 *
 * ```
 * base = https://m.example.com/comic/1/1
 * ref  = ?part=2
 * Dart  Uri.resolve  → https://m.example.com/comic/1/1?part=2   ✅
 * Java  URI.resolve  → https://m.example.com/comic/1/?part=2    ❌（实测踩到）
 * ```
 *
 * 漫画站里 `<a href="?page=2">下一页</a>` 是极常见写法，砍掉末段会直接 404。
 */
object Urls {

    fun resolve(base: String, ref: String): String {
        if (ref.isEmpty()) return base
        val r = ref.trim()
        if (r.isEmpty()) return base
        // 绝对地址直通
        if (r.startsWith("http://") || r.startsWith("https://")) return r

        // 协议相对：//host/path
        if (r.startsWith("//")) {
            val scheme = base.substringBefore("://", "")
            return if (scheme.isEmpty()) r else "$scheme:$r"
        }

        // 路径为空、只有 query / fragment：目标路径 = base 的完整路径（RFC 3986 §5.3）
        if (r.startsWith("?") || r.startsWith("#")) {
            val cut = base.indexOfFirst { it == '?' || it == '#' }
            val head = if (cut >= 0) base.substring(0, cut) else base
            return head + r
        }

        // 其余情况 Java 的 RFC 2396 与 RFC 3986 结论一致
        return try {
            java.net.URI(base).resolve(r).toString()
        } catch (_: Throwable) {
            r
        }
    }
}
