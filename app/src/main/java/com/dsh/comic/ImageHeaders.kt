package com.dsh.comic

import java.util.Locale

/**
 * 取图请求头。
 *
 * **搜索/详情请求**一直带着源自定义的头（`SourceRuntime.headers`
 * = 默认移动端 UA + `source.headers`），但**取图请求**只用规则里的 `@Header:{...}` 再补一个 Referer，
 * **完全没带源自己的 UA/头**；而 `HttpFetcher.defaultClient` 也不设 UA ——
 * 于是图片请求是以 `okhttp/4.x` 的身份发出去的。
 *
 * 后果是最难查的那类现象：**源能搜到、能打开目录，但阅读/下载时图片是空的**（站点对图片单独校验 UA/Referer）。
 * 快照里 484 个源中有 **188 个（38.8%）** 带自定义 UA 或请求头。
 *
 * 优先级（后者覆盖前者）：
 * 源级头（含 UA） → 规则里的 `@Header:{...}` → 默认 Referer（已有 Referer 时不覆盖）。
 * 规则比源更具体，所以规则优先；Referer 只在缺失时补，避免覆盖规则里特意写的防盗链地址。
 *
 * 纯函数，便于单测。
 */
object ImageHeaders {

    const val KEY_UA = "User-Agent"
    const val KEY_REFERER = "Referer"

    fun merge(
        sourceHeaders: Map<String, String>,
        ruleHeaders: Map<String, String>,
        referer: String?,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        // 规则里显式写 none 的头：要**真的不带**，而且第 3 步也不能给它补默认值
        val dropped = HashSet<String>()
        // 1) 源级头：UA 等（跳过空值，避免把 "Referer" = "" 这种污染带进去）
        for ((k, v) in sourceHeaders) {
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        // 2) 规则里的 @Header:{...}（更具体，覆盖源级）
        for ((k, v) in ruleHeaders) {
            if (k.isBlank()) continue
            if (v.equals("none", ignoreCase = true)) {
                // R35：HTTP 头名大小写不敏感，旧实现 out.remove(k) 只删同大小写的键，
                // 源级 "Referer" 遇到规则 "referer:none" 会残留；改为忽略大小写移除全部同名键。
                out.keys.removeAll { it.equals(k, ignoreCase = true) }
                dropped.add(k.lowercase(Locale.ROOT))
                continue
            }
            if (v.isNotBlank()) {
                // R35：规则覆盖源级/前一条规则时也忽略大小写移除旧键，避免同时带出两个同名头
                out.keys.removeAll { it.equals(k, ignoreCase = true) }
                out[k] = v
            }
        }
        // 3) 默认 Referer：只在"没有且没被规则明确禁止"时补（大小写不敏感）
        if (!referer.isNullOrBlank() &&
            KEY_REFERER.lowercase(Locale.ROOT) !in dropped &&
            out.keys.none { it.equals(KEY_REFERER, ignoreCase = true) }
        ) {
            out[KEY_REFERER] = referer
        }
        return out
    }
}
