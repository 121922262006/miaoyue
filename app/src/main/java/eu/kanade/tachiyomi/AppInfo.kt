package eu.kanade.tachiyomi

import com.dsh.comic.BuildConfig

/**
 * Host application info exposed to extensions.
 */
object AppInfo {
    fun getVersionCode(): Int = BuildConfig.VERSION_CODE
    fun getVersionName(): String = BuildConfig.VERSION_NAME
}
