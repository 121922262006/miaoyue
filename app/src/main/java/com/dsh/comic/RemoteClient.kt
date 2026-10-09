package com.dsh.comic

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.net.URL
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 访问用户自己的网络存储：
 *  - **WebDAV**：用标准的 `PROPFIND`（Depth: 1）列目录
 *  - **HTTP 目录**：解析 nginx / Alist 之类 autoindex 页面里的 `<a href>`
 *
 * 只做「列目录 + 取文件」两件事，没有任何针对特定站点的抓取规则。
 */
object RemoteClient {

    private const val UA = "Mozilla/5.0 (Linux; Android 12) ComicReader/0.2"

    /**
     * 超时策略（2026-10-09 细化）：
     *  - 列目录（PROPFIND / autoindex）是「网页级」小请求，连不上就该快点报错，
     *    所以 connect 10s / read 20s；
     *  - 下载大文件（漫画几百 MB）走后一个客户端的 callTimeout=null（不限总时长），
     *    但**单次读取**给 30s——网盘挂起时能感知到，而不是永久卡死。
     */
    private const val CONNECT_TIMEOUT = 10_000L
    private const val LIST_READ_TIMEOUT = 20_000L
    private const val DL_READ_TIMEOUT = 30_000L

    /** 列目录重试：临时性错误（超时/连接抖动/5xx）最多试 3 次，退避 0.4s → 1.2s */
    private const val LIST_RETRY = 3
    private val RETRY_BACKOFF_MS = longArrayOf(400L, 1200L)

    private val XML = "application/xml; charset=utf-8".toMediaType()

    /** 列目录用：短超时 + 自动重试交给 [RetryInterceptor] */
    private val httpList: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT, TimeUnit.MILLISECONDS)
        .readTimeout(LIST_READ_TIMEOUT, TimeUnit.MILLISECONDS)
        .writeTimeout(LIST_READ_TIMEOUT, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .addInterceptor(RetryInterceptor())
        .build()

    /** 下载用：读超时放宽到 30s，总时长不限（边下边报进度，用户能看见在动） */
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT, TimeUnit.MILLISECONDS)
        .readTimeout(DL_READ_TIMEOUT, TimeUnit.MILLISECONDS)
        .writeTimeout(DL_READ_TIMEOUT, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * 只对**幂等的列目录请求**做自动重试。
     * 网络抖动 / 服务器短暂 502 都能自愈；404、401 这类「确定性的错」不重试，避免白等。
     */
    private class RetryInterceptor : okhttp3.Interceptor {
        override fun intercept(chain: okhttp3.Interceptor.Chain): okhttp3.Response {
            var last: Exception? = null
            for (attempt in 0 until LIST_RETRY) {
                try {
                    val resp = chain.proceed(chain.request())
                    // 5xx 是服务端临时性问题，重试；其余直接返回
                    if (resp.code in 500..599 && attempt < LIST_RETRY - 1) {
                        resp.close()
                        sleep(RETRY_BACKOFF_MS[attempt.coerceAtMost(RETRY_BACKOFF_MS.size - 1)])
                        continue
                    }
                    return resp
                } catch (e: java.io.IOException) {
                    last = e
                    if (attempt >= LIST_RETRY - 1) break
                    sleep(RETRY_BACKOFF_MS[attempt.coerceAtMost(RETRY_BACKOFF_MS.size - 1)])
                }
            }
            throw last ?: java.io.IOException("请求失败")
        }
    }

    private fun sleep(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }

    private fun reqBuilder(src: RemoteSource, url: String) = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .apply { if (src.user.isNotEmpty()) header("Authorization", Credentials.basic(src.user, src.pass)) }

    data class Entry(
        val name: String,
        val url: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long
    ) {
        val isComic: Boolean get() = !isDir && LibraryScanner.kindOf(name) != null
    }

    data class Listing(val entries: List<Entry>, val error: String? = null) {
        val ok: Boolean get() = error == null
    }

    // ================= 列目录 =================

    suspend fun list(src: RemoteSource, path: String): Listing = withContext(Dispatchers.IO) {
        try {
            val url = joinUrl(src.baseUrl, path)
            val raw = when (src.type) {
                RemoteSource.Type.WEBDAV -> propfind(src, url)
                RemoteSource.Type.HTTP_DIR -> httpGetText(src, url)
            }
            val entries = when (src.type) {
                RemoteSource.Type.WEBDAV -> parsePropfind(raw, url)
                RemoteSource.Type.HTTP_DIR -> parseHtmlIndex(raw, url)
            }.filter { it.name.isNotEmpty() && it.name != "." && it.name != ".." }
                .sortedWith { a, b ->
                    if (a.isDir != b.isDir) (if (a.isDir) -1 else 1)
                    else NaturalOrder.compare(a.name, b.name)
                }
            Listing(entries)
        } catch (e: Exception) {
            Listing(emptyList(), friendly(e))
        }
    }

    /**
     * 把底层异常翻译成用户看得懂的话。
     * 2026-10-09：细分「连接超时」与「读取超时」——前者多半是地址/网络不通，
     * 后者是服务器活着但不回应（网盘限速、目录太大、服务假死），给的建议完全不同。
     */
    private fun friendly(e: Exception): String {
        val m = e.message ?: ""
        return when {
            // ---- 先按异常类型分流（比抠 message 更可靠）----
            e is java.net.SocketTimeoutException -> {
                if (m.contains("connect", true) || m.contains("connect timed out", true))
                    "连接超时：连不上服务器，检查地址与网络（可能不在同一局域网）"
                else
                    "读取超时：服务器没在 20 秒内响应，可能是网盘限速或服务假死，稍后重试"
            }
            e is java.net.UnknownHostException ->
                "域名解析失败：${e.message ?: ""}，检查地址拼写或本机 DNS"
            e is java.net.ConnectException ->
                "连不上服务器：${e.message ?: ""}（服务没开？端口不对？）"
            e is java.net.NoRouteToHostException ->
                "网络不可达：检查 Wi-Fi / 数据网络是否正常"
            e is javax.net.ssl.SSLException ->
                "HTTPS 证书有问题：${e.message ?: ""}（自建服务可改用 http://）"
            e is java.io.InterruptedIOException ->
                "网络中断（已自动重试 3 次都不通）"

            // ---- 再按 HTTP 状态码 ----
            m.contains("401") -> "需要账号密码（认证失败）"
            m.contains("403") -> "服务器拒绝访问（可能没开 WebDAV 权限）"
            m.contains("404") -> "路径不存在"
            m.contains("405") -> "这个地址不支持 WebDAV，试试改成「HTTP 目录」类型"
            m.contains("500") || m.contains("502") || m.contains("503") ->
                "服务器出错了（${m.take(40)}），已自动重试仍失败，稍后再试"

            // ---- 兜底 ----
            m.contains("timeout", true) -> "请求超时，检查网络或服务器地址"
            m.isNotEmpty() -> m
            else -> e.javaClass.simpleName
        }
    }

    private fun joinUrl(base: String, path: String): String {
        if (path.isEmpty()) return base
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        return base.trimEnd('/') + "/" + path.trimStart('/')
    }

    // ---------- WebDAV ----------

    private val PROPFIND_BODY = """
        <?xml version="1.0" encoding="utf-8"?>
        <d:propfind xmlns:d="DAV:"><d:prop>
          <d:displayname/>
          <d:getcontentlength/>
          <d:getlastmodified/>
          <d:resourcetype/>
        </d:prop></d:propfind>
    """.trimIndent()

    private fun propfind(src: RemoteSource, url: String): String {
        val req = reqBuilder(src, url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML))
            .header("Depth", "1")
            .header("Accept", "*/*")
            .build()
        httpList.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val detail = runCatching { resp.body?.string()?.take(120) }.getOrNull()
                throw Exception("HTTP ${resp.code}${if (detail.isNullOrBlank()) "" else ": $detail"}")
            }
            return resp.body?.string() ?: ""
        }
    }

    /** 解析 207 Multi-Status */
    fun parsePropfind(xml: String, requestUrl: String): List<Entry> {
        val out = ArrayList<Entry>()
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        p.setInput(StringReader(xml))

        var inResponse = false
        var inResourceType = false
        var href = ""
        var display = ""
        var length = -1L
        var modified = 0L
        var isDir = false
        val text = StringBuilder()

        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    text.setLength(0)
                    when (p.name?.lowercase(Locale.ROOT)) {
                        "response" -> {
                            inResponse = true
                            href = ""; display = ""; length = -1L; modified = 0L; isDir = false
                        }
                        "resourcetype" -> inResourceType = true
                        "collection" -> if (inResponse && inResourceType) isDir = true
                    }
                }
                XmlPullParser.TEXT -> text.append(p.text ?: "")
                XmlPullParser.END_TAG -> {
                    if (inResponse) {
                        val v = text.toString().trim()
                        when (p.name?.lowercase(Locale.ROOT)) {
                            "href" -> if (href.isEmpty()) href = v
                            "displayname" -> display = v
                            "getcontentlength" -> length = v.toLongOrNull() ?: -1L
                            "getlastmodified" -> modified = parseHttpDate(v)
                            "resourcetype" -> inResourceType = false
                            "response" -> {
                                inResponse = false
                                toEntry(href, display, isDir, length, modified, requestUrl)?.let { out.add(it) }
                            }
                        }
                    }
                }
            }
            ev = p.next()
        }
        return out
    }

    private fun toEntry(
        href: String, display: String, isDir: Boolean, length: Long, modified: Long, requestUrl: String
    ): Entry? {
        if (href.isEmpty()) return null
        val abs = absolutize(href, requestUrl) ?: return null
        // 目录自身那条（href 与请求路径相同）跳过
        if (trimSlash(abs) == trimSlash(requestUrl)) return null
        val decoded = runCatching { URLDecoder.decode(abs.substringAfterLast('/'), "UTF-8") }.getOrDefault("")
        val name = display.ifEmpty { decoded }
        if (name.isEmpty()) return null
        return Entry(name, abs, isDir, if (length < 0) 0L else length, modified)
    }

    private fun trimSlash(s: String) = s.trimEnd('/')

    private fun absolutize(href: String, requestUrl: String): String? = runCatching {
        if (href.startsWith("http://") || href.startsWith("https://")) href
        else URL(URL(requestUrl), href).toString()
    }.getOrNull()

    private fun parseHttpDate(s: String): Long {
        if (s.isEmpty()) return 0L
        for (f in arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )) {
            runCatching {
                return SimpleDateFormat(f, Locale.US).parse(s)?.time ?: 0L
            }
        }
        return 0L
    }

    // ---------- HTTP 目录（autoindex HTML） ----------

    private val LINK = Regex("""<a\s+[^>]*href\s*=\s*["']([^"']+)["'][^>]*>(.*?)</a>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun parseHtmlIndex(html: String, requestUrl: String): List<Entry> {
        val out = ArrayList<Entry>()
        for (m in LINK.findAll(html)) {
            val href = m.groupValues[1]
            if (href.startsWith("?") || href.startsWith("#")) continue
            if (href.startsWith("http") && !href.startsWith(requestUrl.takeWhile { it != '?' })) continue
            val abs = absolutize(href, requestUrl) ?: continue
            if (trimSlash(abs) == trimSlash(requestUrl)) continue
            val clean = href.substringBefore('?').substringBefore('#')
            val decoded = runCatching {
                URLDecoder.decode(clean.trimEnd('/').substringAfterLast('/'), "UTF-8")
            }.getOrDefault("")
            if (decoded.isEmpty()) continue
            val isDir = clean.endsWith("/")
            val label = m.groupValues[2].replace(Regex("<[^>]+>"), "").trim().ifEmpty { decoded }
            out.add(Entry(label, abs, isDir, 0L, 0L))
        }
        return out.distinctBy { it.url }
    }

    // ================= 取文件 =================

    fun openStream(src: RemoteSource, url: String): InputStream {
        val call = http.newCall(reqBuilder(src, url).get().build())
        val resp = call.execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw Exception(friendly(Exception("HTTP ${resp.code}")))
        }
        return resp.body!!.byteStream()
    }

    /**
     * 下载到指定文件，边下边报进度；先写 .part 再改名，中断不会留下半个文件。
     * @return 实际写入的字节数
     */
    suspend fun download(
        src: RemoteSource,
        url: String,
        dest: File,
        onProgress: (done: Long, total: Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val tmp = File(dest.parentFile, dest.name + ".part")
        tmp.parentFile?.mkdirs()
        val call = http.newCall(reqBuilder(src, url).get().build())
        var done = 0L
        call.execute().use { resp ->
            if (!resp.isSuccessful) throw Exception(friendly(Exception("HTTP ${resp.code}")))
            val body = resp.body ?: throw Exception("服务器没有返回内容")
            val total = body.contentLength()
            var lastTick = 0L
            body.byteStream().use { ins ->
                tmp.outputStream().use { outs ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        outs.write(buf, 0, n)
                        done += n
                        if (done - lastTick >= 128 * 1024) {
                            lastTick = done
                            onProgress(done, total)
                        }
                    }
                    outs.flush()
                }
            }
        }
        onProgress(done, done)
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        done
    }

    // ---------- 工具 ----------

    private fun httpGetText(src: RemoteSource, url: String): String {
        val req = reqBuilder(src, url).get().build()
        httpList.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
            return resp.body?.string() ?: ""
        }
    }
}
