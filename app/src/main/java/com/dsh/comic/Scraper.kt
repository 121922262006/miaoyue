package com.dsh.comic

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 元数据刮削的网络层（P2-⑲）。
 *
 * 两个源一起搜：
 * - **Bangumi**：中文条目最全（国漫/汉化本首选）；
 * - **AniList**：罗马字/英文条目全，兜底。
 *
 * 礼貌约定：带自定义 UA（Bangumi 明确要求）、超时短、一次只发两个请求、
 * 失败就静默降级（刮不到元数据不该打断用户手上的事）。
 *
 * R79（清单 B-07）：所有远程请求都经过 [throttle]（元数据节流调度器）——
 * 同关键词串行、全局并发与最小间隔可配（[configureThrottle]）、按域名失败退避 15 分钟、
 * 连续失败 3 次熔断 15 分钟（[MetaThrottle.reset] 手动重试）。
 */
object Scraper {

    private const val TAG = "MiaoyueScraper"
    private const val UA = "miaoyue/0.8 (+https://github.com/local/miaoyue; personal comic reader)"

    /** 节流路径键：Bangumi 搜索接口所在域名。 */
    const val PATH_BANGUMI = "api.bgm.tv"

    /** 节流路径键：AniList GraphQL 所在域名。 */
    const val PATH_ANILIST = "graphql.anilist.co"

    /** 元数据接口节流调度器（进程内单例；配置由设置页 / 刮削入口按 Prefs 同步）。 */
    val throttle = MetaThrottle()

    /** 把设置里的「元数据并发」「元数据请求间隔」应用到 [throttle]，改动对后续请求即时生效。 */
    fun configureThrottle(concurrency: Int, intervalMs: Long) {
        throttle.configure(concurrency, intervalMs)
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * 一起搜两个源；任一失败不影响另一个。
     *
     * **两个源都查、并行发**（而不是"Bangumi 没有才查 AniList"）：
     * 实测 Bangumi 的搜索接口**不返回 infobox**，也就是说它给不了作者；
     * 而 AniList 的 staff 字段有作者。并行发把延迟压到 max(t1,t2)，
     * 合并后由 [Metadata.rank] 去重排序，同一部作品会留下信息更全的那条。
     *
     * 节流：同一个关键词只会有一个请求在飞（重复触发第二次等第一次结束后再发）；
     * 被退避 / 熔断的源直接跳过（不发请求），另一源照常返回。
     */
    suspend fun search(query: String): List<Metadata.Candidate> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        return@withContext coroutineScope {
            val bgm = async { searchOne(PATH_BANGUMI, q) { searchBangumi(q) } }
            val ani = async { searchOne(PATH_ANILIST, q) { searchAniList(q) } }
            val b = bgm.await()
            val a = ani.await()
            // 一行日志就能看出是"源挂了"还是"源里真没有"——刮削失败最先要区分这两件事
            android.util.Log.i(TAG, "搜索「$q」→ bangumi=${b.size} anilist=${a.size}")
            Metadata.rank(q, b + a)
        }
    }

    /** 单个源的受控搜索：经 [throttle] 执行，把成功 / 被拦 / 失败统一翻成结果列表（失败静默为空）。 */
    private suspend fun searchOne(
        path: String,
        q: String,
        block: () -> List<Metadata.Candidate>,
    ): List<Metadata.Candidate> {
        return when (val r = throttle.run(path, q) { block() }) {
            is MetaThrottle.Result.Ok -> r.value
            is MetaThrottle.Result.Blocked -> {
                android.util.Log.i(TAG, "搜索「$q」@$path 被节流：${r.message}")
                emptyList()
            }
            is MetaThrottle.Result.Failed -> {
                android.util.Log.w(TAG, "$path 搜索失败：${r.error.javaClass.simpleName} ${r.error.message}")
                emptyList()
            }
        }
    }

    /**
     * Bangumi 旧版搜索接口：字段比 v0 多、且不需要 token。
     *
     * 网络 / HTTP / 空响应失败会抛 [IOException]（由 [search] 的节流器记为失败并退避）。
     */
    fun searchBangumi(query: String): List<Metadata.Candidate> {
        val url = "https://api.bgm.tv/search/subject/" +
            java.net.URLEncoder.encode(query, "UTF-8") +
            "?type=2&responseGroup=large&max_results=10"
        val text = getText(url)
        return Metadata.parseBangumi(text)
    }

    /**
     * AniList GraphQL：一次查询拿标题/简介/封面/年份/评分/作者。
     *
     * 失败同样抛 [IOException]（见 [searchBangumi]）。
     */
    fun searchAniList(query: String): List<Metadata.Candidate> {
        val body = """
            {"query":"query(${'$'}q:String){Page(page:1,perPage:10){media(search:${'$'}q,type:MANGA){id title{romaji native english} description coverImage{large} startDate{year} averageScore genres staff(perPage:1){edges{node{name{full}}}}}}}",
             "variables":{"q":${quote(query)}}}
        """.trimIndent()
        val text = postJson("https://graphql.anilist.co", body)
        return Metadata.parseAniList(text)
    }

    private fun quote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** GET 文本；非 2xx / 空响应抛 [IOException]。 */
    private fun getText(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", UA).get().build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                android.util.Log.w(TAG, "GET $url -> HTTP ${r.code}")
                throw IOException("HTTP ${r.code}")
            }
            return r.body?.string() ?: throw IOException("空响应")
        }
    }

    /** POST JSON 拿文本；非 2xx / 空响应抛 [IOException]。 */
    private fun postJson(url: String, json: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .post(json.toRequestBody(jsonType))
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                val snippet = runCatching { r.body?.string()?.take(200) }.getOrNull()
                android.util.Log.w(TAG, "POST $url -> HTTP ${r.code}  body=$snippet")
                throw IOException("HTTP ${r.code}")
            }
            return r.body?.string() ?: throw IOException("空响应")
        }
    }

    /**
     * 拿封面原图（给 CoverLoader 落盘用）。
     *
     * 同样经过节流：路径键取封面域名（[MetaThrottle.hostKey]），不同图床互不拖累；
     * 失败 / 被退避 / 熔断都返回 null（封面是锦上添花，不影响元数据写入）。
     */
    suspend fun fetchCover(url: String): ByteArray? = withContext(Dispatchers.IO) {
        val r = throttle.run(MetaThrottle.hostKey(url), url) {
            val req = Request.Builder().url(url).header("User-Agent", UA).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                resp.body?.bytes() ?: throw IOException("空响应")
            }
        }
        when (r) {
            is MetaThrottle.Result.Ok -> r.value
            is MetaThrottle.Result.Blocked -> {
                android.util.Log.i(TAG, "封面 $url 被节流：${r.message}")
                null
            }
            is MetaThrottle.Result.Failed -> {
                android.util.Log.w(TAG, "封面 $url 失败：${r.error.javaClass.simpleName} ${r.error.message}")
                null
            }
        }
    }
}
