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
        // ★ 2026-10-30：崩溃落盘。必须**最早**装 —— 后面这些初始化本身也可能崩，
        //   装晚了就抓不到。它只追加一个文件，代价可忽略。
        runCatching { CrashLog.install(this) }
        RhinoJs.install()
        runCatching {
            if (Follow.list(this).isNotEmpty()) UpdateWorker.reschedule(this)
        }
        // 自动备份（P0-8）：排期虽然会被 WorkManager 持久化，但用户可能在系统里
        // 清过 App 数据、或刚在设置里开过开关 —— 启动时按当前偏好重排一次最稳妥（幂等）。
        runCatching { AutoBackupWorker.reschedule(this) }
        // C1 离线预增强：同上，启动时按开关补排一次（内部会自查开关，关了就是空操作）。
        // 加这一句是因为"排期丢失"在这类 oneTime work 上更常见：跑完一轮就没了，
        // 单靠开关那一下点击排期，重启后新导入的书永远不会被预增强。
        runCatching { OfflineEnhanceWorker.enqueueForLibrary(this) }
        // 在线书更新：名单非空且开关打开时才排（关了就不会自己冒出来）
        runCatching {
            if (Prefs.onlineUpdateEnabled(this) && OnlineBooks.list(this).isNotEmpty()) {
                OnlineUpdateWorker.reschedule(this)
            }
        }
        // GPU 超分：**只在用户真的选了 GPU 档时**才后台预热一次 EGL 离屏上下文。
        //
        // 早期是无条件预热。对"只当阅读器用"的低端机（例如 4GB/Android 9 那类）
        // 这是白付的成本：建上下文 + 探测要几十毫秒，而它们多半连
        // 「可渲染的 RGBA16F」都不支持，永远用不到这条路径。
        // （本书级覆盖 `bk_<key>_superres` 可能比全局档位更高，那种情况第一次翻到低清页时
        //   再付这次初始化代价，可接受 —— 预热本来就只是省那一下。）
        runCatching {
            if (SuperRes.isGpuLevel(Prefs.superResLevel(this))) Anime4kGl.warmUp()
        }
        // 本地 LLM（llama.cpp）：注册后端 + 已下载模型的后台预热。
        // 注册是零成本的（只是往 registry 放一个对象）；预热只在用户已选中
        // 且模型文件完整时才真的加载，否则立即返回 —— 没用本地翻译的用户
        // 不为此付出任何内存/时间。加载失败也静默：翻译时 active() 为 null
        // 走在线降级，行为与没装 native 时完全一致。
        runCatching {
            com.dsh.comic.llm.LlmRuntime.attach(this)
            com.dsh.comic.llm.LlmBackends.register(com.dsh.comic.llm.LlamaCppTranslator)
            com.dsh.comic.llm.LlmRuntime.warmUp()
        }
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
            // 低内存时只清图片缓存；仅整个 UI 退到后台（UI_HIDDEN）才锁私密书架。
            if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) PrivateShelfLock.lock()
            runCatching { CoverLoader.clear(null) }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }
}
