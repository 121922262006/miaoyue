package com.dsh.comic.source

import java.util.concurrent.ConcurrentHashMap

/**
 * R60 / B-03：单站多域名镜像 failover（纯 JVM，无 Android 依赖）。
 *
 * 规则源模型带可选 `mirrors`（镜像基址列表）+ `pinnedMirror`（用户手动钉住，非空时只走它、
 * 不再自动切）+ `lastMirror`（最近一次可用的非主域镜像，持久化在源 JSON 里）。
 *
 * 运行时：候选顺序 = 钉住（仅一项）→ 最近可用镜像 → 主域 → 其余镜像（去重）；
 * 传输层失败（DNS / 连接 / 超时 / TLS / 5xx 网关）时按顺序换下一个基址，成功后记住选择；
 * 主域成功会清掉"最近可用镜像"，恢复主域优先。
 */
object MirrorFailover {

    /** 进程内最近可用镜像缓存（sourceId → base）；进程重启后靠源 JSON 的 lastMirror 接续。 */
    private val lastGood = ConcurrentHashMap<String, String>()

    /** 归一化一个基址：去空白、只收 http/https、去尾部 `/`；非法返回 ""。 */
    fun normalizeBase(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val lower = t.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return ""
        val noScheme = t.substringAfter("://")
        val hostPart = noScheme.substringBefore('/')
        if (hostPart.isEmpty()) return ""
        return t.trimEnd('/')
    }

    /** URL 的 origin（scheme://authority）；解析失败返回 ""。 */
    fun originOf(url: String): String {
        val u = url.trim()
        val i = u.indexOf("://")
        if (i <= 0) return ""
        val rest = u.substring(i + 3)
        val auth = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (auth.isEmpty()) return ""
        return (u.substring(0, i + 3) + auth).lowercase()
    }

    /** 源的有效基址列表（主域 + 镜像，均已归一化、去重、保序；不含 pinned）。 */
    fun knownBases(primaryUrl: String, mirrors: List<String>): List<String> {
        val out = ArrayList<String>()
        val p = normalizeBase(primaryUrl)
        if (p.isNotEmpty()) out.add(p)
        for (m in mirrors) {
            val n = normalizeBase(m)
            if (n.isNotEmpty() && n !in out) out.add(n)
        }
        return out
    }

    /**
     * 本次请求应尝试的基址顺序。
     * - 钉住：只返回钉住项（若它不在 known 里也照样返回——用户手动指定）；
     * - 否则：最近可用镜像（若仍在 known 里）→ 其余按 known 顺序。
     */
    fun candidates(
        primaryUrl: String,
        mirrors: List<String>,
        pinnedMirror: String = "",
        lastGoodMirror: String = "",
    ): List<String> {
        val known = knownBases(primaryUrl, mirrors)
        val pin = normalizeBase(pinnedMirror)
        if (pin.isNotEmpty()) return listOf(pin)
        val out = ArrayList<String>()
        val good = normalizeBase(lastGoodMirror)
        if (good.isNotEmpty() && good in known) out.add(good)
        for (b in known) if (b !in out) out.add(b)
        if (out.isEmpty() && normalizeBase(primaryUrl).isEmpty() && mirrors.isEmpty()) {
            // 主域为空且无镜像：交给调用方按"无基址"处理
            return emptyList()
        }
        return out
    }

    /** 把 [url] 的 origin 换成 [toBase]（保留路径 / 查询 / 片段）；origin 不同则原样返回。 */
    fun rewriteTo(url: String, toBase: String): String {
        val base = normalizeBase(toBase)
        if (base.isEmpty()) return url
        val u = url.trim()
        val i = u.indexOf("://")
        if (i <= 0) return url
        val rest = u.substring(i + 3)
        val slash = rest.indexOf('/')
        val suffix = if (slash >= 0) rest.substring(slash) else ""
        return base + suffix
    }

    /**
     * 仅当 [url] 的 origin 属于 [fromBase] 或任一 [knownBases] 时，把 origin 换成 [toBase]；
     * 外部 CDN / 图床等非站点地址原样返回。
     */
    fun rebase(url: String, knownBases: List<String>, toBase: String): String {
        val target = normalizeBase(toBase)
        if (target.isEmpty()) return url
        val o = originOf(url)
        if (o.isEmpty()) return url
        val hit = o == originOf(target) || knownBases.any { originOf(it) == o }
        if (!hit) return url
        if (o == originOf(target)) return url
        return rewriteTo(url, target)
    }

    /** 传输层 / 网关类失败：值得换镜像重试。HTTP 4xx（除 408/429）与业务错误不换。 */
    fun isReachableError(t: Throwable): Boolean {
        var e: Throwable? = t
        var depth = 0
        while (e != null && depth < 4) {
            val name = e.javaClass.simpleName
            if (e is java.net.UnknownHostException || e is java.net.ConnectException ||
                e is java.net.SocketTimeoutException || e is java.net.NoRouteToHostException ||
                e is java.net.PortUnreachableException || e is javax.net.ssl.SSLException ||
                e is java.io.InterruptedIOException
            ) return true
            if (e is FetchException) {
                val msg = e.message.orEmpty()
                val prefixes = listOf(
                    "ConnectException", "UnknownHostException", "SocketTimeoutException",
                    "InterruptedIOException", "SSLException", "SSLHandshakeException",
                    "NoRouteToHostException", "PortUnreachableException", "IOException",
                )
                if (prefixes.any { msg.startsWith(it) }) return true
                val m = Regex("""HTTP\s+(\d{3})\b""").find(msg)
                if (m != null) {
                    val code = m.groupValues[1].toIntOrNull() ?: 0
                    return code == 408 || code == 429 || code in 500..599
                }
                return false
            }
            e = e.cause
            depth++
        }
        return t is java.io.IOException
    }

    // ---- 进程内记忆 ----

    fun lastGood(sourceId: String): String = lastGood[sourceId] ?: ""

    fun rememberGood(sourceId: String, base: String) {
        if (sourceId.isEmpty()) return
        val b = normalizeBase(base)
        if (b.isEmpty()) return
        lastGood[sourceId] = b
    }

    fun clearGood(sourceId: String) {
        lastGood.remove(sourceId)
    }

    /** 测试用：清空全部进程内记忆。 */
    fun resetForTest() {
        lastGood.clear()
    }
}
