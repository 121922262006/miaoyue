package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R66：发现页书源变化签名（搜漫画/推荐区重建判定）纯逻辑测试。 */
class DiscoverSourceSignatureTest {

    @Test
    fun firstBuildAlwaysNeedsRebuild() {
        val now = DiscoverSourceSignature.of(0, emptyList())
        assertTrue(DiscoverSourceSignature.changed(null, now))
    }

    @Test
    fun identicalInputsDoNotRebuild() {
        val a = DiscoverSourceSignature.of(342, listOf("a", "b", "c"), "applied=342")
        val b = DiscoverSourceSignature.of(342, listOf("a", "b", "c"), "applied=342")
        assertFalse(DiscoverSourceSignature.changed(a, b))
    }

    @Test
    fun firstBuiltinImportZeroTo342Rebuilds() {
        // 真机现象：空书源进发现页（0 条）→ 在线漫画页导入 342 条 → 返回发现页必须重建。
        val empty = DiscoverSourceSignature.of(0, emptyList(), "")
        val imported = DiscoverSourceSignature.of(342, (0 until 342).map { "builtin_$it" }, "applied=342")
        assertTrue(DiscoverSourceSignature.changed(empty, imported))
        assertNotEquals(empty, imported)
    }

    @Test
    fun enablingOrDisablingSourceRebuilds() {
        val before = DiscoverSourceSignature.of(3, listOf("a", "b"))
        val after = DiscoverSourceSignature.of(3, listOf("a", "b", "c"))
        assertTrue(DiscoverSourceSignature.changed(before, after))
    }

    @Test
    fun deletingSourceChangesTotalCount() {
        val before = DiscoverSourceSignature.of(3, listOf("a", "b", "c"))
        val after = DiscoverSourceSignature.of(2, listOf("a", "b"))
        assertTrue(DiscoverSourceSignature.changed(before, after))
    }

    @Test
    fun idOrderAndDuplicatesAreNormalized() {
        val a = DiscoverSourceSignature.of(2, listOf("b", "a"))
        val b = DiscoverSourceSignature.of(2, listOf("a", "b", "a"))
        assertFalse(DiscoverSourceSignature.changed(a, b))
    }

    @Test
    fun builtinStateTokenChangeRebuildsEvenIfCountsSame() {
        val before = DiscoverSourceSignature.of(342, listOf("a"), "snapshot=1")
        val after = DiscoverSourceSignature.of(342, listOf("a"), "snapshot=2")
        assertTrue(DiscoverSourceSignature.changed(before, after))
    }
}
