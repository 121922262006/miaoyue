package com.dsh.comic.translate

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `TranslateStore` 读路径快照。
 *
 * `savePage` 是「读全表 → 改一页 → 写全表」，原来每次都要把整份 manifest 重新解析，
 * 一本 500 页的书累计是 O(页数²) 的 JSON 解析。加了进程内快照之后，**失效判据**
 * 必须钉死：宁可多解析一次，也不能让用户看到已删除/已改写的旧译文。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslateStoreSnapTest {

    private val ctx = RuntimeEnvironment.getApplication()
    private val book = "snap-test-book"

    private fun bubble(l: Int, t: Int, text: String) =
        Bubble(rect = Rect(l, t, l + 100, t + 100), text = text, lines = listOf(text), vertical = false)

    @Test
    fun writtenPageIsVisibleOnNextLoad() {
        TranslateStore.savePage(ctx, book, 0, listOf(bubble(0, 0, "おはよう")), mapOf("おはよう" to "早上好"))
        val page = TranslateStore.load(ctx, book)[0]
        assertNotNull("写完立刻读必须拿得到（快照由写入侧预填）", page)
        assertEquals("早上好", page!!.zh["おはよう"])
    }

    @Test
    fun externalRewriteInvalidatesSnapshot() {
        TranslateStore.savePage(ctx, book, 0, listOf(bubble(0, 0, "おはよう")), mapOf("おはよう" to "早上好"))
        // 先读一次，让快照确实建立起来（否则这个测试测不到失效逻辑）
        assertNotNull(TranslateStore.load(ctx, book)[0])

        // 模拟「外部改写了 manifest」：手工修复的译文、或者旧版本/别的进程写回来的文件。
        val f = TranslateStore.manifest(ctx, book)
        val rewritten = """
            {"schemaVersion":1,"bookKey":"$book","pages":{
              "3":{"bubbles":[{"l":0,"t":0,"r":100,"b":100,"v":false,"ja":"こんばんは"}],
                   "zh":{"こんばんは":"晚上好"},"rendered":"","updatedAt":1}}}
        """.trimIndent()
        f.writeText(rewritten)
        // 文件系统时间戳精度可能只到秒；显式推一下，保证 stamp 一定变化
        f.setLastModified(f.lastModified() + 5_000)

        val loaded = TranslateStore.load(ctx, book)
        assertTrue("文件被外部改写后必须重新解析，不能返回快照里的旧数据", loaded.containsKey(3))
        assertEquals("晚上好", loaded[3]!!.zh["こんばんは"])
    }

    @Test
    fun clearDropsSnapshot() {
        TranslateStore.savePage(ctx, book, 0, listOf(bubble(0, 0, "おはよう")), mapOf("おはよう" to "早上好"))
        assertNotNull(TranslateStore.load(ctx, book)[0])

        TranslateStore.clear(ctx, book)

        assertTrue(
            "清除本书译文之后不能再从快照里读到已删的页",
            TranslateStore.load(ctx, book).isEmpty(),
        )
    }

    @Test
    fun contentFingerprintDetectsRewriteKeepingMtime() {
        TranslateStore.savePage(ctx, book, 0, listOf(bubble(0, 0, "おはよう")), mapOf("おはよう" to "早上好"))
        assertNotNull(TranslateStore.load(ctx, book)[0])

        val f = TranslateStore.manifest(ctx, book)
        val mtime = f.lastModified()
        val rewritten = """
            {"schemaVersion":1,"bookKey":"$book","pages":{
              "3":{"bubbles":[{"l":0,"t":0,"r":100,"b":100,"v":false,"ja":"こんばんは"}],
                   "zh":{"こんばんは":"晚上好"},"rendered":"","updatedAt":1}}}
        """.trimIndent()
        f.writeText(rewritten)
        // 刻意把 mtime 还原成原值：这条改写只能靠内容指纹被检出（不能只靠 mtime + length）。
        f.setLastModified(mtime)

        val loaded = TranslateStore.load(ctx, book)
        assertTrue("内容变了必须重新解析，不能返回快照里的旧页", loaded.containsKey(3))
        assertFalse("旧页 0 不能残留在快照结果里", loaded.containsKey(0))
    }

    @Test
    fun corruptManifestIsNotCachedAndReloadsAfterRepair() {
        val f = TranslateStore.manifest(ctx, book)
        f.parentFile?.mkdirs()
        f.writeText("{ this is not json")
        assertTrue("坏文件读出来是空表", TranslateStore.load(ctx, book).isEmpty())

        // 修好后必须能读到：解析失败的空表不能进快照，否则会一直缓存到下一次写盘。
        f.writeText(
            """
            {"schemaVersion":1,"bookKey":"$book","pages":{
              "0":{"bubbles":[{"l":0,"t":0,"r":100,"b":100,"v":false,"ja":"おはよう"}],
                   "zh":{"おはよう":"早上好"},"rendered":"","updatedAt":1}}}
            """.trimIndent(),
        )
        val loaded = TranslateStore.load(ctx, book)
        assertEquals("早上好", loaded[0]!!.zh["おはよう"])
    }
}