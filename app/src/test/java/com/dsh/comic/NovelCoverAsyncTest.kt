package com.dsh.comic

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.novel.Novel
import com.dsh.comic.novel.NovelCoverLoader
import com.dsh.comic.novel.NovelFormat
import com.dsh.comic.novel.NovelStore
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * R12 / v0.13.477：小说封面异步加载 / 内存缓存回收回归（Robolectric，NATIVE 图形）。
 *
 * - 书架 onBindViewHolder 不再主线程同步解码：绑定后 drawable 立即可为 null，后台线程解码完回主线程才贴图；
 * - 内存缓存命中、按书 remove、onTrimMemory 清理（与漫画 CoverLoader / 在线封面同口径）；
 * - 角标背景来自静态 drawable，多次绑定不重建。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelCoverAsyncTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        NovelCoverLoader.clearMemory()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
    }

    private fun writeCover(id: String): Novel {
        val f: File = NovelStore.coverFile(ctx, id)
        f.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(48, 64, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.RED)
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return Novel(
            id = id, title = "封面测试$id", author = "", format = NovelFormat.TXT,
            localFile = "x.txt", sizeBytes = 1, chapterCount = 1, totalChars = 10, hasCover = true,
        )
    }

    private fun waitFor(timeoutMs: Long = 4000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("等待封面异步加载超时", cond())
    }

    @Test
    fun shelfBindsCoverAsynchronouslyThenShowsBitmap() {
        val n = writeCover("async1")
        val adapter = NovelShelfAdapter({}, {})
        adapter.submit(listOf(n))
        adapter.progressOf = { 42 }
        val parent = FrameLayout(ContextThemeWrapper(ctx, R.style.Theme_Comic))
        val holder = adapter.onCreateViewHolder(parent, 0)
        val bgBefore = holder.badge.background
        adapter.onBindViewHolder(holder, 0)
        // 同步返回时尚未贴图（解码在后台线程），角标背景直接复用 XML drawable，不在 bind 里 new
        assertNull(holder.cover.drawable)
        assertSame(bgBefore, holder.badge.background)
        waitFor { holder.cover.drawable != null }
        assertNotNull(NovelCoverLoader.cached(n.id, (120 * ctx.resources.displayMetrics.density).toInt(), (160 * ctx.resources.displayMetrics.density).toInt()))
    }

    @Test
    fun memoryCacheHonoursRemoveAndTrimMemory() {
        val n = writeCover("trim1")
        val reqW = (120 * ctx.resources.displayMetrics.density).toInt()
        val reqH = (160 * ctx.resources.displayMetrics.density).toInt()
        val bmp = NovelCoverLoader.load(ctx, n, reqW, reqH)
        assertNotNull(bmp)
        assertSame(bmp, NovelCoverLoader.cached(n.id, reqW, reqH))
        // 换一个尺寸档也应能单独命中
        val bmp2 = NovelCoverLoader.load(ctx, n, 60, 80)
        assertNotNull(bmp2)
        assertNotNull(NovelCoverLoader.cached(n.id, 60, 80))
        NovelCoverLoader.remove(n.id)
        assertNull(NovelCoverLoader.cached(n.id, reqW, reqH))
        assertNull(NovelCoverLoader.cached(n.id, 60, 80))
        // 再加载一次后走系统内存回收（UI_HIDDEN 与漫画封面同一分支）
        assertNotNull(NovelCoverLoader.load(ctx, n, reqW, reqH))
        ApplicationProvider.getApplicationContext<App>().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertNull("onTrimMemory(UI_HIDDEN) 应清空小说封面内存池", NovelCoverLoader.cached(n.id, reqW, reqH))
    }
}