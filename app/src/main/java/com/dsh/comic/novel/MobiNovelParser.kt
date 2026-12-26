package com.dsh.comic.novel

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * MOBI / AZW3(KF8) 解析器（自研纯 Kotlin：PalmDB 记录表 + PalmDOC LZ77 解压 + MOBI/EXTH 头）。
 *
 * 支持范围：
 * - MOBI 6/7：压缩类型 1（未压缩）与 2（PalmDOC LZ77）；EXTH 201 取封面记录；
 * - AZW3 / KF8：按文本 records 解压取正文，HTML 子集用 jsoup 提纯文本（**实验支持**，不承诺复杂版式/目录完整）；
 * - DRM：只识别（加密类型 > 0）并拒绝，文案「文件已加密，暂不支持 DRM 电子书」，不做任何解密；
 * - Huffman(178) 等其它压缩：按「文件已损坏，或该压缩格式暂不支持」拒绝。
 */
class MobiNovelParser(private val fmt: NovelFormat = NovelFormat.MOBI) : NovelParser {

    override val format: NovelFormat get() = fmt

    override fun probe(ext: String, head: ByteArray): Boolean {
        if (ext != "mobi" && ext != "prc" && ext != "azw3" && ext != "azw") return false
        return isMobiHead(head)
    }

    override fun parse(file: File, sink: ChapterSink): NovelParseResult {
        val length = file.length()
        if (length < 78) throw NovelParseException(FAIL_NOT_MOBI)
        RandomAccessFile(file, "r").use { raf ->
            val hdr = ByteArray(78)
            raf.readFully(hdr)
            if (!isMobiHead(hdr)) throw NovelParseException(FAIL_NOT_MOBI)
            val numRecords = le16(hdr, 76)
            if (numRecords < 2) throw NovelParseException(FAIL_NOT_MOBI)

            // 记录偏移表（每项 8 字节：offset(4) + attributes(1) + uid(3)）
            val tableBytes = ByteArray(numRecords * 8)
            raf.seek(78)
            raf.readFully(tableBytes)
            val offsets = LongArray(numRecords)
            for (i in 0 until numRecords) offsets[i] = le32(tableBytes, i * 8)

            fun recordBytes(index: Int): ByteArray {
                if (index < 0 || index >= numRecords) return ByteArray(0)
                val start = offsets[index]
                val end = if (index + 1 < numRecords) offsets[index + 1] else length
                val len = (end - start).toInt()
                if (start < 0 || len <= 0 || start + len > length) return ByteArray(0)
                val b = ByteArray(len)
                raf.seek(start)
                raf.readFully(b)
                return b
            }

            val r0 = recordBytes(0)
            if (r0.size < 24 || String(r0, 16, 4, Charsets.US_ASCII) != "MOBI") {
                throw NovelParseException(FAIL_NOT_MOBI)
            }
            val compression = le16(r0, 0)
            val textLength = le32(r0, 4)
            val recordCount = le16(r0, 8)
            val encryption = le16(r0, 12)
            if (encryption != 0) throw NovelParseException(FAIL_DRM)
            if (compression != 1 && compression != 2) throw NovelParseException(FAIL_BROKEN)

            val headerLen = le32(r0, 20)
            val textEncoding = le32(r0, 28)
            // 正文与书名都用 textEncoding 指定的编码（旧书 936 GBK / 932 / 950 / 949 很常见；
            // 以前除 65001 外一律当 CP1252，CJK 正文直接乱码）
            val charset: Charset = charsetForEncoding(textEncoding)
            val fullNameOffset = if (r0.size >= 0x58) le32(r0, 0x54) else -1L
            val fullNameLen = if (r0.size >= 0x5C) le32(r0, 0x58) else 0L
            val title = if (fullNameOffset >= 0 && fullNameLen > 0 &&
                fullNameOffset + fullNameLen <= r0.size
            ) {
                String(r0, fullNameOffset.toInt(), fullNameLen.toInt(), charset).trim()
            } else ""
            val firstImage = if (r0.size >= 0x70) le32(r0, 0x6C).toInt() else -1
            val exthFlags = if (r0.size >= 0x84) le32(r0, 0x80) else 0L

            // EXTH 里取封面记录偏移（type 201）
            var coverOffset = -1
            val exthBase = 16 + headerLen.toInt()
            if ((exthFlags and 0x40L) != 0L && exthBase >= 0 && exthBase + 12 <= r0.size &&
                String(r0, exthBase, 4, Charsets.US_ASCII) == "EXTH"
            ) {
                val count = le32(r0, exthBase + 8).toInt()
                var p = exthBase + 12
                var n = 0
                while (n < count && p + 8 <= r0.size) {
                    val type = le32(r0, p).toInt()
                    val len = le32(r0, p + 4).toInt()
                    if (len < 8 || p + len > r0.size) break
                    if (type == 201 && len >= 12) coverOffset = le32(r0, p + 8).toInt()
                    p += len
                    n++
                }
            }

            // 解压正文 record
            val maxRecords = minOf(recordCount, numRecords - 1)
            if (maxRecords <= 0) throw NovelParseException(FAIL_EMPTY)
            val textBuf = ByteArrayOutputStream()
            for (i in 1..maxRecords) {
                val rec = recordBytes(i)
                if (rec.isEmpty()) continue
                val dec = if (compression == 2) palmDocDecompress(rec) else rec
                textBuf.write(dec)
                if (textLength in 1..textBuf.size().toLong()) break
            }
            var all = textBuf.toByteArray()
            if (textLength in 1..all.size.toLong()) all = all.copyOf(textLength.toInt())
            val rawText = String(all, charset).trimEnd('\u0000')

            val plain = if (looksLikeHtml(rawText)) NovelText.htmlToText(rawText) else NovelText.normalizeText(rawText)
            val pairs = splitChapters(plain)
            if (pairs.isEmpty()) throw NovelParseException(FAIL_EMPTY)

            val chapters = ArrayList<ChapterToc>()
            for ((t, text) in pairs) {
                if (text.isBlank()) continue
                val chars = NovelText.countChars(text)
                val idx = chapters.size
                sink.write(idx, text)
                chapters.add(
                    ChapterToc(idx, t, chars, ChapterRef.RecordRange(1, maxRecords))
                )
            }
            if (chapters.isEmpty()) throw NovelParseException(FAIL_EMPTY)

            val cover: ByteArray? = if (coverOffset >= 0 && firstImage >= 1) {
                val ci = firstImage + coverOffset
                if (ci in 1 until numRecords) recordBytes(ci).takeIf { isImage(it) } else null
            } else null

            val total = chapters.sumOf { it.charCount }
            return NovelParseResult(
                meta = NovelMeta(
                    title = title,
                    author = "",
                    format = fmt,
                    sizeBytes = length,
                    chapterCount = chapters.size,
                    totalChars = total,
                    encoding = null,
                ),
                chapters = chapters,
                coverBytes = cover,
            )
        }
    }

    private fun looksLikeHtml(s: String): Boolean {
        val h = s.trimStart()
        if (h.startsWith("<")) return true
        val low = h.take(4096).lowercase()
        return low.contains("<html") || low.contains("<body") || low.contains("<p>") || low.contains("<p ")
    }

    /** 纯文本切章：标题行开新章；无标题行 → 整本单章「正文」。 */
    internal fun splitChapters(plain: String): List<Pair<String, String>> {
        if (plain.isBlank()) return emptyList()
        val lines = plain.split('\n')
        val hasTitle = lines.any { ChapterTitleRule.isTitle(it) }
        if (!hasTitle) return listOf("正文" to NovelText.normalizeText(plain))
        return ChapterSplit.splitByTitles(lines) { ChapterTitleRule.isTitle(it) }
            .filter { it.second.isNotBlank() || it.first != "前言" }
    }

    private fun isImage(b: ByteArray): Boolean {
        if (b.size < 8) return false
        val png = b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
        val jpg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()
        val gif = b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()
        return png || jpg || gif
    }

    companion object {
        const val FAIL_DRM = "文件已加密，暂不支持 DRM 电子书"
        const val FAIL_NOT_MOBI = "不是有效的 MOBI/AZW3 电子书"
        const val FAIL_BROKEN = "文件已损坏，或该压缩格式暂不支持"
        const val FAIL_EMPTY = "没有找到章节内容"

        /**
         * MOBI `textEncoding` 代码 → Java 编码。
         * 65001 UTF-8；1252 及 1250–1258 Windows-*；936/GB18030、932/Shift_JIS、950/Big5、949/EUC-KR；
         * 10000 MacRoman。认不出的代码保留旧行为（windows-1252），绝不抛异常。
         */
        fun charsetForEncoding(code: Long): Charset {
            val name = when (code) {
                65001L -> return Charsets.UTF_8
                1252L -> "windows-1252"
                936L -> "GB18030"
                932L -> "Shift_JIS"
                950L -> "Big5"
                949L -> "EUC-KR"
                1250L -> "windows-1250"
                1251L -> "windows-1251"
                1253L -> "windows-1253"
                1254L -> "windows-1254"
                1255L -> "windows-1255"
                1256L -> "windows-1256"
                1257L -> "windows-1257"
                1258L -> "windows-1258"
                10000L -> "MacRoman"
                else -> "windows-1252"
            }
            return runCatching { Charset.forName(name) }.getOrDefault(Charset.forName("windows-1252"))
        }

        /** 文件头 60..68 字节是否为 BOOKMOBI */
        fun isMobiHead(head: ByteArray): Boolean {
            if (head.size < 68) return false
            return head[60] == 'B'.code.toByte() && head[61] == 'O'.code.toByte() &&
                head[62] == 'O'.code.toByte() && head[63] == 'K'.code.toByte() &&
                head[64] == 'M'.code.toByte() && head[65] == 'O'.code.toByte() &&
                head[66] == 'B'.code.toByte() && head[67] == 'I'.code.toByte()
        }

        /** PalmDOC LZ77 解压（纯算法）。 */
        fun palmDocDecompress(src: ByteArray): ByteArray {
            var cap = maxOf(src.size * 3, 256)
            var out = ByteArray(cap)
            var size = 0
            fun ensure(extra: Int) {
                if (size + extra <= out.size) return
                while (size + extra > out.size) cap *= 2
                out = out.copyOf(cap)
            }
            var i = 0
            while (i < src.size) {
                val c = src[i].toInt() and 0xff
                i++
                when {
                    c == 0 -> {
                        ensure(1); out[size++] = 0
                    }
                    c <= 8 -> {
                        val n = minOf(c, src.size - i)
                        ensure(n); System.arraycopy(src, i, out, size, n); size += n; i += n
                    }
                    c <= 0x7f -> {
                        ensure(1); out[size++] = c.toByte()
                    }
                    c <= 0xbf -> {
                        if (i >= src.size) break
                        val c2 = src[i].toInt() and 0xff
                        i++
                        val pair = ((c shl 8) or c2) and 0x3fff
                        val dist = pair shr 3
                        val len = (pair and 7) + 3
                        if (dist <= 0 || dist > size) break
                        ensure(len)
                        for (k in 0 until len) {
                            out[size] = out[size - dist]
                            size++
                        }
                    }
                    else -> {
                        ensure(2)
                        out[size++] = 0x20
                        out[size++] = (c xor 0x80).toByte()
                    }
                }
            }
            return out.copyOf(size)
        }

        private fun le16(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

        private fun le32(b: ByteArray, off: Int): Long =
            (b[off].toLong() and 0xff) or
                ((b[off + 1].toLong() and 0xff) shl 8) or
                ((b[off + 2].toLong() and 0xff) shl 16) or
                ((b[off + 3].toLong() and 0xff) shl 24)
    }
}
