package com.dsh.comic

import android.util.Log

/** 统一的日志开关：排查真机问题时用 adb logcat -s MiaoYue 看 */
object H {
    private const val TAG = "MiaoYue"
    const val ON = true

    fun log(msg: String) {
        if (ON) runCatching { Log.i(TAG, msg) }
    }
}
