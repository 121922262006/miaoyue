package com.dsh.comic

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R16 / v0.13.481：WebDAV 添加页、订阅源、文章页、引导贴士、漫画卡片/页面项剩余硬编码文案资源化契约。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RemainingLayoutStringsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    private fun inflate(layout: Int): View =
        LayoutInflater.from(ContextThemeWrapper(ctx, R.style.Theme_Comic)).inflate(layout, null, false)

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

    private fun assertAllPresent(root: View, ids: List<Int>) {
        val copy = collectCopy(root)
        for (id in ids) {
            val value = ctx.getString(id)
            assertTrue("缺少布局文案 $value", copy.contains(value))
        }
    }

    @Test
    fun remoteAddPageCopyComesFromResources() {
        val root = inflate(R.layout.activity_remote_add)
        assertAllPresent(
            root,
            listOf(
                R.string.remote_add_close, R.string.remote_add_title, R.string.remote_add_seg_http,
                R.string.remote_add_label_name, R.string.remote_add_optional, R.string.remote_add_hint_name,
                R.string.remote_add_label_url, R.string.remote_add_required, R.string.remote_add_label_user,
                R.string.remote_add_user_note, R.string.remote_add_label_pass, R.string.remote_add_hint_pass,
                R.string.remote_add_show_pass, R.string.remote_add_url_note, R.string.remote_add_success,
                R.string.remote_add_retest, R.string.remote_add_err_title, R.string.remote_add_err_tips,
                R.string.remote_add_save_browse, R.string.remote_add_local_only,
            ),
        )
        // 三条排错提示必须保留两处换行，不能挤成一行
        assertEquals(3, ctx.getString(R.string.remote_add_err_tips).split("\n").size)
    }

    @Test
    fun feedAndArticlePageCopyComesFromResources() {
        assertAllPresent(
            inflate(R.layout.activity_feed),
            listOf(R.string.feed_back, R.string.feed_refresh, R.string.feed_more, R.string.feed_search_hint),
        )
        assertAllPresent(
            inflate(R.layout.activity_article),
            listOf(R.string.article_back, R.string.article_open_browser),
        )
    }

    @Test
    fun onboardingTipAndItemCopyComesFromResources() {
        assertAllPresent(inflate(R.layout.dialog_onboarding), listOf(R.string.onboarding_tip))
        assertAllPresent(inflate(R.layout.item_comic), listOf(R.string.comic_private))
        assertAllPresent(inflate(R.layout.item_page), listOf(R.string.page_load_failed_retry))
        assertEquals("这一页加载失败\n点按重试", ctx.getString(R.string.page_load_failed_retry))
    }
}