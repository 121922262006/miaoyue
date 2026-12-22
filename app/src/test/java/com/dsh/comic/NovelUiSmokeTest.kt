package com.dsh.comic

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.novel.NovelImporter
import com.dsh.comic.novel.NovelReaderPrefs
import com.dsh.comic.novel.NovelStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * 小说模式 N2 界面冒烟（Robolectric，无真机时可替代手工点按抓崩溃）。
 *
 * 覆盖：书架启动 + 空态/有书态 + 底栏前 4 项回漫画书架带 `EXTRA_TAB`；
 * 阅读器滚动 / 左右翻页两种模式启动、目录 / 书签 / 设置弹窗与翻页不死锁不崩。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelUiSmokeTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
        NovelStore.clearMemory()
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun importSample(): com.dsh.comic.novel.Novel {
        val text = buildString {
            for (i in 1..12) {
                append("第${i}章 标题$i\n")
                append("这是第${i}章的正文内容，用来撑出多页分页。".repeat(20))
                append("\n")
            }
        }
        return NovelImporter.import(ctx, "冒烟小说.txt", "content://smoke/1") {
            ByteArrayInputStream(text.toByteArray())
        }
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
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
    fun shelfShowsEmptyThenImportedNovelAndNavReturnsToLibraryTab() {
        // 空态
        val c0 = Robolectric.buildActivity(NovelShelfActivity::class.java).setup()
        val emptyAct = c0.get()
        idle()
        // 等待 IO 协程回来
        val deadline = System.currentTimeMillis() + 3000
        while (emptyAct.findViewById<View>(R.id.novel_empty_scroll).visibility != View.VISIBLE &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
            idle()
        }
        assertEquals(View.VISIBLE, emptyAct.findViewById<View>(R.id.novel_empty_scroll).visibility)
        assertEquals(View.GONE, emptyAct.findViewById<View>(R.id.novel_grid).visibility)
        // 第 5 项「小说」指示条可见（当前在小说页）
        assertEquals(View.VISIBLE, emptyAct.findViewById<View>(R.id.nav_novel_ind).visibility)
        c0.pause().stop().destroy()

        // 有一本书
        importSample()
        val c1 = Robolectric.buildActivity(NovelShelfActivity::class.java).setup()
        val act = c1.get()
        idle()
        val deadline2 = System.currentTimeMillis() + 3000
        while (act.findViewById<View>(R.id.novel_grid).visibility != View.VISIBLE &&
            System.currentTimeMillis() < deadline2
        ) {
            Thread.sleep(20)
            idle()
        }
        assertEquals(View.VISIBLE, act.findViewById<View>(R.id.novel_grid).visibility)
        assertEquals(View.GONE, act.findViewById<View>(R.id.novel_empty_scroll).visibility)
        val grid = act.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.novel_grid)
        assertEquals(1, grid.adapter?.itemCount ?: -1)
        assertTrue(act.findViewById<android.widget.TextView>(R.id.novel_subtitle).text.contains("共 1 本"))

        // 底栏前 4 项回漫画书架：点第 1 项，应启动 LibraryActivity 携带 EXTRA_TAB=0 并结束自己
        act.findViewById<View>(R.id.nav_shelf).performClick()
        val started: Intent? = shadowOf(act).nextStartedActivity
        assertNotNull(started)
        assertEquals(LibraryActivity::class.java.name, started!!.component?.className)
        assertEquals(0, started.getIntExtra(LibraryActivity.EXTRA_TAB, -1))
        assertTrue(act.isFinishing)
        c1.pause().stop().destroy()
    }

    @Test
    fun readerScrollModeOpensDialogsAndBookmarksWithoutCrash() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_SCROLL)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        idle()
        assertFalse(act.isFinishing)
        assertEquals(View.VISIBLE, act.findViewById<View>(R.id.novel_scroll).visibility)
        assertEquals(View.GONE, act.findViewById<View>(R.id.novel_page_view).visibility)
        assertEquals("冒烟小说", act.findViewById<android.widget.TextView>(R.id.novel_top_title).text.toString())

        callPrivate(act, "showToc")
        assertNotNull(ShadowDialog.getLatestDialog())
        ShadowDialog.getLatestDialog().dismiss()
        idle()

        callPrivate(act, "toggleCurrentBookmark")
        assertEquals(1, NovelStore.bookmarks(ctx, novel.id).size)
        callPrivate(act, "showBookmarksDialog")
        assertNotNull(ShadowDialog.getLatestDialog())
        ShadowDialog.getLatestDialog().dismiss()
        idle()
        callPrivate(act, "toggleCurrentBookmark")
        assertEquals(0, NovelStore.bookmarks(ctx, novel.id).size)

        callPrivate(act, "showSettingsDialog")
        assertNotNull(ShadowDialog.getLatestDialog())
        ShadowDialog.getLatestDialog().dismiss()
        idle()

        callPrivate(act, "turnPage", true)
        callPrivate(act, "turnPage", false)
        // 暂停时落进度
        c.pause().stop().destroy()
        assertNotNull("退出阅读器应保存进度", NovelStore.progress(ctx, novel.id))
    }

    @Test
    fun readerPageModeUsesPageViewAndTurnsPages() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_PAGE)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        idle()
        // Robolectric 不会自动 measure/layout：先给出真实尺寸（320×480），再让 applySettings 重新装载分页
        val root = act.findViewById<View>(R.id.novel_reader_root)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, 480)
        idle()
        callPrivate(act, "applySettings")
        idle()
        // pageView 初始 GONE，首次 layout 不给它尺寸；变 VISIBLE 后再量一次并重装分页
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, 480)
        idle()
        callPrivate(act, "applySettings")
        idle()
        val pv = act.findViewById<NovelPageView>(R.id.novel_page_view)
        assertEquals(View.VISIBLE, pv.visibility)
        assertTrue("pageView 应获得真实尺寸 ${pv.width}x${pv.height}", pv.width > 0 && pv.height > 0)
        assertEquals(View.GONE, act.findViewById<View>(R.id.novel_scroll).visibility)
        assertTrue(pv.chapterLength() > 0)
        val pages = pv.pageCount()
        assertTrue("正文应分成多页", pages > 1)
        callPrivate(act, "turnPage", true)
        assertEquals(1, pv.currentPage())
        callPrivate(act, "turnPage", false)
        assertEquals(0, pv.currentPage())
        c.pause().stop().destroy()
        assertNotNull(NovelStore.progress(ctx, novel.id))
    }

    @Test
    fun readerMissingNovelFinishesGracefully() {
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, "not-a-real-id")
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        assertTrue(c.get().isFinishing)
        c.destroy()
    }
}
