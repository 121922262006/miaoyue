package com.dsh.comic.llm

import java.io.File

/**
 * GGUF 文件头校验 —— 「这个文件到底是不是模型」。
 *
 * ## 为什么需要它
 * [LlmModelManager] 原来只有两道防线：`sha256`（当时内置模型的哈希**全是空的**，
 * 等于没有；2026-12-20 起可下载的三个已填官方 LFS oid，下载完会真校验）和「大小与预期差 ±10% 以内」。而 1.1~2.1 GB 的下载只靠大小判断，
 * 挡得住「下到一半」「下到 4 KB 的错误页」，挡不住**大小对得上但内容不是 GGUF**：
 *
 * - 镜像站/公司网关返回一个等长的错误页或占位文件；
 * - 用户从 SAF 导入时选错文件（`.zip`、`.7z`、改名过的别的模型）；
 * - 断点续传时服务器换了内容，`.part` 拼出一个长度正确、中段错乱的文件。
 *
 * 前两种 GGUF 头校验能 100% 拦住；第三种拦不住（要 sha256 才行，见下）。
 *
 * ## 为什么不是 sha256
 * 算 1.1 GB 的 sha256 在手机上要几秒且要读全文件；而**头部 4 字节**就能判掉
 * 绝大多数「根本不是模型」的情况。GgufCheck 在 `isDownloaded`（设置页对每个模型
 * 都要问一遍）和导入时都要跑，不能按 GB 读盘 —— 所以它只做**便宜且不会误伤**的那一半。
 * 完整的 sha256 校验放在下载落盘那一刻（`LlmModelManager.downloadFrom`）：
 * 清单里填了官方 LFS oid 的模型（可下载的三个）会真算一遍。
 *
 * ## 判据只有两条，故意不做「完整性校验」
 * 1. 前 4 字节是 ASCII `GGUF`；
 * 2. 版本号是 1 / 2 / 3（little-endian u32）。
 *
 * 不去校验 tensor 数、KV 数、对齐、元数据 —— 那些规则版本间有差异，
 * 猜错一次就会把一个**能用的模型**判成坏的，用户看到「文件损坏」却没有任何补救手段
 * （重下 1 GB）。宁可放过，不可误杀：真正的完整性只有 sha256 能做，
 * 而它缺的是可信哈希值，不是代码。
 */
object GgufCheck {

    /** GGUF 魔数。 */
    private val MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())

    /** magic(4) + version(4)。只读这么多就够判了。 */
    const val HEADER_BYTES = 8

    /** 支持的最高版本。v1 已废弃但仍有存量文件，一并放过。 */
    private const val MAX_VERSION = 3

    /** 校验结论。 */
    sealed interface Verdict {
        /** 看起来是 GGUF。 */
        data class Ok(val version: Int) : Verdict

        /** 文件短于 8 字节 —— 空文件或被截断到只剩文件头。 */
        data object TooShort : Verdict

        /** 前 4 字节不是 `GGUF`：这不是模型文件。 */
        data object NotGguf : Verdict

        /** 魔数对但版本不认识（v0 / v4+ / 字节序错）。 */
        data class UnknownVersion(val version: Long) : Verdict

        /** 给用户看的短句（写进设置页提示，别在这里塞长文案）。 */
        fun reason(): String = when (this) {
            is Ok -> "GGUF v$version"
            TooShort -> "文件太短，不是完整模型"
            NotGguf -> "不是 GGUF 模型文件（可能下到了网页或被网关拦截）"
            is UnknownVersion -> "GGUF 版本 v$version 不认识（本机支持 v1~v$MAX_VERSION）"
        }

        val isOk: Boolean get() = this is Ok
    }

    /** 从文件头判断。文件不存在/读失败一律按 [Verdict.TooShort] 处理（调用方本来也要判存在）。 */
    fun check(file: File): Verdict = runCatching {
        if (!file.isFile || file.length() < HEADER_BYTES) return Verdict.TooShort
        file.inputStream().use { ins ->
            val buf = ByteArray(HEADER_BYTES)
            var off = 0
            while (off < HEADER_BYTES) {
                val n = ins.read(buf, off, HEADER_BYTES - off)
                if (n <= 0) return Verdict.TooShort
                off += n
            }
            verdict(buf)
        }
    }.getOrDefault(Verdict.TooShort)

    /**
     * 从字节判断（纯函数，便于单测）。
     *
     * @param bytes 至少 [HEADER_BYTES] 字节；不足按 [Verdict.TooShort]
     */
    fun verdict(bytes: ByteArray): Verdict {
        if (bytes.size < HEADER_BYTES) return Verdict.TooShort
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return Verdict.NotGguf
        // GGUF 规范里所有整数都是 little-endian
        val version = (bytes[4].toLong() and 0xFF) or
            ((bytes[5].toLong() and 0xFF) shl 8) or
            ((bytes[6].toLong() and 0xFF) shl 16) or
            ((bytes[7].toLong() and 0xFF) shl 24)
        return if (version in 1..MAX_VERSION.toLong()) Verdict.Ok(version.toInt())
        else Verdict.UnknownVersion(version)
    }
}
