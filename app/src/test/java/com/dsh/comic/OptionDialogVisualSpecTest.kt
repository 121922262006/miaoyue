package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [OptionDialogVisualSpec] 纯 JVM 单测（R127，零 Android 依赖、零 Robolectric）。 */
class OptionDialogVisualSpecTest {

    @Test
    fun bookmarkLabelWithoutFractionKeepsOriginalText() {
        assertEquals("第 1 页", OptionDialogVisualSpec.bookmarkLabel(0, 0f, 5))
        assertEquals("第 40 页", OptionDialogVisualSpec.bookmarkLabel(39, 0.004f, 0))
        assertFalse(OptionDialogVisualSpec.bookmarkLabel(0, 0f, 5).contains("约"))
    }

    @Test
    fun bookmarkLabelFormatsPercentAndCurrentSuffix() {
        assertEquals(
            "第 3 页 · 约 46%（当前页）",
            OptionDialogVisualSpec.bookmarkLabel(2, 0.456f, 2),
        )
        assertEquals(
            "第 3 页 · 约 46%",
            OptionDialogVisualSpec.bookmarkLabel(2, 0.456f, 0),
        )
    }

    @Test
    fun bookmarkLabelHandlesNonFiniteAndNegativeFractions() {
        assertEquals("第 1 页", OptionDialogVisualSpec.bookmarkLabel(0, Float.NaN, 3))
        assertEquals("第 1 页", OptionDialogVisualSpec.bookmarkLabel(0, Float.POSITIVE_INFINITY, 3))
        assertEquals("第 1 页", OptionDialogVisualSpec.bookmarkLabel(0, Float.NEGATIVE_INFINITY, 3))
        assertEquals("第 1 页", OptionDialogVisualSpec.bookmarkLabel(0, -0.25f, 3))
    }

    @Test
    fun isCurrentBookmarkRequiresNonNegativeEqualPages() {
        assertTrue(OptionDialogVisualSpec.isCurrentBookmark(0, 0))
        assertTrue(OptionDialogVisualSpec.isCurrentBookmark(7, 7))
        assertFalse(OptionDialogVisualSpec.isCurrentBookmark(2, 3))
        assertFalse(OptionDialogVisualSpec.isCurrentBookmark(-1, -1))
        assertFalse(OptionDialogVisualSpec.isCurrentBookmark(0, -1))
    }

    @Test
    fun longPressIconKeyMapsBookmarkSaveColorizeAndJump() {
        assertEquals(OptionDialogVisualSpec.ICON_BOOKMARK_OFF, OptionDialogVisualSpec.longPressIconKey("取消本页书签"))
        assertEquals(OptionDialogVisualSpec.ICON_BOOKMARK_ON, OptionDialogVisualSpec.longPressIconKey("加入页级书签"))
        assertEquals(OptionDialogVisualSpec.ICON_BOOKMARK_ON, OptionDialogVisualSpec.longPressIconKey("书签列表（3）"))
        assertEquals(OptionDialogVisualSpec.ICON_SAVE, OptionDialogVisualSpec.longPressIconKey("保存这一页"))
        assertEquals(OptionDialogVisualSpec.ICON_PALETTE, OptionDialogVisualSpec.longPressIconKey("AI 上色预览（这一页）"))
        assertEquals(OptionDialogVisualSpec.ICON_JUMP, OptionDialogVisualSpec.longPressIconKey("跳到第 N 页（共 40 页）"))
    }

    @Test
    fun longPressIconKeyMapsToggleTranslateAndFallback() {
        assertEquals(OptionDialogVisualSpec.ICON_PAUSE, OptionDialogVisualSpec.longPressIconKey("关闭自动翻页"))
        assertEquals(OptionDialogVisualSpec.ICON_PLAY, OptionDialogVisualSpec.longPressIconKey("自动翻页（15 秒）"))
        assertEquals(OptionDialogVisualSpec.ICON_EYE, OptionDialogVisualSpec.longPressIconKey("对比原图（临时关闭画质增强）"))
        assertEquals(OptionDialogVisualSpec.ICON_EYE, OptionDialogVisualSpec.longPressIconKey("退出原图对比（恢复画质增强）"))
        assertEquals(OptionDialogVisualSpec.ICON_PAIRING, OptionDialogVisualSpec.longPressIconKey("调整本章配页…"))
        assertEquals(OptionDialogVisualSpec.ICON_DUPLICATE, OptionDialogVisualSpec.longPressIconKey("检查重复页"))
        assertEquals(OptionDialogVisualSpec.ICON_TRANSLATE, OptionDialogVisualSpec.longPressIconKey("翻译整本（第 1 页起）"))
        assertEquals(OptionDialogVisualSpec.ICON_EXPORT, OptionDialogVisualSpec.longPressIconKey("导出本章译文（给 PC 精修）"))
        assertEquals(OptionDialogVisualSpec.ICON_IMPORT, OptionDialogVisualSpec.longPressIconKey("导入本章译文（PC 回传）"))
        assertEquals(OptionDialogVisualSpec.ICON_DELETE, OptionDialogVisualSpec.longPressIconKey("清除本书译文（可重翻）"))
        assertEquals(OptionDialogVisualSpec.ICON_CLOUD, OptionDialogVisualSpec.longPressIconKey("切换云端配置（Sakura）"))
        assertEquals(OptionDialogVisualSpec.ICON_PROOFREAD, OptionDialogVisualSpec.longPressIconKey("本页译文对照 / 术语"))
        assertEquals(OptionDialogVisualSpec.ICON_MORE, OptionDialogVisualSpec.longPressIconKey(""))
        assertEquals(OptionDialogVisualSpec.ICON_MORE, OptionDialogVisualSpec.longPressIconKey("未来新增动作"))
        assertEquals(24, OptionDialogVisualSpec.ALL_ICON_KEYS.size)
        assertTrue(OptionDialogVisualSpec.ALL_ICON_KEYS.none { it.isBlank() })
    }

    @Test
    fun cloudProfileLabelAndSelectionReplacePrefixColumn() {
        assertEquals("Sakura  ·  sakura-14b", OptionDialogVisualSpec.cloudProfileLabel("Sakura", "sakura-14b"))
        assertTrue(OptionDialogVisualSpec.cloudProfileSelected(1, 1))
        assertFalse(OptionDialogVisualSpec.cloudProfileSelected(0, 1))
        assertFalse(OptionDialogVisualSpec.cloudProfileSelected(0, -1))
        assertFalse(OptionDialogVisualSpec.cloudProfileSelected(-1, -1))
    }

    @Test
    fun batchMoreIconKeyReflectsPrivacyDirection() {
        assertEquals(OptionDialogVisualSpec.ICON_COLLECTION, OptionDialogVisualSpec.batchMoreIconKey(0, true))
        assertEquals(OptionDialogVisualSpec.ICON_LOCK, OptionDialogVisualSpec.batchMoreIconKey(1, true))
        assertEquals(OptionDialogVisualSpec.ICON_LOCK_OPEN, OptionDialogVisualSpec.batchMoreIconKey(1, false))
        assertEquals(OptionDialogVisualSpec.ICON_SCRAPE, OptionDialogVisualSpec.batchMoreIconKey(2, false))
        assertEquals(OptionDialogVisualSpec.ICON_EXPORT, OptionDialogVisualSpec.batchMoreIconKey(3, false))
        assertEquals(OptionDialogVisualSpec.ICON_MORE, OptionDialogVisualSpec.batchMoreIconKey(-1, true))
        assertEquals(OptionDialogVisualSpec.ICON_MORE, OptionDialogVisualSpec.batchMoreIconKey(4, true))
    }

    @Test
    fun exportFormatIconKeySeparatesArchiveAndFolder() {
        assertEquals(OptionDialogVisualSpec.ICON_ARCHIVE, OptionDialogVisualSpec.exportFormatIconKey(0))
        assertEquals(OptionDialogVisualSpec.ICON_ARCHIVE, OptionDialogVisualSpec.exportFormatIconKey(1))
        assertEquals(OptionDialogVisualSpec.ICON_FOLDER, OptionDialogVisualSpec.exportFormatIconKey(2))
        assertEquals(OptionDialogVisualSpec.ICON_MORE, OptionDialogVisualSpec.exportFormatIconKey(3))
    }

    @Test
    fun exportTargetIconKeyCoversShareArchiveAndFolder() {
        assertEquals(OptionDialogVisualSpec.ICON_SHARE, OptionDialogVisualSpec.exportTargetIconKey(0))
        assertEquals(OptionDialogVisualSpec.ICON_ARCHIVE, OptionDialogVisualSpec.exportTargetIconKey(1))
        assertEquals(OptionDialogVisualSpec.ICON_ARCHIVE, OptionDialogVisualSpec.exportTargetIconKey(2))
        assertEquals(OptionDialogVisualSpec.ICON_FOLDER, OptionDialogVisualSpec.exportTargetIconKey(3))
        assertEquals(OptionDialogVisualSpec.ICON_MORE, OptionDialogVisualSpec.exportTargetIconKey(99))
    }
}
