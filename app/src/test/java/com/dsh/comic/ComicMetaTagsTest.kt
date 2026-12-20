package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ComicMeta.parseComicInfoTags] / [ComicMeta.mergeTags] 的纯 JVM 测试：
 * 拆分去空去重、大小写不敏感去重、已有标签保留追加。
 */
class ComicMetaTagsTest {

    @Test
    fun splitsTagsByCommaEnumerationSemicolonAndDedup() {
        val tags = ComicMeta.parseComicInfoTags(
            genre = "动作, 科幻；机甲、恋爱",
            tags = "Action，Drama; Slice of Life",
        )
        assertEquals(
            listOf("动作", "科幻", "机甲", "恋爱", "Action", "Drama", "Slice of Life"),
            tags,
        )
    }

    @Test
    fun dedupIsCaseInsensitiveKeepingFirstCasing() {
        val tags = ComicMeta.parseComicInfoTags("", "Action, action, ACTION")
        assertEquals(listOf("Action"), tags)
    }

    @Test
    fun mergeKeepsExistingTagsAndAppendsNewOnes() {
        val merged = ComicMeta.mergeTags(
            existing = listOf("动作", "科幻"),
            incoming = listOf("科幻", "机甲", "恋爱"),
        )
        assertEquals(listOf("动作", "科幻", "机甲", "恋爱"), merged)
    }

    @Test
    fun mergeDoesNotDuplicateExistingCaseInsensitively() {
        val merged = ComicMeta.mergeTags(
            existing = listOf("Action"),
            incoming = listOf("action"),
        )
        assertEquals(listOf("Action"), merged)
    }

    @Test
    fun emptyIncomingLeavesExistingUntouched() {
        val existing = listOf("动作", "科幻")
        val merged = ComicMeta.mergeTags(existing, emptyList())
        assertEquals(existing, merged)
    }

    @Test
    fun blankGenreAndTagsProduceEmptyList() {
        val tags = ComicMeta.parseComicInfoTags("  ", ";\t")
        assertTrue(tags.isEmpty())
    }

    @Test
    fun genreAndTagsAreCombined() {
        val tags = ComicMeta.parseComicInfoTags(genre = "奇幻", tags = "冒险, 喜剧")
        assertEquals(listOf("奇幻", "冒险", "喜剧"), tags)
    }
}
