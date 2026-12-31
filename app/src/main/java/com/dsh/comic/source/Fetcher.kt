package com.dsh.comic.source

import com.dsh.comic.CleartextPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 抓取抽象：引擎不绑定具体 HTTP 栈，应用层可注入带 UA/Cookie/代理的实现。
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
    /** 用途：IMAGE 档在读取正文时按 [DownloadBandwidth] 限速（A-04）。 */
    private val purpose: RetryPolicy.Purpose = RetryPolicy.Purpose.API,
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
        if (res.code >= 400) throw riskOrHttp(res, url)
        riskCheckBody(res, url)
        return res.bytes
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
        if (res.code >= 400) throw riskOrHttp(res, request.url)
        riskCheckBody(res, request.url)
        return res.bytes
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
            val code = res.code
            if (code in 300..399) {
                val location = res.location?.trim()
                if (location.isNullOrEmpty()) throw FetchException("HTTP $code for $currentUrl")
                val next = resolveUrl(currentUrl, location)
                if (code == 303 || (currentMethod == "POST" && (code == 301 || code == 302))) {
                    currentMethod = "GET"
                    currentBody = null
                }
                currentUrl = next
                continue
            }
            if (code >= 400) throw riskOrHttp(res, currentUrl)
            riskCheckBody(res, currentUrl)
            return res.bytes
        }
        throw FetchException("Too many redirects for $url")
    }

    /**
     * @return Triple(statusCode, bodyBytes, locationHeader)
     *
     * B-02：在单次请求内做**有界退避重试** —— 429/5xx 与传输类失败按 [RetryPolicy] 重试，
     * 退避等待走协程 `delay`（可被取消，取消异常原样上抛）；4xx（除 429）不重试；
     * POST 非幂等只在建连前失败时重试。
     */
    private suspend fun execute(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        noFollow: Boolean = false,
    ): Raw {
        val isIdempotent = method != "POST"
        // R70 / C-13：图片档的重试次数可调（默认 2 次额外重试 → 3 次尝试）；其余档位仍是 MAX_ATTEMPTS
        val maxAttempts = RetryPolicy.maxAttempts(purpose)
        var attempt = 0
        while (true) {
            attempt++
            val effectiveUrl = CleartextPolicy.upgradePublicHttp(url)
            try {
                val res = executeOnce(effectiveUrl, method, headers, body, noFollow)
                if (res.code >= 400 && RetryPolicy.shouldRetry(isIdempotent, attempt, RetryPolicy.Failure.HTTP, res.code, maxAttempts)) {
                    delay(RetryPolicy.backoffMs(attempt))
                    continue
                }
                return res
            } catch (e: IOException) {
                val kind = when {
                    e is ConnectException || e is UnknownHostException -> RetryPolicy.Failure.CONNECT
                    e is SocketTimeoutException && e.message.orEmpty().contains("connect", true) -> RetryPolicy.Failure.CONNECT
                    else -> RetryPolicy.Failure.IO
                }
                if (RetryPolicy.shouldRetry(isIdempotent, attempt, kind, null, maxAttempts)) {
                    delay(RetryPolicy.backoffMs(attempt))
                    continue
                }
                throw FetchException("${e.javaClass.simpleName}: ${e.message} ($effectiveUrl)")
            }
        }
    }

    /** 单次请求（不重试）：返回状态码 / 正文 / Location；IOException 原样上抛给 [execute] 判定是否重试。 */
    private suspend fun executeOnce(
        effectiveUrl: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        noFollow: Boolean,
    ): Raw = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(effectiveUrl)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val requestBody = if (method == "POST") {
            (body ?: "").toRequestBody(null)
        } else {
            null
        }
        builder.method(method, requestBody)
        // ⚠ noFollow 必须真的生效：OkHttp 默认自动跟随重定向，
        // 若这里仍用 client，exchange 永远看不到 3xx，逐跳策略（域名黑名单）形同虚设。
        val call = (if (noFollow) noFollowClient else client).newCall(builder.build())
        call.execute().use { resp ->
            val bytes = if (purpose == RetryPolicy.Purpose.IMAGE) {
                readBodyThrottled(resp)
            } else {
                resp.body?.bytes() ?: ByteArray(0)
            }
            Raw(resp.code, bytes, resp.header("Location"), resp.header("Retry-After"))
        }
    }

    /** 单次请求结果（含风控判定所需的 Retry-After 头）。R47 / A-07。 */
    private class Raw(val code: Int, val bytes: ByteArray, val location: String?, val retryAfter: String?)

    /**
     * R47 / A-07：4xx/5xx 统一出口 —— 429 / 业务码 210 命中风控时把 `RISK_WAIT:` / `RISK_BLOCK:`
     * 信号写进异常消息开头，其余保持原 `HTTP <code> for <url>` 文案不变（上层兼容解析）。
     */
    private fun riskOrHttp(res: Raw, url: String): FetchException {
        val hit = RiskControl.classify(res.code, res.retryAfter, smallBodyText(res.bytes), System.currentTimeMillis())
        val sig = RiskControl.signal(hit)
        return FetchException(if (sig != null) "$sig HTTP ${res.code} for $url" else "HTTP ${res.code} for $url")
    }

    /** 2xx 但短 JSON 正文是业务风控码 210 → 按风控抛异常；其余正常返回正文。 */
    private fun riskCheckBody(res: Raw, url: String) {
        val body = smallBodyText(res.bytes) ?: return
        if (!RiskControl.isBusinessRiskCode(body)) return
        val hit = RiskControl.classify(res.code, res.retryAfter, body, System.currentTimeMillis())
        if (hit != RiskControl.Hit.None) throw riskOrHttp(res, url)
    }

    private fun smallBodyText(bytes: ByteArray): String? =
        if (bytes.isEmpty() || bytes.size > 2048) null else runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()

    /**
     * 分片读取图片正文：每片交给 [DownloadBandwidth] 记额度（0 = 不限速时无等待），
     * 协作取消点放在每片之前，暂停/取消能尽快停下。
     */
    private suspend fun readBodyThrottled(resp: okhttp3.Response): ByteArray {
        val body = resp.body ?: return ByteArray(0)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                DownloadBandwidth.consume(n)
            }
        }
        return out.toByteArray()
    }

    /** 关闭自动跟随的客户端副本（策略逐跳校验用）。 */
    private val noFollowClient: OkHttpClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    companion object {
        /**
         * 默认客户端 —— **进程级单例**。
         *
         * 原来是每次调用都 `OkHttpClient.Builder...build` 新建一个。
         * 而 OkHttp 官方明确要求「共享一个实例」：每个 `OkHttpClient` 都自带
         * **连接池**（默认 5 个空闲连接 / 5 分钟）和 **Dispatcher 的线程池**，
         * 新建一个就等于开一堆线程 + 丢掉所有已建立的 TLS 连接。
         * 现有调用点全在热路径上：`SourceEngine` 每次开书都建（第 34/77/191 行）、
         * `OnlineActivity` 每次拉订阅/仓库/图片都建（第 489/819/1369 行）、
         * `SourceRepoCheck` 每轮检查都建（第 57 行）。
         * 刷十来本书就是十几个客户端 → 几十个空闲线程 + 每次重做 TLS 握手。
         *
         * 需要不同行为（如不跟随重定向）的地方应走 [HttpFetcher.noFollowClient]
         * 那种 `client.newBuilder` 派生 —— 派生实例**共享**底层连接池，不会泄漏。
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

        /** 按用途（B-02）分档超时的客户端缓存：都从 sharedClient 派生，共享连接池。 */
        private val purposeClients = ConcurrentHashMap<RetryPolicy.Purpose, OkHttpClient>()

        private fun buildFor(t: RetryPolicy.Timeouts): OkHttpClient {
            val b = sharedClient.newBuilder()
                .connectTimeout(t.connectMs, TimeUnit.MILLISECONDS)
                .readTimeout(t.readMs, TimeUnit.MILLISECONDS)
                .callTimeout(t.callMs, TimeUnit.MILLISECONDS)
            // B-01：代理设置（直连时不动）；派生实例仍共享 sharedClient 的连接池
            ProxyConfig.applyTo(b)
            return b.build()
        }

        /** 代理 / 限速设置变更后清空客户端缓存，下次取用时按新配置重建（共享连接池不丢）。 */
        fun rebuildClients() {
            purposeClients.clear()
        }

        /**
         * 默认客户端。不传 [purpose] 时沿用旧口径（API 档 10s/20s/30s，原为统一的 15s/20s/30s）。
         * 图片字节传输用 [RetryPolicy.Purpose.IMAGE]（读超时更宽），网页/订阅用 HTML 档。
         */
        fun defaultClient(purpose: RetryPolicy.Purpose = RetryPolicy.Purpose.API): OkHttpClient =
            purposeClients.getOrPut(purpose) { buildFor(RetryPolicy.timeouts(purpose)) }

        /** 相对 / 协议相对地址解析（按 RFC 3986，见 [Urls]）。 */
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
