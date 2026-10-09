# -*- coding: utf-8 -*-
"""把 RemoteClient 的 HTTP 层从 HttpURLConnection 换成 OkHttp。

原因：Android 的 HttpURLConnection 不支持自定义方法，PROPFIND 会被直接拒绝
（"Expected one of [OPTIONS, GET, HEAD, POST, PUT, DELETE, TRACE, PATCH]"）。
OkHttp 允许任意方法，并且超时/重定向/连接复用都更可控。
"""
p = r'app\src\main\java\com\dsh\comic\RemoteClient.kt'
t = open(p, encoding='utf-8').read()

# ---- imports ----
t = t.replace('''import java.net.HttpURLConnection
import java.net.URL''', '''import java.net.URL
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody''')

# ---- 客户端单例 ----
t = t.replace('''    private const val CONNECT_TIMEOUT = 12000
    private const val READ_TIMEOUT = 30000''', '''    private const val CONNECT_TIMEOUT = 12_000L
    private const val READ_TIMEOUT = 30_000L
    private val XML = "application/xml; charset=utf-8".toMediaType()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS)
        .writeTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private fun reqBuilder(src: RemoteSource, url: String) = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .apply { if (src.user.isNotEmpty()) header("Authorization", Credentials.basic(src.user, src.pass)) }''')

# ---- propfind ----
old_propfind_start = t.index('    private fun propfind(src: RemoteSource, url: String): String {')
old_propfind_end = t.index('    /** 解析 207 Multi-Status */')
NEW_PROPFIND = '''    private fun propfind(src: RemoteSource, url: String): String {
        val req = reqBuilder(src, url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML))
            .header("Depth", "1")
            .header("Accept", "*/*")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val detail = runCatching { resp.body?.string()?.take(120) }.getOrNull()
                throw Exception("HTTP ${resp.code}${if (detail.isNullOrBlank()) "" else ": $detail"}")
            }
            return resp.body?.string() ?: ""
        }
    }

'''
t = t[:old_propfind_start] + NEW_PROPFIND + t[old_propfind_end:]

# ---- openStream / download / httpGetText ----
start = t.index('    // ================= 取文件 =================')
end = t.index('    // ---------- 工具 ----------')
NEW_FILES = '''    // ================= 取文件 =================

    fun openStream(src: RemoteSource, url: String): InputStream {
        val call = http.newCall(reqBuilder(src, url).get().build())
        val resp = call.execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw Exception("HTTP ${resp.code}")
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
                        if (done - lastTick >= 256 * 1024) {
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

'''
t = t[:start] + NEW_FILES + t[end:]

# ---- httpGetText + auth（HttpURLConnection 版）----
old_tail_start = t.index('    private fun auth(conn: HttpURLConnection, src: RemoteSource) {')
old_tail_end = t.rindex('}')
NEW_TAIL = '''    private fun httpGetText(src: RemoteSource, url: String): String {
        val req = reqBuilder(src, url).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
            return resp.body?.string() ?: ""
        }
    }
}
'''
t = t[:old_tail_start] + NEW_TAIL

open(p, 'w', encoding='utf-8', newline='').write(t)
print('RemoteClient switched to OkHttp')
