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

    /**
     * 等异步章节加载（N3 / v0.13.463：读章改到 IO 线程）完成。
     * Robolectric 的 `idle()` 只排空主线程队列，等不到 IO 线程回主线程的续体 —— 所以这里
     * 反复 idle + 短暂真实等待，直到条件成立或超时。
     */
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
        // N3：翻页模式改异步读章 —— 等首章从 IO 线程读回并完成分页（占位「正在载入…」只有 5 个字符）
        waitFor { pv.chapterLength() > 100 }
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
    fun readerPageModeShowsRetryPlaceholderAndRetriesOnCenterTap() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_PAGE)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        val bookFile = NovelStore.localFile(ctx, novel)
        val backup = bookFile.readBytes()
        // 打开时可能已经把首章载入缓存（异步读在删文件前就完成了）：删副本 + 清缓存，
        // 再显式重新装载一次 → 必走读取失败分支
        assertTrue(bookFile.delete())
        val cacheField = NovelReaderActivity::class.java.getDeclaredField("chapterCache")
        cacheField.isAccessible = true
        (cacheField.get(act) as android.util.LruCache<*, *>).evictAll()

        val root = act.findViewById<View>(R.id.novel_reader_root)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, 480)
        idle()
        val pv = act.findViewById<NovelPageView>(R.id.novel_page_view)
        callPrivate(act, "loadPageChapter", 0, 0)
        waitFor { pv.chapterLength() == NovelReaderActivity.TEXT_FAILED_PAGE.length }

        // 恢复副本后点中间 = 重试 → 异步读回并分页
        bookFile.writeBytes(backup)
        pv.onCenterTap?.invoke()
        waitFor { pv.chapterLength() > 100 }
        assertTrue("重试后应分页成功", pv.pageCount() > 1)
        c.pause().stop().destroy()
    }

    @Test
    fun readerMissingNovelFinishesGracefully() {
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, "not-a-real-id")
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        assertTrue(c.get().isFinishing)
        c.destroy()
    }

    /**
     * N3（v0.13.463）：滚动模式章节异步加载 + 失败占位「点按重试」。
     *
     * 打开后删掉私有副本 → 首章读不到 → 占位失败文案（不能崩、不能当空章）；
     * 恢复副本后点按正文 → 重试 → 异步读回正文并重绑。
     */
    @Test
    fun readerScrollModeLoadsChapterAsyncAndRecoversFromReadFailure() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_SCROLL)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        val bookFile = NovelStore.localFile(ctx, novel)
        val backup = bookFile.readBytes()
        // 先删副本 + 清掉打开瞬间可能已经载入的章节缓存 → 强制首章重新读盘命中失败分支
        assertTrue("先删副本制造读取失败", bookFile.delete())
        val cacheField = NovelReaderActivity::class.java.getDeclaredField("chapterCache")
        cacheField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val cache = cacheField.get(act) as android.util.LruCache<String, String>
        cache.evictAll()

        val root = act.findViewById<View>(R.id.novel_reader_root)
        fun layout() {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 320, 480)
            idle()
        }
        val rv = act.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.novel_scroll)
        fun bodyOf(pos: Int): android.widget.TextView? {
            val vh = rv.findViewHolderForAdapterPosition(pos) ?: return null
            val box = vh.itemView as android.widget.LinearLayout
            return box.getChildAt(1) as? android.widget.TextView
        }
        fun waitBody(expect: (String) -> Boolean, label: String) {
            val end = System.currentTimeMillis() + 5000
            var seen = ""
            while (System.currentTimeMillis() < end) {
                layout()
                val tv = bodyOf(0)
                seen = if (tv == null) {
                    "无 holder（rv.childCount=${rv.childCount}, items=${rv.adapter?.itemCount}, rv=${rv.width}x${rv.height}）"
                } else {
                    "「${tv.text?.take(40)}」"
                }
                if (tv != null && expect(tv.text?.toString().orEmpty())) return
                Thread.sleep(15)
            }
            throw AssertionError("$label 超时，最后看到 $seen")
        }

        // 触发一次完整重绑（清缓存后旧 TextView 还挂着旧文本，必须让 adapter 重绑）
        rv.adapter?.notifyDataSetChanged()
        // 1) 读取失败 → 占位失败文案（不是「正在载入…」，也不是空章）
        waitBody({ it == NovelReaderActivity.TEXT_FAILED }, "读取失败占位")

        // 2) 恢复副本后点按正文 = 重试 → 异步读回正文
        bookFile.writeBytes(backup)
        bodyOf(0)!!.performClick()
        waitBody({ it.contains("第1章的正文内容") }, "重试后正文")
        c.pause().stop().destroy()
    }
}
