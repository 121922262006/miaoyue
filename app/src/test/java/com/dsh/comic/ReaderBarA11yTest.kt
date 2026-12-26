package com.dsh.comic

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R13 / v0.13.478：漫画阅读器顶栏/底栏与其余页面 44dp/32dp 触控目标补齐到 48dp，
 * 以及漫画阅读页布局固定文案/朗读描述迁入字符串资源的契约测试（Robolectric）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderBarA11yTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    private fun inflate(layout: Int, theme: Int = R.style.Theme_Comic): View =
        LayoutInflater.from(ContextThemeWrapper(ctx, theme)).inflate(layout, null, false)

    private fun assertTouchMin(root: View, id: Int) {
        val min = root.resources.getDimensionPixelSize(R.dimen.touch_min)
        val v = root.findViewById<View>(id)
        assertEquals("$id width", min, v.layoutParams.width)
        assertEquals("$id height", min, v.layoutParams.height)
    }

    @Test
    fun readerTopBarButtonsMeetTouchMinAndUseStringResources() {
        val root = inflate(R.layout.activity_reader, R.style.Theme_Comic_Reader)
        assertTouchMin(root, R.id.btn_back)
        assertTouchMin(root, R.id.btn_translate)
        assertTouchMin(root, R.id.btn_settings)
        val res = root.context
        assertEquals(res.getString(R.string.reader_back), root.findViewById<ImageButton>(R.id.btn_back).contentDescription)
        assertEquals(res.getString(R.string.reader_translate_page), root.findViewById<ImageButton>(R.id.btn_translate).contentDescription)
        assertEquals(res.getString(R.string.reader_settings), root.findViewById<ImageButton>(R.id.btn_settings).contentDescription)
    }

    @Test
    fun readerBottomChipsMeetTouchMinAndDefaultLabelsComeFromResources() {
        val root = inflate(R.layout.activity_reader, R.style.Theme_Comic_Reader)
        val min = root.resources.getDimensionPixelSize(R.dimen.touch_min)
        assertEquals(min, root.findViewById<View>(R.id.btn_dir).layoutParams.height)
        assertEquals(min, root.findViewById<View>(R.id.btn_fit).layoutParams.height)
        assertEquals(min, root.findViewById<View>(R.id.btn_mode).layoutParams.height)
        assertTouchMin(root, R.id.btn_chapters)
        assertTouchMin(root, R.id.btn_auto)
        assertTouchMin(root, R.id.btn_bookmark)
        val res = root.context
        assertEquals(res.getString(R.string.reader_page_info_default), root.findViewById<TextView>(R.id.page_info).text.toString())
        assertEquals(res.getString(R.string.reader_dir_default), root.findViewById<TextView>(R.id.btn_dir).text.toString())
        assertEquals(res.getString(R.string.reader_fit_default), root.findViewById<TextView>(R.id.btn_fit).text.toString())
        assertEquals(res.getString(R.string.reader_mode_default), root.findViewById<TextView>(R.id.btn_mode).text.toString())
        assertEquals(res.getString(R.string.reader_toc), root.findViewById<TextView>(R.id.lb_chapters).text.toString())
        assertEquals(res.getString(R.string.reader_auto), root.findViewById<TextView>(R.id.lb_auto).text.toString())
        assertEquals(res.getString(R.string.reader_bookmark), root.findViewById<TextView>(R.id.lb_bookmark).text.toString())
    }

    @Test
    fun remainingIconButtonsMeetTouchMin() {
        val article = inflate(R.layout.activity_article)
        assertTouchMin(article, R.id.btn_browser)
        val remote = inflate(R.layout.activity_remote)
        assertTouchMin(remote, R.id.btn_add)
        assertTouchMin(remote, R.id.btn_refresh)
        assertTouchMin(remote, R.id.btn_up)
        val add = inflate(R.layout.activity_remote_add)
        assertTouchMin(add, R.id.btn_eye)
        val min = add.resources.getDimensionPixelSize(R.dimen.touch_min)
        assertEquals(min, add.findViewById<View>(R.id.seg).layoutParams.height)
        val density = remote.resources.displayMetrics.density
        // 三个 44dp 按钮改 48dp 后，锚定在右侧的相邻按钮右边距同步 +4dp，避免叠压
        assertEquals((54 * density).toInt(), (remote.findViewById<View>(R.id.btn_refresh).layoutParams as ViewGroup.MarginLayoutParams).marginEnd)
        assertEquals((98 * density).toInt(), (remote.findViewById<View>(R.id.btn_up).layoutParams as ViewGroup.MarginLayoutParams).marginEnd)
    }
}