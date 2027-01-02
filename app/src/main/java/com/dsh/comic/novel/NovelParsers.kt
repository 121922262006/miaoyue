package com.dsh.comic.novel

/**
 * 小说解析器注册表：扩展名 + 魔数两级判定。
 *
 * 扩展名与魔数冲突（例如 `.epub` 实际不是 zip）时不会被任何解析器认领 → 导入失败清单
 * 给「文件格式不受支持或文件已损坏」；旧版 `.doc`（OLE 复合文档）单独识别并给出另存提示。
 */
object NovelParsers {

    val all: List<NovelParser> = listOf(
        TxtNovelParser,
        EpubNovelParser,
        Fb2NovelParser,
        DocxNovelParser,
        MobiNovelParser(NovelFormat.MOBI),
        MobiNovelParser(NovelFormat.AZW3),
    )

    /** 扩展名（小写、不带点）；`.fb2.zip` 视为复合扩展名 `fb2.zip`。 */
    fun extOf(name: String): String {
        val low = name.trim().lowercase()
        if (low.endsWith(".fb2.zip")) return "fb2.zip"
        val dot = low.lastIndexOf('.')
        return if (dot >= 0) low.substring(dot + 1) else ""
    }

    /**
     * 先按扩展名初筛，各解析器内部再做魔数二次校验。
     * R114：扩展名缺失或不在支持列表（如 `.bin` / 无扩展名）时按 [NovelSniff] 文件头嗅探兜底（FB2 / MOBI）；
     * 已支持扩展名的魔数冲突（`.epub` 不是 zip 等）照旧不认领，不被嗅探改写。
     */
    fun resolve(name: String, head: ByteArray): NovelParser? {
        val ext = extOf(name)
        all.firstOrNull { it.probe(ext, head) }?.let { return it }
        if (ext in NovelImporter.SUPPORTED_EXTS || ext == "doc") return null
        return when (NovelSniff.sniff(head)) {
            NovelSniff.Hint.FB2 -> Fb2NovelParser
            NovelSniff.Hint.MOBI -> MobiNovelParser(NovelFormat.MOBI)
            else -> null
        }
    }

    fun byFormat(format: NovelFormat): NovelParser? = all.firstOrNull { it.format == format }

    /** 旧版 `.doc`（OLE 复合文档，D0 CF 11 E0） */
    fun isLegacyDoc(name: String, head: ByteArray): Boolean =
        extOf(name) == "doc" && head.size >= 8 &&
            head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() &&
            head[2] == 0x11.toByte() && head[3] == 0xE0.toByte()

    fun isZipHead(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
            head[2] == 3.toByte() && head[3] == 4.toByte()

    fun isOleHead(head: ByteArray): Boolean =
        head.size >= 8 && head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() &&
            head[2] == 0x11.toByte() && head[3] == 0xE0.toByte()
}
