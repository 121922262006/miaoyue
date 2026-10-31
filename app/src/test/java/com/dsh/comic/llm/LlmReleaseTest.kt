package com.dsh.comic.llm

import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * [LlamaCppTranslator.releaseIfIdle]：`App.onTrimMemory` 调它，必须**绝对不抛**。
 *
 * ## 为什么这条必须存在
 * `onTrimMemory` 是系统在**任意线程、任意时刻**回调的（低内存时甚至可能连着来几次）。
 * 里面抛一个异常就是整个进程崩 —— 而且是在用户最不想看到崩溃的时候（正在切后台 /
 * 系统吃紧）。原来的 `onTrimMemory` 里每一行都包了 `runCatching`，就是因为这个。
 *
 * 这里钉住的是"没加载模型时是空操作"这条底线：绝大多数用户从没启用过本地翻译，
 * 他们每次切后台都会走到这里，走的必须是"立刻返回 false"这条最便宜的路径，
 * 不能去碰 native（没 `System.loadLibrary` 时调 `free()` 会抛 `UnsatisfiedLinkError`）。
 */
class LlmReleaseTest {

    @Test
    fun `没加载模型时 releaseIfIdle 返回 false`() {
        // JVM 单测里 native 库从来没被 load 过，ready 恒为 false
        assertFalse("没加载就不该声称释放了什么", LlamaCppTranslator.releaseIfIdle())
    }

    @Test
    fun `没加载时 isReady 为 false`() {
        assertFalse(LlamaCppTranslator.isReady())
    }

    @Test
    fun `连续调用是安全的（onTrimMemory 可能连来好几次）`() {
        repeat(3) {
            assertFalse(LlamaCppTranslator.releaseIfIdle())
        }
    }

    @Test
    fun `LlmRuntime 的转发不依赖 context（onTrimMemory 里可能还没 attach）`() {
        // 不 attach 直接调：不能抛 NPE
        assertFalse(LlmRuntime.releaseIfIdle())
    }
}
