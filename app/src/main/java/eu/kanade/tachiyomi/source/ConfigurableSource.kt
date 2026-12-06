// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.source

import androidx.preference.PreferenceScreen

@Suppress("Unused")
interface ConfigurableSource {

    fun setupPreferenceScreen(screen: PreferenceScreen)
}
