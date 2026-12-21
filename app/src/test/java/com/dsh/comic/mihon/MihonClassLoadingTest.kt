package com.dsh.comic.mihon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扩展宿主可剥离纯逻辑单测：类加载器宿主优先前缀、扩展类名补全。
 *
 * 不引 Context / android.util.Log：只覆盖不依赖 Android 运行时的字符串判定。
 *
 * 说明：`ChildFirstPathClassLoader` 不在单测里实例化——其父类
 * `dalvik.system.DexClassLoader` 在 android.jar 中是 Stub! 构造，纯 JVM 与
 * Robolectric 环境构造即抛 RuntimeException；用 Unsafe 绕构造属 hack，不采用。
 * `findClass` 找不到后回退 `super.loadClass` 的委托分支依赖 ClassLoader 继承
 * 语义，单测只钉住宿主优先前缀判定，回退顺序由真机链路保证。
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

    @Test
    fun isParentFirst_matchesJdkAndroidJsoupPrefixes() {
        assertTrue(isParentFirst("java.lang.String"))
        assertTrue(isParentFirst("javax.net.ssl.SSLSocket"))
        assertTrue(isParentFirst("android.os.Bundle"))
        assertTrue(isParentFirst("org.jsoup.nodes.Document"))
    }

    @Test
    fun isParentFirst_extensionTachiyomiPackagesAreChildFirst() {
        // 只有清单列出的 tachiyomi 子包走宿主优先；扩展根包与未列子包仍是子加载优先
        assertFalse(isParentFirst("eu.kanade.tachiyomi.extension.en.manga.Source"))
        assertFalse(isParentFirst("eu.kanade.tachiyomi.ui.Reader"))
    }

    @Test
    fun isParentFirst_prefixMatchIsCaseSensitive() {
        // 类名大小写敏感，前缀匹配不做小写归一
        assertFalse(isParentFirst("Kotlin.String"))
        assertFalse(isParentFirst("Android.os.Bundle"))
    }
}
