package com.dsh.comic

/**
 * R117：漫画页加载状态提示与失败重试反馈（纯逻辑，零 Android import）。
 *
 * 现状痛点：
 * - 本地大压缩包 / RAR 固实解压 / 超大图解码要好几秒，期间页面一片纯黑，用户分不清「在加载」还是「卡死」；
 * - 解码失败只给一句通用「这一页加载失败」，不知道是读文件失败还是图片本身坏了，连续点重试多少次也没反馈。
 *
 * 这里收口：慢加载提示延迟阈值、加载文案、异常/空结果分类、随连续失败次数升级的失败文案，
 * 以及按「章前缀 + 页号」记连续失败次数（成功即清、容量有上限）的计数器。
 */
object PageLoadFeedback {

    /** 慢加载提示延迟：快于此阈值直接出图，不闪提示；超过才显示「加载中」。 */
    const val SLOW_HINT_DELAY_MS: Long = 600L

    enum class FailKind {
        /** 取原始字节/打开流抛异常（文件被移动、压缩包读取错误等）。 */
        READ_FAILED,
        /** 页码越界。 */
        OUT_OF_RANGE,
        /** 拿到字节但解码出空位图（图片数据损坏或当前设备不支持的编码）。 */
        DECODE_FAILED,
    }

    fun shouldShowSlowHint(elapsedMs: Long, thresholdMs: Long = SLOW_HINT_DELAY_MS): Boolean =
        elapsedMs >= thresholdMs.coerceAtLeast(0L)

    /** [pageIndex] 为章内 0-based 页号。 */
    fun loadingText(pageIndex: Int): String = "第 ${pageIndex.coerceAtLeast(0) + 1} 页加载中…"

    fun classify(error: Throwable?): FailKind = when (error) {
        null -> FailKind.DECODE_FAILED
        is IndexOutOfBoundsException -> FailKind.OUT_OF_RANGE
        else -> FailKind.READ_FAILED
    }

    fun failureText(kind: FailKind, failCount: Int): String {
        val reason = when (kind) {
            FailKind.READ_FAILED -> "页面读取失败（文件或压缩包异常）"
            FailKind.OUT_OF_RANGE -> "页码超出范围"
            FailKind.DECODE_FAILED -> "图片解码失败（损坏或格式不支持）"
        }
        return if (failCount <= 1) {
            "$reason\n点按重试"
        } else {
            "$reason\n已重试 ${failCount - 1} 次未成功，点按再试或翻页跳过"
        }
    }

    /**
     * 每页连续失败计数（成功显示后 [clear] 清零）。超出 [maxEntries] 淘汰最久未更新的键，
     * 防止跨章连读整本书时失败记录无限增长。
     */
    class FailureCounter(private val maxEntries: Int = 64) {
        private val counts = LinkedHashMap<String, Int>(16, 0.75f, true)

        fun record(key: String): Int {
            val next = (counts[key] ?: 0) + 1
            counts.remove(key)
            counts[key] = next
            if (counts.size > maxEntries.coerceAtLeast(1)) {
                val oldest = counts.keys.firstOrNull()
                if (oldest != null) counts.remove(oldest)
            }
            return next
        }

        fun clear(key: String) {
            counts.remove(key)
        }

        fun countOf(key: String): Int = counts[key] ?: 0
    }
}
