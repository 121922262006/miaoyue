package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 书架两个 JSON 的**解析缓存**（[ShelfGhosts.all] / [ShelfMeta.firstSeen]）。
 *
 * ## 为什么要有这一组
 * 这两个方法都在书架的 `onBindViewHolder` 里被**每本书调用一次**
 * （`ghostOf` / `isNewOf` 两个 lambda，见 `LibraryActivity:431-435`）。
 * 原来它们**每次调用都 `readText()` + JSON 解析一遍**，全在主线程：
 * 500 本的书架滚一屏 = 几百次文件读。
 *
 * `ShelfMeta.all()` 早在 2026-10-11 就加了 (mtime, size) 缓存，这两个漏了 ——
 * 同一个问题漏了另外两个文件。
 *
 * ## 这一组守什么
 * 1. 缓存**真的生效**（第二次读返回同一个 Map 实例，没有重新解析）；
 * 2. 但**写入后必须立刻可见** —— `AtomicWrite` 是 delete + rename，
 *    同一毫秒内 mtime/size 可能完全不变，光靠 (mtime, size) 校验会读到旧快照。
 *    这是缓存最容易埋的坑（`ShelfMeta.save` 的注释里就写着）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShelfCacheTest {

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    private fun ghost(id: String) = ShelfGhosts.Ghost(
        id = id, title = "T-$id", kind = "ZIP", pageCount = 3,
        bytes = 100L, addedAt = 1L, originUri = "u",
    )

    // ------------------------------------------------------------------
    //  ShelfGhosts
    // ------------------------------------------------------------------

    @Test
    fun ghostIsVisibleImmediatelyAfterRestore() {
        val c = ctx()
        ShelfGhosts.restore(c, ghost("g1"), "k1")
        // ★ 关键：写入后的**第一次**读必须命中新内容，不能拿到空缓存
        assertTrue(
            "restore 之后立刻 contains 必须为 true（AtomicWrite 同毫秒 mtime 不变）",
            ShelfGhosts.contains(c, "k1")
        )
        assertNotNull("get 也应拿到同一条", ShelfGhosts.get(c, "k1"))
    }

    @Test
    fun ghostCacheIsReusedAcrossReads() {
        val c = ctx()
        ShelfGhosts.restore(c, ghost("g1"), "k1")
        val m1 = ShelfGhosts.all(c)
        val m2 = ShelfGhosts.all(c)
        // 同一个实例 = 第二次没重新解析（这才是"缓存生效"的判据）
        assertSame("第二次 all() 应命中缓存，不该重新解析文件", m1, m2)
    }

    @Test
    fun ghostWriteInvalidatesCache() {
        val c = ctx()
        ShelfGhosts.restore(c, ghost("g1"), "k1")
        ShelfGhosts.all(c)                       // 建缓存
        ShelfGhosts.restore(c, ghost("g2"), "k2") // 再写一条
        assertEquals("写完之后必须能看到两条", 2, ShelfGhosts.all(c).size)
        assertTrue(ShelfGhosts.contains(c, "k2"))
    }

    @Test
    fun ghostRemoveIsVisibleImmediately() {
        val c = ctx()
        ShelfGhosts.restore(c, ghost("g1"), "k1")
        ShelfGhosts.all(c)
        ShelfGhosts.remove(c, "k1")
        assertTrue("删完立刻读必须为空", ShelfGhosts.all(c).isEmpty())
    }

    // ------------------------------------------------------------------
    //  ShelfMeta.firstSeen
    // ------------------------------------------------------------------

    @Test
    fun firstSeenIsVisibleImmediatelyAfterNote() {
        val c = ctx()
        val added = ShelfMeta.noteFirstSeen(c, listOf("a", "b"))
        assertEquals(2, added)
        val m = ShelfMeta.firstSeen(c)
        assertNotNull("写完立刻读必须能看到 a", m["a"])
        assertNotNull("写完立刻读必须能看到 b", m["b"])
    }

    @Test
    fun firstSeenCacheIsReusedAcrossReads() {
        val c = ctx()
        ShelfMeta.noteFirstSeen(c, listOf("a"))
        val m1 = ShelfMeta.firstSeen(c)
        val m2 = ShelfMeta.firstSeen(c)
        assertSame("第二次 firstSeen() 应命中缓存", m1, m2)
    }

    @Test
    fun firstSeenDoesNotDuplicateKnownKeys() {
        val c = ctx()
        assertEquals(1, ShelfMeta.noteFirstSeen(c, listOf("a")))
        assertEquals("已记录的 key 不该重复记", 0, ShelfMeta.noteFirstSeen(c, listOf("a")))
        // 混合：一个新、一个旧
        assertEquals(1, ShelfMeta.noteFirstSeen(c, listOf("a", "b")))
        assertEquals(2, ShelfMeta.firstSeen(c).size)
    }

    @Test
    fun firstSeenSecondBatchIsVisible() {
        val c = ctx()
        ShelfMeta.noteFirstSeen(c, listOf("a"))
        ShelfMeta.firstSeen(c)                    // 建缓存
        ShelfMeta.noteFirstSeen(c, listOf("b"))
        val m = ShelfMeta.firstSeen(c)
        assertEquals("两批都要在", 2, m.size)
        assertNotNull(m["b"])
    }

    // ------------------------------------------------------------------
    //  指纹检查的节流（2026-10-31）
    // ------------------------------------------------------------------

    /**
     * ★ 2026-10-31：`all()` / `firstSeen()` / `ShelfGhosts.all()` 多了 `revalidate` 参数。
     * **默认 true = 老行为**（每次 stat，外部改动立刻可见，`ShelfMetaRobolectricTest`
     * 的 `externalFileChangeInvalidatesCache` / `deleteFileMakesAllEmptyAgain` 守着它）；
     * 书架 bind 路径显式传 `false`，在 400ms 窗口内直接吃缓存。
     *
     * 这条守的是节流那条路径的**边界语义**，两边都要成立：
     * - 窗口内**不重新 stat** → 外部改动看不见（省下来的就是这几百次 stat）；
     * - 窗口外必须**重新校验** → 外部改动要能看见。
     *
     * 为什么"外部改动"要单独测：本进程内的写入（`put` / `restore` / `noteFirstSeen`）
     * 都是**写完直接更新缓存**的，不受节流影响（上面几条用例已覆盖）；
     * 会被节流影响的只有"绕过 API 直接改文件"这一种情况。
     */
    @Test
    fun throttledReadKeepsCacheWithinWindowThenRevalidates() {
        val c = ctx()
        ShelfMeta.put(c, "k1", ShelfMeta.Meta(title = "旧"))
        assertEquals("旧", ShelfMeta.get(c, "k1").title)   // 建缓存，记下 checkedAt

        // 绕过 ShelfMeta 直接改文件，并保证 (mtime, size) 一定变
        val f = java.io.File(c.filesDir, "shelf_meta.json")
        f.writeText(ShelfMetaCodec.encode(mapOf("k1" to ShelfMeta.Meta(title = "新"))))
        f.setLastModified(f.lastModified() + 5_000L)

        assertEquals(
            "revalidate=false 在窗口内不该重新 stat，应仍拿到缓存里的旧值",
            "旧", ShelfMeta.get(c, "k1", revalidate = false).title
        )

        Thread.sleep(450)   // 越过 STAT_TTL_MS
        assertEquals(
            "窗口外必须重新校验，外部改动要能看见",
            "新", ShelfMeta.get(c, "k1", revalidate = false).title
        )
    }
}
