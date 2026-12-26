package com.dsh.comic

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R15 / v0.13.480：书架筛选/多选条、收到文件页、网络来源页布局硬编码文案迁入字符串资源契约。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryLayoutStringsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    private fun inflate(layout: Int): View =
        LayoutInflater.from(ContextThemeWrapper(ctx, R.style.Theme_Comic)).inflate(layout, null, false)

    /** 收集布局里所有可见文案、读屏描述与输入框提示。 */
    private fun collectCopy(root: View): Set<String> {
        val out = HashSet<String>()
        fun walk(v: View) {
            if (v is TextView) out.add(v.text?.toString().orEmpty())
            if (v is EditText) out.add(v.hint?.toString().orEmpty())
            out.add(v.contentDescription?.toString().orEmpty())
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    @Test
    fun libraryFilterAndBatchBarCopyComesFromResources() {
        val root = inflate(R.layout.activity_library)
        val copy = collectCopy(root)
        val ids = listOf(
            R.string.library_filter_all, R.string.library_filter_recent,
            R.string.library_filter_unread, R.string.library_filter_private,
            R.string.library_search, R.string.library_sort, R.string.library_sources,
            R.string.library_search_save_hint, R.string.library_search_hint, R.string.library_clear,
            R.string.library_batch_selected_zero, R.string.library_batch_select_all,
            R.string.library_batch_enable, R.string.library_batch_disable, R.string.library_batch_lock,
            R.string.library_batch_delete, R.string.library_batch_scrape, R.string.library_batch_cancel,
        )
        for (id in ids) {
            val value = ctx.getString(id)
            assertTrue("缺少布局文案 $value", copy.contains(value))
        }
        // 关键词搜索框提示原样保留引号与双空格（精确/排除语法说明不能被压缩）
        val hint = ctx.getString(R.string.library_search_hint)
        assertTrue("hint=$hint", hint.contains("\"精确\"") && hint.contains("  -排除"))
        assertTrue(copy.contains(hint))
    }

    @Test
    fun openFilePageCopyComesFromResources() {
        val root = inflate(R.layout.activity_open_file)
        val copy = collectCopy(root)
        for (id in listOf(
            R.string.open_file_received, R.string.open_file_processing,
            R.string.open_file_cancel, R.string.open_file_add_to_shelf,
        )) {
            assertTrue("缺少布局文案 ${ctx.getString(id)}", copy.contains(ctx.getString(id)))
        }
    }

    @Test
    fun remotePageCopyComesFromResources() {
        val root = inflate(R.layout.activity_remote)
        val copy = collectCopy(root)
        for (id in listOf(
            R.string.remote_back, R.string.remote_title, R.string.remote_add_server,
            R.string.remote_refresh, R.string.remote_up, R.string.remote_col_name,
        )) {
            assertTrue("缺少布局文案 ${ctx.getString(id)}", copy.contains(ctx.getString(id)))
        }
    }
}