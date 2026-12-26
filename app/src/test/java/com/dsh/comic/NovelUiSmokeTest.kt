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
import org.junit.Assert.assertNull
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

    private fun fieldOf(act: Any, name: String): Any? {
        val f = act.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(act)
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
        val root = act.findViewById<View>(R.id.novel_reader_root)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, 480)
        idle()
        val pv = act.findViewById<NovelPageView>(R.id.novel_page_view)
        // 先等打开时的首章加载真正完成（否则清缓存后旧的在途请求回来会直接把正文填上，制造假失败/假成功）
        waitFor { pv.chapterLength() > 100 }
        val bookFile = NovelStore.localFile(ctx, novel)
        val backup = bookFile.readBytes()
        // 删副本 + 清缓存，再显式重新装载一次 → 必走读取失败分支
        assertTrue(bookFile.delete())
        val cacheField = NovelReaderActivity::class.java.getDeclaredField("chapterCache")
        cacheField.isAccessible = true
        (cacheField.get(act) as android.util.LruCache<*, *>).evictAll()
        idle()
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

    // ---- R5（v0.13.470）：设置弹窗/段距选项/音量键连翻/进度口径 ----

    private fun layoutRoot320x480(act: NovelReaderActivity) {
        val root = act.findViewById<View>(R.id.novel_reader_root)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, 480)
        idle()
    }

    private fun openPageModeActivity(novel: com.dsh.comic.novel.Novel): Pair<org.robolectric.android.controller.ActivityController<NovelReaderActivity>, NovelPageView> {
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_PAGE)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        idle()
        layoutRoot320x480(act)
        callPrivate(act, "applySettings")
        layoutRoot320x480(act)
        callPrivate(act, "applySettings")
        val pv = act.findViewById<NovelPageView>(R.id.novel_page_view)
        waitFor { pv.chapterLength() > 100 }
        return c to pv
    }
    @Test
    fun settingsDialogIsSingleAndParaGapDefaultIsSelectable() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_SCROLL)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        idle()
        assertTrue(
            "段距默认值必须在选项列表里（否则弹窗高亮成 0 dp）",
            NovelReaderActivity.PARA_GAP_OPTIONS.contains(NovelReaderPrefs.DEFAULT_PARA_GAP),
        )
        // 选中一项后的真实行为：回调里再次 showSettingsDialog() 重建列表
        callPrivate(act, "showSettingsDialog")
        val first = ShadowDialog.getLatestDialog()
        callPrivate(act, "showSettingsDialog")
        val second = ShadowDialog.getLatestDialog()
        assertFalse("旧设置弹窗应被关闭", first.isShowing)
        assertTrue("新设置弹窗应显示", second.isShowing)
        assertEquals(
            "设置弹窗不能层叠（只应显示 1 个）",
            1,
            ShadowDialog.getShownDialogs().count { it.isShowing },
        )
        second.dismiss()
        idle()
        c.pause().stop().destroy()
    }

    @Test
    fun volumeKeyRepeatEventsDoNotTurnExtraPages() {
        val novel = importSample()
        NovelReaderPrefs.setVolKey(ctx, true)
        val (c, pv) = openPageModeActivity(novel)
        val act = c.get()
        assertTrue("样例首章应分多页", pv.pageCount() > 1)
        assertEquals(0, pv.currentPage())
        // 长按产生的重复事件（repeat=1）：消费掉但绝不能翻页
        val repeat = android.view.KeyEvent(
            0L, 0L, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_VOLUME_DOWN, 1,
        )
        assertTrue(act.onKeyDown(android.view.KeyEvent.KEYCODE_VOLUME_DOWN, repeat))
        assertEquals("长按重复事件不能翻页", 0, pv.currentPage())
        // 首次按下（repeat=0）才翻一页
        val first = android.view.KeyEvent(
            0L, 0L, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_VOLUME_DOWN, 0,
        )
        assertTrue(act.onKeyDown(android.view.KeyEvent.KEYCODE_VOLUME_DOWN, first))
        assertEquals("首次按下应前进一页", 1, pv.currentPage())
        c.pause().stop().destroy()
    }

    @Test
    fun pageModeDoneCharsConvertsRawOffsetToCharCountScale() {
        // 进度百分比走「去空白字数」口径：原始下标（含换行/空白）必须折算，不能直接当字数用
        val text = buildString {
            append("第一章 开始\n")
            repeat(30) { append("第一行 有空格 和标点，第二段 里有空格 的内容。\n") }
        }
        val novel = NovelImporter.import(ctx, "进度口径.txt", "content://smoke/progress") {
            ByteArrayInputStream(text.toByteArray())
        }
        val (c, pv) = openPageModeActivity(novel)
        val act = c.get()
        assertTrue(pv.pageCount() > 1)
        val cacheField = NovelReaderActivity::class.java.getDeclaredField("chapterCache")
        cacheField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val cache = cacheField.get(act) as android.util.LruCache<String, String>
        val raw = cache.get("${novel.id}:0")
        assertNotNull("首章应已进缓存", raw)
        raw!!
        // 取章末偏移：章末把换行/空白都数进去了，原始下标一定大于去空白字数
        val end = raw.length
        assertTrue("样例章正文应含换行/空白", raw.any { it.isWhitespace() })
        val offsetField = NovelReaderActivity::class.java.getDeclaredField("curOffset")
        offsetField.isAccessible = true
        offsetField.setInt(act, end)
        val mDone = NovelReaderActivity::class.java.getDeclaredMethod("doneCharsInChapter")
        mDone.isAccessible = true
        val done = mDone.invoke(act) as Int
        val expected = com.dsh.comic.novel.NovelText.charsBefore(raw, end)
        assertEquals("已读字数必须按字数口径折算", expected, done)
        assertTrue("原始偏移含换行/空白，折算后应更小：raw=$end done=$done", done < end)
        c.pause().stop().destroy()
    }

    @Test
    fun readerRebuildsMissingTocInsteadOfExiting() {
        val novel = importSample()
        // 模拟 meta/<id>.toc.json 被删/丢失：以前阅读页直接提示「目录为空或文件已损坏」并退出
        assertTrue(NovelStore.metaFile(ctx, novel.id).delete())
        NovelStore.clearMemory()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_SCROLL)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        idle()
        val rv = act.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.novel_scroll)
        waitFor { rv.adapter != null && NovelStore.metaFile(ctx, novel.id).exists() }
        assertFalse("目录自愈重建后不应退出阅读页", act.isFinishing)
        assertEquals(View.VISIBLE, rv.visibility)
        assertEquals("冒烟小说", act.findViewById<android.widget.TextView>(R.id.novel_top_title).text.toString())
        assertTrue("重建后的目录应能读取章节", NovelStore.loadToc(ctx, novel.id).isNotEmpty())
        assertTrue("重建后适配器应挂上章节", (rv.adapter?.itemCount ?: 0) > 0)
        c.pause().stop().destroy()
    }

    // ---- R8（v0.13.473）：翻页失败占位偏移 / 滚动待恢复偏移 / 跳章进度即时刷新 / 弹窗随销毁关闭 ----

    @Test
    fun pageModeFailurePlaceholderDoesNotClobberTargetOffset() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_PAGE)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        val pv = act.findViewById<NovelPageView>(R.id.novel_page_view)
        layoutRoot320x480(act)
        waitFor { pv.chapterLength() > 100 }

        // 删副本 + 清缓存 → 第 2 章读取必然失败；目标章内偏移 300
        val bookFile = NovelStore.localFile(ctx, novel)
        val backup = bookFile.readBytes()
        assertTrue(bookFile.delete())
        val cacheField = NovelReaderActivity::class.java.getDeclaredField("chapterCache")
        cacheField.isAccessible = true
        (cacheField.get(act) as android.util.LruCache<*, *>).evictAll()
        layoutRoot320x480(act)
        idle()
        callPrivate(act, "loadPageChapter", 1, 300)
        waitFor { pv.chapterLength() == NovelReaderActivity.TEXT_FAILED_PAGE.length }

        // 失败占位上改设置（applySettings）不能把 curOffset 冲成占位页的 0
        callPrivate(act, "applySettings")
        idle()
        assertEquals("失败占位期间改设置后仍应保留目标偏移", 300, fieldOf(act, "curOffset") as Int)

        // 退出（onPause）保存进度：章号=目标章、偏移=目标偏移，而不是被占位页重置成 0
        c.pause()
        val saved = NovelStore.progress(ctx, novel.id)
        assertNotNull("应保存进度", saved)
        assertEquals(1, saved!!.ch)
        assertEquals("失败占位不应把保存的章内偏移冲成 0", 300, saved.off)
        bookFile.writeBytes(backup)
        c.stop().destroy()
    }

    @Test
    fun pageModeJumpToUncachedChapterUpdatesProgressImmediately() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_PAGE)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        val pv = act.findViewById<NovelPageView>(R.id.novel_page_view)
        layoutRoot320x480(act)
        waitFor { pv.chapterLength() > 100 }
        val progressTv = act.findViewById<android.widget.TextView>(R.id.novel_progress_text)
        assertTrue("初始应显示第 1 章：${progressTv.text}", progressTv.text.toString().contains("第 1/12 章"))

        // 清缓存后直接同步调用 loadPageChapter（不 idle）：模拟跳章后异步读章尚未完成
        val cacheField = NovelReaderActivity::class.java.getDeclaredField("chapterCache")
        cacheField.isAccessible = true
        (cacheField.get(act) as android.util.LruCache<*, *>).evictAll()
        val m = NovelReaderActivity::class.java.getDeclaredMethod(
            "loadPageChapter", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        m.isAccessible = true
        m.invoke(act, 4, 0)
        assertTrue(
            "跳章后章号/进度条应立即指向第 5 章（不等异步读完）：${progressTv.text}",
            progressTv.text.toString().contains("第 5/12 章"),
        )
        idle()
        c.pause().stop().destroy()
    }

    @Test
    fun scrollReaderRestoresSavedIntraChapterOffsetAfterAsyncLoad() {
        val novel = importSample()
        val chapterText = NovelStore.readChapter(ctx, novel, 5)
        val target = chapterText.length * 2 / 5
        assertTrue("目标偏移应在章内非首行：$target/${chapterText.length}", target > 40)
        NovelStore.saveProgress(ctx, novel.id, 5, target, 40)
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_SCROLL)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        val root = act.findViewById<View>(R.id.novel_reader_root)
        fun layoutSmall() {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 320, 240)
            idle()
        }
        val end = System.currentTimeMillis() + 8000
        var curCh = -1
        var curOff = 0
        var pending: Any? = "?"
        while (System.currentTimeMillis() < end) {
            layoutSmall()
            curCh = fieldOf(act, "curChapter") as Int
            curOff = fieldOf(act, "curOffset") as Int
            pending = fieldOf(act, "pendingScroll")
            if (pending == null && curCh == 5 && curOff > 0) break
            Thread.sleep(15)
        }
        assertNull("待恢复偏移最终应被消费：$pending", pending)
        assertEquals("应停在第 6 章", 5, curCh)
        assertTrue("应滚到保存的目标行附近（不是章首 0）：curOff=$curOff target=$target", curOff in (target - 90)..target)
        c.pause().stop().destroy()
    }

    @Test
    fun readerDialogsAreDismissedWhenActivityDestroys() {
        val novel = importSample()
        NovelReaderPrefs.setPageMode(ctx, NovelReaderPrefs.MODE_SCROLL)
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        val c = Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup()
        val act = c.get()
        layoutRoot320x480(act)
        callPrivate(act, "showToc")
        val tocDlg = ShadowDialog.getLatestDialog()
        assertTrue("目录弹窗应显示", tocDlg.isShowing)
        callPrivate(act, "showBookmarksDialog")
        val bmDlg = ShadowDialog.getLatestDialog()
        assertTrue("书签弹窗应显示", bmDlg.isShowing)
        callPrivate(act, "showSettingsDialog")
        val setDlg = ShadowDialog.getLatestDialog()
        assertTrue("设置弹窗应显示", setDlg.isShowing)
        c.pause().stop().destroy()
        assertFalse("目录弹窗应随阅读页销毁关闭（防 WindowLeaked）", tocDlg.isShowing)
        assertFalse("书签弹窗应随阅读页销毁关闭（防 WindowLeaked）", bmDlg.isShowing)
        assertFalse("设置弹窗应随阅读页销毁关闭", setDlg.isShowing)
    }
}
