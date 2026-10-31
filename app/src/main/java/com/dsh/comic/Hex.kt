package com.dsh.comic

/**
 * 小写十六进制编码（MD5 / SHA-256 摘要转键名、指纹转文本）。
 *
 * ★ 为什么不写 `bytes.joinToString("") { "%02x".format(it) }`：
 *   那等于**每个字节一次 `String.format`** —— 一次要构造 `Formatter`、查 Locale、
 *   解析格式串、再拼一个 String。32 字节的 MD5 就是 **32 次**这种开销，SHA-256 是 64 次。
 *
 *   而在本项目里这些调用并不都是"一次性的"：
 *   - `CoverLoader.fileOf()` 每次加载封面都要算一次键名，而
 *     `CoverLoader.diskStatsFor()` 是 `key × 3 个尺寸档`的循环 ——
 *     500 本的书架在「设置 → 占用」里就是 1500 次 → **48000 次 String.format**；
 *   - `ComicCache.key()` / `OfflineEnhance` 在导入/扫描时按文件逐个调；
 *   - `LlmModelManager` 校验模型时对**整个模型文件**分块算 SHA-256。
 *
 *   查表版本是纯算术（两次数组下标 + 一次移位），比格式化快两个数量级
 *   （量级见 `HexTest.measureAgainstStringFormat` 打印的实测值）。
 */
object Hex {

    private const val DIGITS = "0123456789abcdef"

    /** 编码成小写十六进制字符串（长度 = `bytes.size * 2`）。空数组返回空串。 */
    fun encode(bytes: ByteArray): String {
        val n = bytes.size
        if (n == 0) return ""
        val out = CharArray(n * 2)
        var i = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out[i++] = DIGITS[v ushr 4]
            out[i++] = DIGITS[v and 0x0F]
        }
        return String(out)
    }

    /** 摘要便捷入口：`Hex.md5(text)` 之类。 */
    fun md5(text: String): String =
        encode(java.security.MessageDigest.getInstance("MD5").digest(text.toByteArray()))
}
