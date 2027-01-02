package com.dsh.comic.novel

/**
 * R115 / v0.14.78：DOCX 文档属性元数据（`docProps/core.xml`）提取（纯逻辑、无 Android 依赖）。
 *
 * 参考 `roxycon-dev/Ciallo-Reader`（MIT，只借「本地 DOCX 解析同时读取文档核心属性」的思路，
 * 独立实现、不复制代码、不引依赖）：Word / WPS 保存的 DOCX 都会写 `docProps/core.xml`，
 * 其中 `dc:title` / `dc:creator` 是用户填在文档属性里的书名与作者。此前 `DocxNovelParser`
 * 的 `meta.title` / `meta.author` 恒为空串，导入后书架只能退回文件名、作者栏空白。
 */
object DocxMeta {

    /** core.xml 在 DOCX 包内的标准路径（`NovelZip.find` 忽略大小写与 `./` 前缀）。 */
    const val CORE_PATH = "docProps/core.xml"

    /** 字段长度上限：挡掉异常超长的属性串把书架 / 封面文字撑爆。 */
    const val MAX_FIELD = 200

    data class Meta(val title: String = "", val author: String = "")

    /**
     * 解析 `docProps/core.xml` 字节（容忍 BOM / UTF-16 / XML 声明编码 / 坏 XML）。
     * 缺失、空、损坏或字段为空均返回空串；多个 `dc:creator` 取第一个非空。
     * 不读 `dc:subject`、`cp:keywords` 等其它字段，也不解析 XMP 扩展包。
     */
    fun parse(coreXml: ByteArray?): Meta {
        if (coreXml == null || coreXml.isEmpty()) return Meta()
        val xml = runCatching { NovelXml.decode(coreXml) }.getOrNull() ?: return Meta()
        val doc = runCatching { NovelXml.parse(xml) }.getOrNull() ?: return Meta()
        return Meta(
            title = clean(firstNonBlank(doc, "title")),
            author = clean(firstNonBlank(doc, "creator")),
        )
    }

    private fun firstNonBlank(doc: org.jsoup.nodes.Document, local: String): String {
        for (el in NovelXml.allByLocal(doc, local)) {
            val text = el.text()
            if (text.isNotBlank()) return text
        }
        return ""
    }

    /** 去控制字符 / BOM、连续空白（含换行）折叠成单空格、去首尾并限长。 */
    internal fun clean(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val sb = StringBuilder()
        var pendingSpace = false
        for (ch in raw) {
            if (ch == '\u0000' || ch == '\uFEFF') continue
            if (ch.isWhitespace()) {
                if (sb.isNotEmpty()) pendingSpace = true
                continue
            }
            val extra = (if (pendingSpace) 1 else 0) + 1
            if (sb.length + extra > MAX_FIELD) break
            if (pendingSpace) sb.append(' ')
            pendingSpace = false
            sb.append(ch)
        }
        return sb.toString().trim().take(MAX_FIELD).trimEnd()
    }
}
