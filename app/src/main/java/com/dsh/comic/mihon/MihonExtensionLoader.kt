package com.dsh.comic.mihon

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import java.io.File
import java.security.MessageDigest

data class LoadedSource(
    val source: Source,
    val apk: File,
    val packageName: String,
    val libVersion: String,
)

data class ExtensionError(
    val apk: File,
    val message: String,
)

/**
 * Loads Mihon/Tachiyomi extension APKs from app-private storage.
 *
 * Extensions are compiled against `extensions-lib`; the host provides its classes.
 */
object MihonExtensionLoader {

    fun dir(ctx: Context): File = File(ctx.filesDir, "mihon_ext").apply { mkdirs() }

    fun installed(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?: emptyList()

    /** Copy a picked APK into private storage. Returns null when reading fails. */
    fun import(ctx: Context, uri: Uri): File? = runCatching {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
            .take(16)
        val dst = File(dir(ctx), "ext-$hash.apk")
        dst.writeBytes(bytes)
        dst.setReadOnly()
        dst
    }.getOrNull()

    fun delete(ctx: Context, apk: File) {
        runCatching { apk.delete() }
    }

    /**
     * 扩展类名相对包名补全：以 '.' 开头时拼上包名（`.foo.Bar` + `com.ext` → `com.ext.foo.Bar`），
     * 否则原样返回。纯函数，可 JVM 单测；口径与原有内联判定一致。
     */
    internal fun resolveClassName(raw: String, packageName: String): String =
        if (raw.startsWith(".")) packageName + raw else raw

    fun loadAll(ctx: Context): Pair<List<LoadedSource>, List<ExtensionError>> {
        val loaded = mutableListOf<LoadedSource>()
        val errors = mutableListOf<ExtensionError>()
        for (apk in installed(ctx)) {
            val (sources, error) = load(ctx, apk)
            loaded += sources
            if (error != null) errors += ExtensionError(apk, error)
        }
        return loaded to errors
    }

    fun load(ctx: Context, apk: File): Pair<List<LoadedSource>, String?> {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= 33) {
                ctx.packageManager.getPackageArchiveInfo(
                    apk.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_META_DATA)
            } ?: return@runCatching emptyList<LoadedSource>() to "读不到扩展 APK 的清单"

            val appInfo = info.applicationInfo ?: return@runCatching emptyList<LoadedSource>() to "APK 没有 applicationInfo"
            val meta = appInfo.metaData ?: Bundle()
            val classes = metaStrings(meta, "tachiyomi.extension.class") +
                metaStrings(meta, "tachiyomi.extension.factory")
            if (classes.isEmpty()) {
                return@runCatching emptyList<LoadedSource>() to "清单里没有 tachiyomi.extension.class/factory"
            }
            val lib = metaStrings(meta, "tachiyomix.extensionLib").firstOrNull()
                ?: metaStrings(meta, "tachiyomi.extension.lib").firstOrNull()
                ?: metaStrings(meta, "tachiyomi.extension.libVersion").firstOrNull()
                ?: ""

            runCatching { apk.setReadOnly() }
            val loader = ChildFirstPathClassLoader(
                apk.absolutePath,
                ctx.codeCacheDir.absolutePath,
                null,
                ctx.classLoader,
            )
            val out = mutableListOf<LoadedSource>()
            for (raw in classes) {
                val name = resolveClassName(raw, info.packageName)
                val obj = Class.forName(name, false, loader)
                    .getDeclaredConstructor()
                    .newInstance()
                when (obj) {
                    is SourceFactory -> obj.createSources().forEach {
                        out += LoadedSource(it, apk, info.packageName, lib)
                    }
                    is Source -> out += LoadedSource(obj, apk, info.packageName, lib)
                }
            }
            out to null
        }.getOrElse {
            android.util.Log.e("MihonExtension", "加载失败 ${apk.name}", it)
            emptyList<LoadedSource>() to (it.message ?: it.javaClass.simpleName)
        }
    }

    private fun metaStrings(meta: Bundle, key: String): List<String> {
        val value = meta.get(key) ?: return emptyList()
        val raw = when (value) {
            is String -> listOf(value)
            is Array<*> -> value.mapNotNull { it as? String }
            is Iterable<*> -> value.mapNotNull { it as? String }
            else -> listOf(value.toString())
        }
        return raw.flatMap { it.split(';') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }
}
