package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import java.io.IOException

/**
 * 打开一本书用于阅读。按类型提供"取第 N 页"的能力：
 *  - ZIP   : 自研 ZipArchive 随机读取 → 原始图片字节
 *  - RAR   : junrar 解压 .cbr/.rar → 原始图片字节
 *  - FOLDER: 列出图片 Uri → 原始图片字节
 *  - PDF   : PdfRenderer 渲染成 Bitmap
 * 用完必须 close()。
 */
class ComicSession private constructor(
    private val appContext: Context,
    val comic: Comic,
    private val zip: ZipArchive?,
    private val rar: RarArchive?,
    private val folderPages: List<Uri>?,
    private val pdf: PdfRenderer?,
    private val pdfPfd: ParcelFileDescriptor?
) : AutoCloseable {

    val pageCount: Int = zip?.pageCount ?: rar?.pageCount ?: folderPages?.size ?: pdf?.pageCount ?: 0

    val isPdf: Boolean get() = pdf != null

    /** 取原始图片字节（ZIP / RAR / FOLDER） */
    @Throws(IOException::class)
    fun imageBytes(index: Int): ByteArray {
        zip?.let { return it.read(index) }
        rar?.let { return it.read(index) }
        val list = folderPages ?: throw IOException("该类型不支持字节读取")
        val uri = list[index]
        return appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("读不到第 ${index + 1} 页")
    }

    /** PDF 渲染成 Bitmap（targetW 一般传屏幕宽度） */
    fun renderPdf(index: Int, targetW: Int): Bitmap? {
        val r = pdf ?: return null
        synchronized(r) {
            r.openPage(index).use { page ->
                val scale = if (page.width > 0) targetW.toFloat() / page.width else 1f
                val w = (page.width * scale).toInt().coerceAtLeast(1)
                val h = (page.height * scale).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bmp
            }
        }
    }

    override fun close() {
        runCatching { zip?.close() }
        runCatching { rar?.close() }
        runCatching { pdf?.close() }
        runCatching { pdfPfd?.close() }
    }

    companion object {
        @Throws(IOException::class)
        fun open(context: Context, comic: Comic): ComicSession {
            val app = context.applicationContext
            return when (comic.kind) {
                Comic.Kind.ZIP -> ComicSession(app, comic, ZipArchive.open(app, comic.uri), null, null, null, null)

                Comic.Kind.RAR -> ComicSession(app, comic, null, RarArchive.open(app, comic.uri), null, null, null)

                Comic.Kind.FOLDER -> {
                    val imgs: List<Uri> = if (comic.uri.scheme == "file") {
                        // 离线缓存副本：直接列目录
                        val d = java.io.File(comic.uri.path ?: throw IOException("坏路径"))
                        if (!d.isDirectory) throw IOException("目录不存在: $d")
                        (d.listFiles() ?: emptyArray())
                            .filter { it.isFile && ZipArchive.isImage(it.name) }
                            .sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
                            .map { Uri.fromFile(it) }
                    } else {
                        val dir = DocumentFile.fromTreeUri(app, comic.uri)
                            ?: throw IOException("打不开文件夹")
                        dir.listFiles()
                            .filter { !it.isDirectory && ZipArchive.isImage(it.name ?: "") }
                            .sortedWith { a, b -> NaturalOrder.compare(a.name ?: "", b.name ?: "") }
                            .map { it.uri }
                    }
                    if (imgs.isEmpty()) throw IOException("文件夹里没有图片")
                    ComicSession(app, comic, null, null, imgs, null, null)
                }

                Comic.Kind.PDF -> {
                    val pfd = if (comic.uri.scheme == "file") {
                        ParcelFileDescriptor.open(
                            java.io.File(comic.uri.path ?: throw IOException("坏路径")),
                            ParcelFileDescriptor.MODE_READ_ONLY
                        )
                    } else {
                        app.contentResolver.openFileDescriptor(comic.uri, "r")
                            ?: throw IOException("打不开 PDF")
                    }
                    ComicSession(app, comic, null, null, null, PdfRenderer(pfd), pfd)
                }
            }
        }
    }
}
