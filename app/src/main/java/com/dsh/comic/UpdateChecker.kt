package com.dsh.comic

import android.os.Build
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
        /** 与本机 ABI 匹配的安装包；null = 资产里没有能装的包（此时只能去下载页手动挑）。 */
        val apk: Apk?,
    )

    /**
     * Release 里一个 APK 资产。
     *
     * @param sha256 GitHub API `assets[].digest`（形如 `sha256:abcd…`，2024 起新增字段）；
     * 空串 = 老镜像没回传该字段，跳过哈希校验（大小校验仍然生效）。
     */
    data class Apk(
        val name: String,
        val url: String,
        val size: Long,
        val sha256: String,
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
     * 把 Release 正文（Markdown）整理成更新弹窗能直接显示的纯文本。
     *
     * 为什么不能直接截前几行：Release 正文是我们自己写的 Markdown，`**加粗**`、
     * `` `包名` ``、`[English](#english)`、`---` 分隔线原样进 AlertDialog 就是一堆
     * 符号（v0.13.349 真机实测：弹窗里出现 `**设置页「版本」直接显示新版本**` 和
     * `[English](#english)`，像没渲染的源码）。弹窗是纯文本，这里把格式剥干净。
     *
     * 规则：
     * - 空行、`#` 标题行、`---`/`***`/`___` 分隔线不显示；**遇到分隔线直接停**——
     *   我们 Release 正文的结构是「中文更新要点 + `---` + 完整双语说明」，后半段
     *   （安装包说明 / 英文段）不属于「这次改了什么」；
     * - `[文字](链接)` → 文字；`**`/`__`/`` ` `` 去掉；列表前缀统一成「· 」；
     * - 「简体中文 | English」语言切换行跳过；
     * - 最多 [maxLines] 行，避免长说明把弹窗撑满一屏。
     */
    fun formatReleaseNotes(body: String, maxLines: Int = 8): String {
        if (body.isBlank()) return ""
        val out = ArrayList<String>()
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line == "---" || line == "***" || line == "___") break
            if (line.startsWith("#")) continue
            val plain = stripInlineMarkdown(line)
            if (plain.isEmpty()) continue
            if (plain.contains("简体中文") && plain.contains("English", ignoreCase = true)) continue
            out += plain
            if (out.size >= maxLines) break
        }
        return out.joinToString("\n")
    }

    /** 去掉一行里的行内 Markdown 标记（见 [formatReleaseNotes]）。 */
    private fun stripInlineMarkdown(line: String): String {
        var s = line
        s = Regex("\\[([^\\]]*)\\]\\([^)]*\\)").replace(s, "$1")
        s = s.replace("**", "").replace("__", "").replace("`", "")
        s = Regex("^[-*+]\\s+").replace(s, "· ")
        return s.trim()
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
                apk = pickApk(parseAssets(m), Build.SUPPORTED_ABIS.toList()),
            )
        } finally {
            conn.disconnect()
        }
    }

    // - ----- ---- 安装包选择（纯逻辑，单测覆盖） - ----- ----

    /**
     * 从 Release JSON 里解出所有 APK 资产。只认 `app-*-release.apk` 命名——
     * 这是 release.yml 的产物命名约定，其它附件（Release 说明截图之类）不该混进来。
     * 字段缺失 / 类型不对都按"没有这个资产"处理，不让 API 返回结构的小变化炸掉检查。
     */
    internal fun parseAssets(release: Map<String, Any?>): List<Apk> {
        val assets = release["assets"] as? List<*> ?: return emptyList()
        val out = ArrayList<Apk>()
        for (a in assets) {
            val m = a as? Map<*, *> ?: continue
            val name = (m["name"] as? String)?.trim().orEmpty()
            if (!name.startsWith("app-") || !name.endsWith("-release.apk")) continue
            val url = (m["browser_download_url"] as? String)?.trim().orEmpty()
            if (url.isEmpty()) continue
            out += Apk(
                name = name,
                url = url,
                size = (m["size"] as? Number)?.toLong() ?: -1L,
                sha256 = parseDigest(m["digest"] as? String),
            )
        }
        return out
    }

    /** `"sha256:abcd…"` → `"abcd…"`；格式不对返回空串（跳过校验，不报错）。 */
    internal fun parseDigest(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val i = raw.indexOf(':')
        if (i <= 0 || i == raw.length - 1) return ""
        return raw.substring(i + 1).trim()
    }

    /**
     * 按设备的 ABI 支持顺序挑包（`SUPPORTED_ABIS` 最优在前）。
     *
     * - 精确匹配：`app-<abi>-release.apk`，按 ABI 优先级找；
     * - 兜底 arm64：ABI 列表一个都没匹配上时，只要设备是 64 位的就还能装 arm64 包
     *   （minSdk 24 的设备几乎全是 arm64 可跑；x86_64 模拟器会精确命中，走不到这）；
     * - 32 位纯设备 / 资产里根本没有包 → null，弹窗退回「浏览器下载页」。
     */
    internal fun pickApk(assets: List<Apk>, abis: List<String>): Apk? {
        for (abi in abis) {
            assets.firstOrNull { it.name == "app-$abi-release.apk" }?.let { return it }
        }
        if (abis.any { it.contains("64") }) {
            return assets.firstOrNull { it.name.startsWith("app-arm64") }
        }
        return null
    }

    /**
     * APK 下载的候选 URL（按顺序试）。
     *
     * 与 [API_URLS] 相反，这里 **镜像在前**：27 MB 的 APK 走直连，
     * 国内网络实测只有 ~50 KB/s（2026-12-19，下到一半超时）；`gh-proxy.com`
     * 代理实测能到 MB/s 级。API 那种几 KB 的 JSON 直连更稳（不经过第三方），
     * 大文件则反过来 —— 这也是把两者分成两个函数的原因，别共用。
     */
    internal fun downloadUrls(url: String): List<String> = listOf(
        "https://gh-proxy.com/$url",
        url,
    )
}
