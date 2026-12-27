package com.dsh.comic

import com.dsh.comic.source.Chapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 章节级跳过（P1-7）的纯 JVM 测试。
 *
 * 最重的两条：
 * 1. **重复判定的"保留谁"**：源列表通常新章在前，重复条目（重传/不同分组）多半在后；
 *    必须保第一个，保错就是"下载了旧版本、跳过新版本"。
 * 2. **已读跳过不能把没读过的章也吞掉**：判据是"缓存 + 进度到末页"，不是"打开过"。
 */
class ChapterSkipTest {

    private fun ch(title: String, url: String = "u:$title") = Chapter(title = title, url = url)

    private fun urls(vararg cs: Chapter) = cs.map { it.url }.toHashSet()

    @Test
    fun normTitle_foldsCaseSpaceAndPunctuation() {
        assertEquals("第12话", ChapterSkip.normTitle("第 12 话！"))
        assertEquals("第12话", ChapterSkip.normTitle("第12话　"))
        assertEquals("abc", ChapterSkip.normTitle("A.B-C"))
        assertEquals("", ChapterSkip.normTitle("  ·—  "))
    }

    @Test
    fun plan_skipsReadChapters() {
        val a = ch("第1话", "u1")
        val b = ch("第2话", "u2")
        val plan = ChapterSkip.plan(
            listOf(a, b), urls(a),
            ChapterSkip.Rules(skipRead = true, skipDuplicate = false),
        )
        assertEquals(listOf(b), plan.todo)
        assertEquals(ChapterSkip.Reason.READ, plan.skipped.single().reason)
    }

    @Test
    fun plan_readRuleOffKeepsEverything() {
        val a = ch("第1话", "u1")
        val plan = ChapterSkip.plan(
            listOf(a), urls(a),
            ChapterSkip.Rules(skipRead = false, skipDuplicate = false),
        )
        assertEquals(1, plan.todo.size)
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun plan_duplicateKeepsFirst() {
        val first = ch("第3话 高清", "u1")
        val dup = ch("第 3 話 高清".replace("話", "话"), "u2")
        val plan = ChapterSkip.plan(
            listOf(first, dup), emptySet(),
            ChapterSkip.Rules(skipRead = false, skipDuplicate = true),
        )
        assertEquals("保留列表第一个（通常是最新上传的那份）", listOf(first), plan.todo)
        assertEquals(ChapterSkip.Reason.DUPLICATE, plan.skipped.single().reason)
    }

    @Test
    fun plan_duplicateDetectsAfterReadSkip() {
        // 第一份被"已读"跳过，第二份同名仍应算重复（不能因为第一份没进 keep 就放过）
        val a = ch("第1话", "u1")
        val b = ch("第 1 话", "u2")
        val plan = ChapterSkip.plan(
            listOf(a, b), urls(a),
            ChapterSkip.Rules(skipRead = true, skipDuplicate = true),
        )
        assertTrue(plan.todo.isEmpty())
        assertEquals(
            listOf(ChapterSkip.Reason.READ, ChapterSkip.Reason.DUPLICATE),
            plan.skipped.map { it.reason },
        )
    }

    @Test
    fun plan_keywordFiltersByNormalizedTitle() {
        val a = ch("公告：休刊一周")
        val b = ch("第10话")
        val plan = ChapterSkip.plan(
            listOf(a, b), emptySet(),
            ChapterSkip.Rules(skipRead = false, skipDuplicate = false, keywords = listOf("公告")),
        )
        assertEquals(listOf(b), plan.todo)
        assertEquals(ChapterSkip.Reason.KEYWORD, plan.skipped.single().reason)
    }

    @Test
    fun plan_emptyTitlesAreNotDuplicates() {
        val a = ch("", "u1")
        val b = ch("  ", "u2")
        val plan = ChapterSkip.plan(
            listOf(a, b), emptySet(),
            ChapterSkip.Rules(skipRead = false, skipDuplicate = true),
        )
        assertEquals("空标题不能被判成互为重复", 2, plan.todo.size)
    }

    @Test
    fun plan_doesNotMergeDifferentChapters() {
        // 深加工（去掉话数）会误伤的形态：第12话 与 第12.5话 必须都保留
        val a = ch("第12话")
        val b = ch("第12.5话")
        val plan = ChapterSkip.plan(
            listOf(a, b), emptySet(),
            ChapterSkip.Rules(skipRead = false, skipDuplicate = true),
        )
        assertEquals(2, plan.todo.size)
    }

    @Test
    fun summary_onlyListsNonZeroReasons() {
        val a = ch("第1话", "u1")
        val b = ch("第 1 话", "u2")
        val c = ch("公告", "u3")
        val plan = ChapterSkip.plan(
            listOf(a, b, c), urls(a),
            ChapterSkip.Rules(skipRead = true, skipDuplicate = true, keywords = listOf("公告")),
        )
        assertEquals("已跳过 3 章（已读 1 · 重复 1 · 关键词 1）", ChapterSkip.summary(plan))
        assertTrue("没跳过东西时不给文案", ChapterSkip.summary(
            ChapterSkip.plan(listOf(a), emptySet(), ChapterSkip.Rules()).let {
                ChapterSkip.Plan(it.todo, emptyList())
            }
        ).isEmpty())
    }

    /** R35：标题归一化必须与系统区域无关（土耳其区域 lowercase 会把 I 变成 ı）。 */
    @Test
    fun normTitleIsLocaleIndependent() {
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            assertEquals("bölümi", ChapterSkip.normTitle("BÖLÜM I"))
            assertEquals(ChapterSkip.normTitle("BÖLÜM I"), ChapterSkip.normTitle("bölüm i"))
        } finally {
            java.util.Locale.setDefault(old)
        }
    }
}
