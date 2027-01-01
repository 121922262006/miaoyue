package com.dsh.comic

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R85 / D-12：外部繁简词典原子安装 / 校验 / 回退纯逻辑测试。 */
class ZhDictStoreTest {

    private val dir: File = Files.createTempDirectory("zhdict").toFile()

    @After fun cleanup() {
        dir.deleteRecursively()
    }

    private fun metaFor(text: String, ver: String = "1", rev: Int = 1): ZhDictStore.Meta {
        val b = text.toByteArray(Charsets.UTF_8)
        return ZhDictStore.Meta(ver, rev, ZhDictStore.sha256Hex(b), b.size.toLong())
    }

    private fun install(text: String, ver: String = "1", rev: Int = 1): ZhDictStore.InstallResult =
        ZhDictStore.install(dir, text.toByteArray(Charsets.UTF_8), metaFor(text, ver, rev))

    @Test fun metaRoundTripAndRejectsDirty() {
        val m = ZhDictStore.Meta("2026.1", 3, "a".repeat(64), 12L)
        assertEquals(m, ZhDictStore.parseMeta(ZhDictStore.formatMeta(m)))
        assertNull(ZhDictStore.parseMeta(""))
        assertNull(ZhDictStore.parseMeta("version=\nrevision=1\nsha256=${"a".repeat(64)}\nsize=1"))
        assertNull(ZhDictStore.parseMeta("version=v\nrevision=-1\nsha256=${"a".repeat(64)}\nsize=1"))
        assertNull(ZhDictStore.parseMeta("version=v\nrevision=1\nsha256=abc\nsize=1"))
        assertNull(ZhDictStore.parseMeta("version=v\nrevision=1\nsha256=${"a".repeat(64)}\nsize=-2"))
    }

    @Test fun parseDictSkipsBadLinesAndOnlyAcceptsSingleChars() {
        val text = "# comment\n萬\t万\n龍 龙\nA\tB\n\nbadline\n萬\t万万\n同\t同\n"
        val m = ZhDictStore.parseDict(text)
        assertEquals('万', m['萬'])
        assertEquals('龙', m['龍'])
        assertEquals('B', m['A'])
        assertFalse(m.containsKey('同'))
        assertEquals(3, m.size)
    }

    @Test fun installThenLoadActiveWorks() {
        val text = "萬\t万\n龍\t龙\n"
        assertTrue(install(text).ok)
        val m = ZhDictStore.loadActiveDict(dir)
        assertEquals('万', m['萬'])
        assertEquals('龙', m['龍'])
    }

    @Test fun installRejectsBadShaOrSizeAndKeepsOld() {
        val good = "萬\t万\n"
        assertTrue(install(good).ok)
        val badSha = ZhDictStore.Meta("2", 2, "0".repeat(64), good.toByteArray().size.toLong())
        val r = ZhDictStore.install(dir, good.toByteArray(), badSha)
        assertFalse(r.ok)
        assertEquals('万', ZhDictStore.loadActiveDict(dir)['萬'])
        val badSize = ZhDictStore.Meta("2", 2, ZhDictStore.sha256Hex(good.toByteArray()), 999L)
        assertFalse(ZhDictStore.install(dir, good.toByteArray(), badSize).ok)
        assertEquals('万', ZhDictStore.loadActiveDict(dir)['萬'])
    }

    @Test fun corruptActiveFallsBackToBackup() {
        assertTrue(install("萬\t万\n", "1", 1).ok)
        assertTrue(install("萬\t万\n龍\t龙\n", "2", 2).ok)
        // 破坏当前生效文件 → 应自动读取上一版备份
        File(dir, ZhDictStore.ACTIVE_FILE).writeText("corrupted", Charsets.UTF_8)
        val m = ZhDictStore.loadActiveDict(dir)
        assertEquals('万', m['萬'])
        assertFalse(m.containsKey('龍'))
    }

    @Test fun missingOrEmptyDirReturnsEmpty() {
        assertTrue(ZhDictStore.loadActiveDict(File(dir, "nope")).isEmpty())
        assertNotNull(dir)
    }

    @Test fun emptyDictionaryRejected() {
        val text = "# only comments\nbad line\n"
        val r = install(text)
        assertFalse(r.ok)
        assertTrue(ZhDictStore.loadActiveDict(dir).isEmpty())
    }
}
