package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ShelfMeta] 合集名前置校验纯函数契约测试（纯 JVM，不碰 Context / 文件）。
 *
 * 覆盖：空名 / 空白名拒绝、新建重名拒绝、重命名到自身名忽略、重命名到他人现有合集拒绝、
 * 正常新建与重命名通过。落盘与归一分组链路不在本类覆盖（见 ShelfMetaRobolectricTest）。
 */
class ShelfMetaTest {

    @Test
    fun blankNamesAreRejected() {
        assertEquals("合集名不能为空", ShelfMeta.collectionNameError(existing = emptyList(), name = ""))
        assertEquals("合集名不能为空", ShelfMeta.collectionNameError(existing = listOf("科幻"), name = "   "))
        assertEquals("合集名不能为空", ShelfMeta.collectionNameError(existing = listOf("科幻"), name = "\t\n "))
    }

    @Test
    fun duplicateNewNameRejected() {
        val existing = listOf("科幻", "热血")
        assertEquals("已有同名合集", ShelfMeta.collectionNameError(existing, "科幻"))
        assertEquals("已有同名合集", ShelfMeta.collectionNameError(existing, "热血"))
        // 带首尾空白的同名也按重名处理
        assertEquals("已有同名合集", ShelfMeta.collectionNameError(existing, " 科幻 "))
    }

    @Test
    fun freshNewNamePasses() {
        assertNull(ShelfMeta.collectionNameError(existing = listOf("科幻"), name = "新组"))
        assertNull(ShelfMeta.collectionNameError(existing = emptyList(), name = "第一个组"))
    }

    @Test
    fun renameToSelfNameIsNoError() {
        val existing = listOf("旧名")
        assertNull(ShelfMeta.collectionNameError(existing, "旧名", self = "旧名"))
        assertNull(ShelfMeta.collectionNameError(existing, " 旧名 ", self = "旧名"))
    }

    @Test
    fun renameToOtherExistingRejected() {
        val existing = listOf("旧名", "别人")
        assertEquals(
            "已有同名合集",
            ShelfMeta.collectionNameError(existing, "别人", self = "旧名"),
        )
    }

    @Test
    fun renameToFreshNamePasses() {
        assertNull(ShelfMeta.collectionNameError(listOf("旧名"), "新名", self = "旧名"))
    }
}
