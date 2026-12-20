package com.dsh.comic.mihon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扩展宿主可剥离纯逻辑单测：类加载器宿主优先前缀、扩展类名补全。
 *
 * 不引 Context / android.util.Log：只覆盖不依赖 Android 运行时的字符串判定。
 */
class MihonClassLoadingTest {

    @Test
    fun isParentFirst_matchesHostPrefixes() {
        assertTrue(isParentFirst("kotlin.String"))
        assertTrue(isParentFirst("okhttp3.Request"))
        assertTrue(isParentFirst("com.dsh.comic.Foo"))
        assertTrue(isParentFirst("eu.kanade.tachiyomi.source.Source"))
        assertTrue(isParentFirst("rx.Observable"))
    }

    @Test
    fun isParentFirst_extensionClassesAreChildFirst() {
        assertFalse(isParentFirst("com.extension.my.Source"))
        assertFalse(isParentFirst(""))
    }

    @Test
    fun resolveClassName_relativePrefixGetsPackage() {
        assertEquals("com.ext.foo.Bar", MihonExtensionLoader.resolveClassName(".foo.Bar", "com.ext"))
    }

    @Test
    fun resolveClassName_absoluteNameKeptAsIs() {
        assertEquals("com.ext.Bar", MihonExtensionLoader.resolveClassName("com.ext.Bar", "com.ext"))
        assertEquals("", MihonExtensionLoader.resolveClassName("", "com.ext"))
    }

    @Test
    fun isParentFirst_matchesRemainingHostPrefixes() {
        assertTrue(isParentFirst("androidx.appcompat.App"))
        assertTrue(isParentFirst("org.json.JSONObject"))
        assertTrue(isParentFirst("okio.Buffer"))
        assertTrue(isParentFirst("eu.kanade.tachiyomi.network.Client"))
        assertTrue(isParentFirst("eu.kanade.tachiyomi.util.H"))
        assertTrue(isParentFirst("eu.kanade.tachiyomi.AppInfo"))
        assertTrue(isParentFirst("kotlinx.datetime.Clock"))
    }

    @Test
    fun isParentFirst_doesNotMatchPrefixWithoutDot() {
        // 仅字符串前缀相同、缺包分隔点的兄弟包不算宿主优先
        assertFalse(isParentFirst("com.dsh.comicX"))
        assertFalse(isParentFirst("eu.kanade.tachiyomi.sourceX"))
        assertFalse(isParentFirst("com.extension.Source"))
    }

    @Test
    fun resolveClassName_relativeOneSegmentGetsPackage() {
        assertEquals("com.ext.Bar", MihonExtensionLoader.resolveClassName(".Bar", "com.ext"))
    }

    @Test
    fun resolveClassName_emptyPackageNameKeepsRaw() {
        // 现状：包名为空时不拼接，原样返回
        assertEquals(".foo.Bar", MihonExtensionLoader.resolveClassName(".foo.Bar", ""))
    }
}
