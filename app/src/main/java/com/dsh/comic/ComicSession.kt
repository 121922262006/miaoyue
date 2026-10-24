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

    /**
     * 只读某页图片的**开头若干字节**（不解码、不整页读）。
     *
     * zip 走 `readHead`（DEFLATE 也只需解压到够用为止）；
     * 其它容器退化为"读整页再截断"——rar 格式不支持便宜的部分读取，
     * 但这条路径只在检测/占位时偶尔用到，不常驻。
     */
    @Throws(IOException::class)
    fun headBytes(index: Int, max: Int): ByteArray {
        zip?.let { return it.readHead(index, max) }
        if (rar == null && folderPages != null) {
            // 文件夹里的图片：只读前 max 字节，别为了读个头把整页几 MB 拉进来
            val uri = folderPages[index]
            appContext.contentResolver.openInputStream(uri)?.use { ins ->
                val buf = ByteArray(max)
                var n = 0
                while (n < max) {
                    val r = ins.read(buf, n, max - n)
                    if (r <= 0) break
                    n += r
                }
                return if (n == max) buf else buf.copyOf(n)
            } ?: throw IOException("读不到第 ${index + 1} 页")
        }
        val all = imageBytes(index)   // rar 不支持便宜的部分读取，只能整页读再截断
        return if (all.size <= max) all else all.copyOf(max)
    }

    /**
     * 页尺寸缓存：值是 IntArray(w,h) 或"已查过但没有"的空数组。
     *
     * ⚠ 必须用 ConcurrentHashMap：后台协程在写（预热尺寸），
     * 而 onBindViewHolder 在主线程读（算占位高度）—— HashMap 并发读写会抛
     * ConcurrentModificationException，甚至（扩容时）死循环。
     */
    private val sizeCache = java.util.concurrent.ConcurrentHashMap<Int, IntArray>()

    /**
     * 只看缓存、**不做 IO**（给 onBindViewHolder 用：那里在主线程，绝不能读文件）。
     * 返回 null 表示"还不知道"，调用方退回默认占位。
     */
    fun pageSizeCached(index: Int): ImageSize.Size? {
        val v = sizeCache[index] ?: return null
        return if (v.size == 2) ImageSize.Size(v[0], v[1]) else null
    }

    /**
     * 后台预热若干页的尺寸（条漫展开与自动识别都要提前知道）。
     *
     * 返回**本次新学到尺寸**的页数（之前缓存里没有、这次读出来了的）。
     * 调用方据此决定要不要刷新列表 —— 一页都没学到时刷新是白闪一趟。
     */
    fun warmSizes(indexes: Iterable<Int>): Int {
        var learned = 0
        for (i in indexes) {
            if (i !in 0 until pageCount || sizeCache.containsKey(i)) continue
            if (pageSize(i) != null) learned++
        }
        return learned
    }

    /**
     * 把**解码时**读到的真实尺寸登记进缓存。
     *
     * 为什么需要：连续滚动的 item 高度靠 [pageSizeCached] 预先占位，而预热只覆盖
     * 开书时的一小段窗口 —— 解码一张页时 bounds 是现成的，顺手登记下来，
     * 该页之后再绑定/重算高度就能拿到准确值，不用再读一次文件头。
     * 与 [pageSize] 一样「同页同文件」，直接覆写不会引入不一致。
     */
    fun noteSize(index: Int, width: Int, height: Int) {
        if (index !in 0 until pageCount) return
        if (width <= 0 || height <= 0) return
        sizeCache[index] = intArrayOf(width, height)
    }

    /**
     * 拿到某页的像素尺寸（不解码像素）。
     *
     * 用途：① 连续滚动时先占位，避免图片加载完"跳一下"；② 自动判断这本是不是条漫。
     * 读不到就返回 null，调用方退回默认占位（不能因为某页读不出尺寸就出错）。
     */
    fun pageSize(index: Int): ImageSize.Size? {
        if (index < 0 || index >= pageCount) return null
        sizeCache[index]?.let { return if (it.size == 2) ImageSize.Size(it[0], it[1]) else null }
        val s: ImageSize.Size? = runCatching {
            if (isPdf) {
                val r = pdf ?: return@runCatching null
                synchronized(r) {
                    r.openPage(index).use { ImageSize.Size(it.width, it.height) }
                }
            } else {
                ImageSize.read(headBytes(index, HEAD_FOR_SIZE))
            }
        }.getOrNull()
        sizeCache[index] = if (s == null) IntArray(0) else intArrayOf(s.width, s.height)
        return s
    }

    /** PDF 渲染成 Bitmap（targetW 一般传屏幕宽度）。[preview]=true 时按半宽快速渲染（F2 低清预览）。 */
    fun renderPdf(index: Int, targetW: Int, preview: Boolean = false): Bitmap? {
        val r = pdf ?: return null
        val tw = if (preview) (targetW / 2).coerceAtLeast(1) else targetW
        synchronized(r) {
            r.openPage(index).use { page ->
                val scale = if (page.width > 0) tw.toFloat() / page.width else 1f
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
        /**
         * 读多少字节来判尺寸：JPEG 的 SOF 通常在前几百字节。
         * 给到 64 KB 是为了容忍"前面挂着大段 EXIF/ICC"的扫描件（实测有源站的图就是这样），
         * 而 zip 的 readHead 只解压到够用为止，成本仍然是常数级。
         */
        private const val HEAD_FOR_SIZE = 64 * 1024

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
