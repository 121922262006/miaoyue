package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

/**
 * [Hex]：摘要转十六进制。
 *
 * ## 为什么要有这一组
 * 这个函数的输出**直接当文件名用**（`CoverLoader.fileOf` 的 `md5(key@size).png`、
 * `ComicCache.remoteId` 的副本目录名、`OfflineEnhance.dirName` 的落盘目录…）。
 * 只要有一位大小写或补零写错，后果不是崩溃而是**"缓存全部失效"**：
 * 旧文件找不到 → 所有封面重新解码、所有离线副本变成"未下载"。
 * 所以这里逐字节比对旧实现（`"%02x".format`）的输出，而不是抽查两个值。
 */
class HexTest {

    /** 旧实现，原样保留作为"标准答案"。 */
    private fun oldWay(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun matchesOldImplementationForEveryByteValue() {
        // 0x00 / 0x7F / 0x80 / 0xFF 这几个是最容易写错的（符号扩展、补零）
        val all = ByteArray(256) { it.toByte() }
        assertEquals(oldWay(all), Hex.encode(all))
        // 长度必须正好 512，不能多也不能少（`"%02x"` 对负字节若不 and 0xFF 会变成 8 位）
        assertEquals(512, Hex.encode(all).length)
    }

    @Test
    fun zeroIsPaddedToTwoDigits() {
        assertEquals("00", Hex.encode(byteArrayOf(0)))
        assertEquals("0f", Hex.encode(byteArrayOf(15)))
        assertEquals("10", Hex.encode(byteArrayOf(16)))
        assertEquals("ff", Hex.encode(byteArrayOf(-1)))
        assertEquals("80", Hex.encode(byteArrayOf(-128)))
    }

    @Test
    fun emptyArrayGivesEmptyString() {
        assertEquals("", Hex.encode(ByteArray(0)))
    }

    @Test
    fun md5MatchesKnownVector() {
        // RFC 1321 的测试向量之一：md5("abc")
        assertEquals("900150983cd24fb0d6963f7d28e17f72", Hex.md5("abc"))
        // 长度固定 32，且全小写（文件名区分大小写，混用会产生两套缓存）
        val h = Hex.md5("喵阅/comic_reader@320")
        assertEquals(32, h.length)
        assertEquals(h.lowercase(), h)
    }

    /**
     * 打印实测倍率（**不做断言** —— 定时断言在 CI/负载下必然抖动）。
     *
     * 数字会出现在 `app/build/test-results/testDebugUnitTest/TEST-com.dsh.comic.HexTest.xml`
     * 的 `<system-out>` 里，用来给文档里的"快两个数量级"提供依据。
     */
    @Test
    fun measureAgainstStringFormat() {
        val digest = MessageDigest.getInstance("MD5").digest("some/comic/uri@320".toByteArray())
        assertEquals(oldWay(digest), Hex.encode(digest))

        val rounds = 200_000
        var sink = 0

        // 预热（让 JIT 编译两条路径，否则第一次跑的数字没有意义）
        repeat(20_000) {
            sink += Hex.encode(digest).length
            sink += oldWay(digest).length
        }

        val t0 = System.nanoTime()
        repeat(rounds) { sink += Hex.encode(digest).length }
        val t1 = System.nanoTime()
        repeat(rounds) { sink += oldWay(digest).length }
        val t2 = System.nanoTime()

        val fast = (t1 - t0) / rounds.toDouble()
        val slow = (t2 - t1) / rounds.toDouble()
        println(
            "[Hex] 32 字节编码 %d 次：查表 %.0f ns/次，String.format %.0f ns/次，快 %.1f×（sink=%d）"
                .format(rounds, fast, slow, slow / fast, sink)
        )
    }
}
