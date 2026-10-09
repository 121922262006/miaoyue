package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 重复书判定里"该不该默认删"的那部分（纯逻辑）。
 *
 * 重点不是"能不能找出重复"，而是**不把假重复当成真重复删掉**：
 * 首图指纹会把共用封面/扉页的不同书判成一对，而删掉的是应用私有目录里的离线副本 ——
 * 原来源不在线（网盘/授权被回收）时就是**永久丢失**。所以低置信度的组必须让用户逐个确认。
 */
class DedupTest {

    private fun e(title: String, pages: Int, added: Long = 0L) = ComicCache.Entry(
        id = title,
        title = title,
        kind = "ZIP",
        pageCount = pages,
        bytes = 1000L,
        isDir = false,
        addedAt = added,
        originUri = "file:///$title.cbz",
    )

    @Test
    fun samePageCountIsConfident() {
        val keep = e("A", 24)
        val g = Dedup.Group(keep, listOf(e("B", 24) to 2, e("C", 23) to 3))
        assertTrue("页数都一样 → 高置信度，可以默认勾选", Dedup.confident(g))
    }

    @Test
    fun veryDifferentPageCountIsNotConfident() {
        // 同一张封面但页数差一倍 → 多半是两本不同的书，不能默认删
        val keep = e("A", 24)
        val g = Dedup.Group(keep, listOf(e("B", 48) to 1))
        assertFalse(Dedup.confident(g))
    }

    @Test
    fun oneBadMemberMakesTheWholeGroupUnconfident() {
        // 组里只要有一本可疑，整组都要用户确认（宁可多问，不可误删）
        val keep = e("A", 100)
        val g = Dedup.Group(keep, listOf(e("B", 100) to 1, e("C", 20) to 2))
        assertFalse(Dedup.confident(g))
    }

    @Test
    fun pagesLookSameBoundaryIsTwentyPercent() {
        // 差距按"较大的那个"算相对值：100 vs 125 = 恰好 20% → 算接近
        val keep = e("A", 100)
        assertTrue("100 vs 125 恰好 20%", Dedup.pagesLookSame(keep, e("B", 125)))
        assertTrue("反向也一样", Dedup.pagesLookSame(e("A", 125), e("B", 100)))
        // ⚠ 126 就不是 20% 了（26/126 = 20.6%）—— 用整数截断实现会把它错判成"接近"，
        //   从而少问用户一次（危险方向）。这条用例就是钉这个的。
        assertFalse("100 vs 126 超过 20%", Dedup.pagesLookSame(keep, e("B", 126)))
        assertFalse(Dedup.pagesLookSame(keep, e("B", 74)))
    }

    @Test
    fun unknownPageCountIsTreatedAsUncertain() {
        // 页数未知（0）时不参与"接近"判定 → 不默认删
        val keep = e("A", 0)
        val g = Dedup.Group(keep, listOf(e("B", 24) to 1))
        assertFalse(Dedup.confident(g))
        assertFalse(Dedup.pagesLookSame(keep, e("B", 24)))
        assertFalse(Dedup.pagesLookSame(e("A", 24), e("B", 0)))
    }

    @Test
    fun describeMarksSuspiciousEntriesAndKeepsTheKeeper() {
        val keep = e("原书", 100)
        val g = Dedup.Group(keep, listOf(e("真重复", 100) to 1, e("假重复", 30) to 2))
        val text = Dedup.describe(g)
        assertTrue("要写清保留哪本", text.contains("保留：原书"))
        assertTrue("页数接近的要标出来", text.contains("页数接近"))
        assertTrue("页数差很多的要有警告", text.contains("⚠ 页数差很多"))
    }

    @Test
    fun emptyDupListIsConfidentButUseless() {
        // 空组不该出现（findGroups 只在有 dup 时建组），但真出现了也不能崩
        val g = Dedup.Group(e("A", 10), emptyList())
        assertTrue(Dedup.confident(g))
        assertTrue(Dedup.describe(g).contains("保留：A"))
    }

    @Test
    fun thresholdMatchesPerceptualHashConvention() {
        // 阈值是与 PerceptualHash 的约定，改动要同时看那边的单测
        assertEquals(8, Dedup.THRESHOLD)
    }

    @Test
    fun confidentDupsFiltersPerBookNotPerGroup() {
        // 同一组里：一本页数一样（真重复）、一本页数差很多（共用封面的假重复）
        // → 只把前者交给批量删除，后者必须留下并告知用户
        val keep = e("A", 100)
        val real = e("B", 100)
        val fake = e("C", 20)
        val g = Dedup.Group(keep, listOf(real to 1, fake to 2))
        val sure = Dedup.confidentDups(g)
        assertEquals(1, sure.size)
        assertEquals("B", sure.first().first.title)
        // 整组层面仍然是"不确定"（有假重复），但**不该因此连真重复也不删**
        assertFalse(Dedup.confident(g))
    }

    @Test
    fun confidentDupsIsEmptyWhenNothingIsSure() {
        val g = Dedup.Group(e("A", 100), listOf(e("B", 10) to 1, e("C", 200) to 2))
        assertTrue(Dedup.confidentDups(g).isEmpty())
    }
}
