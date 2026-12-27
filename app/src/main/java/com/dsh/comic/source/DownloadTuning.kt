package com.dsh.comic.source

/**
 * 下载并发 / 限速的纯逻辑（A-04）。
 *
 * - 并发度钳位 1–10（默认 3，只管跨源并行，同源仍串行）；
 * - 限速以 KiB/s 存储（0 = 不限），界面按 MiB/s 输入输出：
 *   输入用十进制 HALF_UP 换到 KiB/s，输出最多三位小数并去掉尾零。
 */
object DownloadTuning {

    const val MIN_CONCURRENCY = 1
    const val MAX_CONCURRENCY = 10
    const val DEFAULT_CONCURRENCY = 3

    /** 限速上限 100 MiB/s（102400 KiB/s）——再高的值对手机网络没有意义。 */
    const val MAX_LIMIT_KIB = 102400

    fun clampConcurrency(v: Int): Int = v.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)

    fun clampLimitKib(v: Int): Int = v.coerceIn(0, MAX_LIMIT_KIB)

    /**
     * 把用户输入的 MiB/s 文本换成 KiB/s：
     * - 空串 / "0" → 0（不限）；
     * - 非法（非数字 / 负数 / 超过 100 MiB/s）→ null（调用方保留旧值）；
     * - 其余按 `×1024` 十进制 HALF_UP 取整；不足 1 KiB/s 按 0 处理。
     */
    fun parseLimitKib(text: String): Int? {
        val s = text.trim()
        if (s.isEmpty()) return 0
        val dec = s.toBigDecimalOrNull() ?: return null
        if (dec.signum() < 0) return null
        if (dec.compareTo(java.math.BigDecimal(100)) > 0) return null
        val kib = dec.multiply(java.math.BigDecimal(1024))
            .setScale(0, java.math.RoundingMode.HALF_UP).toInt()
        return if (kib < 1) 0 else clampLimitKib(kib)
    }

    /** KiB/s → 界面显示用 MiB/s 数字（最多三位小数，去尾零）；0 记作 "0"。 */
    fun formatMibPerSec(kib: Int): String {
        if (kib <= 0) return "0"
        val mib = java.math.BigDecimal(kib)
            .divide(java.math.BigDecimal(1024), 3, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toPlainString()
        return mib
    }
}