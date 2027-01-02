package com.dsh.comic.novel

/**
 * R114 / v0.14.77：小说文件的文件头内容嗅探（纯逻辑，无 Android 依赖，可 JVM 单测）。
 *
 * 参考 roxycon-dev/Ciallo-Reader（MIT）「本地格式识别」的思路独立实现：
 * 续 R95（漫画归档魔数）/ R109（外部打开按小说格式优先分流），补一处残留 ——
 * 外部应用 / 网盘 / 下载器常把文件存成无扩展名或通用 `.bin`，这类小说文件此前在
 * 「打开方式 / 分享」入口被直接拒绝，在小说书架导入时也报「不支持的文件类型」。
 *
 * 规则（只认头部能明确判定的三种，宁缺毋滥）：
 * - ZIP 头（EPUB / DOCX / FB2.zip / 漫画归档共用容器）只看头分不清，返回 null，交原有扩展名 / 归档识别；
 * - 偏移 60..67 为 `BOOKMOBI` → MOBI / AZW3；
 * - OLE 复合文档头（D0 CF 11 E0）→ 旧版 `.doc`（交导入器给「另存为 .docx」的友好提示）；
 * - 跳过 BOM / XML 声明 / 注释 / DOCTYPE 后根元素为 `FictionBook` → FB2。
 *
 * 调用方只在**扩展名缺失或不在支持列表**时才采用嗅探结果；已支持的扩展名维持原有「扩展名 + 魔数冲突」语义。
 */
object NovelSniff {

    /** 头部采样字节数：`BOOKMOBI` 在偏移 60..67，FB2 根元素在 XML 声明 / 注释之后，256 字节留足余量。 */
    const val HEAD_BYTES = 256

    /** 嗅探提示：对应应采用的解析器扩展名；[legacyDoc] 为旧 `.doc`（交导入器报友好错误）。 */
    enum class Hint(val ext: String, val legacyDoc: Boolean = false) {
        FB2("fb2"),
        MOBI("mobi"),
        LEGACY_DOC("doc", legacyDoc = true),
    }

    fun sniff(head: ByteArray?): Hint? {
        if (head == null || head.isEmpty()) return null
        if (NovelParsers.isZipHead(head)) return null
        if (MobiNovelParser.isMobiHead(head)) return Hint.MOBI
        if (NovelParsers.isOleHead(head)) return Hint.LEGACY_DOC
        if (isFictionBookXml(head)) return Hint.FB2
        return null
    }

    /** 头部是否为 FB2 XML：容忍 UTF-8 / UTF-16 BOM、`<?xml …?>` 声明、注释与 DOCTYPE，根元素名须为 `FictionBook`。 */
    internal fun isFictionBookXml(head: ByteArray): Boolean {
        val xml = NovelXml.decode(head)
        var i = 0
        while (i < xml.length) {
            while (i < xml.length && xml[i].isWhitespace()) i++
            when {
                xml.startsWith("<?", i) -> {
                    val end = xml.indexOf("?>", i + 2)
                    if (end < 0) return false
                    i = end + 2
                }
                xml.startsWith("<!--", i) -> {
                    val end = xml.indexOf("-->", i + 4)
                    if (end < 0) return false
                    i = end + 3
                }
                xml.startsWith("<!DOCTYPE", i, ignoreCase = true) -> {
                    val end = xml.indexOf('>', i + 9)
                    if (end < 0) return false
                    i = end + 1
                }
                else -> break
            }
        }
        if (i >= xml.length || xml[i] != '<') return false
        var j = i + 1
        val start = j
        while (j < xml.length && (xml[j].isLetterOrDigit() || xml[j] == '_' || xml[j] == ':' || xml[j] == '-' || xml[j] == '.')) j++
        val name = xml.substring(start, j).substringAfterLast(':')
        return name == "FictionBook"
    }
}
