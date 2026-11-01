package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.util.Locale

/** 一本书（一个 cbz/zip/pdf，或一个装满图片的文件夹） */
data class Comic(
    val uri: Uri,
    val title: String,
    val kind: Kind,
    val pageCount: Int,          // 0 = 尚未统计
    val sizeBytes: Long,
    /** 是否已有离线副本（在应用私有目录里） */
    val cached: Boolean = false
) {
    enum class Kind { ZIP, FOLDER, PDF, RAR }

    /** 稳定的进度键：用 documentId 而不是完整 uri（uri 里的树 id 会变） */
    val key: String get() = (uri.lastPathSegment ?: uri.toString())
}

object LibraryScanner {

    private val ARCHIVE_EXT = setOf("cbz", "zip")
    private val RAR_EXT = setOf("cbr", "rar")
    private val PDF_EXT = setOf("pdf")

    /** 从 DocumentFile 猜类型；不认识的返回 null */
    fun kindOf(name: String): Comic.Kind? {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            ext in ARCHIVE_EXT -> Comic.Kind.ZIP
            ext in RAR_EXT -> Comic.Kind.RAR
            ext in PDF_EXT -> Comic.Kind.PDF
            else -> null
        }
    }

    fun isRar(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT) in RAR_EXT

    /**
     * 扫描用户选定的目录树。
     * 规则：
     *  - .cbz/.zip/.cbr/.rar/.pdf 文件 → 一本
     *  - 直接包含图片的文件夹 → 一本（不再往里递归）
     *  - 其它文件夹 → 继续递归
     *
     * @throws IOException 根目录**根本打不开**（授权失效 / 目录被删）。
     *   ⚠️ 必须区分"空目录"和"打不开"：两者的表现都是 0 本，但含义完全相反。
     *   原来这里 `?: return emptyList()`，于是一次权限失效看起来就像"文件夹是空的"，
     *   用户看到的是「找到 0 本漫画」，而书架上还摆着 25 本缓存书 —— 完全无从判断。
     *   根目录打不开是**环境问题**，得让调用方去提示用户重新授权；
     *   子目录打不开才是可以忽略的（一个坏子目录不该毁掉整次扫描）。
     */
    fun scan(context: Context, treeUri: Uri, onProgress: (Int) -> Unit = {}): List<Comic> {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("打不开书架目录（授权已失效）")
        if (!root.exists() || !root.canRead()) {
            throw IOException("书架目录不可读（授权已失效或目录已被删除）")
        }
        // 再验一次"真能列出来"：`canRead()` 说能、`listFiles()` 却返回 null 的 ROM 是有的
        // （授权被回收后 DocumentFile 的属性来自缓存，不会实时刷新）。
        // 这一句是整个"扫描返回 0 本"谜团的分界线：null = 打不开，空数组 = 真的是空文件夹。
        if (runCatching { root.listFiles() }.getOrNull() == null) {
            throw IOException("书架目录列不出来（授权已失效）")
        }
        val out = ArrayList<Comic>()
        var visited = 0
        walk(context, root, out) { visited++; if (visited % 20 == 0) onProgress(out.size) }
        onProgress(out.size)
        return out.sortedWith { a, b -> NaturalOrder.compare(a.title, b.title) }
    }

    private fun walk(context: Context, dir: DocumentFile, out: MutableList<Comic>, tick: () -> Unit) {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        var imageCount = 0
        val subDirs = ArrayList<DocumentFile>()

        for (f in children) {
            tick()
            if (f.isDirectory) { subDirs.add(f); continue }
            val name = f.name ?: continue
            if (name.startsWith(".")) continue

            when (kindOf(name)) {
                Comic.Kind.ZIP -> out.add(Comic(f.uri, name.substringBeforeLast('.'), Comic.Kind.ZIP, countZipPages(context, f.uri), f.length()))
                Comic.Kind.RAR -> {
                    val pages = countRarPages(f.uri)
                    if (pages > 0) out.add(Comic(f.uri, name.substringBeforeLast('.'), Comic.Kind.RAR, pages, f.length()))
                }
                Comic.Kind.PDF -> out.add(Comic(f.uri, name.substringBeforeLast('.'), Comic.Kind.PDF, countPdfPages(context, f.uri), f.length()))
                else -> if (ZipArchive.isImage(name)) imageCount++
            }
        }

        // ★ 2026-10-11：判定规则**必须与 `DeviceScanner`（扫本机那条路）一致**，
        //   统一走 [FolderBookRule]。原实现是 `if (imageCount > 0)` —— 只要有一张图
        //   就把这个目录当成"一本书"并且**不再递归子目录**。
        //   于是「用户选的根目录里有 1 张海报 + 几十本漫画子目录」时，
        //   整个漫画库被吞成一本 1 页的"书"（同一批文件用「扫描本机」导入却正常）。
        //   规则细节与理由见 [FolderBookRule] 的注释。
        if (FolderBookRule.isBookFolder(imageCount, hasBookLikeSubdir(subDirs))) {
            out.add(Comic(dir.uri, dir.name ?: "未命名", Comic.Kind.FOLDER, imageCount, 0))
        } else {
            for (d in subDirs) walk(context, d, out, tick)
        }
    }

    /**
     * 子目录里有没有"自己就像一本书"的（直属图片数 ≥ [FolderBookRule.MIN_IMAGES]）。
     * 与 `DeviceScanner.hasBookLikeSubdir` 同一套判据 —— 见 [FolderBookRule]。
     */
    private fun hasBookLikeSubdir(subDirs: List<DocumentFile>): Boolean {
        for (d in subDirs) {
            var n = 0
            for (f in runCatching { d.listFiles() }.getOrNull() ?: continue) {
                if (f.isDirectory) continue
                val name = f.name ?: continue
                if (name.startsWith(".")) continue
                if (kindOf(name) == null && ZipArchive.isImage(name)) n++
                if (FolderBookRule.looksLikeBook(n)) return true
            }
        }
        return false
    }

    private fun countZipPages(context: Context, uri: Uri): Int =
        runCatching { ZipArchive.open(context, uri).use { it.pageCount } }.getOrDefault(0)

    /**
     * 数 rar 里的图片数。rar 的目录必须整文件流式读一遍，
     * 所以 SAF 的 content:// 没法直接数；只有能拿到真实路径（file://）时才数。
     * 拿不到就返回 0，该本会在导入时再确认（不静默排掉用户可能真的想要的包）。
     */
    private fun countRarPages(uri: Uri): Int {
        if (uri.scheme != "file") return 0
        val f = File(uri.path ?: return 0)
        return runCatching { RarArchive.openFile(f).use { it.pageCount } }.getOrDefault(0)
    }

    private fun countPdfPages(context: Context, uri: Uri): Int =
        runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                android.graphics.pdf.PdfRenderer(pfd).use { it.pageCount }
            } ?: 0
        }.getOrDefault(0)
}
