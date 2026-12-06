// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.source.online

import com.dsh.comic.mihon.MihonHost
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import java.net.URI
import java.security.MessageDigest

/**
 * Base implementation for website-backed sources.
 */
abstract class HttpSource : CatalogueSource {

    protected val network: NetworkHelper
        get() = MihonHost.network

    abstract val baseUrl: String

    open fun getHomeUrl(): String = baseUrl

    open val versionId: Int = 1

    override val id: Long by lazy { generateId(name, lang, versionId) }

    val headers: Headers by lazy { headersBuilder().build() }

    open val client: OkHttpClient
        get() = network.client

    protected open fun headersBuilder(): Headers.Builder =
        Headers.Builder().add("User-Agent", MihonHost.userAgent)

    override fun toString(): String = name

    override suspend fun getPopularManga(page: Int): MangasPage =
        popularMangaParse(client.newCall(popularMangaRequest(page)).awaitSuccess())

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun popularMangaRequest(page: Int): Request = throw Exception("Stub!")

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun popularMangaParse(response: Response): MangasPage = throw Exception("Stub!")

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        searchMangaParse(client.newCall(searchMangaRequest(page, query, filters)).awaitSuccess())

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
        throw Exception("Stub!")

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun searchMangaParse(response: Response): MangasPage = throw Exception("Stub!")

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        latestUpdatesParse(client.newCall(latestUpdatesRequest(page)).awaitSuccess())

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun latestUpdatesRequest(page: Int): Request = throw Exception("Stub!")

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun latestUpdatesParse(response: Response): MangasPage = throw Exception("Stub!")

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val updatedManga = if (fetchDetails) {
            mangaDetailsParse(client.newCall(mangaDetailsRequest(manga)).awaitSuccess())
        } else {
            manga
        }
        val updatedChapters = if (fetchChapters) {
            chapterListParse(client.newCall(chapterListRequest(manga)).awaitSuccess())
        } else {
            chapters
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    open fun mangaDetailsRequest(manga: SManga): Request = throw Exception("Stub!")

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun mangaDetailsParse(response: Response): SManga = throw Exception("Stub!")

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun chapterListRequest(manga: SManga): Request = throw Exception("Stub!")

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun chapterListParse(response: Response): List<SChapter> = throw Exception("Stub!")

    override suspend fun getPageList(chapter: SChapter): List<Page> =
        pageListParse(client.newCall(pageListRequest(chapter)).awaitSuccess())

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun pageListRequest(chapter: SChapter): Request = throw Exception("Stub!")

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun pageListParse(response: Response): List<Page> = throw Exception("Stub!")

    open suspend fun getImageUrl(page: Page): String {
        page.imageUrl?.takeIf { it.isNotBlank() }?.let { return it }
        return imageUrlParse(client.newCall(imageUrlRequest(page)).awaitSuccess())
    }

    /**
     * Newer extensions override this to resolve multi-host image URLs themselves.
     * The default keeps the old behavior.
     */
    open fun getImageRequest(page: Page): Request = imageRequest(page)

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun imageUrlRequest(page: Page): Request = GET(page.url, headers)

    @Deprecated(
        "The helper functions are inherently limiting. Source developers should make their own implementation.",
    )
    protected open fun imageUrlParse(response: Response): String = throw Exception("Stub!")

    protected open fun imageRequest(page: Page): Request =
        GET(page.imageUrl?.takeIf { it.isNotBlank() } ?: page.url, headers)

    fun SChapter.setUrlWithoutDomain(url: String) {
        this.url = getUrlWithoutDomain(url)
    }

    fun SManga.setUrlWithoutDomain(url: String) {
        this.url = getUrlWithoutDomain(url)
    }

    private fun getUrlWithoutDomain(orig: String): String {
        if (!orig.startsWith("http://") && !orig.startsWith("https://")) return orig
        return runCatching {
            val uri = URI(orig)
            buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.rawQuery?.let { append('?').append(it) }
                uri.rawFragment?.let { append('#').append(it) }
            }
        }.getOrDefault(orig)
    }

    open fun getMangaUrl(manga: SManga): String =
        if (manga.url.startsWith("http://") || manga.url.startsWith("https://")) manga.url
        else baseUrl + manga.url

    open fun getChapterUrl(chapter: SChapter): String =
        if (chapter.url.startsWith("http://") || chapter.url.startsWith("https://")) chapter.url
        else baseUrl + chapter.url

    @Deprecated("All modifications should be done when constructing the chapter")
    open fun prepareNewChapter(chapter: SChapter, manga: SManga) {}

    // ---- Deprecated Rx bridges ----

    @Deprecated("Use the suspend API instead", ReplaceWith("getPopularManga"))
    override fun fetchPopularManga(page: Int): Observable<MangasPage> =
        Observable.fromCallable { runBlocking { getPopularManga(page) } }

    @Deprecated("Use the suspend API instead", ReplaceWith("getSearchManga"))
    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> =
        Observable.fromCallable { runBlocking { getSearchManga(page, query, filters) } }

    @Deprecated("Use the suspend API instead", ReplaceWith("getLatestUpdates"))
    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> =
        Observable.fromCallable { runBlocking { getLatestUpdates(page) } }

    @Deprecated("Use the combined suspend API instead", ReplaceWith("getMangaUpdate"))
    override fun fetchMangaDetails(manga: SManga): Observable<SManga> =
        Observable.fromCallable { runBlocking { getMangaUpdate(manga, emptyList(), true, false).manga } }

    @Deprecated("Use the combined suspend API instead", ReplaceWith("getMangaUpdate"))
    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> =
        Observable.fromCallable { runBlocking { getMangaUpdate(manga, emptyList(), false, true).chapters } }

    @Deprecated("Use the suspend API instead", ReplaceWith("getPageList"))
    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> =
        Observable.fromCallable { runBlocking { getPageList(chapter) } }

    @Deprecated("Use the suspend API instead", ReplaceWith("getImageUrl"))
    open fun fetchImageUrl(page: Page): Observable<String> =
        Observable.fromCallable { runBlocking { getImageUrl(page) } }

    private fun generateId(name: String, lang: String, versionId: Int): Long {
        val key = "${name.lowercase()}/$lang/$versionId"
        val bytes = MessageDigest.getInstance("MD5").digest(key.toByteArray())
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (bytes[i].toLong() and 0xFF)
        }
        return value and Long.MAX_VALUE
    }
}
