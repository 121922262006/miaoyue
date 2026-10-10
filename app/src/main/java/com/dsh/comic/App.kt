package com.dsh.comic

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration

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
        // 在线书更新：名单非空且开关打开时才排（关了就不会自己冒出来）
        runCatching {
            if (Prefs.onlineUpdateEnabled(this) && OnlineBooks.list(this).isNotEmpty()) {
                OnlineUpdateWorker.reschedule(this)
            }
        }
        // GPU 超分：后台预热一次 EGL 离屏上下文。
        // 不预热的话，用户第一次翻到低清页时才建上下文（着色器要到真正用到那一档时才编译），
        // 那一下会白等几十毫秒；预热是**异步**的，不阻塞启动。
        runCatching { Anime4kGl.warmUp() }
    }

    /**
     * 内存压力：把**内存里**的封面缓存放掉（磁盘缓存不动）。
     *
     * 之前全 App 都没处理 `onTrimMemory` —— 切到后台、或前台内存吃紧时，
     * 那几十 MB 已解码的封面位图就一直占着，进程更容易被系统回收
     * （用户回来时书架又要重新解码一遍，反而是双输）。
     *
     * `TRIM_MEMORY_UI_HIDDEN` 表示界面已不可见、`RUNNING_LOW/CRITICAL` 表示正在吃紧，
     * 这两种情况都值得把缓存让出去。页面缓存由 ReaderActivity 自己处理。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            runCatching { CoverLoader.clear(null) }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }
}
