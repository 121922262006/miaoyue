// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.util

import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Returns a Jsoup document for this response.
 */
fun Response.asJsoup(html: String? = null): Document {
    val text = html ?: body?.string().orEmpty()
    return Jsoup.parse(text, request.url.toString())
}
