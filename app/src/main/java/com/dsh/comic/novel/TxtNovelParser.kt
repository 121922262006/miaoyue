package com.dsh.comic.novel

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * TXT 小说解析器（流式，不整本进内存）。
 *
 * 流程：读前 64KB 做编码探测（BOM 优先 → 严格 UTF-8 → GB18030 回退）→
 * 以 64KB 分块扫行、只记录章节边界字节偏移与每章字数（逐行解码时累计）→
 * 生成 `TextOffset` 章节引用；阅读某章时按偏移 seek 读该段再解码。
 */
object TxtNovelParser : NovelParser {

    override val format: NovelFormat = NovelFormat.TXT

    const val ENC_UTF8 = "UTF-8"
    const val ENC_UTF8_BOM = "UTF-8 BOM"
    const val ENC_UTF16LE = "UTF-16 LE"
    const val ENC_UTF16BE = "UTF-16 BE"
    const val ENC_UTF16LE_NOBOM = "UTF-16 LE (no BOM)"
    const val ENC_UTF16BE_NOBOM = "UTF-16 BE (no BOM)"
    const val ENC_GB18030 = "GB18030"

    private const val SAMPLE_BYTES = 64 * 1024
    private const val BLOCK = 64 * 1024
    const val MAX_CHAPTER_BYTES = 1 shl 20

    /**
     * 单行跨块累积的字节上限（= [MAX_CHAPTER_BYTES]）。
     *
     * 为什么要有上限：`scanLines` 对「跨块的一行」用 `pending` 攒字节，直到遇到换行才解码。
     * 遇到**整本没有换行**的 TXT（网络抓的、导出工具漏了换行的，很常见）时，`pending` 会
     * 一路攒到文件大小（50MB 级）→ 解码再翻一倍内存 → OOM。而且 `readChapter` 本来就只读
     * 前 1MB 并提示截断，后面那些字节攒了也永远看不到。
     *
     * 超限后：停止往 `pending` 写（该行剩余字节丢弃，直到下一个换行），换行处仍按真实
     * `lineStart..absEnd` 产出这一行的边界 —— 章节偏移表保持正确，字数口径与可见内容一致。
     */
    const val MAX_LINE_BYTES = MAX_CHAPTER_BYTES

    override fun probe(ext: String, head: ByteArray): Boolean {
        if (ext != "txt" && ext != "text") return false
        // 魔数冲突：真实是 zip / OLE / PDF 的伪装 .txt 拒绝
        if (head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
            head[2] == 3.toByte() && head[3] == 4.toByte()
        ) return false
        if (head.size >= 8 && head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() &&
            head[2] == 0x11.toByte() && head[3] == 0xE0.toByte()
        ) return false
        if (head.size >= 5 && String(head, 0, 5, Charsets.US_ASCII) == "%PDF-") return false
        return true
    }

    override fun parse(file: File, sink: ChapterSink): NovelParseResult {
        val len = file.length()
        if (len <= 0) throw NovelParseException("文件为空或没有可读文本")
        val head = ByteArray(minOf(len, SAMPLE_BYTES.toLong()).toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(0)
            raf.readFully(head)
        }
        val encoding = detectEncoding(head)
        val charset = charsetOf(encoding)
        val bodyStart = bomLen(encoding).toLong()
        val nlLen = if (isUtf16(encoding)) 2L else 1L

        val chapters = ArrayList<ChapterToc>()
        // R102 / v0.14.65：只收集第一个章节标题前的前言区有限行，供提取「书名 / 作者」标注
        val preambleLines = ArrayList<String>()
        var preambleChars = 0
        var curTitle: String? = null
        var curChars = 0
        var curHasText = false
        var curStart = bodyStart

        scanLines(file, len, encoding, charset) { lineStart, lineEnd, text ->
            if (ChapterTitleRule.isTitle(text)) {
                if (curTitle == null) {
                    if (preambleChars > 0) {
                        chapters.add(
                            ChapterToc(
                                index = chapters.size,
                                title = "前言",
                                charCount = preambleChars,
                                ref = ChapterRef.TextOffset(bodyStart, lineStart),
                            )
                        )
                    }
                } else if (curHasText) {
                    // 两个标题相邻（或标题后只有空白）不产出空章节，避免目录里出现点开空白的章
                    chapters.add(
                        ChapterToc(
                            index = chapters.size,
                            title = curTitle!!,
                            charCount = curChars,
                            ref = ChapterRef.TextOffset(curStart, maxOf(curStart, lineStart)),
                        )
                    )
                }
                curTitle = text.trim()
                curChars = 0
                curHasText = false
                curStart = minOf(lineEnd + nlLen, len)
            } else {
                if (curTitle == null && preambleLines.size < TxtHeaderMeta.MAX_SCAN_LINES) preambleLines.add(text)
                val c = NovelText.countChars(text)
                if (text.isNotBlank()) curHasText = true
                if (curTitle == null) preambleChars += c else curChars += c
            }
        }

        if (curTitle == null) {
            if (preambleChars <= 0) throw NovelParseException("文件为空或没有可读文本")
            chapters.add(
                ChapterToc(
                    index = 0,
                    title = "正文",
                    charCount = preambleChars,
                    ref = ChapterRef.TextOffset(bodyStart, len),
                )
            )
        } else if (curHasText) {
            chapters.add(
                ChapterToc(
                    index = chapters.size,
                    title = curTitle!!,
                    charCount = curChars,
                    ref = ChapterRef.TextOffset(curStart, len),
                )
            )
        }
        if (chapters.isEmpty()) throw NovelParseException("文件为空或没有可读文本")

        val total = chapters.sumOf { it.charCount }
        val header = TxtHeaderMeta.parse(preambleLines)
        return NovelParseResult(
            meta = NovelMeta(
                title = header.title,
                author = header.author,
                format = NovelFormat.TXT,
                sizeBytes = len,
                chapterCount = chapters.size,
                totalChars = total,
                encoding = encoding,
            ),
            chapters = chapters,
            coverBytes = null,
        )
    }

    /** 按偏移读一章正文（懒加载 seek + 解码）。 */
    fun readChapter(file: File, encoding: String?, start: Long, end: Long): String {
        val len = (end - start).coerceAtLeast(0)
        if (len <= 0) return ""
        val toRead = minOf(len, MAX_CHAPTER_BYTES.toLong()).toInt()
        val buf = ByteArray(toRead)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(buf)
        }
        val text = NovelText.normalizeText(String(buf, charsetOf(encoding ?: ENC_UTF8)))
        return if (len > MAX_CHAPTER_BYTES) text + "\n\n（本章内容超过 1 MB，已截断显示）" else text
    }

    // ------------------------------------------------------------------
    // 编码探测
    // ------------------------------------------------------------------

    fun detectEncoding(head: ByteArray): String {
        if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) {
            return ENC_UTF8_BOM
        }
        if (head.size >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte()) return ENC_UTF16LE
        if (head.size >= 2 && head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte()) return ENC_UTF16BE
        // 无 BOM 的 UTF-16 必须排在严格 UTF-8 之前：UTF-16 里的 0x00 字节本身是合法 UTF-8，先判 UTF-8 会直接认成 UTF-8
        detectUtf16NoBom(head)?.let { return it }
        // 无 BOM：严格 UTF-8 校验；样本是文件开头 64KB，末尾可能截断在多字节字符中间，允许去掉最多 3 个尾字节重试
        val maxTrim = if (head.size >= SAMPLE_BYTES) 3 else 0
        for (trim in 0..maxTrim) {
            if (isValidUtf8(head, head.size - trim)) return ENC_UTF8
        }
        return ENC_GB18030
    }

    fun charsetOf(encoding: String): Charset = when (encoding) {
        ENC_UTF16LE, ENC_UTF16LE_NOBOM -> Charsets.UTF_16LE
        ENC_UTF16BE, ENC_UTF16BE_NOBOM -> Charsets.UTF_16BE
        ENC_GB18030 -> Charset.forName("GB18030")
        else -> Charsets.UTF_8
    }

    fun bomLen(encoding: String): Int = when (encoding) {
        ENC_UTF8_BOM -> 3
        ENC_UTF16LE, ENC_UTF16BE -> 2
        // 无 BOM 版本不能跳过开头 2 字节，否则首章开头会丢字
        else -> 0
    }

    /**
     * 无 BOM UTF-16 启发式：UTF-16 文本里 ASCII/换行/空格的高位字节是 0x00，呈隔字节规律；
     * GBK/UTF-8 正文几乎不出现 0x00。再用解码结果排除控制字符/替换符误判。
     * 纯 CJK 且完全没有 ASCII/换行的无 BOM UTF-16 无法可靠区分，仍走原回退路径。
     */
    private fun detectUtf16NoBom(head: ByteArray): String? {
        if (head.size < 8) return null
        val n = minOf(head.size, 4096) and 1.inv()
        if (n < 8) return null
        var evenZero = 0
        var oddZero = 0
        var i = 0
        while (i < n) {
            if (head[i].toInt() == 0) evenZero++
            if (head[i + 1].toInt() == 0) oddZero++
            i += 2
        }
        val pairs = n / 2
        val minZero = maxOf(2, pairs / 50)
        if (oddZero >= minZero && evenZero * 2 <= oddZero && looksLikeUtf16Text(head, n, Charsets.UTF_16LE)) {
            return ENC_UTF16LE_NOBOM
        }
        if (evenZero >= minZero && oddZero * 2 <= evenZero && looksLikeUtf16Text(head, n, Charsets.UTF_16BE)) {
            return ENC_UTF16BE_NOBOM
        }
        return null
    }

    private fun looksLikeUtf16Text(buf: ByteArray, n: Int, charset: Charset): Boolean {
        val s = String(buf, 0, n, charset)
        if (s.isEmpty()) return false
        for (ch in s) {
            val c = ch.code
            if (c == 0 || c == 0xFFFD) return false
            if (c < 0x20 && c != 0x09 && c != 0x0A && c != 0x0D) return false
        }
        return true
    }

    private fun isValidUtf8(buf: ByteArray, len: Int): Boolean {
        if (len <= 0) return true
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching {
            dec.decode(ByteBuffer.wrap(buf, 0, len))
            true
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------
    // 流式扫行
    // ------------------------------------------------------------------

    private fun isUtf16(encoding: String) = encoding == ENC_UTF16LE || encoding == ENC_UTF16BE ||
        encoding == ENC_UTF16LE_NOBOM || encoding == ENC_UTF16BE_NOBOM

    /**
     * 按块扫行：回调 (行起 byte, 行止 byte（不含换行）, 解码后的行文本)。
     * 只扫原始字节找换行（UTF-8/GB18030 的 0x0A 与 UTF-16 的 0A 00 / 00 0A 都不会误命中）。
     */
    private fun scanLines(
        file: File,
        len: Long,
        encoding: String,
        charset: Charset,
        onLine: (Long, Long, String) -> Unit,
    ) {
        val utf16 = isUtf16(encoding)
        val nl: ByteArray = when {
            !utf16 -> byteArrayOf(0x0A)
            encoding == ENC_UTF16LE || encoding == ENC_UTF16LE_NOBOM -> byteArrayOf(0x0A, 0)
            else -> byteArrayOf(0, 0x0A)
        }
        val startSkip = bomLen(encoding).toLong()
        val buf = ByteArray(BLOCK)
        val pending = ByteArrayOutputStream()
        // 跨块行累积是否已超 MAX_LINE_BYTES（超限后丢弃该行剩余字节，直到换行；见常量注释）
        var overflow = false

        fun accumulate(from: Int, to: Int) {
            if (overflow || to <= from) return
            val remain = MAX_LINE_BYTES - pending.size()
            if (remain <= 0) {
                overflow = true
                return
            }
            val take = minOf(remain, to - from)
            pending.write(buf, from, take)
            if (to - from > take) overflow = true
        }

        RandomAccessFile(file, "r").use { raf ->
            var pos = startSkip
            var lineStart = startSkip
            while (pos < len) {
                val want = minOf(BLOCK.toLong(), len - pos).toInt()
                val n = if (utf16) want and 1.inv() else want
                if (n <= 0) break
                raf.seek(pos)
                raf.readFully(buf, 0, n)
                var segStart = 0
                var i = 0
                while (i < n) {
                    val nlAt = if (utf16) {
                        if (i + 1 < n && buf[i] == nl[0] && buf[i + 1] == nl[1]) i else -1
                    } else if (buf[i] == nl[0]) i else -1
                    if (nlAt < 0) {
                        i++
                        continue
                    }
                    val absEnd = pos + nlAt
                    if (pending.size() == 0 && !overflow) {
                        val s = (lineStart - pos).toInt().coerceIn(0, nlAt)
                        onLine(lineStart, absEnd, String(buf, s, nlAt - s, charset))
                    } else {
                        accumulate(segStart, nlAt)
                        val b = pending.toByteArray()
                        pending.reset()
                        overflow = false
                        onLine(lineStart, absEnd, String(b, charset))
                    }
                    lineStart = absEnd + nl.size
                    segStart = nlAt + nl.size
                    i = segStart
                }
                // 当前行若跨块，把本块里属于它的剩余字节攒起来（超上限即停）
                if (segStart < n) accumulate(segStart, n)
                pos += n
            }
            if ((pending.size() > 0 || overflow) && lineStart < len) {
                onLine(lineStart, len, String(pending.toByteArray(), charset))
            }
        }
    }
}
