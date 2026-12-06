// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.network.interceptor

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Placeholder Cloudflare interceptor.
 *
 * Mihon extensions check that a client carries this interceptor; most non-Cloudflare
 * sources never actually need the challenge bypass. Keeping a no-op here makes the
 * client contract valid without embedding a WebView-based solver.
 */
class CloudflareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
}
