package com.dsh.comic

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
 */
object Scraper {

    private const val TAG = "MiaoyueScraper"
    private const val UA = "miaoyue/0.8 (+https://github.com/local/miaoyue; personal comic reader)"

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
     */
    suspend fun search(query: String): List<Metadata.Candidate> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        var b: List<Metadata.Candidate> = emptyList()
        var a: List<Metadata.Candidate> = emptyList()
        return@withContext coroutineScope {
            val bgm = async {
                runCatching { searchBangumi(q) }
                    .onFailure { android.util.Log.w(TAG, "bangumi 搜索失败: ${it.javaClass.simpleName} ${it.message}") }
                    .getOrDefault(emptyList())
            }
            val ani = async {
                runCatching { searchAniList(q) }
                    .onFailure { android.util.Log.w(TAG, "anilist 搜索失败: ${it.javaClass.simpleName} ${it.message}") }
                    .getOrDefault(emptyList())
            }
            b = bgm.await()
            a = ani.await()
            // 一行日志就能看出是"源挂了"还是"源里真没有"——刮削失败最先要区分这两件事
            android.util.Log.i(TAG, "搜索「$q」→ bangumi=${b.size} anilist=${a.size}")
            Metadata.rank(q, b + a)
        }
    }

    /** Bangumi 旧版搜索接口：字段比 v0 多、且不需要 token。 */
    fun searchBangumi(query: String): List<Metadata.Candidate> {
        val url = "https://api.bgm.tv/search/subject/" +
            java.net.URLEncoder.encode(query, "UTF-8") +
            "?type=2&responseGroup=large&max_results=10"
        val text = getText(url) ?: return emptyList()
        return Metadata.parseBangumi(text)
    }

    /** AniList GraphQL：一次查询拿标题/简介/封面/年份/评分/作者。 */
    fun searchAniList(query: String): List<Metadata.Candidate> {
        val body = """
            {"query":"query(${'$'}q:String){Page(page:1,perPage:10){media(search:${'$'}q,type:MANGA){id title{romaji native english} description coverImage{large} startDate{year} averageScore genres staff(perPage:1){edges{node{name{full}}}}}}}",
             "variables":{"q":${quote(query)}}}
        """.trimIndent()
        val text = postJson("https://graphql.anilist.co", body) ?: return emptyList()
        return Metadata.parseAniList(text)
    }

    private fun quote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun getText(url: String): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", UA).get().build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                android.util.Log.w(TAG, "GET $url -> HTTP ${r.code}")
                return@use null
            }
            r.body?.string()
        }
    }.onFailure {
        android.util.Log.w(TAG, "GET $url 失败: ${it.javaClass.simpleName} ${it.message}")
    }.getOrNull()

    private fun postJson(url: String, json: String): String? = runCatching {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .post(json.toRequestBody(jsonType))
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                android.util.Log.w(TAG, "POST $url -> HTTP ${r.code}  body=${r.body?.string()?.take(200)}")
                return@use null
            }
            r.body?.string()
        }
    }.onFailure {
        android.util.Log.w(TAG, "POST $url 失败: ${it.javaClass.simpleName} ${it.message}")
    }.getOrNull()

    /** 拿封面原图（给 CoverLoader 落盘用） */
    suspend fun fetchCover(url: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", UA).get().build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use null
                r.body?.bytes()
            }
        }.getOrNull()
    }
}
