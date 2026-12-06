// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.network.interceptor

import okhttp3.Interceptor
import okhttp3.Response

class UserAgentInterceptor(
    private val defaultUserAgentProvider: () -> String,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        return if (original.header("User-Agent").isNullOrEmpty()) {
            chain.proceed(
                original.newBuilder()
                    .removeHeader("User-Agent")
                    .addHeader("User-Agent", defaultUserAgentProvider())
                    .build()
            )
        } else {
            chain.proceed(original)
        }
    }
}
