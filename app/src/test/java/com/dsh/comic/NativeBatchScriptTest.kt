package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原生批量搬移的**脚本生成**（纯逻辑）。
 *
 * ★ 2026-11-15：导入逐页 rename、回收区逐章 rename 都改为「一个 sh 进程批量跑」，
 *   把鸿蒙 ANCO 容器桥上的 N 次往返压成 1 次（皮皮喵同时迁移 225G 时，
 *   每次 Java 文件操作都要排队，一章 15 秒）。脚本由 shell 执行，
 *   **转义是否正确 = 数据是否会丢**，必须单测锁死。
 */
class NativeBatchScriptTest {

    // ---------- shQuote ----------

    @Test
    fun quoteWrapsPlainName() {
        assertEquals("'/sdcard/abc/123'", PpcatImporter.shQuote("/sdcard/abc/123"))
    }

    @Test
    fun quoteEscapesSingleQuotes() {
        // a'b → 'a'\''b'：先闭合，再转义引号，再重开
        assertEquals("'a'\\''b'", PpcatImporter.shQuote("a'b"))
        // 转义结果必须还能还原出原串：/p/a'b/c → '/p/a'\''b/c'
        assertEquals("'/p/a'\\''b/c'", PpcatImporter.shQuote("/p/a'b/c"))
    }

    // ---------- buildMoveScript（导入逐页搬移） ----------

    @Test
    fun moveScriptEmitsChapterProgressOncePerChapter() {
        val script = PpcatImporter.buildMoveScript(listOf(
            Triple("第1话", "/src/1", "/dst/00000.jpg"),
            Triple("第1话", "/src/2", "/dst/00001.jpg"),
            Triple("第2话", "/src/3", "/dst/00002.jpg"),
        ))
        val lines = script.trim().split('\n')
        // CH1, mv, mv, CH2, mv —— 5 行
        assertEquals("每章只在切换时 echo 一次进度", 5, lines.size)
        assertTrue(lines[0].startsWith("echo 'MIAO_CH:第1话'"))
        assertTrue(lines[1].startsWith("mv '/src/1' '/dst/00000.jpg'"))
        assertTrue(lines[2].startsWith("mv '/src/2' '/dst/00001.jpg'"))
        assertTrue(lines[3].startsWith("echo 'MIAO_CH:第2话'"))
        assertTrue(lines[4].startsWith("mv '/src/3' '/dst/00002.jpg'"))
    }

    @Test
    fun moveScriptFailsLoudlyPerLine() {
        val script = PpcatImporter.buildMoveScript(listOf(
            Triple("ch", "/src/a", "/dst/x.jpg"),
        ))
        assertTrue(
            "mv 失败必须回显 MIAO_FAIL:<src>，调用方对失败页退回 Java 复制兜底",
            script.contains("|| echo 'MIAO_FAIL:/src/a'")
        )
    }

    // ---------- buildTrashScript（回收区批量） ----------

    @Test
    fun trashScriptMovesAllAndDusOnce() {
        val script = PpcatImporter.buildTrashScript(
            listOf("/src/ch1" to "/trash/b/ch1", "/src/ch2" to "/trash/b/ch2 (2)"),
            listOf("/trash/b/ch1", "/trash/b/ch2 (2)"),
        )
        val lines = script.trim().split('\n')
        assertEquals("两行 mv + 一行 du", 3, lines.size)
        assertTrue(lines[0].startsWith("mv '/src/ch1' '/trash/b/ch1'"))
        assertTrue(lines[1].startsWith("mv '/src/ch2'"))
        assertTrue("du 一次量完全部目标", lines[2].startsWith("du -sk '/trash/b/ch1' '/trash/b/ch2 (2)'"))
        assertFalse("回收区 mv 失败也要回显", lines.none { it.contains("MIAO_FAIL") })
    }

    @Test
    fun trashScriptWithNothingToMoveHasNoDu() {
        val script = PpcatImporter.buildTrashScript(emptyList(), emptyList())
        assertEquals("", script.trim())
    }

    // ---------- buildCollectScript（归集批量：校验+搬移都在 native 进程内） ----------

    @Test
    fun collectScriptValidatesPageCountBeforeMove() {
        val script = PpcatImporter.buildCollectScript(
            listOf("/sdcard/x/喵阅可删除", "/sdcard/x/喵阅可删除/book1"),
            listOf(PpcatImporter.CollectMove("/src/book1/ch1", "/c/book1/ch1", 42, "ch1")),
        )
        val lines = script.trim().split('\n')
        assertEquals("两条 mkdir + 一行校验搬运", 3, lines.size)
        assertTrue(lines[0].startsWith("mkdir -p"))
        assertTrue(lines[1].startsWith("mkdir -p"))
        // 校验：页数必须等于 manifest 记录；不符 → MIAO_PAGES，mv 失败 → MIAO_FAIL
        assertTrue(lines[2].contains("ls '/src/book1/ch1' | grep -cE '^[0-9]+$'"))
        assertTrue(lines[2].contains("= \"42\""))
        assertTrue(lines[2].contains("MIAO_FAIL:ch1"))
        assertTrue(lines[2].contains("MIAO_PAGES:ch1"))
    }

    @Test
    fun collectScriptSuccessLineIsSilent() {
        // 搬成功的章不能有输出：Java 侧用 moves.size - skip 数 算成功数，
        // mv 成功若回显会把这个算式搞错
        val script = PpcatImporter.buildCollectScript(
            emptyList(),
            listOf(PpcatImporter.CollectMove("/s", "/d", 1, "ch")),
        )
        assertTrue(script.contains("then mv '/s' '/d'"))
        assertFalse(script.contains("MIAO_OK"))
    }

    // ---------- 安全底线 ----------

    @Test
    fun maliciousNameCannotBreakOutOfQuotes() {
        // 即使未来出现奇怪的名字（不可能，但防线不能少），也绝不能 break out：
        // 按 POSIX 单引号 + \' 转义规则解析脚本里生成的参数，实际生效文本必须
        // 恰好等于原串 —— evil 里的分号仍被引号保护，不会变成命令分隔符。
        val evil = "/x'; rm -rf /; '"
        val script = PpcatImporter.buildMoveScript(listOf(Triple("c", evil, "/d/1.jpg")))
        // 脚本里 mv 行生成的参数，经 shell 解析后实际生效文本 = 原串（带前缀验证行结构）
        assertEquals("mv " + evil, activeShellText("mv " + PpcatImporter.shQuote(evil)))
    }

    /** 按 POSIX 规则解析单引号段与引号外的 `\x` 转义，返回实际交给 shell 的文本。 */
    private fun activeShellText(s: String): String {
        val sb = StringBuilder()
        var inQuote = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\'' -> inQuote = !inQuote
                !inQuote && c == '\\' && i + 1 < s.length -> { sb.append(s[i + 1]); i++ }
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }
}
