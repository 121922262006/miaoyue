package com.dsh.comic

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater

/**
 * 自研 ZIP 随机读取器。
 *
 * 为什么不用 java.util.zip.ZipFile：它只接受 File，而 SAF 给的是 content:// URI（没有真实路径）。
 * 为什么要随机读取：漫画包动辄几百 MB，整包解压或复制到缓存都太浪费；翻页要能"秒到任意一页"。
 *
 * 做法：通过 ParcelFileDescriptor 拿到可 seek 的 FileChannel →
 *   ① 从尾部找 EOCD（0x06054b50）拿到中央目录位置
 *   ② 解析中央目录，拿到每个条目的 压缩方式/大小/local header 偏移
 *   ③ 取某一页时 seek 到 local header，读压缩数据，按需 inflate
 */
class ZipArchive private constructor(
    private val ch: FileChannel,
    private val pfdClose: () -> Unit
) : AutoCloseable {

    class Entry(
        val name: String,
        val method: Int,
        val compressedSize: Long,
        val size: Long,
        val localHeaderOffset: Long
    )

    private val entries = ArrayList<Entry>()
    /** 只保留图片条目，按自然序排好 */
    val pages: List<Entry>

    init {
        val cd = readCentralDirectory()
        entries.addAll(cd)
        pages = entries.filter { isImage(it.name) }.sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
        if (pages.isEmpty()) throw IOException("压缩包内没有图片：${entries.size} 个条目")
    }

    val pageCount get() = pages.size

    /** 读出第 index 页的**原始图片字节**（未解码） */
    @Throws(IOException::class)
    fun read(index: Int): ByteArray = readRaw(pages[index])

    /**
     * 按文件名读一个**非图片条目**（例如 `ComicInfo.xml`）；找不到返回 null。
     *
     * 匹配时忽略大小写，并允许带目录前缀（`xxx/ComicInfo.xml`）——不同打包工具的写法不一样。
     */
    fun readEntryByName(name: String): ByteArray? {
        val e = entries.firstOrNull {
            val base = it.name.substringAfterLast('/')
            base.equals(name, ignoreCase = true) || it.name.equals(name, ignoreCase = true)
        } ?: return null
        return runCatching { readRaw(e) }.getOrNull()
    }

    @Throws(IOException::class)
    /**
     * 只读某个 entry 的**开头若干字节**（给"不解码拿尺寸"用）。
     *
     * STORED 直接 seek 读；DEFLATE 必须从头解压，但**够 [max] 字节就停**，
     * 于是不用为一整页 3 MB 的扫描图付出全部解压成本（SOF/IHDR 通常在前几百字节）。
     */
    fun readHead(index: Int, max: Int): ByteArray = readHead(pages[index], max)

    fun readHead(e: Entry, max: Int): ByteArray {
        if (max <= 0) return ByteArray(0)
        synchronized(ch) {
            val lh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            readFully(lh, e.localHeaderOffset)
            lh.rewind()
            if (lh.int != 0x04034b50) throw IOException("local header 签名不对")
            lh.position(26)
            val nameLen = lh.short.toInt() and 0xffff
            val extraLen = lh.short.toInt() and 0xffff
            val dataStart = e.localHeaderOffset + 30L + nameLen + extraLen
            val want = minOf(max.toLong(), e.compressedSize).toInt().coerceAtLeast(1)

            if (e.method == 0) {
                val out = ByteArray(minOf(want.toLong(), e.size).toInt())
                readFully(ByteBuffer.wrap(out), dataStart)
                return out
            }
            if (e.method != 8) throw IOException("不支持的压缩方式: ${e.method}")

            // DEFLATE：分块喂压缩数据，解到够 [max] 就收工。
            //
            // ★ 2026-10-11：原实现是「一次只读 minOf(want, 16KB) 压缩数据」。
            //   但调用方 `ComicSession.headBytes` 传的是 `HEAD_FOR_SIZE = 64 * 1024`，
            //   注释里明确说要容忍"前面挂着大段 EXIF/ICC 的扫描件"。结果：
            //     · 单次最多喂 16 KB 压缩数据，deflate 对已压缩的 JPEG 压缩比接近 1:1，
            //       解压出来也就 ~16–20 KB —— **承诺的 64 KB 根本兑不了**；
            //     · 若 SOF/IHDR 落在 20 KB 之后，就找不到尺寸、静默退化成"尺寸未知"。
            //   现在按需循环：`needsInput()` 时再读下一块（同样是 16 KB 粒度，
            //   所以**成本不是一次付清**，仍是"解到够用为止"）。
            val out = ByteArray(minOf(max.toLong(), maxOf(e.size, 1L)).toInt())
            val inf = Inflater(true)
            try {
                var srcRead = 0L            // 已从 dataStart 读入的压缩字节数
                var srcEof = false
                var written = 0
                val block = 16 * 1024
                while (written < out.size) {
                    if (inf.needsInput()) {
                        if (srcEof) break
                        val remain = e.compressedSize - srcRead
                        if (remain <= 0) break
                        val take = minOf(remain, block.toLong()).toInt()
                        val comp = ByteArray(take)
                        readFully(ByteBuffer.wrap(comp), dataStart + srcRead)
                        inf.setInput(comp)
                        srcRead += take
                        if (srcRead >= e.compressedSize) srcEof = true
                        continue
                    }
                    val n = inf.inflate(out, written, out.size - written)
                    if (n == 0) {
                        if (inf.finished() || inf.needsDictionary()) break
                        // 既不 needsInput 又没产出 → 避免死循环
                        if (!inf.needsInput()) break
                    }
                    written += n
                }
                return if (written == out.size) out else out.copyOf(written)
            } finally {
                inf.end()
            }
        }
    }

    private fun readRaw(e: Entry): ByteArray {
        synchronized(ch) {
            // ---- local file header ----
            val lh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            readFully(lh, e.localHeaderOffset)
            lh.rewind()
            val sig = lh.int
            if (sig != 0x04034b50) throw IOException("local header 签名不对: ${Integer.toHexString(sig)}")
            lh.position(26)
            val nameLen = lh.short.toInt() and 0xffff
            val extraLen = lh.short.toInt() and 0xffff
            val dataStart = e.localHeaderOffset + 30L + nameLen + extraLen

            // ---- 压缩数据 ----
            val comp = ByteArray(e.compressedSize.toInt())
            val buf = ByteBuffer.wrap(comp)
            readFully(buf, dataStart)

            return when (e.method) {
                0 -> comp                                   // STORED
                8 -> inflate(comp, e.size.toInt())          // DEFLATE
                else -> throw IOException("不支持的压缩方式: ${e.method}")
            }
        }
    }

    private fun inflate(src: ByteArray, expected: Int): ByteArray {
        val out = ByteArray(if (expected > 0) expected else src.size * 8)
        val inf = Inflater(true)   // raw deflate
        try {
            inf.setInput(src)
            var written = 0
            while (!inf.finished()) {
                val n = inf.inflate(out, written, out.size - written)
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break
                }
                written += n
                if (written == out.size && !inf.finished()) {
                    throw IOException("解压缓冲区不足")
                }
            }
            return if (written == out.size) out else out.copyOf(written)
        } finally {
            inf.end()
        }
    }

    private fun readFully(buf: ByteBuffer, offset: Long) {
        var pos = offset
        while (buf.hasRemaining()) {
            val n = ch.read(buf, pos)
            if (n < 0) throw IOException("文件提前结束 @$pos")
            pos += n
        }
    }

    private fun readCentralDirectory(): List<Entry> {
        val size = ch.size()
        if (size < 22) throw IOException("文件太小，不是 zip")

        // ---- 找 EOCD：从尾部往前扫最多 64KB+22 ----
        val scan = minOf(size, 65536L + 22L).toInt()
        val tail = ByteArray(scan)
        val tb = ByteBuffer.wrap(tail)
        readFully(tb, size - scan)
        var eocd = -1
        for (i in scan - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) { eocd = i; break }
        }
        if (eocd < 0) throw IOException("找不到 EOCD（不是有效 zip）")

        val eb = ByteBuffer.wrap(tail, eocd, 22).order(ByteOrder.LITTLE_ENDIAN)
        eb.position(eocd + 10)
        val total = eb.short.toInt() and 0xffff
        val cdSize = eb.int.toLong() and 0xffffffffL
        val cdOffset = eb.int.toLong() and 0xffffffffL

        // ---- 解析中央目录 ----
        val cdBytes = ByteArray(cdSize.toInt())
        readFully(ByteBuffer.wrap(cdBytes), cdOffset)
        val cb = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = ArrayList<Entry>(total)
        var p = 0
        while (p + 46 <= cdBytes.size) {
            cb.position(p)
            if (cb.int != 0x02014b50) break
            cb.position(p + 10)
            val method = cb.short.toInt() and 0xffff
            cb.position(p + 20)
            val csize = cb.int.toLong() and 0xffffffffL
            val usize = cb.int.toLong() and 0xffffffffL
            val nameLen = cb.short.toInt() and 0xffff
            val extraLen = cb.short.toInt() and 0xffff
            val commentLen = cb.short.toInt() and 0xffff
            cb.position(p + 42)
            val lho = cb.int.toLong() and 0xffffffffL
            val name = String(cdBytes, p + 46, nameLen, Charsets.UTF_8)
            if (!name.endsWith("/")) {
                out.add(Entry(name, method, csize, usize, lho))
            }
            p += 46 + nameLen + extraLen + commentLen
        }
        return out
    }

    override fun close() {
        try { ch.close() } catch (_: Exception) {}
        try { pfdClose() } catch (_: Exception) {}
    }

    companion object {
        private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "avif", "heic", "jfif")

        fun isImage(name: String): Boolean {
            val base = name.substringAfterLast('/')
            if (base.startsWith(".")) return false
            val ext = base.substringAfterLast('.', "").lowercase()
            return ext in IMAGE_EXT
        }

        /** 直接打开本地文件（扫描/导入时用，不走 ContentResolver） */
        @Throws(IOException::class)
        fun openFile(f: File): ZipArchive {
            if (!f.exists()) throw IOException("文件不存在: $f")
            val fis = FileInputStream(f)
            return ZipArchive(fis.channel) { runCatching { fis.close() } }
        }

        /** 打开一个 zip/cbz：支持 content:// 与 file://（离线缓存副本） */
        @Throws(IOException::class)
        fun open(context: Context, uri: Uri): ZipArchive {
            if (uri.scheme == "file") {
                val f = File(uri.path ?: throw IOException("坏路径: $uri"))
                if (!f.exists()) throw IOException("文件不存在: $f")
                val fis = FileInputStream(f)
                return ZipArchive(fis.channel) { runCatching { fis.close() } }
            }
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IOException("打不开文件: $uri")
            val fis = FileInputStream(pfd.fileDescriptor)
            return ZipArchive(fis.channel) { runCatching { pfd.close() }; runCatching { fis.close() } }
        }

        /** 用于单测/调试：直接从 InputStream 读不到随机访问，这里只是留个说明位 */
        fun unsupported(): Nothing = throw IOException("该来源不支持随机读取")
    }
}
