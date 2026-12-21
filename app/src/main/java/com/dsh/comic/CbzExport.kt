package com.dsh.comic

import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 导出 CBZ。
 *
 * 与「离线副本」方向相反：那边是本地 → 私有目录"为了自己读"，
 * 这边是本地 → 归档文件"为了带走/交给别的阅读器/Komga 建库"。
 *
 * 两个刻意的工程取舍：
 * 1. **页用 STORED（不压缩）**：漫画页本身已是 JPEG/WebP，deflate 基本 1:1，
 * 白费 CPU 还可能让别的工具误判；只有 [ComicInfoFile.FILE_NAME] 走 DEFLATE（它是文本）。
 * 2. **页名零填充**（`0001.jpg`）：不少阅读器/系统按字典序排文件名，
 * 不补零时 `10.jpg < 2.jpg` 会把页序打乱（NaturalOrder 能救自己，救不了别人）。
 *
 * 纯 JVM：不碰 Android SDK，可直接单测（写出的包能用自家 [ZipArchive] 读回）。
 */
object CbzExport {

    /**
     * 书名前缀截断长度（存图 [PageSave.fileName] 与 CBZ 导出两条路径共用）。
     * 同一本书走两条路径时前缀长短要一致，避免同书存图名与导出名对不上。
     */
    internal const val TITLE_SAFE_MAX = 60

    /** 包内页名：按总页数决定补零宽度（0001.jpg / 01.jpg / 1.jpg） */
    fun pageName(index: Int, total: Int, ext: String): String {
        val width = total.coerceAtLeast(1).toString().length
        return index.toString().padStart(width, '0') + "." + ext
    }

    /**
     * 用字节头判图片扩展名。
     *
     * 为什么要判而不是沿用源文件名：离线副本/文件夹里的页文件名可能是 `page_1`（没扩展名）
     * 或与实际格式不符；导出包给别人用时，扩展名错了有些严格的解码器会直接拒读。
     * 嗅探直接复用 [ComicCompress] 的头部识别——**和「压过的页写成 WebP」同一口径**，
     * 不会出现"压缩说它是 WebP、导出说它是 jpg"两套答案。
     * 判不出退回 jpg（CBZ 里最常见，且多数阅读器按内容兜底）。
     */
    fun extOf(bytes: ByteArray): String = when {
        ComicCompress.isJpeg(bytes) -> "jpg"
        ComicCompress.isPng(bytes) -> "png"
        ComicCompress.isGif(bytes) -> "gif"
        ComicCompress.isWebp(bytes) -> "webp"
        ComicCompress.isBmp(bytes) -> "bmp"
        else -> "jpg"
    }

    /** 书名 → 安全的 .cbz 文件名（与 [PageSave.fileName] 同一套非法字符口径） */
    fun fileName(title: String): String {
        // 非法字符先统一换成 "_"，再剪掉尾部的分隔符 / 点 / 空格：
        // 标题里带换行（刮削来的）不该变成 `标题_.cbz` 这种看着像出错的尾巴。
        val base = title.replace(Regex("""[\\/:*?"<>|\n\r\t]"""), "_")
            .trim()
            .take(TITLE_SAFE_MAX)
            .trimEnd('_', ' ', '.')
        return (base.ifEmpty { "漫画" }) + ".cbz"
    }

    /**
     * 写出一个 CBZ。
     *
     * @param readPage 取第 index 页（0-based）的**原始图片字节**；按需一页一页读，
     * 不整包进内存（几百 MB 的扫描件整包读会 OOM）。
     * @param comicInfoXml 可选：写成包内 `ComicInfo.xml`（Komga/Kavita/Calibre 认它）
     * @param onPage 每页写完回调（给进度提示用）
     * @return 实际写出的页数
     */
    fun write(
        out: OutputStream,
        pageCount: Int,
        readPage: (Int) -> ByteArray,
        comicInfoXml: String? = null,
        onPage: ((Int) -> Unit)? = null,
    ): Int {
        val zos = ZipOutputStream(out)
        comicInfoXml?.let { xml ->
            zos.putNextEntry(ZipEntry(ComicInfoFile.FILE_NAME))
            zos.write(xml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        var written = 0
        for (i in 0 until pageCount) {
            val bytes = readPage(i)
            val entry = ZipEntry(pageName(i + 1, pageCount, extOf(bytes))).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                val sum = CRC32().apply { update(bytes) }
                crc = sum.value
            }
            zos.putNextEntry(entry)
            zos.write(bytes)
            zos.closeEntry()
            written++
            onPage?.invoke(i + 1)
        }
        // finish（不是 close）：底层 OutputStream 由调用方（SAF/文件流）管理，
        // 这里 close 会把 SAF 流一起关掉，调用方再想写别的就没法写了。
        zos.finish()
        zos.flush()
        return written
    }
}
