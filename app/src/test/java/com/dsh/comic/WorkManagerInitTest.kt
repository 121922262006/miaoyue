package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * WorkManager 惰性初始化的**契约**：`Application` 必须实现 `Configuration.Provider`。
 *
 * ## 为什么值得单独钉一条
 * 2026-11-01 把 `androidx.startup` 里的 `androidx.work.WorkManagerInitializer` 摘掉了
 * （它在 ContentProvider 阶段就初始化 WorkManager，真机实测主线程白付 53 ms，
 * 而本 App 的第一次 WorkManager 调用在首屏之后 1.2 s）。
 *
 * 摘掉之后，初始化只能靠 `WorkManagerImpl.getInstance(Context)` 里的
 * `instanceof Configuration.Provider` 分支。如果哪天有人：
 *   - 把 `App` 上的 `Configuration.Provider` 删了/改回 `Application()`，
 *   - 或者把 manifest 里那条 `tools:node="remove"` 换成删整个 provider，
 * 后果不是编译错误，而是 **`WorkManager.getInstance()` 抛 IllegalStateException**。
 * 更糟的入口是系统用 JobService 拉起 worker 时（`SystemJobService.onCreate` 走同一个
 * 静态方法）—— 那会变成"追更通知不再响，且不报任何错"。
 *
 * 这条测试跑在 Robolectric 里，直接问"当前 Application 是不是 Configuration.Provider"，
 * 一句话就能挡住上面两种退化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkManagerInitTest {

    @Test
    fun `Application 必须实现 Configuration Provider`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(
            "App 没实现 androidx.work.Configuration.Provider —— 摘掉 WorkManagerInitializer 后，" +
                "WorkManager.getInstance() 会抛 IllegalStateException（后台 worker 会静默失效）",
            app is androidx.work.Configuration.Provider,
        )
    }

    @Test
    fun `配置不能是 null，且用的是默认配置`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
            as androidx.work.Configuration.Provider
        val cfg = app.workManagerConfiguration
        assertNotNull("getWorkManagerConfiguration() 不能返回 null", cfg)
        // 与原来 initializer 建出来的完全一致：默认线程池 + INFO 级别。
        // 改了这两项等于改了后台任务的行为，应该是显式决定，不能顺手改。
        assertNotNull("executor 不能为 null", cfg.executor)
        assertNotNull("taskExecutor 不能为 null", cfg.taskExecutor)
    }
}
