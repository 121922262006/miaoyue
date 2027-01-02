package com.dsh.comic

import java.io.InputStream

/**
 * 本地漫画归档 / PDF 的**文件头魔数识别**（纯逻辑，仅依赖 JVM 标准库，可单测）。
 *
 * 参考 Ciallo-Reader（MIT）「本地格式识别 + 外部文件『打开方式 / 分享』导入」的思路独立实现：
 * 下载站或网盘经常把 RAR 直接改名成 `.zip` / `.cbz`（或反过来），只按扩展名选解析器会打不开；
 * 外部 App 分享过来的文件名也可能没有扩展名或只是通用 `.bin`。
 *
 * 规则：**文件头能明确认出 ZIP / RAR / PDF 时以真实内容为准；认不出时回退扩展名结果**，
 * 因此不改变原有合法归档、自解压包或空头的扩展名兜底行为。
 */
object ArchiveSniff {

    /** 读文件头最大字节数：覆盖 RAR5（8B）/ RAR4（7B）/ ZIP（4B）/ PDF（5B）签名绰绰有余 */
    const val HEAD_BYTES = 16

    private val RAR_PREFIX = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07) // "Rar!" 0x1A 0x07
    private val ZIP_PREFIX = byteArrayOf(0x50, 0x4B, 0x03, 0x04)              // PK\003\004
    private val PDF_PREFIX = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D)        // %PDF-

    /**
     * 从输入流读取前 [max] 字节（默认 [HEAD_BYTES]；处理短读）；空流或读取失败返回 null，不关闭调用方的流。
     * R114：可选上限参数供小说头部嗅探一次读足 256 字节（MOBI `BOOKMOBI` 在 60..67、FB2 根元素在声明之后）。
     */
    fun readHead(ins: InputStream, max: Int = HEAD_BYTES): ByteArray? {
        if (max <= 0) return null
        val buf = ByteArray(max)
        var off = 0
        while (off < max) {
            val n = runCatching { ins.read(buf, off, max - off) }.getOrDefault(-1)
            if (n <= 0) break
            off += n
        }
        return if (off > 0) buf.copyOf(off) else null
    }

    /** 仅按文件头字节识别 RAR / PDF / ZIP；认不出返回 null */
    fun kindFromHeader(head: ByteArray?): Comic.Kind? {
        if (head == null) return null
        if (startsWith(head, RAR_PREFIX)) {
            // RAR4 完整签名为 ...07 00，RAR5 为 ...07 01 00：第 7 字节必须是版本标记 0 或 1
            val ver = head.getOrNull(6)?.toInt()?.and(0xFF) ?: return null
            if (ver == 0 || ver == 1) return Comic.Kind.RAR
        }
        if (startsWith(head, PDF_PREFIX)) return Comic.Kind.PDF
        if (startsWith(head, ZIP_PREFIX)) return Comic.Kind.ZIP
        return null
    }

    /**
     * 结合文件头与扩展名判断结果给出最终 kind：
     * 魔数命中 ZIP/RAR/PDF 优先于扩展名；否则回退 [extKind]。
     */
    fun resolve(head: ByteArray?, extKind: Comic.Kind?): Comic.Kind? =
        kindFromHeader(head) ?: extKind

    private fun startsWith(head: ByteArray, prefix: ByteArray): Boolean {
        if (head.size < prefix.size) return false
        for (i in prefix.indices) if (head[i] != prefix[i]) return false
        return true
    }
}
