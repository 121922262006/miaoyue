package com.dsh.comic.source

import android.content.Context
import com.dsh.comic.Prefs
import okhttp3.Credentials
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * 网络代理配置（B-01）：直连 / HTTP 代理 + 绕过列表。
 *
 * - 仅实现 HTTP 代理（CONNECT 隧道同样走它）；SOCKS5 / PAC 未实现时 [Mode.UNSUPPORTED]，
 *   界面明确提示并退回直连，不静默装作生效；
 * - 凭据（用户名 / 密码）加密存储（[com.dsh.comic.SecretStore]），只存密文进偏好；
 * - 绕过列表按域名 / 后缀匹配：`*.example.com`、`.example.com`、`example.com` 均匹配
 *   自身与所有子域；`*` 表示全部直连；
 * - 不可达代理会抛出常规 IO 异常，由 [HttpFetcher] 包装成可读的 FetchException。
 *
 * 配置在 [refresh] 时读到内存并重建 [HttpFetcher] 客户端缓存。
 */
object ProxyConfig {

    enum class Mode { DIRECT, HTTP, UNSUPPORTED }

    data class Config(
        val mode: Mode,
        val host: String = "",
        val port: Int = 0,
        val bypass: List<String> = emptyList(),
        val user: String = "",
        val pass: String = "",
    )

    @Volatile
    private var current: Config = Config(Mode.DIRECT)

    @Volatile
    var unsupportedHint: Boolean = false
        private set

    fun currentConfig(): Config = current

    /** 从偏好刷新内存配置并重建抓取客户端缓存。 */
    fun refresh(ctx: Context) {
        val mode = parseMode(Prefs.proxyMode(ctx))
        val host = Prefs.proxyHost(ctx).trim()
        val port = Prefs.proxyPort(ctx)
        val bypass = parseBypass(Prefs.proxyBypass(ctx))
        val user = Prefs.proxyUser(ctx)
        val pass = Prefs.proxyPass(ctx)
        unsupportedHint = mode == Mode.UNSUPPORTED
        current = if (mode == Mode.HTTP && host.isNotEmpty() && port in 1..65535) {
            Config(Mode.HTTP, host, port, bypass, user, pass)
        } else {
            Config(if (mode == Mode.UNSUPPORTED) Mode.UNSUPPORTED else Mode.DIRECT)
        }
        HttpFetcher.rebuildClients()
    }

    /** 把代理设置应用到 OkHttp 构建器（未启用代理时不动）。 */
    fun applyTo(builder: OkHttpClient.Builder) {
        val c = current
        if (c.mode != Mode.HTTP) return
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(c.host, c.port))
        builder.proxySelector(BypassProxySelector(proxy, c.bypass))
        if (c.user.isNotEmpty()) {
            builder.proxyAuthenticator { _, response ->
                val cred = Credentials.basic(c.user, c.pass, Charsets.UTF_8)
                response.request.newBuilder().header("Proxy-Authorization", cred).build()
            }
        }
    }

    internal fun parseMode(raw: String): Mode = when (raw.trim().lowercase()) {
        "http" -> Mode.HTTP
        "socks", "socks5", "pac", "auto" -> Mode.UNSUPPORTED
        else -> Mode.DIRECT
    }

    /** 解析 "host:port"（容忍 `http://` 前缀、路径与 `user:pass@` 前缀）。 */
    internal fun parseHostPort(raw: String): Pair<String, Int>? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        s = s.removePrefix("http://").removePrefix("https://").trimEnd('/')
        val at = s.lastIndexOf('@')
        if (at >= 0) s = s.substring(at + 1)
        val idx = s.lastIndexOf(':')
        if (idx <= 0) return null
        val host = s.substring(0, idx).trim().trim('[', ']')
        val port = s.substring(idx + 1).trim().toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535) return null
        return host to port
    }

    internal fun parseBypass(text: String): List<String> =
        text.split(',', '\n', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }

    /** 主机是否命中绕过列表（不区分大小写，匹配自身与子域）。 */
    fun shouldBypass(host: String, bypass: List<String>): Boolean {
        val h = host.trim().lowercase().trimEnd('.')
        if (h.isEmpty()) return false
        for (raw in bypass) {
            var p = raw.trim().lowercase().trimEnd('.')
            if (p.isEmpty()) continue
            if (p == "*") return true
            if (p.startsWith("*.")) p = p.substring(2)
            p = p.removePrefix(".")
            if (p.isEmpty()) continue
            if (h == p || h.endsWith(".$p")) return true
        }
        return false
    }

    /** 绕过选择器：命中绕过列表返回 NO_PROXY，其余走代理。 */
    class BypassProxySelector(
        private val proxy: Proxy,
        private val bypass: List<String>,
    ) : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val host = uri?.host.orEmpty()
            if (host.isEmpty() || shouldBypass(host, bypass)) return listOf(Proxy.NO_PROXY)
            return listOf(proxy)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }
}