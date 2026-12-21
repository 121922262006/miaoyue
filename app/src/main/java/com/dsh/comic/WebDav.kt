package com.dsh.comic

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 极简 WebDAV 客户端（P2-⑯ 用）。
 *
 * 只实现进度同步需要的三个动作：**PROPFIND 列目录 / GET 读 / PUT 写**。
 * 不上 MKCOL（目录让用户自己在网盘里建好）、不做锁、不解析完整的 DAV 属性——
 * 目标端是用户自己的网盘（坚果云/Nextcloud/NAS/alist），够用即止。
 *
 * 凭据只存在本机 SharedPreferences，**不上传、不经过任何我们的服务器**。
 */
object WebDav {

    data class Config(
        /** 例如 https://dav.jianguoyun.com/dav/ 或 http://192.168.1.9:5244/dav/ */
        val baseUrl: String,
        val user: String,
        val pass: String,
        /** 子目录（可为空）；会在末尾统一补 '/' */
        val dir: String = "",
    ) {
        /** 目录完整地址，末尾必带 '/' */
        val dirUrl: String
            get() {
                val b = baseUrl.trim().trimEnd('/')
                val d = dir.trim().trim('/')
                return if (d.isEmpty()) "$b/" else "$b/$d/"
            }

        fun fileUrl(name: String) = dirUrl + name

        /**
         * 校验 baseUrl 形态：合法返回 null；否则返回明确中文文案。
         * 只管地址本身（空/空白、scheme、host 缺失），账号密码不在这层。
         */
        internal fun validate(): String? {
            val raw = baseUrl.trim()
            if (raw.isEmpty()) return "WebDAV 地址不能为空"
            val schemeLen = when {
                raw.startsWith("https://", ignoreCase = true) -> 8
                raw.startsWith("http://", ignoreCase = true) -> 7
                else -> return "地址要以 http:// 或 https:// 开头（如 https://dav.example.com/dav/）"
            }
            val host = raw.substring(schemeLen)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .trim()
            if (host.isEmpty()) return "地址缺少主机名（如 dav.example.com 或 192.168.1.9）"
            return null
        }
    }

    private const val TAG = "MiaoyueWebDav"
    private const val PROPFIND_BODY =
        """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:getcontentlength/></d:prop></d:propfind>"""

    private val http: OkHttpClient by lazy {
        // WebDAV 常在局域网/慢网盘上，超时给宽一点，但也不能无限等
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val xmlType = "application/xml; charset=utf-8".toMediaType()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun req(url: String, cfg: Config) = Request.Builder()
        .url(url)
        .header("Authorization", Credentials.basic(cfg.user, cfg.pass))
        .header("User-Agent", "miaoyue/0.8")

    /** 列目录，返回文件名（不含路径）。失败返回 null（区分"空目录"和"请求失败"）。 */
    suspend fun list(cfg: Config): List<String>? = withContext(Dispatchers.IO) {
        runCatching {
            val r = http.newCall(
                req(cfg.dirUrl, cfg).method("PROPFIND", PROPFIND_BODY.toRequestBody(xmlType))
                    .header("Depth", "1")
                    .build()
            ).execute()
            r.use {
                if (!it.isSuccessful) {
                    android.util.Log.w(TAG, "PROPFIND ${cfg.dirUrl} -> HTTP ${it.code}")
                    return@use null
                }
                stripSelf(parseMultiStatus(it.body?.string()), cfg.dirUrl)
            }
        }.onFailure { android.util.Log.w(TAG, "PROPFIND 失败: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull()
    }

    suspend fun get(cfg: Config, name: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            http.newCall(req(cfg.fileUrl(name), cfg).get().build()).execute().use {
                if (!it.isSuccessful) {
                    // 404 是正常情况（这台设备第一次同步），不当错误
                    if (it.code != 404) android.util.Log.w(TAG, "GET $name -> HTTP ${it.code}")
                    return@use null
                }
                it.body?.string()
            }
        }.getOrNull()
    }

    suspend fun put(cfg: Config, name: String, text: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            http.newCall(
                req(cfg.fileUrl(name), cfg).put(text.toRequestBody(jsonType)).build()
            ).execute().use {
                if (!it.isSuccessful) android.util.Log.w(TAG, "PUT $name -> HTTP ${it.code}")
                it.isSuccessful
            }
        }.getOrDefault(false)
    }

    /** 探活：只要 PROPFIND 不是 4xx/连接失败，就认为配置可用 */
    suspend fun test(cfg: Config): String = withContext(Dispatchers.IO) {
        runCatching {
            http.newCall(
                req(cfg.dirUrl, cfg).method("PROPFIND", PROPFIND_BODY.toRequestBody(xmlType))
                    .header("Depth", "1")
                    .build()
            ).execute().use { r ->
                when {
                    r.isSuccessful -> probeOkMessage(stripSelf(parseMultiStatus(r.body?.string()), cfg.dirUrl).size)
                    r.code == 401 || r.code == 403 -> "账号或密码不对（HTTP ${r.code}）"
                    r.code == 404 -> "目录不存在：检查地址末尾的路径（HTTP 404）"
                    r.code == 405 -> "服务器不接受 PROPFIND，可能不是 WebDAV 地址（HTTP 405）"
                    else -> "服务器返回 HTTP ${r.code}"
                }
            }
        }.getOrElse { "连不上：${it.javaClass.simpleName} ${it.message}" }
    }

    /**
     * 解析 multistatus 响应里的 `<d:href>` 列表（纯逻辑，可用样例单测）。
     *
     * 不用完整 XML 解析器：响应可能有命名空间前缀差异（d:/D:/无前缀），
     * 用正则取 href 足够稳，而且不会被奇怪的命名空间搞崩。
     */
    fun parseMultiStatus(xml: String?): List<String> {
        if (xml.isNullOrBlank()) return emptyList()
        val out = ArrayList<String>()
        val re = Regex("""<[a-zA-Z0-9]*:?href[^>]*>(.*?)</[a-zA-Z0-9]*:?href>""", RegexOption.DOT_MATCHES_ALL)
        for (m in re.findAll(xml)) {
            val raw = m.groupValues[1].trim()
            if (raw.isEmpty()) continue
            out.add(decodeHref(raw))
        }
        return out
    }

    /** href 是 URL 编码过的，且可能是绝对路径或完整 URL；统一成"文件名" */
    private fun decodeHref(href: String): String {
        val decoded = runCatching { java.net.URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
        return decoded.trimEnd('/').substringAfterLast('/')
    }

    /** 去掉目录自身那条（PROPFIND 会把父目录也列出来） */
    private fun stripSelf(hrefs: List<String>?, dirUrl: String): List<String> {
        val self = decodeHref(dirUrl)
        return (hrefs ?: emptyList()).filter { it.isNotEmpty() && it != self }
    }

    /** 探活成功后的目录摘要（纯函数，便于单测）：空目录单独成句，避免「0 个文件」。 */
    internal fun probeOkMessage(count: Int): String =
        if (count == 0) "连接成功，目录是空的" else "连接成功，目录里有 $count 个文件"
}
