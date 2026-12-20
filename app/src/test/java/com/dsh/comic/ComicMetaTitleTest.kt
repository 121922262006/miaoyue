package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ComicMeta.backfillTitle] 的纯 JVM 测试：ComicInfo 规范标题只在「仍是文件名占位、
 * 且用户没手改」时回填索引；手改标题与空规范名不动。
 */
class ComicMetaTitleTest {

    @Test
    fun placeholderTitleIsBackfilledWithInfoTitle() {
        val backfill = ComicMeta.backfillTitle(
            entryTitle = "[汉化组] 第01话",
            shelfTitle = "",
            sourceName = "[汉化组] 第01话",
            infoTitle = "  幽灵恋人 ",
        )
        assertEquals("去空白后回填规范名", "幽灵恋人", backfill)
    }

    @Test
    fun userRenamedTitleIsNotOverwritten() {
        val backfill = ComicMeta.backfillTitle(
            entryTitle = "我的收藏名",
            shelfTitle = "",
            sourceName = "[汉化组] 第01话",
            infoTitle = "幽灵恋人",
        )
        assertNull("索引标题已被手改，不能回填覆盖", backfill)
    }

    @Test
    fun shelfMetaOverrideIsNotOverwritten() {
        val backfill = ComicMeta.backfillTitle(
            entryTitle = "[汉化组] 第01话",
            shelfTitle = "用户在书架上改的显示名",
            sourceName = "[汉化组] 第01话",
            infoTitle = "幽灵恋人",
        )
        assertNull("ShelfMeta 有手改覆盖值时不动索引", backfill)
    }

    @Test
    fun blankInfoTitleIsIgnored() {
        val backfill = ComicMeta.backfillTitle(
            entryTitle = "[汉化组] 第01话",
            shelfTitle = "",
            sourceName = "[汉化组] 第01话",
            infoTitle = "   ",
        )
        assertNull("规范名为空时不回填", backfill)
    }

    @Test
    fun emptyEntryTitleIsBackfilled() {
        val backfill = ComicMeta.backfillTitle(
            entryTitle = "",
            shelfTitle = "",
            sourceName = "[汉化组] 第01话",
            infoTitle = "幽灵恋人",
        )
        assertEquals("索引标题为空也按占位处理并回填", "幽灵恋人", backfill)
    }

    @Test
    fun alreadyMatchingTitleIsIdempotent() {
        val backfill = ComicMeta.backfillTitle(
            entryTitle = "幽灵恋人",
            shelfTitle = "",
            sourceName = "[汉化组] 第01话",
            infoTitle = "幽灵恋人",
        )
        assertEquals("已是规范名：返回同值，重复写入不产生变化", "幽灵恋人", backfill)
    }
}
