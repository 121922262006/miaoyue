package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ScrapeController.pickBest] 批量刮削自动匹配选优契约测试（纯 JVM，不碰 Activity / 网络）。
 *
 * 钉住：对同一变体的全部命中取相似度最高且达标的候选；最高分在首条/第二条/末尾都能挑中；
 * 全不达标返 null；并列取先出现者；空列表返 null；原名匹配也算命中。
 * 外层「变体依次尝试、有达标即停」仍在 `bestMatch`，不在本类覆盖。
 */
class ScrapeControllerTest {

    private fun cand(id: String, title: String, originalTitle: String = "") =
        Metadata.Candidate(source = "bangumi", id = id, title = title, originalTitle = originalTitle)

    @Test
    fun pickBest_highestScoreFirst_returnsFirst() {
        val hits = listOf(
            cand("1", "Naruto Shippuden"),
            cand("2", "One Piece"),
        )
        assertEquals("1", ScrapeController.pickBest("Naruto Shippuden", hits)?.id)
    }

    @Test
    fun pickBest_highestScoreSecond_returnsSecond() {
        val hits = listOf(
            cand("1", "One Piece"),
            cand("2", "Naruto Shippuden"),
        )
        assertEquals("2", ScrapeController.pickBest("Naruto Shippuden", hits)?.id)
    }

    @Test
    fun pickBest_highestScoreLast_returnsLast() {
        val hits = listOf(
            cand("1", "One Piece"),
            cand("2", "Naruto Boruto"),
            cand("3", "Naruto Shippuden"),
        )
        assertEquals("3", ScrapeController.pickBest("Naruto Shippuden", hits)?.id)
    }

    @Test
    fun pickBest_allBelowAccept_returnsNull() {
        val hits = listOf(
            cand("1", "Naruto Boruto"),
            cand("2", "One Piece"),
        )
        assertNull(ScrapeController.pickBest("Naruto Shippuden", hits))
    }

    @Test
    fun pickBest_tieKeepsFirstOccurrence() {
        val hits = listOf(
            cand("1", "Naruto Shippuden"),
            cand("2", "Naruto Shippuden"),
        )
        assertEquals("1", ScrapeController.pickBest("Naruto Shippuden", hits)?.id)
    }

    @Test
    fun pickBest_emptyList_returnsNull() {
        assertNull(ScrapeController.pickBest("Naruto Shippuden", emptyList()))
    }

    @Test
    fun pickBest_originalTitleMatch_picked() {
        val hits = listOf(
            cand("1", "One Piece", originalTitle = "Naruto Shippuden"),
        )
        assertEquals("1", ScrapeController.pickBest("Naruto Shippuden", hits)?.id)
    }
}
