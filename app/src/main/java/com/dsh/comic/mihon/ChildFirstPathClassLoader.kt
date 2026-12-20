package com.dsh.comic.mihon

import dalvik.system.DexClassLoader

/** 宿主优先（父加载器）的类前缀：这些包必须永远来自宿主，不能被扩展包覆盖。 */
internal val PARENT_FIRST_PREFIXES: List<String> = listOf(
    "java.",
    "javax.",
    "kotlin.",
    "kotlinx.",
    "android.",
    "androidx.",
    "org.json.",
    "org.jsoup.",
    "okhttp3.",
    "okio.",
    "rx.",
    "eu.kanade.tachiyomi.source.",
    "eu.kanade.tachiyomi.network.",
    "eu.kanade.tachiyomi.util.",
    "eu.kanade.tachiyomi.AppInfo",
    "com.dsh.comic.",
)

/** 类名是否命中宿主优先前缀。纯函数，可 JVM 单测；判定口径与原有 `parentFirst` 一致。 */
internal fun isParentFirst(name: String): Boolean =
    PARENT_FIRST_PREFIXES.any { name.startsWith(it) }

/**
 * Extension classloader: extension classes win over host classes, except for the
 * packages that must always come from the host (Kotlin/OkHttp/Android/source-api).
 */
class ChildFirstPathClassLoader(
    dexPath: String,
    optimizedDirectory: String?,
    librarySearchPath: String?,
    parent: ClassLoader,
) : DexClassLoader(dexPath, optimizedDirectory, librarySearchPath, parent) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (isParentFirst(name)) {
            return super.loadClass(name, resolve)
        }
        return try {
            findClass(name)
        } catch (_: ClassNotFoundException) {
            super.loadClass(name, resolve)
        }
    }
}
