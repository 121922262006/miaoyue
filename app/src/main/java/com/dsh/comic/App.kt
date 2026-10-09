package com.dsh.comic

import android.app.Application

/**
 * 进程级初始化。
 *
 * 目前做两件事：
 * 1. 装规则 JS 引擎（Rhino）——[com.dsh.comic.source.SourceRuntime] 的 JS 取图回退要在
 *    **任何**入口之前就绪，包括从通知/分享拉起的 `OpenFileActivity`；
 * 2. 恢复追更排期——WorkManager 的排期虽然会持久化，但用户可能在系统里清过数据、
 *    或改过设置，启动时按当前偏好重排一次最稳妥（幂等，`UPDATE` 策略）。
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        RhinoJs.install()
        runCatching {
            if (Follow.list(this).isNotEmpty()) UpdateWorker.reschedule(this)
        }
    }
}
