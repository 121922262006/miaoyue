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
}
