package com.dsh.comic.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.ComicCache
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 书级 key → 章级 key 的反解（2026-11-17 审核修正的回归测试）。
 *
 * ## 这个函数为什么必须存在
 * 译文按**章级** key 落盘（`TranslateRunner.storeKey`），但「清除本书译文」「自动抽术语」
 * 手上只有**书级** key（`源id|书名`）。两者之间没有文本关系 —— 在线章的 key 是缓存
 * 文件名（`<md5><ext>`）。修之前这两处直接拿书级 key 去读/删，结果是在线多章书上
 * 永远读到空、删也删不到东西，还提示「已清除 0 页」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslateStoreBookKeysTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearIndex() {
        ComicCache.replaceIndex(ctx, emptyList())
    }

    private fun entry(id: String, title: String, origin: String) = ComicCache.Entry(
        id = id,
        title = title,
        kind = "ZIP",
        pageCount = 10,
        bytes = 1L,
        isDir = false,
        addedAt = 0L,
        originUri = origin,
    )

    @Test
    fun localBookIsItsOwnChapterKey() {
        // 本地单文件书：bookKeyOf() 就是 session.comic.key，本身已是章级口径
        assertEquals(listOf("本子.cbz"), TranslateStore.chapterKeysOfBook(ctx, "本子.cbz"))
    }

    @Test
    fun onlineBookResolvesOnlyItsOwnChapters() {
        ComicCache.replaceIndex(
            ctx,
            listOf(
                entry("a1", "海贼王 · 第1话", "online:src1:http://x/1"),
                entry("a2", "海贼王 · 第2话", "online:src1:http://x/2"),
                // 同源、不同书 —— 标题前缀对不上，必须排除
                entry("b1", "火影 · 第1话", "online:src1:http://y/1"),
                // 同书、不同源 —— originUri 前缀对不上，必须排除
                entry("c1", "海贼王 · 第1话", "online:src2:http://x/1"),
            ),
        )
        assertEquals(
            listOf("a1.cbz", "a2.cbz"),
            TranslateStore.chapterKeysOfBook(ctx, "src1|海贼王"),
        )
    }

    @Test
    fun bookTitleAloneCounts() {
        // 有些入口（从书架直接开）标题就是书名本身，没有「· 章名」后缀
        ComicCache.replaceIndex(
            ctx,
            listOf(
                entry("d1", "海贼王", "online:src1:http://x/1"),
                entry("d2", "海贼王 · 第2话", "online:src1:http://x/2"),
            ),
        )
        assertEquals(
            listOf("d1.cbz", "d2.cbz"),
            TranslateStore.chapterKeysOfBook(ctx, "src1|海贼王"),
        )
    }

    @Test
    fun noCacheEntryYieldsEmptyNotTheBookKey() {
        // 空集合是**正确**答案：没有缓存条目就没有章落过盘，也就没有译文可清。
        // 这里绝不能退化成 listOf(bookKey) —— 那正是原 bug 的形状。
        assertEquals(emptyList<String>(), TranslateStore.chapterKeysOfBook(ctx, "src1|海贼王"))
    }

    @Test
    fun malformedBookKeyDegradesToItself() {
        // 末尾直接是 `|`（书名缺失）时按本地书处理，不要把后半段当书名去瞎匹配
        assertEquals(listOf("src1|"), TranslateStore.chapterKeysOfBook(ctx, "src1|"))
    }
}
