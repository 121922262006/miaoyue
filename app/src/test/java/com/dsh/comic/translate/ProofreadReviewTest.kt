package com.dsh.comic.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R97 校对面板纯逻辑单测（纯 JVM，无 Android / Robolectric 依赖）。 */
class ProofreadReviewTest {

    @Test
    fun statusSeparatesMissingSuspectAndOk() {
        assertEquals(ProofreadReview.STATUS_MISSING, ProofreadReview.statusOf("おはよう", "  "))
        assertEquals(ProofreadReview.STATUS_SUSPECT, ProofreadReview.statusOf("おはよう", "拿着の东西"))
        assertEquals(ProofreadReview.STATUS_SUSPECT, ProofreadReview.statusOf("おはよう", " おはよう "))
        assertEquals(ProofreadReview.STATUS_OK, ProofreadReview.statusOf("おはよう", "早上好"))
    }

    @Test
    fun reasonsDoNotFalsePositiveOnMiddleDotOrEllipsis() {
        // 中文译名间隔号「・」不算假名残留
        assertEquals(ProofreadReview.STATUS_OK, ProofreadReview.statusOf("スターク", "艾达伍德・斯塔克"))
        // 漫画对白常见的纯省略号/语气词不误判
        assertEquals(ProofreadReview.STATUS_OK, ProofreadReview.statusOf("……", "……"))
        // 多条原因同时命中时全部列出
        val both = ProofreadReview.reasons("おはよう", "おはよう")
        assertTrue(both.contains("与原文相同"))
        assertTrue(both.isEmpty().not())
        assertEquals(listOf("未译出"), ProofreadReview.reasons("おはよう", ""))
        assertEquals(emptyList<String>(), ProofreadReview.reasons("おはよう", "早上好"))
    }

    @Test
    fun lengthBlowupAndKanaHintsAreNonBlockingLabels() {
        val longJa = "なに"
        val longZh = "这是一段明显超出正常长度范围的机器翻译加戏内容超过阈值很多很多字"
        assertEquals(ProofreadReview.STATUS_SUSPECT, ProofreadReview.statusOf(longJa, longZh))
        assertEquals(listOf("译文异常偏长"), ProofreadReview.reasons(longJa, longZh))
        // 残留假名原因文案明确
        assertEquals(listOf("疑似残留假名"), ProofreadReview.reasons("コーラ", "喝可乐です"))
    }

    @Test
    fun summaryAndTitleAndHintTrackCounts() {
        val pairs = listOf(
            "あ" to "啊",
            "い" to "",
            "う" to "う",
            "え" to "诶",
        )
        val s = ProofreadReview.summary(pairs)
        assertEquals(4, s.total)
        assertEquals(1, s.missing)
        assertEquals(1, s.suspect)
        assertEquals(2, s.needsReview)
        assertEquals(2, s.ok)
        assertEquals("本页译文 · 4 条（1 条没译出、1 条待复核）", ProofreadReview.titleText(pairs))
        assertEquals("待译 1 · 待复核 1 · 共 4 条（点击译文修改，长按复制）", ProofreadReview.hintText(pairs))
        // 全部改好后标题恢复原口径
        val fixed = listOf("あ" to "啊", "い" to "咦", "う" to "呜", "え" to "诶")
        assertEquals("本页译文 · 4 条", ProofreadReview.titleText(fixed))
        assertEquals(0, ProofreadReview.summary(fixed).needsReview)
    }

    @Test
    fun nextReviewIndexWrapsAndSkipsCurrent() {
        val pairs = listOf(
            "a" to "好",
            "b" to "",
            "c" to "行",
            "d" to "の",
            "e" to "妥",
        )
        // 索引 1 修改后仍在待校对（此处测试通用跳转）：从 0 出发下一个待处理是 1，从 1 出发跳到 3
        assertEquals(1, ProofreadReview.nextReviewIndex(pairs, 0))
        assertEquals(3, ProofreadReview.nextReviewIndex(pairs, 1))
        // 末尾回绕到 1（跳过 fromIndex 自身 3）
        assertEquals(1, ProofreadReview.nextReviewIndex(pairs, 3))
        // 只有自身待校对时不原地打转
        val oneBad = listOf("a" to "好", "b" to "")
        assertEquals(-1, ProofreadReview.nextReviewIndex(oneBad, 1))
        assertEquals(-1, ProofreadReview.nextReviewIndex(listOf("a" to "好"), 0))
        assertEquals(-1, ProofreadReview.nextReviewIndex(emptyList(), 0))
        // 负起点安全回绕
        assertEquals(1, ProofreadReview.nextReviewIndex(pairs, -1))
    }

    @Test
    fun firstReviewAndPrevNextAndUnchanged() {
        assertEquals(1, ProofreadReview.firstReviewIndex(listOf("a" to "好", "b" to "", "c" to "行")))
        assertEquals(0, ProofreadReview.firstReviewIndex(listOf("a" to "好", "b" to "行")))
        assertEquals(-1, ProofreadReview.firstReviewIndex(emptyList()))

        assertEquals(0, ProofreadReview.nextIndex(3, 2))
        assertEquals(2, ProofreadReview.prevIndex(3, 0))
        assertEquals(-1, ProofreadReview.nextIndex(0, 0))
        assertEquals(-1, ProofreadReview.prevIndex(0, 0))

        assertTrue(ProofreadReview.isUnchanged(" 早上好 ", "早上好"))
        assertFalse(ProofreadReview.isUnchanged("早上好", "早安"))
    }
}
