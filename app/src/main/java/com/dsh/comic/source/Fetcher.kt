package com.dsh.comic.source

import com.dsh.comic.CleartextPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 抓取抽象：引擎不绑定具体 HTTP 栈，应用层可注入带 UA/Cookie/代理的实现。
 *
 * 移植自 comic-forge `engine/lib/src/net/fetcher.dart`（MIT）。
 */
interface Fetcher {
    /** 返回解码后的文本。 */
    suspend fun getString(url: String, headers: Map<String, String>? = null, charset: String? = null): String

    /** 返回原始字节。 */
    suspend fun getBytes(url: String, headers: Map<String, String>? = null): ByteArray

    /** 发送完整请求（支持 POST form/JSON 与附加请求头）。 */
    suspend fun send(request: SourceRequest, headers: Map<String, String>? = null): ByteArray
}

/** 主机访问策略：在真正发起请求前拦一道（域名黑名单等）。 */
interface NetworkPolicy {
    /** 不允许时抛 [FetchException]。 */
    fun assertAllowed(url: String)
}

/** 在委托前按 [NetworkPolicy] 拦截主机。 */
class PolicyFetcher(
    private val inner: Fetcher,
    private val policy: NetworkPolicy,
) : Fetcher {
    override suspend fun getString(url: String, headers: Map<String, String>?, charset: String?): String {
        policy.assertAllowed(url)
        return inner.getString(url, headers, charset)
    }

    override suspend fun getBytes(url: String, headers: Map<String, String>?): ByteArray {
        policy.assertAllowed(url)
        return inner.getBytes(url, headers)
    }

    override suspend fun send(request: SourceRequest, headers: Map<String, String>?): ByteArray {
        policy.assertAllowed(request.url)
        return inner.send(request, headers)
    }
}

/**
 * 默认实现：OkHttp 直连；挂上 [policy] 后会关闭自动跟随，
 * 逐跳解析 Location 并套用策略（含相对 / 协议相对地址）。
 */
class HttpFetcher(
    private val client: OkHttpClient = defaultClient(),
    private val defaultHeaders: Map<String, String>? = null,
    var policy: NetworkPolicy? = null,
    private val maxRedirects: Int = 5,
) : Fetcher {

    override suspend fun getString(url: String, headers: Map<String, String>?, charset: String?): String {
        val bytes = getBytes(url, headers)
        return decode(bytes, charset)
    }

    override suspend fun getBytes(url: String, headers: Map<String, String>?): ByteArray {
        val h = LinkedHashMap<String, String>()
        defaultHeaders?.let { h.putAll(it) }
        headers?.let { h.putAll(it) }
        if (policy != null) return exchange("GET", url, h, null)
        val res = execute(url, "GET", h, null)
        if (res.first >= 400) throw FetchException("HTTP ${res.first} for $url")
        return res.second
    }

    override suspend fun send(request: SourceRequest, headers: Map<String, String>?): ByteArray {
        val h = LinkedHashMap<String, String>()
        defaultHeaders?.let { h.putAll(it) }
        h.putAll(request.headers)
        headers?.let { h.putAll(it) }
        val method = if (request.isPost) "POST" else "GET"
        if (policy != null) {
            return exchange(method, request.url, h, if (request.isPost) request.body else null)
        }
        val res = execute(request.url, method, h, if (request.isPost) request.body else null)
        if (res.first >= 400) throw FetchException("HTTP ${res.first} for ${request.url}")
        return res.second
    }

    /** 关闭自动跟随，逐跳解析 Location 并套用黑名单。 */
    private suspend fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): ByteArray {
        var currentMethod = method.uppercase()
        var currentUrl = url
        var currentBody = body
        val seen = mutableSetOf<String>()

        for (hop in 0..maxRedirects) {
            policy?.assertAllowed(currentUrl)
            val stamp = "$currentMethod $currentUrl"
            if (!seen.add(stamp)) throw FetchException("Redirect loop for $url")

            val res = execute(currentUrl, currentMethod, headers, currentBody, noFollow = true)
            val code = res.first
            if (code in 300..399) {
                val location = res.third?.trim()
                if (location.isNullOrEmpty()) throw FetchException("HTTP $code for $currentUrl")
                val next = resolveUrl(currentUrl, location)
                if (code == 303 || (currentMethod == "POST" && (code == 301 || code == 302))) {
                    currentMethod = "GET"
                    currentBody = null
                }
                currentUrl = next
                continue
            }
            if (code >= 400) throw FetchException("HTTP $code for $currentUrl")
            return res.second
        }
        throw FetchException("Too many redirects for $url")
    }

    /** @return Triple(statusCode, bodyBytes, locationHeader) */
    private suspend fun execute(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        noFollow: Boolean = false,
    ): Triple<Int, ByteArray, String?> = withContext(Dispatchers.IO) {
        // 公网 http:// 会被 network_security_config 拦（CLEARTEXT not permitted，
        // 请求根本发不出去）—— 这里统一升级成 https 再发：能救回一大批
        // "只写了 http" 的书源（用户设备 151 条 http 源里 61 条支持 https），
        // 失败也无损失（原本同样发不出去）。内网/回环地址保持 http（LAN 服务没有证书）。
        // 详见 CleartextPolicy.upgradePublicHttp。
        val effectiveUrl = CleartextPolicy.upgradePublicHttp(url)
        val builder = Request.Builder().url(effectiveUrl)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val requestBody = if (method == "POST") {
            (body ?: "").toRequestBody(null)
        } else {
            null
        }
        builder.method(method, requestBody)
        // ⚠ noFollow 必须真的生效：OkHttp 默认自动跟随重定向，
        // 若这里仍用 client，exchange() 永远看不到 3xx，逐跳策略（域名黑名单）形同虚设。
        val call = (if (noFollow) noFollowClient else client).newCall(builder.build())
        try {
            call.execute().use { resp ->
                Triple(resp.code, resp.body?.bytes() ?: ByteArray(0), resp.header("Location"))
            }
        } catch (e: IOException) {
            throw FetchException("${e.javaClass.simpleName}: ${e.message} ($effectiveUrl)")
        }
    }

    /** 关闭自动跟随的客户端副本（策略逐跳校验用）。 */
    private val noFollowClient: OkHttpClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    companion object {
        /**
         * 默认客户端 —— **进程级单例**。
         *
         * ★ 2026-10-11：原来是每次调用都 `OkHttpClient.Builder()...build()` 新建一个。
         *   而 OkHttp 官方明确要求「共享一个实例」：每个 `OkHttpClient` 都自带
         *   **连接池**（默认 5 个空闲连接 / 5 分钟）和 **Dispatcher 的线程池**，
         *   新建一个就等于开一堆线程 + 丢掉所有已建立的 TLS 连接。
         *   现有调用点全在热路径上：`SourceEngine` 每次开书都建（第 34/77/191 行）、
         *   `OnlineActivity` 每次拉订阅/仓库/图片都建（第 489/819/1369 行）、
         *   `SourceRepoCheck` 每轮检查都建（第 57 行）。
         *   刷十来本书就是十几个客户端 → 几十个空闲线程 + 每次重做 TLS 握手。
         *
         * 需要不同行为（如不跟随重定向）的地方应走 [HttpFetcher.noFollowClient]
         * 那种 `client.newBuilder()` 派生 —— 派生实例**共享**底层连接池，不会泄漏。
         */
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        fun defaultClient(): OkHttpClient = sharedClient

        /** 相对 / 协议相对地址解析（与 Dart 的 `Uri.resolve` 等价，见 [Urls]）。 */
        fun resolveUrl(base: String, ref: String): String = Urls.resolve(base, ref)

        fun decode(bytes: ByteArray, charset: String?): String {
            if (!charset.isNullOrEmpty()) {
                return try {
                    bytes.toString(charset(charset))
                } catch (_: Throwable) {
                    String(bytes, Charsets.UTF_8)
                }
            }
            return String(bytes, Charsets.UTF_8)
        }
    }
}

class FetchException(message: String) : Exception(message) {
    override fun toString(): String = "FetchException: ${message}"
}
