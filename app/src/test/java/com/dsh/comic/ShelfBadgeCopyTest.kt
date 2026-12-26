package com.dsh.comic

import android.content.Context
import android.net.Uri
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R17 / v0.13.482：漫画书架卡片角标/继续阅读横幅文案资源化，角标圆角底板复用 tint 着色（不每次换色新建 Drawable）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShelfBadgeCopyTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun shelfBadgeAndContinueCopyComeFromResources() {
        assertEquals("已读", ctx.getString(R.string.shelf_badge_finished))
        assertEquals("12/40", ctx.getString(R.string.shelf_badge_reading, 12, 40))
        assertEquals("7", ctx.getString(R.string.shelf_badge_reading_single, 7))
        assertEquals("✓ 已选", ctx.getString(R.string.shelf_badge_selected))
        assertEquals("未选", ctx.getString(R.string.shelf_badge_unselected))
        assertEquals("阅读日期 12-26", ctx.getString(R.string.shelf_continue_date, "12-26"))
        assertEquals("还没有阅读记录，先打开一本", ctx.getString(R.string.shelf_no_history_hint))
    }

    @Test
    fun adapterBadgeTextsAndBackgroundReuse() {
        val act = Robolectric.buildActivity(LibraryActivity::class.java).setup().get()
        val comic = Comic(Uri.parse("content://r17/document/1"), "角标测试", Comic.Kind.ZIP, 40, 1024)
        var multi = false
        val adapter = LibraryAdapter(
            act, {}, {},
            selecting = { multi },
            selectedKeys = { setOf(comic.key) },
            titleOf = { it.title },
        )
        adapter.submit(listOf(comic))
        val parent = FrameLayout(act)
        val holder = adapter.onCreateViewHolder(parent, 0)

        // 已读：文案来自资源，底板是静态圆角 drawable
        Prefs.setLastPage(ctx, comic.key, 39)
        adapter.onBindViewHolder(holder, 0)
        assertEquals(ctx.getString(R.string.shelf_badge_finished), holder.badge.text.toString())
        val bg = holder.badge.background
        assertNotNull("角标应使用静态 pill 底板", bg)

        // 读到第 12/40：文案资源格式化，底板复用同一实例而非重建
        Prefs.setLastPage(ctx, comic.key, 11)
        adapter.onBindViewHolder(holder, 0)
        assertEquals("12/40", holder.badge.text.toString())
        assertSame("换色不应重建背景 Drawable", bg, holder.badge.background)

        // 多选态：已选 / 未选走资源
        multi = true
        adapter.onBindViewHolder(holder, 0)
        assertEquals(ctx.getString(R.string.shelf_badge_selected), holder.badge.text.toString())
        assertSame(bg, holder.badge.background)
        assertEquals(View.VISIBLE, holder.badge.visibility)
    }
}