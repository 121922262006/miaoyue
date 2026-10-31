package com.dsh.comic

import android.os.Looper
import com.dsh.comic.llm.LlmRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * 设置页「本地翻译模型」那一行必须**自己变**。
 *
 * ## 这条守的是什么
 * 那行的文案来自 `LlamaCppTranslator.isReady()`，而 `isReady` 会在**用户什么都没做**的
 * 情况下变：
 * - 切后台 → `App.onTrimMemory(UI_HIDDEN)` → `releaseIfIdle()` 把 ~1 GB 还给系统；
 * - 回到前台第一次翻译 → `MangaOcr` 就地 `prepare()` 又把它加载回来。
 *
 * `buildSettings` 只在切页签时跑，所以真机上出现过：内存里早没模型了，设置页还写着
 * 「已就绪」。用户据此判断"模型还在"（其实下次翻译要重新等 1.5 秒），或者反过来
 * 以为模型坏了。现在靠 `LlmRuntime` 的状态通知就地改这一行。
 *
 * ## 为什么用 Robolectric 而不是上真机点
 * 真机上要复现得先有那个 1 GB 的 GGUF、再真的把它加载进内存 —— 而这里要验的是
 * **通知 → 改一行字**这条纯 UI 链路，与 native 加载无关。把「手点」换成测试，
 * 以后每次提交都会跑（见 `docs/交接-20261030-全量优化与下一步.md` §三）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class LlmRowRefreshTest {

    /** 把主线程消息跑干净（`runOnUiThread` / `post` 都要落地） */
    private fun drain() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            ShadowLooper.idleMainLooper()
        }
    }

    /** 起 Activity 并切到设置页（返回 controller 以便模拟生命周期） */
    private fun openSettings(): Pair<org.robolectric.android.controller.ActivityController<LibraryActivity>, LibraryActivity> {
        val c = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = c.get()
        drain()
        a.switchTab(LibraryActivity.TAB_SETTINGS)
        drain()
        return c to a
    }

    @Test
    fun `模型状态一变，那一行就地更新（不重建整页、不切页签）`() {
        val (c, a) = openSettings()
        val tv = a.llmRowValue
        assertNotNull("设置页必须把「本地翻译模型」行的 TextView 交给 Activity，否则无从就地更新", tv)

        Prefs.setLlmModelId(a, "")
        LlmRuntime.notifyStateChanged()
        drain()
        val before = tv!!.text.toString()
        assertEquals("未选模型时应该显示未启用", "未启用（走在线翻译）", before)

        // 模拟"用户启用了某个模型"（真实触发点是 prepare() 成功后发通知）
        Prefs.setLlmModelId(a, "qwen2.5-1.5b-q4")
        LlmRuntime.notifyStateChanged()
        drain()

        assertNotEquals("状态变了文案却没变 —— 通知没接上", before, tv.text.toString())
        assertEquals("文案必须和 llmModelSummary 一致（唯一事实来源）", Pages.llmModelSummary(a), tv.text.toString())
        // 同一个实例 = 没有整页重建（重建会换掉 TextView，也会丢滚动位置）
        assertSameInstance(tv, a.llmRowValue)

        c.pause().stop().destroy()
    }

    @Test
    fun `退订后不再改界面，回到前台会补一次刷新`() {
        val (c, a) = openSettings()
        val tv = a.llmRowValue!!
        Prefs.setLlmModelId(a, "")
        LlmRuntime.notifyStateChanged()
        drain()
        val before = tv.text.toString()

        // 切后台：onStop 里退订。此时"模型被释放"就发生在这段期间（UI_HIDDEN 在 onStop 之后到）。
        c.pause().stop()
        drain()
        Prefs.setLlmModelId(a, "sakura-1.5b-q4")
        LlmRuntime.notifyStateChanged()
        drain()
        assertEquals("退订之后不该再改这个界面（否则就是 Activity 泄漏 + 改已废弃的 View）", before, tv.text.toString())

        // 回到前台：onStart 无条件补一次，把后台期间错过的变更补上
        c.start().resume()
        drain()
        assertEquals(
            "回到前台必须补上后台期间发生的变化（这正是 UI_HIDDEN 释放模型的路径）",
            Pages.llmModelSummary(a),
            tv.text.toString(),
        )

        c.pause().stop().destroy()
    }

    @Test
    fun `设置页重建后引用换成新那一行（不会改到已废弃的 TextView）`() {
        val (c, a) = openSettings()
        val first = a.llmRowValue
        assertNotNull(first)

        a.switchTab(LibraryActivity.TAB_SHELF)
        drain()
        a.switchTab(LibraryActivity.TAB_SETTINGS)
        drain()

        val second = a.llmRowValue
        assertNotNull("重建之后必须重新记下新的那一行", second)
        assertNotSame("设置页每次切页都会重建，旧引用必须被换掉", first, second)

        c.pause().stop().destroy()
    }

    private fun assertSameInstance(expected: Any?, actual: Any?) {
        org.junit.Assert.assertSame("必须是同一个 TextView（换实例说明整页被重建了）", expected, actual)
    }
}
