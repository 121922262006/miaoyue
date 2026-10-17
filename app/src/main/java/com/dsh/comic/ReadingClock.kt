package com.dsh.comic

/**
 * 阅读时长计时（纯逻辑，可单测）。
 *
 * 起因（用户调研 + Mihon 0.19.4 changelog）：『Fix reader not saving read duration when
 * changing chapter』——原来只有「每 10 秒 tick 一次、够 10 秒才记一笔」，于是
 * **退出/切章/锁屏时那段不足 10 秒的时间直接丢了**，读 9 秒的书在统计里是 0。
 *
 * 改成"按真实经过时间结算"：每次结算把**不足 1 秒的零头留下**（`pending`），
 * 下段接着累加——切几十次章也不会白丢半分钟。
 */
object ReadingClock {

    /** 一次结算的结果：要落盘的整秒数 + 留到下次的毫秒零头。 */
    data class Result(val seconds: Int, val pendingMs: Long)

    /**
     * @param pendingMs 上一段攒下的零头（< 1000）
     * @param sinceMs   本段阅读开始时刻（`uptimeMillis`）；<= 0 表示当前没在计时（已暂停）
     * @param nowMs     现在时刻（`uptimeMillis`）
     */
    fun flush(pendingMs: Long, sinceMs: Long, nowMs: Long): Result {
        if (sinceMs <= 0L) return Result(0, pendingMs)          // 没在计时：一秒都不记
        val elapsed = nowMs - sinceMs
        // 时钟异常（倒流/重置）：本段按 0 算，别记负时长
        val safeElapsed = if (elapsed > 0L) elapsed else 0L
        val total = pendingMs + safeElapsed
        return Result((total / 1000L).toInt(), total % 1000L)
    }
}
