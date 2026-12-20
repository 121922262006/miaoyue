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
}
