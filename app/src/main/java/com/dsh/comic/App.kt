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
        // ★ 2026-10-31：**第一件事**就是把 prefs 的 XML 解析踢起来。
        //   它不阻塞（解析在自己的后台线程），但第一个 `get*` 会等它 ——
        //   而本 App 的第一个 `get*` 就在下面几行的超分档位读取里。
        //   放在最前面，解析就能与崩溃落盘/JS 引擎安装/排期重做**重叠**掉。
        //   详见 Prefs.warm 的 KDoc。
        runCatching { Prefs.warm(this) }
        // ★ 2026-10-30：崩溃落盘。必须**最早**装 —— 后面这些初始化本身也可能崩，
        //   装晚了就抓不到。它只追加一个文件，代价可忽略。
        runCatching { CrashLog.install(this) }
        RhinoJs.install()
        // ★ 2026-10-31：追更重排 / 自动备份重排 / 离线预增强排期 / 在线更新重排
        //   / **本地 LLM 预热**全部搬到后台延迟执行（见 StartupTasks 的 KDoc）。
        //   原来前四件同步跑在 onCreate 里，其中「离线预增强」要列全库 + 每本一次
        //   WorkManager 数据库写 —— 书越多，点图标到看见书架越久，而它们的产物
        //   全在后台（WorkManager 排期 / 下一次充电窗口），首屏一个都用不到。
        runCatching { StartupTasks.schedule(this) }
        // GPU 超分：**只在用户真的选了 GPU 档时**才后台预热一次 EGL 离屏上下文。
        //
        // 早期是无条件预热。对"只当阅读器用"的低端机（例如 4GB/Android 9 那类）
        // 这是白付的成本：建上下文 + 探测要几十毫秒，而它们多半连
        // 「可渲染的 RGBA16F」都不支持，永远用不到这条路径。
        // （本书级覆盖 `bk_<key>_superres` 可能比全局档位更高，那种情况第一次翻到低清页时
        //   再付这次初始化代价，可接受 —— 预热本来就只是省那一下。）
        // 注意 warmUp 内部是 handler.post，本身不阻塞主线程，所以留在 onCreate 里没问题。
        runCatching {
            if (SuperRes.isGpuLevel(Prefs.superResLevel(this))) Anime4kGl.warmUp()
        }
        // 本地 LLM（llama.cpp）：注册后端 + 已下载模型的后台预热。
        // 注册是零成本的（只是往 registry 放一个对象）；预热只在用户已选中
        // 且模型文件完整时才真的加载，否则立即返回 —— 没用本地翻译的用户
        // 不为此付出任何内存/时间。加载失败也静默：翻译时 active() 为 null
        // 走在线降级，行为与没装 native 时完全一致。
        //
        // ★ 2026-10-31：**预热本身挪到了 [StartupTasks]**，这里只挂 context + 注册后端。
        //   原因（真机 logcat 实测，不是推测）：用户装了 sakura-1.5b-q4 时，
        //   `warmUp()` 原来在这里就 `GlobalScope.launch(Dispatchers.IO)` 直接开跑，
        //   而它做的是「读 ~1GB 权重 + 4 个线程解量化」——
        //     11-01 00:23:05.9  main 进入首帧布局
        //     11-01 00:23:06.389 llama_jni: model loaded: sakura-1.5b-q4.gguf ctx=2048 threads=4
        //     11-01 00:23:06.395 main  WaitForGcToComplete blocked NativeAlloc for 14.292ms
        //     11-01 00:23:06.615 Davey! LibraryActivity duration=1099ms
        //   也就是**首帧那 1.1 秒里，后台正用 4 个核啃 1GB 权重**，还顺手把主线程
        //   拖进了一次 NativeAlloc 阻塞 GC。首屏一个字的翻译都不需要，这笔开销纯属
        //   挡在用户和书架之间。挪到首屏之后再做，代价只是"启动 1 秒内就点开翻译"
        //   那一次会等模型加载 —— 与没预热时完全一样。
        runCatching {
            com.dsh.comic.llm.LlmRuntime.attach(this)
            com.dsh.comic.llm.LlmBackends.register(com.dsh.comic.llm.LlamaCppTranslator)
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
            // ★ 2026-10-31：在线封面缩略图也是十几 MB 的位图（16 MB 上限），同样要让出去。
            runCatching { OnlineCover.clear() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }
}
