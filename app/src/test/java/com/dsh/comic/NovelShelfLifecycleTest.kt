package com.dsh.comic

import android.content.Context
import android.os.Looper
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.novel.NovelImporter
import com.dsh.comic.novel.NovelStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayInputStream

/**
 * R10 / v0.13.475：小说书架生命周期回归（Robolectric）。
 *
 * - 冷启动 onCreate + 首次 onResume 不再重复触发两次 IO 加载；
 * - 从阅读页返回（再次 onResume）仍会重新加载进度；
 * - 排序弹窗、批量删除确认弹窗在 Activity 销毁时关闭（防 WindowLeaked，与 R8 阅读页弹窗同口径）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelShelfLifecycleTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
        NovelStore.clearMemory()
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitFor(timeoutMs: Long = 5000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            idle()
            if (cond()) return
            Thread.sleep(15)
        }
        idle()
        assertTrue("等待异步加载超时", cond())
    }

    private fun callPrivate(act: Any, name: String, vararg args: Any?) {
        val m = act.javaClass.declaredMethods.firstOrNull {
            it.name == name && it.parameterTypes.size == args.size
        } ?: throw NoSuchMethodException("$name/${args.size}")
        m.isAccessible = true
        m.invoke(act, *args)
        idle()
    }

    @Test
    fun coldStartLoadsOnceAndReturningFromReaderReloads() {
        val controller = Robolectric.buildActivity(NovelShelfActivity::class.java).setup()
        val act = controller.get()
        assertEquals("onCreate + 首次 onResume 只应发起一次加载", 1, act.reloadCount)
        controller.pause().resume()
        assertEquals("从阅读页返回（再次 onResume）应重新加载", 2, act.reloadCount)
    }

    @Test
    fun sortDialogIsDismissedWhenShelfDestroys() {
        val controller = Robolectric.buildActivity(NovelShelfActivity::class.java).setup()
        val act = controller.get()
        callPrivate(act, "showSortDialog")
        val dlg = ShadowDialog.getLatestDialog()
        assertTrue(dlg != null && dlg.isShowing)
        controller.destroy()
        assertFalse("销毁后排序弹窗不应仍显示", dlg.isShowing)
    }

    @Test
    fun deleteConfirmDialogIsDismissedWhenShelfDestroys() {
        val text = "第1章 标题\n正文内容".repeat(10)
        NovelImporter.import(ctx, "生命周期.txt", "content://life/1") {
            ByteArrayInputStream(text.toByteArray())
        }
        val controller = Robolectric.buildActivity(NovelShelfActivity::class.java).setup()
        val act = controller.get()
        val grid = act.findViewById<RecyclerView>(R.id.novel_grid)
        val adapter = grid.adapter as NovelShelfAdapter
        waitFor { adapter.items.isNotEmpty() }
        adapter.setSelectionMode(true)
        adapter.toggle(adapter.items.first().id)
        callPrivate(act, "confirmDeleteSelected")
        val dlg = ShadowDialog.getLatestDialog()
        assertTrue(dlg != null && dlg.isShowing)
        controller.destroy()
        assertFalse("销毁后删除确认弹窗不应仍显示", dlg.isShowing)
    }
}