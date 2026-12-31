package com.dsh.comic

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import kotlinx.coroutines.launch

/**
 * 进程级初始化。
 *
 * 目前做两件事：
 * 1. 装规则 JS 引擎（Rhino）——[com.dsh.comic.source.SourceRuntime] 的 JS 取图回退要在
 * **任何**入口之前就绪，包括从通知/分享拉起的 `OpenFileActivity`；
 * 2. 恢复追更排期——WorkManager 的排期虽然会持久化，但用户可能在系统里清过数据、
 * 或改过设置，启动时按当前偏好重排一次最稳妥（幂等，`UPDATE` 策略）。
 */
class App : Application(), androidx.work.Configuration.Provider {
    override fun onCreate() {
        super.onCreate()
        // 暗黑模式必须在**任何 Activity 创建之前**应用。
        //
        // 原来这段逻辑写在 `LibraryActivity.onCreate` 的 `super.onCreate` **之后**：
        // 那时 Activity 已经按旧的 uiMode 把 `activity_library.xml` 建出来了
        // （根布局 `android:background="@color/bg_page"` 被解析成**日间**色 #FAF7F3），
        // 而随后再 `setDefaultNightMode` 只影响**之后新建**的 View ——
        // 于是出现「背景日间、文字夜间」的半夜间状态。
        //
        // 真机实测（设置页）：行标题 #F0EAE5（night text_title）画在 #FAF7F3
        // （day bg_page）上，几乎完全看不见；同页的分组标题/右侧值/图标正常，
        // 书架页也正常 —— 只有设置页翻车。
        // 复现与验证：把「暗黑模式」切一次（Activity 重建）立刻恢复正常。
        //
        // 放在 Application 里之后，进程一启动就定好 uiMode，所有 Activity 一开始
        // 就是对的配置。运行中切换仍由 Pages.kt 里的显式 recreate 负责。
        runCatching {
            androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                when (Prefs.darkMode(this)) {
                    1 -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                    0 -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                    else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
        // **第一件事**就是把 prefs 的 XML 解析踢起来。
        // 它不阻塞（解析在自己的后台线程），但第一个 `get*` 会等它 ——
        // 而本 App 的第一个 `get*` 就在下面几行的超分档位读取里。
        // 放在最前面，解析就能与崩溃落盘/JS 引擎安装/排期重做**重叠**掉。
        // 详见 Prefs.warm 的 KDoc。
        runCatching { Prefs.warm(this) }
        // R70 / C-13：按用户偏好恢复「图片加载」调优（重试次数 / 请求超时秒数）。
        // 默认值即旧口径，不改任何行为；用户调过才与旧版不同。必须在任何抓图之前。
        runCatching { SourceEngine.applyImageTuning(this) }
        // R72 / E-02：上次备份恢复若在半路被杀（prepared / applying 留盘），启动时按快照回滚（幂等、轻量）
        runCatching { Backup.recoverInterruptedRestore(this) }
        // WorkManager 改成"后台线程提前建"（manifest 里已摘掉
        // `androidx.work.WorkManagerInitializer`，配置见下面的 Configuration.Provider）。
        //
        // 为什么不干脆"等第一次用的时候再建"（纯惰性）：**实测过，不行**。
        // 本 App 的第一次 WorkManager 调用在 `StartupTasks`（首屏之后 1.2 s），
        // 而这台机器冷启动要 ~3 s 才 Displayed —— 于是初始化（开 SQLite +
        // 枚举 JobScheduler）正好落进**首帧窗口**里，把一帧拖成 800 ms：
        // WM-Schedulers: Created SystemJobScheduler ... (+2.4 s)
        // Davey! LibraryActivity duration=893ms
        // Skipped 38 frames!
        // Displayed ... +2s975ms
        // 而原来由 ContentProvider 初始化时，这 53 ms 是**藏在启动屏下面**的
        // （setContentView 之前），用户看不见。
        // 所以这里主动在 IO 线程踢一脚：初始化与 dex 加载重叠，且完全不占主线程。
        //
        // 净收益 = 那 53 ms 从主线程上消失；代价 = 一行。
        AppScope.io.launch {
            runCatching { androidx.work.WorkManager.getInstance(this@App) }
        }
        // 崩溃落盘。必须**最早**装 —— 后面这些初始化本身也可能崩，
        // 装晚了就抓不到。它只追加一个文件，代价可忽略。
        runCatching { CrashLog.install(this) }
        RhinoJs.install()
        // Mihon 扩展宿主：NetworkHelper / JS 引擎需要 Application context。
        runCatching { com.dsh.comic.mihon.MihonHost.init(this) }
        // 追更重排 / 自动备份重排 / 离线预增强排期 / 在线更新重排
        // / **本地 LLM 预热**全部搬到后台延迟执行（见 StartupTasks 的 KDoc）。
        // 原来前四件同步跑在 onCreate 里，其中「离线预增强」要列全库 + 每本一次
        // WorkManager 数据库写 —— 书越多，点图标到看见书架越久，而它们的产物
        // 全在后台（WorkManager 排期 / 下一次充电窗口），首屏一个都用不到。
        runCatching { StartupTasks.schedule(this) }
        // GPU 超分：**只在用户真的选了 GPU 档时**才后台预热一次 EGL 离屏上下文。
        //
        // 早期是无条件预热。对"只当阅读器用"的低端机（例如 4GB/Android 9 那类）
        // 这是白付的成本：建上下文 + 探测要几十毫秒，而它们多半连
        // 「可渲染的 RGBA16F」都不支持，永远用不到这条路径。
        // （本书级覆盖 `bk_<key>_superres` 可能比全局档位更高，那种情况第一次翻到低清页时
        // 再付这次初始化代价，可接受 —— 预热本来就只是省那一下。）
        // 注意 warmUp 内部是 handler.post，本身不阻塞主线程，所以留在 onCreate 里没问题。
        runCatching {
            if (SuperRes.isGpuLevel(Prefs.superResLevel(this))) Anime4kGl.warmUp()
        }
        // 本地 LLM（llama.cpp）：**只挂 context + 注册后端，不加载模型**。
        //
        // 注册是零成本的（只是往 registry 放一个对象）。
        //
        // **启动预热彻底去掉**（上一版只是把它从 onCreate 挪到
        // StartupTasks 的首屏之后，这一版连那一步也不做了）。
        // 原因：预热一次要常驻 ~1GB 原生内存 —— 真机 `dumpsys meminfo` 实测
        // `Native Heap 951 MB` / `TOTAL PSS 1.39 GB`，而这个 App 本体（书架 + 阅读器）
        // 只要几十 MB。为了一个"偶尔翻一页才用一次"的功能常驻 1GB，在 4~6GB 的机器上
        // 基本等于把自己排在 LMK 的第一顺位。
        // 而按需加载本来就是既有设计：`MangaOcr` 在每次翻译前都会
        // `takeIf { !it.isReady }?.prepare`（幂等，`loadMutex` 保护），
        // 注释里也早写了"App 启动预热失败/被杀后，第一次翻译就地补加载"。
        // 代价：**本次进程里第一次翻译多等约 1.5 秒**（IO 线程上，不卡 UI）。
        // 设置页的状态本来就分「未下载 / 已下载，待加载 / 已就绪」三档，
        // 没预热时显示"已下载，待加载"，用户不会误以为坏了。
        // 另外 `onTrimMemory` 会把已加载的模型还回去，见下面的 KDoc。
        runCatching {
            com.dsh.comic.llm.LlmRuntime.attach(this)
            com.dsh.comic.llm.LlmBackends.register(com.dsh.comic.llm.LlamaCppTranslator)
        }
    }

    /**
     * WorkManager 的配置（惰性初始化用）。
     *
     * 配合 manifest 里摘掉 `androidx.work.WorkManagerInitializer`
     * 的那条 meta-data。摘掉之后 WorkManager 不再在 ContentProvider 阶段抢着初始化
     * （真机实测主线程省 53 ms），改为第一次 `WorkManager.getInstance` 时才建 ——
     * 而本 App 的第一次调用发生在 `StartupTasks`（首屏之后 1.2 s、IO 线程）。
     *
     * 没有这个 override 的话 `getInstance` 会直接抛 `IllegalStateException`，
     * 包括系统用 JobService 拉起 worker 的那条路径。
     *
     * 用默认配置（与原来 initializer 建出来的完全一致）：默认线程池 + `Log.INFO`。
     */
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()


    /**
     * 内存压力：把**内存里**的东西放掉（磁盘缓存一律不动）。
     *
     * 之前全 App 都没处理 `onTrimMemory` —— 切到后台、或前台内存吃紧时，
     * 那几十 MB 已解码的封面位图就一直占着，进程更容易被系统回收
     * （用户回来时书架又要重新解码一遍，反而是双输）。
     *
     * `TRIM_MEMORY_UI_HIDDEN` 表示界面已不可见、`RUNNING_LOW/CRITICAL` 表示正在吃紧，
     * 这两种情况都值得把内存让出去。页面缓存由 ReaderActivity 自己处理。
     *
     * 本地翻译模型也归到这里。它是整个进程最大的一块内存
     * （真机 `Native Heap 951 MB`），而"界面不可见 / 系统吃紧"时它毫无用处。
     * 让出去之后，下一次翻译由 `MangaOcr` 就地 `prepare` 补回来（约 1.5 s，
     * 在 IO 线程上，不卡 UI）。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            // 低内存时只清图片缓存；仅整个 UI 退到后台（UI_HIDDEN）才锁私密书架。
            if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) PrivateShelfLock.lock()
            runCatching { CoverLoader.clear(null) }
            // 在线封面缩略图也是十几 MB 的位图（16 MB 上限），同样要让出去。
            runCatching { OnlineCover.clear() }
            // R12：小说封面内存 LRU（16 MB 上限）之前漏了，同样要在 UI_HIDDEN/低内存时释放。
            runCatching { com.dsh.comic.novel.NovelCoverLoader.clearMemory() }
            // 本地翻译模型（~1GB）。`releaseIfIdle` 在"正在推理"或
            // "正在加载"时直接返回 false —— 绝不会把 native 句柄从推理中途抽掉。
            runCatching {
                if (com.dsh.comic.llm.LlmRuntime.releaseIfIdle()) {
                    android.util.Log.i("MiaoYue", "llm released (trim=$level)")
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }
}
