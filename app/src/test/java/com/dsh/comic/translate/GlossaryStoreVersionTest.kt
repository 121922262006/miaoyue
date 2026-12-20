package com.dsh.comic.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 术语表「内容版本」与读路径快照。
 *
 * 这里钉的是一个真缺陷：`GlossaryStore.version` 原来算的是
 * `内置版本 * 100 + 文件里的 schemaVersion`，而 `schemaVersion` 是格式版本常量
 * （恒为 1）——术语内容怎么改它都不动。于是「改了译法 → 重翻 → 每句都命中旧缓存 →
 * 改动完全没生效」，而且界面上无从察觉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlossaryStoreVersionTest {

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `改了译法 版本号必须跟着变`() {
        val key = "glossary-version-book"
        GlossaryStore.save(ctx(), key, listOf(GlossaryEntry(ja = "佐藤さん", zh = "佐藤")))
        val v1 = GlossaryStore.version(ctx(), key)

        GlossaryStore.save(ctx(), key, listOf(GlossaryEntry(ja = "佐藤さん", zh = "佐藤同学")))
        val v2 = GlossaryStore.version(ctx(), key)

        assertNotEquals(
            "改了译法，缓存键必须跟着变 —— 否则重翻会命中旧译文，用户的修改永远不生效",
            v1, v2,
        )
    }

    @Test
    fun `加了术语 版本号也要失效`() {
        val key = "glossary-version-add"
        GlossaryStore.save(ctx(), key, listOf(GlossaryEntry(ja = "佐藤", zh = "佐藤")))
        val v1 = GlossaryStore.version(ctx(), key)

        GlossaryStore.save(ctx(), key, listOf(
            GlossaryEntry(ja = "佐藤", zh = "佐藤"),
            GlossaryEntry(ja = "田中", zh = "田中"),
        ))
        val v2 = GlossaryStore.version(ctx(), key)

        assertNotEquals("加了术语也要失效", v1, v2)
    }

    @Test
    fun `内容没变 版本号稳定可复用`() {
        val key = "glossary-version-stable"
        GlossaryStore.save(ctx(), key, listOf(GlossaryEntry(ja = "佐藤", zh = "佐藤")))
        val a = GlossaryStore.version(ctx(), key)
        val b = GlossaryStore.version(ctx(), key)
        assertEquals("内容没变时版本必须稳定，否则每页都会重新联网", a, b)
    }

    @Test
    fun `保存后立刻取 effective 必须拿到新译法`() {
        val key = "glossary-version-effective"
        GlossaryStore.save(ctx(), key, listOf(GlossaryEntry(ja = "佐藤さん", zh = "佐藤")))
        assertEquals(
            "佐藤",
            GlossaryStore.effective(ctx(), key).first { it.ja == "佐藤さん" }.zh,
        )

        GlossaryStore.save(ctx(), key, listOf(GlossaryEntry(ja = "佐藤さん", zh = "佐藤同学")))
        assertEquals(
            "保存后立刻取，必须拿到新译法（不能返回上一次的快照）",
            "佐藤同学",
            GlossaryStore.effective(ctx(), key).first { it.ja == "佐藤さん" }.zh,
        )
    }

    @Test
    fun `没写过书级文件 仍返回内置表`() {
        // 防的是"快照把空结果缓存住"：没写过文件时 effective 必须是内置表
        val entries = GlossaryStore.effective(ctx(), "never-saved-book")
        assertTrue("内置术语表应当非空（assets/glossary/default.json 有内容）", entries.isNotEmpty())
    }

    @Test
    fun `内置表版本与书级内容都进合成版本号`() {
        // 同一书级内容、内置表版本不同 → 合成版本必须不同（内置表更新要让旧缓存失效）
        val a = GlossaryStore.composeVersion(builtin = 1, contentHash = 12_345)
        val b = GlossaryStore.composeVersion(builtin = 2, contentHash = 12_345)
        assertNotEquals("内置表版本变了，合成版本必须跟着变", a, b)
        // 同一内置版本、书级内容哈希不同 → 也必须不同
        val c = GlossaryStore.composeVersion(builtin = 1, contentHash = 99_999)
        assertNotEquals("书级内容变了，合成版本必须跟着变", a, c)
        assertEquals(0L, GlossaryStore.composeVersion(0, 0))
    }

    @Test
    fun `取模截断已去除 同余哈希也必须得到不同版本`() {
        // 旧实现 floorMod(hash, 100_000) 会把 100_000 与 0 压到同一尾部分量；新编码保留完整 32 位哈希。
        val a = GlossaryStore.composeVersion(builtin = 1, contentHash = 100_000)
        val b = GlossaryStore.composeVersion(builtin = 1, contentHash = 0)
        assertNotEquals("完整哈希不同就不能落到同一 version", a, b)
        val neg = GlossaryStore.composeVersion(builtin = 1, contentHash = -1)
        assertNotEquals("负哈希（符号位）也不能与 0 碰撞", neg, b)
        // 内置版本占高位：同一哈希、builtin 不同仍可区分
        val c = GlossaryStore.composeVersion(builtin = 2, contentHash = 0)
        assertNotEquals(b, c)
    }
}
