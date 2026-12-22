package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [LibraryA11y.coverDescription] 的纯 JVM 测试：核对各状态后缀的拼装与空标题兜底。
 */
class LibraryA11yTest {

    @Test
    fun normalBookDescriptionIsJustTitle() {
        assertEquals(
            "火影忍者",
            LibraryA11y.coverDescription("火影忍者", isPrivate = false, isNew = false, badgeText = "", isGhost = false),
        )
    }

    @Test
    fun privateBookAppendsPrivateMarker() {
        assertEquals(
            "火影忍者，私密",
            LibraryA11y.coverDescription("火影忍者", isPrivate = true, isNew = false, badgeText = "", isGhost = false),
        )
    }

    @Test
    fun newBookAppendsNewMarker() {
        assertEquals(
            "某漫画，新书",
            LibraryA11y.coverDescription("某漫画", isPrivate = false, isNew = true, badgeText = "", isGhost = false),
        )
    }

    @Test
    fun ghostBoxAppendsNoOfflineCopyMarker() {
        assertEquals(
            "某漫画，无离线副本",
            LibraryA11y.coverDescription("某漫画", isPrivate = false, isNew = false, badgeText = "", isGhost = true),
        )
    }

    @Test
    fun badgeTextIsIncluded() {
        assertEquals(
            "某漫画，已读",
            LibraryA11y.coverDescription("某漫画", isPrivate = false, isNew = false, badgeText = "已读", isGhost = false),
        )
        assertEquals(
            "某漫画，12/40",
            LibraryA11y.coverDescription("某漫画", isPrivate = false, isNew = false, badgeText = "12/40", isGhost = false),
        )
    }

    @Test
    fun emptyTitleFallsBackToUnnamed() {
        assertEquals(
            "未命名",
            LibraryA11y.coverDescription("  ", isPrivate = false, isNew = false, badgeText = "", isGhost = false),
        )
    }

    @Test
    fun displayTitleKeepsNormalTitle() {
        assertEquals("火影忍者", LibraryA11y.displayTitle("火影忍者"))
    }

    @Test
    fun displayTitleTrimsSurroundingSpaces() {
        assertEquals("火影", LibraryA11y.displayTitle("  火影  "))
    }

    @Test
    fun displayTitleBlankFallsBackToUnnamed() {
        assertEquals("未命名", LibraryA11y.displayTitle(""))
        assertEquals("未命名", LibraryA11y.displayTitle("   \t"))
    }

    @Test
    fun updateLineNormalTitleWithoutLabel() {
        assertEquals("《火影忍者》", LibraryA11y.formatUpdateLine("火影忍者", null))
    }

    @Test
    fun updateLineAppendsLabelInParentheses() {
        assertEquals("《火影忍者》（预计周三）", LibraryA11y.formatUpdateLine("火影忍者", "预计周三"))
    }

    @Test
    fun updateLineBlankTitleFallsBackToUnnamed() {
        assertEquals("《未命名》", LibraryA11y.formatUpdateLine("", null))
        assertEquals("《未命名》（预计周三）", LibraryA11y.formatUpdateLine("  ", "预计周三"))
    }

    @Test
    fun updateLineBlankLabelDropsParentheses() {
        assertEquals("《火影忍者》", LibraryA11y.formatUpdateLine("火影忍者", "   "))
    }

    @Test
    fun combinationMarkersAssembledInOrder() {
        assertEquals(
            "标题，私密，新书，无离线副本，12/40",
            LibraryA11y.coverDescription(
                title = "标题",
                isPrivate = true,
                isNew = true,
                badgeText = "12/40",
                isGhost = true,
            ),
        )
    }

    @Test
    fun blankBadgeTextIsOmitted() {
        assertEquals(
            "某漫画",
            LibraryA11y.coverDescription("某漫画", isPrivate = false, isNew = false, badgeText = "   ", isGhost = false),
        )
        // 多选态（勾选态由调用处过滤为空串）：封面描述不混入「✓ 已选 / 未选」
        assertEquals(
            "某漫画",
            LibraryA11y.coverDescription("某漫画", isPrivate = false, isNew = false, badgeText = "", isGhost = false),
        )
    }

    // ---------- v0.13.459：自定义行 contentDescription ----------

    @Test
    fun rowDescriptionJoinsTitleAndValue() {
        assertEquals("本地翻译模型，Qwen2.5 1.5B · 已就绪", LibraryA11y.rowDescription("本地翻译模型", "Qwen2.5 1.5B · 已就绪"))
    }

    @Test
    fun rowDescriptionOmitsBlankValue() {
        assertEquals("新增配置", LibraryA11y.rowDescription("新增配置", null))
        assertEquals("新增配置", LibraryA11y.rowDescription("新增配置", "   "))
    }

    @Test
    fun rowDescriptionFallsBackWhenTitleBlank() {
        assertEquals("未命名，值", LibraryA11y.rowDescription("  ", "值"))
    }
}
