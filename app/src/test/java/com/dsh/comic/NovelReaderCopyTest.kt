package com.dsh.comic

import androidx.appcompat.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import android.util.LruCache
import com.dsh.comic.novel.NovelImporter
import com.dsh.comic.novel.NovelStore
import org.junit.Assert.assertEquals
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
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayInputStream

/**
 * R14 / v0.13.479：小说阅读页弹窗/设置/书签文案资源化、设置行读屏合并、书签摘录异步化契约。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelReaderCopyTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
        NovelStore.clearMemory()
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitFor(timeoutMs: Long = 5000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            idle()
            if (cond()) return
            Thread.sleep(15)
        }
        idle()
        assertTrue("等待异步操作超时", cond())
    }

    private fun importSample(): com.dsh.comic.novel.Novel {
        val text = buildString {
            for (i in 1..8) {
                append("第${i}章 标题$i\n")
                append("这是第${i}章的正文内容，用来撑出多页分页。".repeat(12))
                append("\n")
            }
        }
        return NovelImporter.import(ctx, "书签契约.txt", "content://r14/1") {
            ByteArrayInputStream(text.toByteArray())
        }
    }

    private fun openReader(novel: com.dsh.comic.novel.Novel): NovelReaderActivity {
        val intent = Intent(ctx, NovelReaderActivity::class.java)
            .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
        return Robolectric.buildActivity(NovelReaderActivity::class.java, intent).setup().get()
    }

    @Test
    fun readerDialogAndSettingFormatsComeFromResources() {
        assertEquals("目录 · 当前第 2/10 章", ctx.getString(R.string.novel_reader_toc_title, 2, 10))
        assertEquals("书签（3）", ctx.getString(R.string.novel_reader_bookmark_dialog_title, 3))
        assertEquals(
            "第 1 章 · 摘录（12-26 10:00）",
            ctx.getString(R.string.novel_reader_bookmark_item, "第 1 章", "摘录", "12-26 10:00"),
        )
        assertEquals("16 sp", ctx.getString(R.string.novel_reader_unit_sp, 16))
        assertEquals("20 dp", ctx.getString(R.string.novel_reader_unit_dp, 20))
        assertEquals("1.3x", ctx.getString(R.string.novel_reader_line_gap_value, 1.3f))
        assertEquals("字号，16 sp", ctx.getString(R.string.novel_reader_setting_a11y, "字号", "16 sp"))
        assertEquals("跟随日夜", ctx.getString(R.string.novel_reader_bg_follow))
        assertEquals("左右翻页", ctx.getString(R.string.novel_reader_mode_page))
        assertEquals("阅读设置", ctx.getString(R.string.novel_reader_settings))
    }

    @Test
    fun bookmarkExcerptFallsBackToTitleForPlaceholders() {
        val title = "第一章 标题"
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt(null, 0, title))
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt("", 0, title))
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt(NovelReaderActivity.TEXT_LOADING, 0, title))
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt(NovelReaderActivity.TEXT_FAILED, 0, title))
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt(NovelReaderActivity.TEXT_FAILED_PAGE, 0, title))
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt(NovelReaderActivity.TEXT_EMPTY, 0, title))
        // 正文：从偏移起截 40 字，换行压成空格
        val body = "第一行\n第二行" + "字".repeat(60)
        val ex = NovelReaderActivity.bookmarkExcerpt(body, 0, title)
        assertEquals(40, ex.length)
        assertTrue(ex.startsWith("第一行 第二行"))
        // 偏移超长/落在空白处 → 退回标题
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt("   \n  ", 0, title))
        assertEquals(title, NovelReaderActivity.bookmarkExcerpt("abc", 99, title))
    }

    @Test
    fun settingsRowsMergeAccessibilityDescriptionAndKeepTouchHeight() {
        val novel = importSample()
        val act = openReader(novel)
        ReflectionHelpers.callInstanceMethod<Unit>(act, "showSettingsDialog")
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val rows = mutableListOf<LinearLayout>()
        fun collect(v: View) {
            if (v is LinearLayout && v.orientation == LinearLayout.HORIZONTAL && v.isClickable &&
                v.contentDescription?.toString()?.contains("，") == true
            ) rows.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(dialog.window!!.decorView)
        // R54 / D-01：新增「本章插图」行（翻页方式之后、音量键翻页之前）
        // R55 / D-02：再增 字体 / 字重 / 内容宽度 / 隐藏空行 / 分栏 / 屏幕常亮（共 14 行）
        // R62 / D-06：再增 对白引号高亮 / 对白引号集（共 16 行）
        // R73 / D-11：再增 专注模式（上下遮罩）/ 上遮罩高度 / 下遮罩高度（共 19 行）
        // R80 / D-10：最上方新增「AI 章节总结」入口（共 20 行，其后各行索引顺延 +1）
        // R85 / D-12：末尾新增「繁体转简体显示」开关（共 21 行）
        // R113：翻页方式之后新增「自动翻页间隔（左右翻页）」（共 22 行，其后各行索引顺延 +1）
        assertEquals(22, rows.size)
        val minPx = (48 * act.resources.displayMetrics.density).toInt()
        for (row in rows) {
            assertTrue("设置行高度需 ≥48dp", row.layoutParams.height >= minPx)
            val desc = row.contentDescription?.toString().orEmpty()
            assertTrue("设置行需有合并读屏描述", desc.contains("，"))
        }
        assertTrue(rows[0].contentDescription.toString().startsWith("AI 章节总结，"))
        assertTrue(rows[1].contentDescription.toString().startsWith("字号，"))
        assertTrue(rows[2].contentDescription.toString().startsWith("字体，"))
        assertTrue(rows[3].contentDescription.toString().startsWith("字重，"))
        assertTrue(rows[4].contentDescription.toString().startsWith("行距，"))
        assertTrue(rows[6].contentDescription.toString().startsWith("页边距，"))
        assertTrue(rows[7].contentDescription.toString().startsWith("内容宽度，"))
        assertTrue(rows[8].contentDescription.toString().startsWith("隐藏空行，"))
        assertTrue(rows[9].contentDescription.toString().startsWith("对白引号高亮，"))
        assertTrue(rows[10].contentDescription.toString().startsWith("对白引号集，"))
        // R73 / D-11：专注模式三行插在对白引号集之后（10/11/12），其后各行索引顺延 +3
        assertTrue(rows[11].contentDescription.toString().startsWith("专注模式（上下遮罩），"))
        assertTrue(rows[12].contentDescription.toString().startsWith("上遮罩高度，"))
        assertTrue(rows[13].contentDescription.toString().startsWith("下遮罩高度，"))
        assertTrue(rows[14].contentDescription.toString().startsWith("背景，"))
        assertTrue(rows[15].contentDescription.toString().startsWith("翻页方式，"))
        assertTrue(rows[16].contentDescription.toString().startsWith("自动翻页间隔（左右翻页），"))
        assertTrue(rows[17].contentDescription.toString().startsWith("分栏，"))
        assertTrue(rows[18].contentDescription.toString().startsWith("屏幕常亮，"))
        assertTrue(rows[19].contentDescription.toString().startsWith("本章插图，"))
        assertTrue(rows[20].contentDescription.toString().startsWith("音量键翻页，"))
        assertTrue(rows[21].contentDescription.toString().startsWith("繁体转简体显示，"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun bookmarkAddUsesAsyncChapterTextAndIgnoresDoubleTap() {
        val novel = importSample()
        val act = openReader(novel)
        val key = "${novel.id}:0"
        val cacheField = NovelReaderActivity::class.java.getDeclaredField("chapterCache").apply { isAccessible = true }
        val cache = cacheField.get(act) as LruCache<String, String>
        waitFor { cache.get(key) != null }
        // 模拟章节尚未读入缓存：清掉 LRU，再连点两次「添加书签」
        cache.evictAll()
        ReflectionHelpers.callInstanceMethod<Unit>(act, "toggleCurrentBookmark")
        ReflectionHelpers.callInstanceMethod<Unit>(act, "toggleCurrentBookmark")
        // 连点期间不应同步写出任何书签（旧实现会在主线程同步读章并立刻写一条）
        assertEquals(0, NovelStore.bookmarks(ctx, novel.id).size)
        waitFor { NovelStore.bookmarks(ctx, novel.id).size == 1 }
        val bm = NovelStore.bookmarks(ctx, novel.id).single()
        val raw = NovelStore.readChapterOrNull(ctx, novel, 0)
        val title = NovelStore.loadToc(ctx, novel.id).first().title
        assertEquals(NovelReaderActivity.bookmarkExcerpt(raw, bm.off, title), bm.excerpt)
        assertTrue(bm.excerpt != NovelReaderActivity.TEXT_LOADING)
        assertTrue(bm.excerpt.isNotEmpty())
        idle()
        assertEquals(1, NovelStore.bookmarks(ctx, novel.id).size)
    }
}