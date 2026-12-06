// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.network

import android.content.Context
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import com.dsh.comic.mihon.MihonHost
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttp client for Mihon-style extensions.
 */
class NetworkHelper(context: Context) {

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(UncaughtExceptionInterceptor())
        .addInterceptor(UserAgentInterceptor { MihonHost.userAgent })
        .addInterceptor(CloudflareInterceptor())
        .cookieJar(MemoryCookieJar)
        .cache(Cache(File(context.cacheDir, "mihon_http"), 32L * 1024L * 1024L))
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Deprecated(
        message = "The provided regular client should have cloudflare handling capability",
        replaceWith = ReplaceWith("client"),
    )
    val cloudflareClient: OkHttpClient = client
}

/** Small in-memory cookie jar. Enough for sites that only need session cookies. */
internal object MemoryCookieJar : CookieJar {
    private val store = HashMap<String, MutableList<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(store) {
            val list = store.getOrPut(url.host) { mutableListOf() }
            for (c in cookies) {
                list.removeAll { it.name == c.name && it.path == c.path }
                list.add(c)
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(store) {
        val now = System.currentTimeMillis()
        store[url.host]?.filter { it.expiresAt > now } ?: emptyList()
    }
}
