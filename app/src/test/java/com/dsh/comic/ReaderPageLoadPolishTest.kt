package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * R19 / v0.13.484：阅读页加载性能/稳健性契约。
 * - 动画 WebP 判定缓存可无 IO 查询（主线程据此决定探测/直走静态）；
 * - 缓存里被回收的位图不再挡住预取；
 * - 封面扩展名判定大小写不敏感且集合提成常量（行为不变）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderPageLoadPolishTest {

    private lateinit var ctx: Context
    private lateinit var dir: File

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        dir = File(ctx.cacheDir, "r19-pages").apply { deleteRecursively(); mkdirs() }
        for (i in 1..2) {
            val b = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
            b.eraseColor(Color.WHITE)
            File(dir, "p$i.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            b.recycle()
        }
    }

    private fun openSession(): ComicSession {
        val comic = Comic(
            uri = Uri.fromFile(dir), title = "r19", kind = Comic.Kind.FOLDER,
            pageCount = 2, sizeBytes = 0L,
        )
        return ComicSession.open(ctx, comic)
    }

    @Test
    fun animatedFlagIsQueryableWithoutIoAndCachesResult() {
        openSession().use { s ->
            val loader = PageLoader(s, 320, 480)
            assertNull("未探测前应为 null（主线程不读文件）", loader.animatedFlagCached(0))
            assertFalse("PNG 不是动画 WebP", loader.isAnimatedPage(0))
            assertEquals(false, loader.animatedFlagCached(0))
        }
    }

    @Test
    fun recycledCachedBitmapDoesNotBlockPrefetch() {
        openSession().use { s ->
            val loader = PageLoader(s, 320, 480)
            val first = loader.get(0)!!
            assertFalse(first.isRecycled)
            first.recycle()
            loader.prefetch(0)
            val second = loader.get(0)!!
            assertFalse("预取应重新解出可用位图", second.isRecycled)
            assertNotSame("应为新解码实例", first, second)
        }
    }

    @Test
    fun coverImageNamesAreCaseInsensitive() {
        assertTrue(CoverLoader.isCoverImageName("COVER.JPG"))
        assertTrue(CoverLoader.isCoverImageName("封面.WebP"))
        assertFalse(CoverLoader.isCoverImageName("notes.txt"))
        assertFalse(CoverLoader.isCoverImageName("noext"))
    }
}