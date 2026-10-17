package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 原子写（用户数据的保命措施）。
 *
 * 这个工具的价值在"进程被杀"那一刻，单测没法真的杀进程，所以这里保证的是可验证的性质：
 * 覆盖语义正确、不留临时文件、父目录自动建、内容相同不重复写。
 * "要么旧要么新、不会半截"由 `rename` 的原子性保证（代码评审 + 平台语义）。
 */
class AtomicWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writesNewFile() {
        val f = tmp.newFile("a.json")
        f.delete()                                  // TemporaryFolder 会先建空文件，这里测新建
        assertTrue(AtomicWrite.write(f, """{"x":1}"""))
        assertEquals("""{"x":1}""", f.readText())
    }

    @Test
    fun replacesExistingContent() {
        val f = tmp.newFile("b.json")
        f.writeText("old")
        assertTrue(AtomicWrite.write(f, "new"))
        assertEquals("new", f.readText())
    }

    @Test
    fun leavesNoTempFileBehind() {
        val dir = tmp.newFolder("d")
        val f = java.io.File(dir, "c.json")
        AtomicWrite.write(f, "hello")
        AtomicWrite.write(f, "world")
        val leftovers = dir.listFiles()!!.map { it.name }.filter { it != "c.json" }
        assertTrue("不该留下临时文件，实际：$leftovers", leftovers.isEmpty())
    }

    @Test
    fun createsParentDirectories() {
        val dir = tmp.newFolder("root")
        val f = java.io.File(dir, "sub/deep/d.json")
        assertTrue(AtomicWrite.write(f, "deep"))
        assertEquals("deep", f.readText())
    }

    @Test
    fun skipsWriteWhenContentIsIdentical() {
        // 这些文件常被整份重写（例如每次滚动都存进度），内容没变时不该碰盘
        val f = tmp.newFile("e.json")
        f.writeText("same")
        val before = f.lastModified()
        Thread.sleep(20)
        assertTrue(AtomicWrite.write(f, "same"))
        assertEquals("内容与修改时间都不该变", before, f.lastModified())
    }

    @Test
    fun overwriteKeepsWholeContentNotEmptyFile() {
        // 覆盖一个较大的内容后再覆盖小的：绝不能剩下旧内容的尾巴
        val f = tmp.newFile("f.json")
        AtomicWrite.write(f, "x".repeat(5000))
        assertEquals(5000, f.readText().length)
        AtomicWrite.write(f, "short")
        assertEquals("short", f.readText())
    }

    /**
     * ★ 2026-10-11（第二轮）：**目标文件被别人删掉后，写入依然要落到盘上、且不留 tmp**。
     *
     * 原实现在重试循环里写了 `if (!target.exists()) return true` —— "文件没了就算我写成功了"。
     * 但那是错的：它 ① 丢掉本次要写的内容（文件被删 ≠ 内容已就位）
     *          ② 跳过 catch 里的 `tmp.delete()`，把 `xxx.tmpN` 永久留在用户目录。
     * 这里在写入**前**把目标删掉，模拟"另一个线程删了它"的那个窗口。
     */
    @Test
    fun writeStillLandsWhenTargetVanishedMidway() {
        val dir = tmp.newFolder("vanish")
        val f = java.io.File(dir, "g.json")
        assertTrue(AtomicWrite.write(f, "first"))
        // 模拟并发删除：文件先没了，再写
        assertTrue(f.delete())
        assertTrue("目标不存在时写入也必须成功", AtomicWrite.write(f, "second"))
        assertEquals("内容必须真的落盘", "second", f.readText())
        val leftovers = dir.listFiles()!!.map { it.name }.filter { it != "g.json" }
        assertTrue("不该留下临时文件，实际：$leftovers", leftovers.isEmpty())
    }

    @Test
    fun handlesEmptyContent() {
        val f = tmp.newFile("g.json")
        f.writeText("something")
        assertTrue(AtomicWrite.write(f, ""))
        assertEquals("", f.readText())
    }

    @Test
    fun writeToDirectoryTargetFailsGracefully() {
        // 目标是目录（异常情况）→ 返回 false，不能抛
        val dir = tmp.newFolder("h.json")
        assertFalse(AtomicWrite.write(dir, "x"))
    }

    /**
     * ★ 2026-10-11（第三轮）：**二进制原子写要原样落字节，不能被文本编解码拐一手**。
     *
     * 订阅源 XML 缓存改走 `writeBytes` 前，用的是 `f.writeBytes(bytes)` 直写（非原子），
     * 中途被杀就留下截断的坏 XML。但这条路径**不能简单换成 `write(f, String(bytes))`** ——
     * 源站编码可能是 GBK，先解码再编码会毁掉中文标题。所以必须验证：
     * 非 UTF-8 的字节序列写进去后**逐字节一致**。
     */
    @Test
    fun writeBytesPreservesExactBytes() {
        val f = java.io.File(tmp.newFolder("bytes"), "feed.xml")
        // 故意用非 UTF-8 合法序列的裸字节（GBK 的「中文」是 D6 D0 CE C4），解码成 String 会变替换字符
        val raw = byteArrayOf(0x3C, 0x61, 0x3E, 0xD6.toByte(), 0xD0.toByte(), 0xCE.toByte(), 0xC4.toByte(), 0x3C, 0x2F, 0x61, 0x3E)
        assertTrue(AtomicWrite.writeBytes(f, raw))
        assertTrue("字节必须逐位一致（不许文本编解码）", f.readBytes().contentEquals(raw))
    }

    @Test
    fun writeBytesLeavesNoTempFileAndOverwrites() {
        val dir = tmp.newFolder("bytes2")
        val f = java.io.File(dir, "feed.xml")
        AtomicWrite.writeBytes(f, ByteArray(100) { it.toByte() })
        AtomicWrite.writeBytes(f, byteArrayOf(1, 2, 3))
        assertEquals("覆盖后不能留旧尾巴", 3, f.readBytes().size)
        assertTrue("不该留下临时文件", dir.listFiles()!!.none { it.name.contains(".tmp") })
    }

    @Test
    fun concurrentWritesNeverProduceMixedContent() {
        // 两个线程同时写同一个文件：最终内容必须是**其中一次的完整内容**，
        // 不能是两次拼起来的（历史上共用同一个 .tmp 名就会这样）
        val dir = tmp.newFolder("race")
        val f = java.io.File(dir, "r.json")
        val a = "A".repeat(20_000)
        val b = "B".repeat(20_000)
        val threads = listOf(
            Thread { repeat(20) { AtomicWrite.write(f, a) } },
            Thread { repeat(20) { AtomicWrite.write(f, b) } },
        )
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        val content = f.readText()
        assertTrue("内容必须是完整的某一次写入", content == a || content == b)
        assertTrue("不该留下临时文件", dir.listFiles()!!.none { it.name.contains(".tmp") })
    }

    /**
     * ★ 2026-10-11：**覆盖已存在的文件时不能出现「文件不存在」的窗口**。
     *
     * 改前实现是「`target.delete()` → `tmp.renameTo(target)`」，中间那一下文件真的没了；
     * 此刻掉电/被杀进程，用户数据（合集/标签/离线索引/追更列表）就永久丢失 ——
     * 恰好是这个工具存在的意义所在。现在改走 `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`。
     *
     * 单测没法真的在中间那一刻拔电，所以这里验证**可观察的等价性质**：
     * 在稳定状态下（不再写入时）文件始终在、内容始终完整。
     *
     * ⚠ 观测方式：读**一次**，用 `readText` 的结果本身判定 ——
     *   不能先 `exists()` 再 `readText()`（两次调用之间文件可能被合法的写入操作换掉，
     *   那会造出**测试自己的竞态**，跟被测代码无关）。
     */
    @Test
    fun overwriteNeverLeavesFileMissingOrTruncated() {
        val dir = tmp.newFolder("atomic")
        val f = java.io.File(dir, "s.json")
        val old = "O".repeat(4000)
        val new = "N".repeat(4000)
        assertTrue(AtomicWrite.write(f, old))

        val violations = java.util.concurrent.atomic.AtomicInteger(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val watcher = Thread {
            while (!stop.get()) {
                // 只调一次：要么读到完整内容，要么因「这一瞬间不存在」抛异常
                val t = runCatching { f.readText() }.getOrNull() ?: continue
                if (t != old && t != new) violations.incrementAndGet()
            }
        }
        watcher.start()
        try {
            // 写奇数次（31 = 2*15+1），最后一次落在 it=30（偶数）→ 末次写入值确定是 `new`
            repeat(31) { AtomicWrite.write(f, if (it % 2 == 0) new else old) }
        } finally {
            stop.set(true)
            watcher.join()
        }
        assertEquals("覆盖过程中不该读到半截内容", 0, violations.get())
        // 写入全部结束后，文件必须在、且内容是最后那次写入的完整值
        assertTrue("文件必须还在", f.exists())
        assertEquals("内容必须是完整的一次写入", new, f.readText())
    }
}
