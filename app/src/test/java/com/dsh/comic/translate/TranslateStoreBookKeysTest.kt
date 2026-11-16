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

    /**
     * ★ 2026-11-17（真机推翻旧结论）：这里原来造的是 `kind="ZIP", isDir=false` 的条目，
     *   期望 key = `<id>.cbz` —— **与生产形状不符**。在线章缓存走
     *   `SourceEngine.fetchChapter` → `registerDir`，落的是**目录**（`kind=FOLDER, isDir=true`），
     *   阅读器写入时 `Comic.key` 是 `<md5>`（无扩展名）；而 `keyOfEntry` 当时无条件拼
     *   `extOf(kind)` 给出 `<md5>.bin`。于是这些用例全绿、「清除本书译文」在真机上照样清 0 页。
     *
     *   现在条目类型如实反映生产，并直接断言"反解结果 == 阅读器实际写入的 key"。
     */
    private fun dirEntry(
        id: String,
        title: String,
        origin: String,
        bookTitle: String = "",
    ) = ComicCache.Entry(
        id = id,
        title = title,
        kind = "FOLDER",
        pageCount = 10,
        bytes = 1L,
        isDir = true,
        addedAt = 0L,
        originUri = origin,
        bookTitle = bookTitle,
    )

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
        // 在线章缓存是**目录型**（fetchChapter → registerDir），key 就是 md5 本身
        ComicCache.replaceIndex(
            ctx,
            listOf(
                dirEntry("a1", "海贼王 · 第1话", "online:src1:http://x/1"),
                dirEntry("a2", "海贼王 · 第2话", "online:src1:http://x/2"),
                // 同源、不同书 —— 标题前缀对不上，必须排除
                dirEntry("b1", "火影 · 第1话", "online:src1:http://y/1"),
                // 同书、不同源 —— originUri 前缀对不上，必须排除
                dirEntry("c1", "海贼王 · 第1话", "online:src2:http://x/1"),
            ),
        )
        assertEquals(
            listOf("a1", "a2"),
            TranslateStore.chapterKeysOfBook(ctx, "src1|海贼王"),
        )
    }

    @Test
    fun resolvedKeysEqualTheKeyTheReaderWritesWith() {
        // 这条是**契约**：反解出来的每个 key 必须等于 `ComicCache.toComic(ctx, e).key`
        // （阅读器 `chapterKeyOf()` 就是它）。两边口径一旦漂移，
        // 「清除本书译文 / 本页译文对照 / 术语抽取」在在线书上就会静默失效。
        val entries = listOf(
            dirEntry("d1", "海贼王 · 第1话", "online:src1:http://x/1"),
            entry("d2", "海贼王 · 第2话", "online:src1:http://x/2"),
        )
        ComicCache.replaceIndex(ctx, entries)
        // Windows 上 Robolectric 的 `Uri.fromFile().lastPathSegment` 返回整条路径，
        // 取文件名归一；真机（Linux 路径）下二者本就直接相等。
        val expected = entries.map { java.io.File(ComicCache.toComic(ctx, it).key).name }
        assertEquals(expected, TranslateStore.chapterKeysOfBook(ctx, "src1|海贼王"))
    }

    @Test
    fun bookTitleAloneCounts() {
        // 有些入口（从书架直接开）标题就是书名本身，没有「· 章名」后缀
        ComicCache.replaceIndex(
            ctx,
            listOf(
                dirEntry("d1", "海贼王", "online:src1:http://x/1"),
                dirEntry("d2", "海贼王 · 第2话", "online:src1:http://x/2"),
            ),
        )
        assertEquals(
            listOf("d1", "d2"),
            TranslateStore.chapterKeysOfBook(ctx, "src1|海贼王"),
        )
    }

    @Test
    fun bookTitleFieldSeparatesPrefixSiblingBooks() {
        // ★ 2026-11-17 真机复现：两本书书名互为前缀时，靠标题猜必误伤 ——
        //   清《本地测试漫画》会把《本地测试漫画 · 番外》的译文一起删掉（真机上确认过）。
        //   缓存时记了 bookTitle 之后，精确比对就不会跨书。
        ComicCache.replaceIndex(
            ctx,
            listOf(
                dirEntry("a1", "本地测试漫画 · 第1话", "online:s1:http://x/1", "本地测试漫画"),
                dirEntry("a2", "本地测试漫画 · 第6话", "online:s1:http://x/6", "本地测试漫画"),
                dirEntry(
                    "b1", "本地测试漫画 · 番外 · 番外1", "online:s1:http://y/1",
                    "本地测试漫画 · 番外",
                ),
            ),
        )
        assertEquals(
            listOf("a1", "a2"),
            TranslateStore.chapterKeysOfBook(ctx, "s1|本地测试漫画"),
        )
        assertEquals(
            listOf("b1"),
            TranslateStore.chapterKeysOfBook(ctx, "s1|本地测试漫画 · 番外"),
        )
    }

    @Test
    fun legacyEntryWithoutBookTitleFallsBackToTitlePrefix() {
        // 升级前缓存的条目没有 bookTitle，只能靠标题前缀猜。
        // 这里把**已知的降级行为**钉住：老条目上《X》的清除会连带《X · 番外》。
        // 一旦哪天改了判据，这条会红，提醒同步更新文档里的"已知降级"说明。
        ComicCache.replaceIndex(
            ctx,
            listOf(
                dirEntry("a1", "本地测试漫画 · 第1话", "online:s1:http://x/1"),
                dirEntry("b1", "本地测试漫画 · 番外 · 番外1", "online:s1:http://y/1"),
            ),
        )
        assertEquals(
            listOf("a1", "b1"),
            TranslateStore.chapterKeysOfBook(ctx, "s1|本地测试漫画"),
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
