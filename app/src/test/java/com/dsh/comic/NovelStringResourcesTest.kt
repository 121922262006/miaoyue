package com.dsh.comic

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.novel.NovelImporter
import com.dsh.comic.novel.NovelStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream

/**
 * R11 / v0.13.476：共享底栏、引导弹窗、小说书架/卡片/阅读页动态文案资源化契约（Robolectric）。
 * 确保占位符文案的实参顺序与中文标点、百分号转义没有被改坏。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelStringResourcesTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
        NovelStore.clearMemory()
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun inflate(layout: Int, theme: Int = R.style.Theme_Comic): View =
        LayoutInflater.from(ContextThemeWrapper(ctx, theme)).inflate(layout, null, false)

    @Test
    fun sharedBottomNavLabelsComeFromResources() {
        val root = inflate(R.layout.view_bottom_nav)
        assertEquals(root.context.getString(R.string.nav_shelf), root.findViewById<TextView>(R.id.nav_shelf_text).text.toString())
        assertEquals(root.context.getString(R.string.nav_discover), root.findViewById<TextView>(R.id.nav_discover_text).text.toString())
        assertEquals(root.context.getString(R.string.nav_cache), root.findViewById<TextView>(R.id.nav_cache_text).text.toString())
        assertEquals(root.context.getString(R.string.nav_settings), root.findViewById<TextView>(R.id.nav_settings_text).text.toString())
        assertEquals(root.context.getString(R.string.nav_novel), root.findViewById<TextView>(R.id.nav_novel_text).text.toString())
    }

    @Test
    fun onboardingDialogCopyComesFromResources() {
        val root = inflate(R.layout.dialog_onboarding)
        val texts = mutableListOf<String>()
        fun collect(v: View) {
            if (v is TextView) texts.add(v.text?.toString().orEmpty())
            if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(root)
        val res = root.context
        assertTrue(texts.contains(res.getString(R.string.onboarding_title)))
        assertTrue(texts.contains(res.getString(R.string.onboarding_subtitle)))
        assertTrue(texts.contains(res.getString(R.string.onboarding_step1_title)))
        assertTrue(texts.contains(res.getString(R.string.onboarding_step2_title)))
        assertTrue(texts.contains(res.getString(R.string.onboarding_step3_title)))
        assertTrue(texts.contains(res.getString(R.string.onboarding_translate_title)))
    }

    @Test
    fun novelShelfDynamicCopyFormatsArgsCorrectly() {
        val res = ctx.resources
        assertEquals("共 3 本 · 独立小说书架", ctx.getString(R.string.novel_shelf_subtitle, 3))
        assertEquals("已选 2 本", ctx.getString(R.string.novel_shelf_batch_count, 2))
        assertEquals("删除 5 本小说？", ctx.getString(R.string.novel_delete_title, 5))
        assertEquals("已删除 5 本小说", ctx.getString(R.string.novel_deleted, 5))
        // 百分号必须转义成字面 %，否则 getString 抛格式异常 / 吃掉字符
        assertEquals("42%", ctx.getString(R.string.novel_progress_percent, 42))
        // 空书架初始化文案与资源一致
        val act = Robolectric.buildActivity(NovelShelfActivity::class.java).setup().get()
        assertEquals(ctx.getString(R.string.novel_shelf_title), act.findViewById<TextView>(R.id.novel_title).text.toString())
    }

    @Test
    fun novelReaderProgressAndPageInfoFormats() {
        assertEquals("书 · 第 2/10 章 · 35%", ctx.getString(R.string.novel_reader_progress, "书", 2, 10, 35))
        assertEquals("3/7 页", ctx.getString(R.string.novel_reader_page_info, 3, 7))
    }

    @Test
    fun novelCardBindsStringsFromResources() {
        val text = "第1章 标题\n正文内容".repeat(5)
        val n = NovelImporter.import(ctx, "字符串契约.txt", "content://str/1") {
            ByteArrayInputStream(text.toByteArray())
        }
        val adapter = NovelShelfAdapter({}, {})
        adapter.submit(listOf(n))
        val parent = FrameLayout(ContextThemeWrapper(ctx, R.style.Theme_Comic))
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.progressOf = { 42 }
        adapter.onBindViewHolder(holder, 0)
        assertEquals(n.title, holder.title.text.toString())
        assertTrue(holder.sub.text.toString().contains("章 ·"))
        assertEquals("42%", holder.badge.text.toString())
        adapter.progressOf = { 100 }
        adapter.onBindViewHolder(holder, 0)
        assertEquals(ctx.getString(R.string.novel_read_done), holder.badge.text.toString())
    }
}