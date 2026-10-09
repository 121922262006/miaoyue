package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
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
     */
    fun scan(context: Context, treeUri: Uri, onProgress: (Int) -> Unit = {}): List<Comic> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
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

        if (imageCount > 0) {
            out.add(Comic(dir.uri, dir.name ?: "未命名", Comic.Kind.FOLDER, imageCount, 0))
        } else {
            for (d in subDirs) walk(context, d, out, tick)
        }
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
