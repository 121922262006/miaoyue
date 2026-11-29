package com.dsh.comic.mihon

import dalvik.system.DexClassLoader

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

    private val parentFirst = listOf(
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

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (parentFirst.any { name.startsWith(it) }) {
            return super.loadClass(name, resolve)
        }
        return try {
            findClass(name)
        } catch (_: ClassNotFoundException) {
            super.loadClass(name, resolve)
        }
    }
}
