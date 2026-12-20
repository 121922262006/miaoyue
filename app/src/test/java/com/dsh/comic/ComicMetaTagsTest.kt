package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ComicMeta.parseComicInfoTags] / [ComicMeta.parseManualTags] / [ComicMeta.mergeTags]
 * 的纯 JVM 测试：拆分去空去重、大小写不敏感去重、已有标签保留追加、斜杠不拆碎。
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

    @Test
    fun slashIsNotTreatedAsDelimiter() {
        val tags = ComicMeta.parseComicInfoTags(genre = "", tags = "Action/Adventure, Sci-Fi/Comedy")
        assertEquals(listOf("Action/Adventure", "Sci-Fi/Comedy"), tags)
    }

    @Test
    fun manualTagsSplitByCommaEnumerationSemicolon() {
        val tags = ComicMeta.parseManualTags("动作, 科幻；机甲、恋爱;悬疑")
        assertEquals(listOf("动作", "科幻", "机甲", "恋爱", "悬疑"), tags)
    }

    @Test
    fun manualTagsTrimWhitespaceAndDropBlanks() {
        val tags = ComicMeta.parseManualTags("  日常 ,  ，\t、 ,治愈 ")
        assertEquals(listOf("日常", "治愈"), tags)
    }

    @Test
    fun manualTagsDedupCaseInsensitivelyKeepingFirstCasing() {
        val tags = ComicMeta.parseManualTags("Action, action, ACTION")
        assertEquals(listOf("Action"), tags)
    }

    @Test
    fun manualTagsBlankInputReturnsEmptyList() {
        assertTrue(ComicMeta.parseManualTags("   ").isEmpty())
        assertTrue(ComicMeta.parseManualTags("").isEmpty())
    }

    @Test
    fun manualTagsAlsoSplitByHalfAndFullWidthPipe() {
        val tags = ComicMeta.parseManualTags("A | B｜C")
        assertEquals(listOf("A", "B", "C"), tags)
    }
}
