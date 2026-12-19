package com.dsh.comic

import com.dsh.comic.source.Json
import java.net.HttpURLConnection
import java.net.URL

/**
 * 「检查更新」：比对 GitHub 最新 Release 与本机版本。
 *
 * ## 为什么需要它
 * 项目只通过 GitHub Release 分发（不上架应用商店），用户装了某个版本后**没有任何渠道
 * 知道有新版本**——设置页「版本」那行原来只是个死标签。这导致 60 MB → 27 MB 这种
 * 实质改进发出去也没人升级。
 *
 * ## 隐私边界（与 README「没有统计、没有埋点」保持一致）
 * - 手动点「检查更新」时请求一次；另外启动时最多**每天一次**静默检查
 *   （见 [shouldRunAutoCheck]；设置页「启动时检查更新」可关）——不后台定时、不轮询；
 * - 请求只带 User-Agent，不带任何设备标识、版本号以外的信息；
 * - 请求失败就是失败，不重试、不上报。
 *
 * ## 版本号格式（见 app/build.gradle 的推导规则）
 * - 本地：`0.13.345`，或 HEAD 不在 tag 上时的 `0.13.345+3`（+N = 距该 tag 的提交数）
 * - 远程：tag 形如 `v0.13.345`
 * - 比较时 **`+N` 后缀一律忽略**：它表示"比同 tag 多的提交"，不代表版本更高；
 *   真正的版本高低只看 tag 的数字段。
 */
object UpdateChecker {

    /**
     * 只认这一个仓库；换仓库要同步改这里与 README 的链接。
     *
     * ## 为什么有第二个源
     * `api.github.com` 在部分国内网络下不通（和 Releases 下载一个毛病）。
     * 2026-12-13 实测：直连 200；`gh-proxy.com` 代理同一 URL 也是 200 且返回完整 JSON；
     * `ghfast.top` 对 API 返回 403（它只代理下载，不代理 API），所以不能拿它兜底。
     * 顺序：先直连（最快、不经过第三方），失败再走镜像。
     */
    private val API_URLS = listOf(
        "https://api.github.com/repos/121922262006/miaoyue/releases/latest",
        "https://gh-proxy.com/https://api.github.com/repos/121922262006/miaoyue/releases/latest",
    )

    /** 下载页（与 README 的「最新版直链」同源，用户点过去能自己挑包）。 */
    const val RELEASES_PAGE = "https://github.com/121922262006/miaoyue/releases/latest"

    /** 启动静默检查的最小间隔：24 小时（与源订阅启动检查同一节奏）。 */
    const val AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    /**
     * 启动静默检查是否该跑：距上次检查满 24 小时才跑一次。
     * 首次安装（lastAt = 0）会跑；时钟回拨（now < lastAt）也放行，避免永远不检查。
     */
    fun shouldRunAutoCheck(lastAt: Long, now: Long): Boolean =
        lastAt <= 0L || now < lastAt || now - lastAt >= AUTO_CHECK_INTERVAL_MS

    /**
     * 上次检查存下来的新版本 tag 是否仍然比本机版本新。
     *
     * 设置页「版本」行用它决定显不显示「有新版本 vX」：
     * - 空串 / 空白 → false（没有记录）
     * - 升级到该版本后 → false（旧记录自动失效，不必手动清）
     * - 远端被回退成更旧的 tag → false（与 [isNewer] 同口径，宁漏勿误）
     */
    fun hasNewerTag(storedTag: String, localVersion: String): Boolean =
        storedTag.isNotBlank() && isNewer(storedTag, localVersion)

    /** 网络超时：手动触发的操作，宁可早失败也别让用户对着转圈等太久。 */
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    /** 最新 Release 的关键字段（body 用于给用户看这次改了什么）。 */
    data class Latest(
        val tag: String,
        val title: String,
        val pageUrl: String,
        val notes: String,
    )

    /**
     * 把版本串解析成可比较的数字段。
     *
     * 处理三种输入：`v0.13.345`（远程 tag）、`0.13.345`（本地）、`0.13.345+3`（本地带提交数）。
     * 非数字段直接丢弃（例如 `v` 前缀、`+3` 后缀），不抛异常——版本号格式不该有能力让检查崩掉。
     */
    fun parseVersion(raw: String): List<Int> {
        val core = raw.trim().removePrefix("v").substringBefore('+')
        return core.split('.').mapNotNull { it.trim().toIntOrNull() }
    }

    /**
     * `remote` 是否比 `local` 新。
     *
     * 逐段比较，缺的段按 0 补齐（`0.13` 等价 `0.13.0`）。
     * 任一侧解析不出任何数字段时返回 false —— **宁可漏报一次，也不误报**：
     * 误报会让用户白跑一趟下载页，还显得这个功能不可靠。
     */
    fun isNewer(remote: String, local: String): Boolean {
        val r = parseVersion(remote)
        val l = parseVersion(local)
        if (r.isEmpty() || l.isEmpty()) return false
        val n = maxOf(r.size, l.size)
        for (i in 0 until n) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /**
     * 拉取最新 Release。所有源都失败（断网 / 限流 / 返回结构变了）才返回 null，
     * 由调用方给一句轻提示。
     *
     * 必须跑在 IO 线程（[fetchLatest] 是阻塞调用）。
     */
    fun fetchLatest(): Latest? {
        for (url in API_URLS) {
            val got = runCatching { fetchOne(url) }.getOrNull()
            if (got != null) return got
        }
        return null
    }

    /** 从单个源拉一次；失败返回 null（不抛，交给 [fetchLatest] 换下一个源）。 */
    private fun fetchOne(api: String): Latest? {
        val conn = (URL(api).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            // GitHub API 对无 UA 的请求直接 403；UA 里只放项目名，不夹带设备信息。
            setRequestProperty("User-Agent", "miaoyue-android-update-check")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val m = Json.decodeMap(text) ?: return null
            val tag = (m["tag_name"] as? String)?.trim().orEmpty()
            if (tag.isEmpty()) return null
            return Latest(
                tag = tag,
                title = (m["name"] as? String)?.trim().orEmpty().ifEmpty { tag },
                pageUrl = (m["html_url"] as? String)?.trim().orEmpty().ifEmpty { RELEASES_PAGE },
                notes = (m["body"] as? String).orEmpty(),
            )
        } finally {
            conn.disconnect()
        }
    }
}
