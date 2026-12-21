package com.dsh.comic

import android.util.Log

/** 统一的日志开关：排查真机问题时用 adb logcat -s MiaoYue 看 */
object H {
    private const val TAG = "MiaoYue"

    /** 跟随构建类型：debug 构建放行，release 构建拦截，避免 release 设备留下调试日志与无谓 IO。 */
    val ON: Boolean = BuildConfig.DEBUG

    /**
     * 纯判定：debug 放行且消息非空白才记日志（纯空白串不打日志）。
     * 抽出不触碰 Android Log 的纯函数，便于纯 JVM 单测钉住开关口径。
     */
    internal fun shouldLog(debug: Boolean, msg: String): Boolean = debug && msg.isNotBlank()

    fun log(msg: String) {
        if (shouldLog(ON, msg)) runCatching { Log.i(TAG, msg) }
    }
}
