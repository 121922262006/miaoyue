package com.dsh.comic

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R9 / v0.13.474：小说书架 / 小说阅读页布局的无障碍与文案资源契约（Robolectric）。
 *
 * 覆盖：
 * - 搜索框关闭系统自动填充、触控高度达 48dp、键盘搜索键有监听；
 * - 阅读页底栏「阅读设置」与空态「导入小说」按钮达 48dp 触控下限；
 * - 小说卡片角标不小于设计 token 最小字号 11sp；
 * - 布局里的可见文案 / contentDescription 全部来自 strings 资源（不再硬编码）；
 * - 共享底栏关闭 baselineAligned（lint DisableBaselineAlignment）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelUiAccessibilityTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    private fun inflate(layout: Int, theme: Int = R.style.Theme_Comic): View {
        val themed = ContextThemeWrapper(ctx, theme)
        return LayoutInflater.from(themed).inflate(layout, null, false)
    }

    @Test
    fun shelfSearchDisablesAutofillMeetsTouchMinAndHandlesImeSearch() {
        val act = Robolectric.buildActivity(NovelShelfActivity::class.java).setup().get()
        val search = act.findViewById<EditText>(R.id.novel_search)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, search.importantForAutofill)
        assertEquals(act.resources.getDimensionPixelSize(R.dimen.touch_min), search.layoutParams.height)
        // 此前只写了 imeOptions=actionSearch 却没注册监听，按键盘搜索键既不刷新也不收键盘。
        assertTrue(
            search.imeOptions and EditorInfo.IME_MASK_ACTION == EditorInfo.IME_ACTION_SEARCH
        )
        search.requestFocus()
        assertTrue(search.hasFocus())
        search.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
        assertFalse("搜索键应消费动作并收起焦点/键盘", search.hasFocus())
    }

    @Test
    fun novelReaderSettingsButtonMeetsTouchMinAndDescriptionsUseResources() {
        val root = inflate(R.layout.activity_novel_reader, R.style.Theme_Comic_Reader)
        val settings = root.findViewById<ImageButton>(R.id.novel_btn_settings)
        val min = root.resources.getDimensionPixelSize(R.dimen.touch_min)
        assertEquals(min, settings.layoutParams.width)
        assertEquals(min, settings.layoutParams.height)
        assertEquals(root.context.getString(R.string.novel_reader_settings), settings.contentDescription)
        assertEquals(
            root.context.getString(R.string.novel_reader_back),
            root.findViewById<ImageButton>(R.id.novel_btn_back).contentDescription,
        )
        assertEquals(
            root.context.getString(R.string.novel_reader_toc),
            root.findViewById<ImageButton>(R.id.novel_btn_toc).contentDescription,
        )
        assertEquals(
            root.context.getString(R.string.novel_reader_bookmark),
            root.findViewById<ImageButton>(R.id.novel_btn_bookmark).contentDescription,
        )
    }

    @Test
    fun shelfLayoutUsesTouchMinForImportButtonAndStringResources() {
        val act = Robolectric.buildActivity(NovelShelfActivity::class.java).setup().get()
        val res = act.resources
        val emptyImport = act.findViewById<TextView>(R.id.btn_novel_empty_import)
        assertEquals(res.getDimensionPixelSize(R.dimen.touch_min), emptyImport.layoutParams.height)
        assertEquals(res.getString(R.string.novel_shelf_import), emptyImport.text.toString())
        assertEquals(res.getString(R.string.novel_shelf_sort),
            act.findViewById<ImageButton>(R.id.btn_novel_sort).contentDescription)
        assertEquals(res.getString(R.string.novel_shelf_import),
            act.findViewById<ImageButton>(R.id.btn_novel_import).contentDescription)
        assertEquals(res.getString(R.string.novel_shelf_search_hint),
            act.findViewById<EditText>(R.id.novel_search).hint.toString())
    }

    @Test
    fun novelCardBadgeUsesMinimumTextTokenAndSelectedLabelFromResources() {
        val root = inflate(R.layout.item_novel)
        val badge = root.findViewById<TextView>(R.id.badge)
        val expectedPx = root.resources.getDimension(R.dimen.text_micro)
        assertEquals(expectedPx, badge.textSize)
        assertTrue(badge.textSize >= 11f * root.resources.displayMetrics.scaledDensity - 0.01f)
        assertEquals(
            root.context.getString(R.string.novel_selected),
            root.findViewById<ImageView>(R.id.check_badge).contentDescription,
        )
    }

    @Test
    fun bottomNavDisablesBaselineAlignment() {
        val root = inflate(R.layout.view_bottom_nav) as LinearLayout
        assertFalse(root.isBaselineAligned)
    }
}