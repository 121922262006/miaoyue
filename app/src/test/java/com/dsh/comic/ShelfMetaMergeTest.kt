package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架元数据换 key 合并（纯函数，不依赖 Android）。
 *
 * 覆盖：置顶标记随合集/标签一起在扫描态 ↔ 缓存态之间搬运；只带置顶的条目
 * 不算空记录；两边都空仍然落盘删除。
 */
class ShelfMetaMergeTest {

    @Test
    fun pinFromSourceSurvivesWhenTargetEmpty() {
        val merged = ShelfMetaMerge.decide(
            ShelfMeta.Meta(pinned = true, collection = "热血"),
            ShelfMeta.Meta(),
        ).merged
        assertTrue(merged?.pinned == true)
        assertEquals("热血", merged?.collection)
    }

    @Test
    fun pinTargetKeptWhenSourceUnpinned() {
        val merged = ShelfMetaMerge.decide(
            ShelfMeta.Meta(collection = "公开组"),
            ShelfMeta.Meta(pinned = true),
        ).merged
        assertTrue(merged?.pinned == true)
        assertEquals("公开组", merged?.collection)
    }

    @Test
    fun pinOnlyEntryIsNotDroppedByMerge() {
        val r = ShelfMetaMerge.decide(ShelfMeta.Meta(pinned = true), ShelfMeta.Meta())
        assertTrue("只带置顶的条目不算空记录", r.merged != null)
        assertTrue(r.merged?.pinned == true)
    }

    @Test
    fun bothPlainEmptyStillDrops() {
        val r = ShelfMetaMerge.decide(ShelfMeta.Meta(), ShelfMeta.Meta())
        assertNull("两边都空 → 两个键都不留", r.merged)
    }
}
