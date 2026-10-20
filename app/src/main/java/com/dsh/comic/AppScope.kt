package com.dsh.comic

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * 进程级协程作用域。
 *
 * 用于**必须活过 Activity 生命周期**的任务（目前是整章翻译）。
 * 配 [TranslateKeepAliveService] 的前台保活：用户切走/锁屏时进程不回收，任务继续跑。
 *
 * 注意：这里的协程不会随 Activity 销毁而取消；需要停止请用业务自己的取消入口
 * （整章翻译用 `TranslateRunner.cancel()`），不要指望 scope 被取消。
 */
object AppScope {
    val io: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}
