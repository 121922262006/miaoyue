package com.dsh.comic.novel

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.Inflater

/**
 * 小说侧自用的随机读 ZIP（EPUB / FB2.zip / DOCX 复用）。
 *
 * 为什么不复用 [com.dsh.comic.ZipArchive]：那一个是给漫画包用的，构造时只保留图片条目
 * 且要求至少有一页图 —— 小说的 XML/文本条目会被全部过滤掉，初始化还会因「没有图片」失败。
 * 这里按需读取中央目录、按条目 inflate，不依赖 content://（导入后小说是应用私有副本文件）。
 */
class NovelZip private constructor(
    private val raf: RandomAccessFile,
    val entries: List<Entry>,
) : AutoCloseable {

    class Entry(
        val name: String,
        val method: Int,
        val compressedSize: Long,
        val size: Long,
        val crc: Long,
        val localHeaderOffset: Long,
    )

    /** 按名找条目：先精确，再忽略 `./` 前缀 / 大小写（不同打包工具写法不一）。 */
    fun find(name: String): Entry? {
        val clean = name.trimStart('/').removePrefix("./")
        return entries.firstOrNull { it.name == clean }
            ?: entries.firstOrNull { it.name.trimStart('/').removePrefix("./").equals(clean, ignoreCase = true) }
    }

    @Throws(IOException::class)
    fun read(e: Entry): ByteArray {
        val nameLen: Int
        val extraLen: Int
        val dataStart: Long
        synchronized(raf) {
            raf.seek(e.localHeaderOffset)
            val lh = ByteArray(30)
            raf.readFully(lh)
            val sig = le32(lh, 0)
            if (sig != 0x04034b50L) throw IOException("local header 签名不对")
            nameLen = le16(lh, 26)
            extraLen = le16(lh, 28)
            dataStart = e.localHeaderOffset + 30L + nameLen + extraLen
        }
        if (e.compressedSize < 0 || e.compressedSize > MAX_ENTRY_BYTES) {
            throw IOException("条目过大：${e.name}")
        }
        val comp = ByteArray(e.compressedSize.toInt())
        synchronized(raf) {
            raf.seek(dataStart)
            raf.readFully(comp)
        }
        val data = when (e.method) {
            0 -> comp
            8 -> inflate(comp, e.size.toInt())
            else -> throw IOException("不支持的压缩方式：${e.method}")
        }
        // 中央目录带 CRC32：存储条目位损坏、解压结果异常都在这里拦下，避免坏正文被当成正常内容
        val actualCrc = java.util.zip.CRC32().apply { update(data) }.value
        if (actualCrc != e.crc) throw IOException("CRC32 校验失败：${e.name}")
        return data
    }

    fun read(name: String): ByteArray? {
        val e = find(name) ?: return null
        return runCatching { read(e) }.getOrNull()
    }

    override fun close() {
        runCatching { raf.close() }
    }

    private fun inflate(src: ByteArray, expected: Int): ByteArray {
        val outSize = if (expected > 0) expected else maxOf(src.size * 4, 1024)
        if (outSize > MAX_ENTRY_BYTES) throw IOException("条目解压过大")
        val out = ByteArray(outSize)
        val inf = Inflater(true)
        try {
            inf.setInput(src)
            var written = 0
            while (true) {
                if (written == out.size) {
                    // 输出刚好填满缓冲区时 Inflater 可能尚未置 finished：再探 1 字节确认流结束，
                    // 不能直接当作「缓冲区不足」（否则恰好整除的章节会被误吞）。
                    if (inf.finished()) break
                    val probe = ByteArray(1)
                    if (inf.inflate(probe) > 0) throw IOException("解压超出预期大小")
                    if (inf.finished() || inf.needsInput() || inf.needsDictionary()) break
                    continue
                }
                val n = inf.inflate(out, written, out.size - written)
                if (n > 0) {
                    written += n
                    continue
                }
                if (inf.finished() || inf.needsInput() || inf.needsDictionary()) break
            }
            return if (written == out.size) out else out.copyOf(written)
        } finally {
            inf.end()
        }
    }

    private fun readFullyAt(offset: Long, len: Int): ByteArray {
        val b = ByteArray(len)
        synchronized(raf) {
            raf.seek(offset)
            raf.readFully(b)
        }
        return b
    }

    companion object {
        private const val MAX_ENTRY_BYTES = 64L * 1024 * 1024

        /**
         * 条目名解码：通用标志位 bit 11 置位 = UTF-8；未置位按老 ZIP 约定是 CP437。
         * 实测很多打包器写 UTF-8 但不置位，所以未置位时先试严格 UTF-8，不合法再按 CP437 解。
         */
        private fun decodeEntryName(buf: ByteArray, off: Int, len: Int, flags: Int): String {
            if ((flags and 0x800) != 0) return String(buf, off, len, Charsets.UTF_8)
            val bytes = buf.copyOfRange(off, off + len)
            val utf8 = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            if (runCatching { utf8.decode(java.nio.ByteBuffer.wrap(bytes)) }.isSuccess) {
                return String(bytes, Charsets.UTF_8)
            }
            val cp437 = runCatching { java.nio.charset.Charset.forName("IBM437") }
                .getOrDefault(Charsets.ISO_8859_1)
            return String(bytes, cp437)
        }

        private fun le16(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

        private fun le32(b: ByteArray, off: Int): Long =
            (b[off].toLong() and 0xff) or
                ((b[off + 1].toLong() and 0xff) shl 8) or
                ((b[off + 2].toLong() and 0xff) shl 16) or
                ((b[off + 3].toLong() and 0xff) shl 24)

        @Throws(IOException::class)
        fun open(f: File): NovelZip {
            if (!f.exists() || f.length() < 22) throw IOException("不是有效 zip")
            val raf = RandomAccessFile(f, "r")
            try {
                val size = raf.length()
                val scan = minOf(size, 65536L + 22L).toInt()
                raf.seek(size - scan)
                val tail = ByteArray(scan)
                raf.readFully(tail)
                var eocd = -1
                for (i in scan - 22 downTo 0) {
                    if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() &&
                        tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                    ) {
                        eocd = i
                        break
                    }
                }
                if (eocd < 0) throw IOException("找不到 EOCD（不是有效 zip）")
                val total = le16(tail, eocd + 10)
                var cdSize = le32(tail, eocd + 12)
                var cdOffset = le32(tail, eocd + 16)
                if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL || total == 0xffff) {
                    throw IOException("暂不支持 zip64")
                }
                if (cdSize <= 0 || cdSize > 16L * 1024 * 1024 || cdOffset + cdSize > size) {
                    throw IOException("中央目录位置不对")
                }
                raf.seek(cdOffset)
                val cd = ByteArray(cdSize.toInt())
                raf.readFully(cd)
                val list = ArrayList<Entry>()
                var p = 0
                while (p + 46 <= cd.size) {
                    val sig = le32(cd, p)
                    if (sig != 0x02014b50L) break
                    val flags = le16(cd, p + 8)
                    val method = le16(cd, p + 10)
                    val crc = le32(cd, p + 16)
                    val csize = le32(cd, p + 20)
                    val usize = le32(cd, p + 24)
                    val nameLen = le16(cd, p + 28)
                    val extraLen = le16(cd, p + 30)
                    val commentLen = le16(cd, p + 32)
                    val lho = le32(cd, p + 42)
                    if (p + 46 + nameLen > cd.size) break
                    val name = decodeEntryName(cd, p + 46, nameLen, flags)
                    if (!name.endsWith("/")) list.add(Entry(name, method, csize, usize, crc, lho))
                    p += 46 + nameLen + extraLen + commentLen
                }
                return NovelZip(raf, list)
            } catch (t: Throwable) {
                runCatching { raf.close() }
                throw if (t is IOException) t else IOException(t.message ?: "zip 打开失败")
            }
        }
    }
}
