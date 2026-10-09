package com.dsh.comic

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * 后台任务的作用域（下载队列等）。
 *
 * 为什么要单独拿出来：**后台任务的作用域绝不能是某个 Activity 的 `lifecycleScope`**。
 * 用户按下返回键退出书架、或者屏幕旋转导致 Activity 销毁时，`lifecycleScope` 会被取消 ——
 * 正在下载的章节会**一起被取消**，用户看到的是"我的下载怎么全变成已取消了"。
 *
 * 这里是一个进程级的 `SupervisorJob` 作用域：
 * - 与界面无关，进程活着它就活着；
 * - `SupervisorJob` 让单个任务失败**不影响**其它任务（普通 Job 会连锁取消）；
 * - 独立成 object 是为了让这条性质**可被单测断言**（见 `QueueScopeTest`）。
 */
internal object QueueScope {
    val app: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
}
