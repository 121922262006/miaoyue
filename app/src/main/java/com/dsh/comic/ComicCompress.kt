package com.dsh.comic

import java.util.Locale

/**
 * 离线副本**压缩**的纯逻辑层 —— 与 Android 无关，可 JVM 单测（真正干活的在 [ComicCompressor]）。
 *
 * ## 为什么要有这个功能
 * 手机上"已经下好的漫画"往往比想象的占地方：导入书架时是**原样复制**页面
 * （源文件 + 喵阅离线副本各一份），而页面多是 `q75 JPEG`。
 * 重编码成 **WebP q80** 通常能再省三成左右，且 Android 从 4.0 起原生解码 WebP，
 * 喵阅的 ZIP/文件夹扫描也早就把 webp 当页图（[ZipArchive] 的 IMAGE_EXT）。
 *
 * ## 三条安全约定（都在 [decide] 里）
 * 1. **已经是 WebP 的跳过** —— 这既是"别白费工"，也是**可中断续跑**的判据：
 * 压过的页本来就是 WebP，下次再跑自然跳过，不需要额外的进度文件。
 * 2. **太小的跳过**：几十 KB 的页本来就没多少可压，重编码还可能**变大**。
 * 3. **超大的跳过**：解码 + 编码要同时持有两份像素（4B/px），
 * 4 GB 机器上碰到 1200 万像素以上的巨页就该让路，而不是赌它不会 OOM。
 */
object ComicCompress {

    /** WebP 质量。80 在漫画线稿上基本看不出差别（真实素材抽样 PSNR 见 docs）。 */
    const val QUALITY = 80

    /** 小于这个体积就不折腾了（省不下多少，还可能压大）。 */
    const val MIN_BYTES = 24L * 1024

    /** 解码+编码的内存护栏（像素数）。 */
    const val MAX_PIXELS = 12_000_000L

    /**
     * 估算用的压缩率：真实素材上实测 JPEG→WebP q80 大约省三成。
     * 只用于**开始前给用户一个预期**，不参与实际决策（实际能省多少跑完按真实字节算）。
     */
    const val ASSUMED_SAVING = 0.30

    /** 判定结果。 */
    enum class Decision {
        /** 值得压 */
        COMPRESS,

        /** 已经是 WebP（压过了） */
        SKIP_WEBP,

        /** 太小 */
        SKIP_SMALL,

        /** 太大（内存护栏） */
        SKIP_TOO_BIG,

        /** 不是图片（ComicInfo.xml / .download 之类） */
        SKIP_NOT_IMAGE,

        /**
         * GIF：**一律跳过**（可能是动图）。
         *
         * 为什么不做"静态 GIF 转 WebP"：判断动图要遍历整个 GIF 块结构，
         * 而**判错的代价是把动图的其余帧静默删掉**（实测踩过：一本 89 页的多帧 GIF，
         * 每页 4.8 MB，只取首帧后"省 99.5%"，其实是把动画全删了）。
         * 这类页在漫画库里占比很小，不值得为它冒毁数据的风险。
         */
        SKIP_GIF,
    }

    // - ----- ---- 页头识别（只读前 16 字节；离线副本里也可能没有扩展名） ----- -----

    fun isWebp(head: ByteArray): Boolean =
        head.size >= 12 && head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte() &&
            head[8] == 'W'.code.toByte() && head[9] == 'E'.code.toByte() &&
            head[10] == 'B'.code.toByte() && head[11] == 'P'.code.toByte()

    fun isJpeg(head: ByteArray): Boolean =
        head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()

    fun isPng(head: ByteArray): Boolean =
        head.size >= 8 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() &&
            head[2] == 'N'.code.toByte() && head[3] == 'G'.code.toByte()

    fun isGif(head: ByteArray): Boolean =
        head.size >= 6 && head[0] == 'G'.code.toByte() && head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte()

    fun isBmp(head: ByteArray): Boolean =
        head.size >= 2 && head[0] == 'B'.code.toByte() && head[1] == 'M'.code.toByte()

    /** 认得出是图片吗（含已是 WebP 的）。 */
    fun isImage(head: ByteArray): Boolean =
        isWebp(head) || isJpeg(head) || isPng(head) || isGif(head) || isBmp(head)

    /**
     * 这一页该不该压。
     *
     * @param bytes 文件大小
     * @param head 文件头（≥12 字节最好，短的也能判 JPEG/PNG）
     * @param pixels 像素数（w×h）；还没解码时传 0 = 未知（那就只按体积判，内存护栏交给调用方）
     */
    fun decide(bytes: Long, head: ByteArray, pixels: Long = 0L): Decision = when {
        !isImage(head) -> Decision.SKIP_NOT_IMAGE
        isWebp(head) -> Decision.SKIP_WEBP
        isGif(head) -> Decision.SKIP_GIF
        bytes < MIN_BYTES -> Decision.SKIP_SMALL
        pixels > MAX_PIXELS -> Decision.SKIP_TOO_BIG
        else -> Decision.COMPRESS
    }

    // - ----- ---- 报告 - ----- ----

    /** 一次压缩的账。 */
    data class Report(
        var pages: Int = 0,
        var before: Long = 0,
        var after: Long = 0,
        var skipped: Int = 0,
        var failed: Int = 0,
    ) {
        val saved: Long get() = (before - after).coerceAtLeast(0)

        /** 省下的比例（0~1）；没压到东西时返回 0。 */
        fun ratio(): Double = if (before <= 0) 0.0 else saved.toDouble() / before

        /** 给用户看的一句话。 */
        fun text(): String = when {
            // 没压成、也没跳过：确实没东西可压
            pages == 0 && skipped == 0 && failed == 0 -> "没有需要压缩的页"
            // 可压的页全部转码失败：不能报"没有需要压缩的页"，否则失败被藏住
            pages == 0 && skipped == 0 -> "失败 $failed 页（文件可能已损坏或不可读）"
            pages == 0 -> "已全部压过（跳过 $skipped 页）" +
                (if (failed > 0) "，失败 $failed 页" else "")
            else -> "已压 $pages 页，省 ${mb(saved)}（省 ${(ratio() * 100).toInt()}%）" +
                (if (skipped > 0) "，跳过 $skipped 页" else "") +
                (if (failed > 0) "，失败 $failed 页" else "")
        }
    }

    /** 开始前的预估（给确认框用）。 */
    fun estimateText(bytes: Long): String {
        val save = (bytes * ASSUMED_SAVING).toLong()
        return "约省 ${mb(save)}（按三成估；实际按页算，压不动的会跳过）"
    }

    fun mb(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
