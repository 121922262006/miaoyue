package com.dsh.comic.novel

import java.nio.charset.Charset

/**
 * R115 / v0.14.78：MOBI / AZW3 的 EXTH 记录解析（纯逻辑、无 Android 依赖）。
 *
 * 参考 `roxycon-dev/Ciallo-Reader`（MIT，只借「本地 MOBI 解析同时读取元数据」的思路，
 * 独立实现、不复制代码、不引依赖）：`MobiNovelParser` 原本已从 EXTH 201 取封面记录偏移，
 * 但没有读 EXTH 100 作者，导致导入的 MOBI 作者栏恒为空。这里把 EXTH 遍历抽成纯函数，
 * 同时返回封面偏移与作者；EXTH 字符串按规范为 UTF-8，遇到 UTF-8 非法字节（老书按书内
 * 编码写入）再退回书内编码解码，尾部 NUL 与多余空白清洗掉。
 */
object MobiExth {

    /** MOBI 头 offset 0x80 的 EXTH 标志位：置位才存在 EXTH 区块。 */
    const val FLAG_EXTH = 0x40L

    private const val TYPE_AUTHOR = 100
    private const val TYPE_COVER_OFFSET = 201
    private const val MAX_RECORDS = 10_000
    private const val MAX_FIELD = 200

    data class Info(val coverOffset: Int = -1, val author: String = "")

    /**
     * 从 record 0 解析 EXTH 区块。
     *
     * @param r0 MOBI record 0（含 MOBI 头与 EXTH）
     * @param headerLen MOBI 头长度（record 0 偏移 20 处的 32 位值）
     * @param exthFlags record 0 偏移 0x80 处的标志（缺省按 0）
     * @param fallbackCharset EXTH 字符串非合法 UTF-8 时的回退编码（通常是书内 textEncoding）
     */
    fun parse(
        r0: ByteArray,
        headerLen: Int,
        exthFlags: Long,
        fallbackCharset: Charset = Charsets.UTF_8,
    ): Info {
        if ((exthFlags and FLAG_EXTH) == 0L) return Info()
        if (headerLen <= 0 || headerLen > r0.size) return Info()
        val base = 16 + headerLen
        if (base + 12 > r0.size) return Info()
        if (String(r0, base, 4, Charsets.US_ASCII) != "EXTH") return Info()
        val countLong = le32(r0, base + 8)
        if (countLong <= 0L || countLong > MAX_RECORDS) return Info()
        val count = countLong.toInt()
        var coverOffset = -1
        var author = ""
        var p = base + 12
        var n = 0
        while (n < count && p + 8 <= r0.size) {
            val type = le32(r0, p).toInt()
            val lenLong = le32(r0, p + 4)
            if (lenLong < 8L || lenLong > (r0.size - p).toLong()) break
            val len = lenLong.toInt()
            if (type == TYPE_COVER_OFFSET && len >= 12) coverOffset = le32(r0, p + 8).toInt()
            if (type == TYPE_AUTHOR && author.isEmpty() && len > 8) {
                author = decodeText(r0, p + 8, len - 8, fallbackCharset)
            }
            p += len
            n++
        }
        return Info(coverOffset, author)
    }

    /** 解码 EXTH 字符串：去尾部 NUL、UTF-8 优先，含替换符（非合法 UTF-8）时按 [fallbackCharset] 重解。 */
    fun decodeText(buf: ByteArray, offset: Int, len: Int, fallback: Charset = Charsets.UTF_8): String {
        if (offset < 0 || len <= 0 || offset + len > buf.size) return ""
        var end = offset + len
        while (end > offset && buf[end - 1] == 0.toByte()) end--
        if (end <= offset) return ""
        val bytes = buf.copyOfRange(offset, end)
        val utf8 = String(bytes, Charsets.UTF_8)
        var raw = if (utf8.indexOf('\uFFFD') >= 0) String(bytes, fallback) else utf8
        // 部分 GBK 字节（如 C2B3 D1B8「鲁迅」）恰好是合法 UTF-8（变成 ³Ѹ 一类无汉字乱码），
        // 此时若书内编码非 UTF-8 且回退解码含汉字，优先回退结果。
        if (fallback != Charsets.UTF_8 && raw == utf8 && !hasCjk(utf8)) {
            val alt = String(bytes, fallback)
            if (hasCjk(alt) && alt.indexOf('\uFFFD') < 0) raw = alt
        }
        return clean(raw)
    }

    private fun clean(raw: String): String {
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

    private fun hasCjk(s: String): Boolean = s.any { it.code in 0x4E00..0x9FFF }

    private fun le32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)
}
