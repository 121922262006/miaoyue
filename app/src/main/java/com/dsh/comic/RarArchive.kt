package com.dsh.comic

import android.content.Context
import android.net.Uri
import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * .cbr / .rar 漫画包读取器（新增）。
 *
 * junrar 只接受 File / InputStream，SAF 的 content:// 没有真实路径，
 * 所以这里统一先「落到本地临时文件」再交给 junrar。
 * 因为 rar 的中央目录就是流式读的（不像 zip 能 seek 到 EOCD），
 * 无论如何都要把整个文件读一遍，多一次落盘换来实现简单、可靠。
 *
 * 注意：junrar 对 **加密的 rar**、**RAR5 的分卷**支持有限，遇到会抛异常，
 * 由调用方 fallback 成「这本打不开」而不是崩溃。
 */
/**
 * 从非目录条目名单里筛出图片页并按自然序排好（纯函数，可 JVM 单测）。
 *
 * 目录判定由调用方按 `FileHeader.isDirectory` 先过滤，这里只处理文件名：
 * 隐藏点文件 / 非图片扩展名剔除，剩余按 [NaturalOrder] 排序。
 */
internal fun selectPageNames(names: List<String>): List<String> =
    names.filter { ZipArchive.isImage(it) }
        .sortedWith(NaturalOrder)

class RarArchive private constructor(
    private val archive: Archive,
    private val tmp: File?          // content:// 时落盘的临时文件，close 时删掉
) : AutoCloseable {

    /** 只保留图片条目，按自然序排好 */
    val pages: List<FileHeader>

    init {
        val heads = runCatching { archive.fileHeaders }.getOrNull().orEmpty()
            .filter { it != null && !it.isDirectory }
        // 直接在 header 列表上筛选 + 自然序排序：同名重复条目必须全部保留，
        // 不能按名字回挂首条（否则重复页被静默丢弃，read(index) 会偏差）。
        pages = heads
            .filter { ZipArchive.isImage(it.fileName ?: "") }
            .sortedWith { a, b -> NaturalOrder.compare(a.fileName ?: "", b.fileName ?: "") }
        if (pages.isEmpty()) throw IOException("压缩包内没有图片：${heads.size} 个条目")
    }

    val pageCount get() = pages.size

    /** 读出第 index 页的**原始图片字节**（未解码） */
    @Throws(IOException::class)
    fun read(index: Int): ByteArray {
        val h = pages[index]
        synchronized(archive) {
            val out = ByteArrayOutputStream(if (h.fullUnpackSize > 0) h.fullUnpackSize.toInt() else 256 * 1024)
            archive.extractFile(h, out)
            return out.toByteArray()
        }
    }

    override fun close() {
        runCatching { archive.close() }
        tmp?.let { runCatching { it.delete() } }
    }

    companion object {
        /** 直接打开本地文件（扫描/导入/离线副本） */
        @Throws(IOException::class)
        fun openFile(f: File): RarArchive {
            if (!f.exists()) throw IOException("文件不存在: $f")
            return RarArchive(Archive(f), null)
        }

        /** 打开一个 cbr/rar：支持 content:// 与 file:// */
        @Throws(IOException::class)
        fun open(context: Context, uri: Uri): RarArchive {
            if (uri.scheme == "file") {
                val f = File(uri.path ?: throw IOException("坏路径: $uri"))
                if (!f.exists()) throw IOException("文件不存在: $f")
                return RarArchive(Archive(f), null)
            }
            // content://：junrar 读不了 fd，先复制到 cache 再打开
            val tmp = File.createTempFile("rar_", ".cbr", context.cacheDir)
            try {
                context.contentResolver.openInputStream(uri)?.use { ins ->
                    tmp.outputStream().use { outs -> ins.copyTo(outs, 256 * 1024) }
                } ?: throw IOException("打不开文件: $uri")
                return RarArchive(Archive(tmp), tmp)
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw if (e is IOException) e else IOException("读取 rar 失败: ${e.message}", e)
            }
        }

        /** 从已打开的 InputStream 打开（暂不支持：rar 需要随机访问，留给未来） */
        @Throws(IOException::class)
        fun openStream(ins: InputStream, cacheDir: File): RarArchive {
            val tmp = File.createTempFile("rar_", ".cbr", cacheDir)
            try {
                ins.use { it.copyTo(tmp.outputStream(), 256 * 1024) }
                return RarArchive(Archive(tmp), tmp)
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw if (e is IOException) e else IOException("读取 rar 失败: ${e.message}", e)
            }
        }
    }
}
