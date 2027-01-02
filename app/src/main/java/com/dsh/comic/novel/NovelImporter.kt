package com.dsh.comic.novel

import android.content.Context
import com.dsh.comic.AtomicWrite
import com.dsh.comic.Hex
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * 小说导入统一入口：校验 → 复制私有副本 → 解析（章节写缓存）→ 目录/封面落盘 → 原子写索引。
 *
 * 任何一步失败都会清理已写文件且**不产生索引条目**（最后一步才 upsert 索引）；
 * 失败原因统一抛 [NovelParseException]，文案直接进导入失败清单给用户看。
 */
object NovelImporter {

    /** 单文件上限 512 MB（txt 大文件常见，但也挡住误选的视频/镜像） */
    const val MAX_FILE_BYTES = 512L * 1024 * 1024

    /** 魔数探测读的头部字节数（覆盖 MOBI 60..67 的 BOOKMOBI，留余量）。 */
    const val HEAD_SAMPLE_BYTES = 256

    const val FAIL_UNSUPPORTED = "不支持的文件类型（支持 TXT / EPUB / FB2 / DOCX / MOBI / AZW3）"
    const val FAIL_LEGACY_DOC = "旧版 .doc 格式不支持，请另存为 .docx 后导入"
    const val FAIL_EMPTY_FILE = "文件为空或没有可读文本"
    const val FAIL_MISMATCH = "文件格式不受支持或文件已损坏"
    const val FAIL_TOO_LARGE = "文件过大（上限 512 MB）"
    const val FAIL_BROKEN = "文件已损坏或格式不受支持"
    const val FAIL_WRITE = "无法写入小说存储空间"
    const val FAIL_EXISTS = "这本书已在小说书架里了"

    val SUPPORTED_EXTS = setOf("txt", "text", "epub", "fb2", "fb2.zip", "docx", "mobi", "prc", "azw3", "azw")

    /** 从文件名取书名（去扩展名）。 */
    internal fun titleFromFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        val low = base.lowercase()
        val stripped = when {
            low.endsWith(".fb2.zip") -> base.dropLast(8)
            low.endsWith(".txt") || low.endsWith(".text") || low.endsWith(".epub") ||
                low.endsWith(".fb2") || low.endsWith(".docx") || low.endsWith(".mobi") ||
                low.endsWith(".prc") || low.endsWith(".azw3") || low.endsWith(".azw") ->
                base.substringBeforeLast('.')
            else -> base
        }.trim()
        return stripped.ifEmpty { base.ifEmpty { "未命名小说" } }.take(120)
    }

    private fun normalizedExt(ext: String): String = when (ext) {
        "text" -> "txt"
        "prc", "azw", "mobi" -> "mobi"
        else -> ext
    }

    /**
     * 导入一个小说文件。
     *
     * @param originUri 来源标识（SAF uri 字符串或本机路径），与 `"novel:"` 拼后 md5 作 ID
     * @param open 打开输入流的回调（调用方负责 contentResolver / FileInputStream；每次调用应返回新流，
     *        扩展名未知时嗅探会先读一次头部样本）
     * @throws NovelParseException 失败原因
     */
    fun import(ctx: Context, displayName: String, originUri: String, open: () -> InputStream?): Novel {
        val name = displayName.trim().ifEmpty { "未命名.txt" }
        val rawExt = NovelParsers.extOf(name)
        if (rawExt == "doc") {
            // 旧版 Word 复合文档：单独提示另存
            throw NovelParseException(FAIL_LEGACY_DOC)
        }
        // R114：扩展名缺失 / 通用名（.bin 等）先按文件头嗅探 FB2 / MOBI / 旧 DOC；已支持扩展名维持原口径
        val sniffedExt: String? = if (rawExt in SUPPORTED_EXTS) null else {
            val hint = NovelSniff.sniff(readHeadSample(open))
                ?: throw NovelParseException(FAIL_UNSUPPORTED)
            if (hint.legacyDoc) throw NovelParseException(FAIL_LEGACY_DOC)
            hint.ext
        }
        val ext = sniffedExt ?: rawExt

        val id = NovelStore.idOf(originUri.ifEmpty { name })
        if (NovelStore.list(ctx).any { it.id == id }) throw NovelParseException(FAIL_EXISTS)

        val booksDir = NovelStore.booksDir(ctx)
        val coversDir = NovelStore.coversDir(ctx)
        val metaDir = NovelStore.metaDir(ctx)
        val cacheDir = File(NovelStore.cacheDir(ctx), id)
        if (!booksDir.exists() && !booksDir.mkdirs()) throw NovelParseException(FAIL_WRITE)
        if (!coversDir.exists() && !coversDir.mkdirs()) throw NovelParseException(FAIL_WRITE)
        if (!metaDir.exists() && !metaDir.mkdirs()) throw NovelParseException(FAIL_WRITE)

        val localName = if (ext == "fb2.zip") "$id.fb2.zip" else "$id.${normalizedExt(ext)}"
        val localFile = File(booksDir, localName)
        val coverFile = NovelStore.coverFile(ctx, id)
        val metaFile = NovelStore.metaFile(ctx, id)

        fun cleanup() {
            runCatching { localFile.delete() }
            runCatching { coverFile.delete() }
            runCatching { metaFile.delete() }
            runCatching { cacheDir.deleteRecursively() }
        }

        try {
            // 1) 复制私有副本（读原流，写临时名再改名，避免半截文件占用正式名）
            val tmp = File(booksDir, "$localName.tmp")
            runCatching { tmp.delete() }
            val input = open() ?: throw NovelParseException(FAIL_BROKEN)
            var copied = 0L
            try {
                input.use { ins ->
                    tmp.outputStream().use { outs ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            copied += n
                            if (copied > MAX_FILE_BYTES) throw NovelParseException(FAIL_TOO_LARGE)
                            outs.write(buf, 0, n)
                        }
                    }
                }
            } catch (e: NovelParseException) {
                runCatching { tmp.delete() }
                throw e
            } catch (t: Throwable) {
                // 协程取消不是文件损坏：原样抛出，让调用方按取消语义收尾
                if (t is CancellationException) {
                    runCatching { tmp.delete() }
                    throw t
                }
                runCatching { tmp.delete() }
                throw NovelParseException(FAIL_BROKEN)
            }
            if (copied <= 0L) {
                runCatching { tmp.delete() }
                throw NovelParseException(FAIL_EMPTY_FILE)
            }
            if (!tmp.renameTo(localFile)) {
                runCatching { tmp.delete() }
                throw NovelParseException(FAIL_WRITE)
            }
            val sizeBytes = localFile.length()

            // 2) 扩展名 + 魔数定解析器
            // 头部采样要读到 256 字节：MOBI/AZW 的 BOOKMOBI 魔数在偏移 60..67，
            // 以前只读 64 字节（60..63 只有 "BOOK"），isMobiHead 恒 false → 合法 MOBI/AZW3
            // 一律落进「文件格式不受支持或文件已损坏」，整个 MOBI 格式不可导入。
            val head = ByteArray(minOf(sizeBytes, HEAD_SAMPLE_BYTES.toLong()).toInt())
            runCatching { localFile.inputStream().use { it.read(head) } }
            val parser = NovelParsers.resolve(name, head)
                ?: throw NovelParseException(if (NovelParsers.isLegacyDoc(name, head)) FAIL_LEGACY_DOC else FAIL_MISMATCH)

            // 2.5) 内容指纹去重（R7 / v0.13.472）：同一物理文件经不同 SAF 入口/复制后 URI 不同，
            // 只看 URI 会重复入库；大小相同且格式相同时再比「头 32KB + 尾 32KB」指纹，一致即视为已存在。
            val fp = contentFingerprint(localFile)
            if (fp != null) {
                val dup = NovelStore.list(ctx).any {
                    it.id != id && it.sizeBytes == sizeBytes && it.format == parser.format &&
                        contentFingerprint(NovelStore.localFile(ctx, it)) == fp
                }
                if (dup) throw NovelParseException(FAIL_EXISTS)
            }

            // 3) 解析：章节正文按章写 cache/<id>/<idx>.txt（TXT 只建偏移表，不建缓存目录）
            if (parser.format != NovelFormat.TXT && !cacheDir.exists() && !cacheDir.mkdirs()) {
                throw NovelParseException(FAIL_WRITE)
            }
            // 章节缓存写入失败要可见（N3 / v0.13.463）：以前 sink 忽略 AtomicWrite 返回值，
            // 只有第 0 章缺失才会被发现，后面的章写失败会导入出一本「只有前几章能读」的书。
            var cacheWriteFailed = false
            val sink = object : ChapterSink {
                override fun write(index: Int, text: String) {
                    val ok = runCatching { AtomicWrite.write(File(cacheDir, "$index.txt"), text) }
                        .getOrDefault(false)
                    if (!ok) cacheWriteFailed = true
                }

                // R54 / D-01：内嵌插图落 `cache/<id>/img/<章>_<序号>.<ext>`，失败只跳过该图、不影响导入
                override fun image(index: Int, ordinal: Int, bytes: ByteArray) {
                    NovelImages.save(cacheDir, index, ordinal, bytes)
                }
            }
            val result = try {
                parser.parse(localFile, sink)
            } catch (e: NovelParseException) {
                throw e
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                throw NovelParseException(FAIL_MISMATCH)
            }
            if (result.chapters.isEmpty()) throw NovelParseException("没有找到章节内容")
            // TXT 没有解析期 sink 写入；其它格式确认缓存确实落了盘
            if (parser.format != NovelFormat.TXT && (cacheWriteFailed || !File(cacheDir, "0.txt").exists())) {
                throw NovelParseException(FAIL_WRITE)
            }

            // 4) 目录 + 封面
            if (!NovelStore.saveToc(ctx, id, result.chapters)) throw NovelParseException(FAIL_WRITE)
            val title = result.meta.title.trim().ifEmpty {
                // 嗅探导入的通用文件名（如 旧书.bin）按普通后缀去扩展名；原本无扩展名保持原样
                titleFromFileName(if (sniffedExt != null) name.substringBeforeLast('.', name) else name)
            }
            val author = result.meta.author.trim()
            var coverOk = false
            val rawCover = result.coverBytes
            if (rawCover != null && rawCover.isNotEmpty()) {
                coverOk = NovelCoverFactory.saveImageBytesTo(rawCover, coverFile)
            }
            if (!coverOk) {
                coverOk = NovelCoverFactory.generateTo(coverFile, id, title, author)
            }
            if (!coverOk) throw NovelParseException(FAIL_WRITE)

            // 5) 最后一步写索引
            val novel = Novel(
                id = id,
                title = title,
                author = author,
                format = parser.format,
                localFile = localName,
                sizeBytes = sizeBytes,
                chapterCount = result.chapters.size,
                totalChars = result.meta.totalChars,
                encoding = result.meta.encoding,
                addedAt = System.currentTimeMillis(),
                originUri = originUri,
                hasCover = coverFile.exists(),
                series = result.meta.series,
                seriesIndex = result.meta.seriesIndex,
            )
            if (!NovelStore.upsert(ctx, novel)) throw NovelParseException(FAIL_WRITE)
            return novel
        } catch (t: Throwable) {
            cleanup()
            // 协程取消：原样抛出（不伪装成「文件已损坏」，也不被上层 runCatching 吞掉）
            if (t is CancellationException) throw t
            if (t is NovelParseException) throw t
            throw NovelParseException(FAIL_BROKEN)
        }
    }

    /** R114：扩展名未知时读取源开头样本（最多 [NovelSniff.HEAD_BYTES] 字节）；打不开 / 读失败返回 null。 */
    private fun readHeadSample(open: () -> InputStream?): ByteArray? {
        val ins = runCatching { open() }.getOrNull() ?: return null
        return runCatching {
            ins.use { input ->
                val buf = ByteArray(NovelSniff.HEAD_BYTES)
                var off = 0
                while (off < buf.size) {
                    val n = input.read(buf, off, buf.size - off)
                    if (n <= 0) break
                    off += n
                }
                if (off > 0) buf.copyOf(off) else ByteArray(0)
            }
        }.getOrNull()
    }

    /** 内容指纹采样长度：头/尾各 32 KB（TXT 等大文件也只读固定量）。 */
    private const val FP_SAMPLE_BYTES = 32 * 1024

    /**
     * 文件内容指纹（R7 / v0.13.472）：`MD5(size + 头 32KB + 尾 32KB)`，用于识别
     * 「同一文件、不同来源 URI」的重复导入；与大小、格式一起比对，不单独作为去重键。
     */
    internal fun contentFingerprint(file: File): String? = runCatching {
        if (!file.exists()) return@runCatching null
        val len = file.length()
        val md = MessageDigest.getInstance("MD5")
        for (shift in 56 downTo 0 step 8) md.update(((len ushr shift) and 0xFF).toByte())
        val headLen = minOf(len, FP_SAMPLE_BYTES.toLong()).toInt()
        if (headLen > 0) {
            val head = ByteArray(headLen)
            var off = 0
            file.inputStream().use { ins ->
                while (off < headLen) {
                    val n = ins.read(head, off, headLen - off)
                    if (n <= 0) break
                    off += n
                }
            }
            md.update(head, 0, off)
        }
        if (len > FP_SAMPLE_BYTES) {
            val tail = ByteArray(FP_SAMPLE_BYTES)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - FP_SAMPLE_BYTES)
                raf.readFully(tail)
            }
            md.update(tail)
        }
        Hex.encode(md.digest())
    }.getOrNull()
}
