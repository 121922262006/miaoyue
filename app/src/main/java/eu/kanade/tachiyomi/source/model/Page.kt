// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.source.model

import android.net.Uri

@Suppress("Unused")
class Page(
    val index: Int,
    val url: String = "",
    var imageUrl: String? = null,
    var uri: Uri? = null,
)
