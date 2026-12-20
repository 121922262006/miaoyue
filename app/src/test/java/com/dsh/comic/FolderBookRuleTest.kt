package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FolderBookRule] 目录算书规则边界矩阵（纯 JVM，不碰 File / 扫描器）。
 *
 * 钉住两条规则：图片数 < [FolderBookRule.MIN_IMAGES] 不算书；达标但存在像书子目录
 * 让位给子目录。阈值边界 7 / 8 与子目录标志组合逐一覆盖。
 */
class FolderBookRuleTest {

    @Test
    fun isBookFolder_belowThresholdNotABook() {
        assertFalse(FolderBookRule.isBookFolder(0, false))
        assertFalse(FolderBookRule.isBookFolder(7, false))
        assertFalse(FolderBookRule.isBookFolder(-1, false))
    }

    @Test
    fun isBookFolder_atThresholdWithoutSubdirIsBook() {
        assertTrue(FolderBookRule.isBookFolder(FolderBookRule.MIN_IMAGES, false))
    }

    @Test
    fun isBookFolder_atThresholdWithBookLikeSubdirYieldsToSubdir() {
        assertFalse(FolderBookRule.isBookFolder(FolderBookRule.MIN_IMAGES, true))
        assertFalse(FolderBookRule.isBookFolder(50, true))
    }

    @Test
    fun looksLikeBook_thresholdBoundary() {
        assertFalse(FolderBookRule.looksLikeBook(0))
        assertFalse(FolderBookRule.looksLikeBook(FolderBookRule.MIN_IMAGES - 1))
        assertTrue(FolderBookRule.looksLikeBook(FolderBookRule.MIN_IMAGES))
        assertTrue(FolderBookRule.looksLikeBook(9))
        assertFalse(FolderBookRule.looksLikeBook(-1))
    }
}
