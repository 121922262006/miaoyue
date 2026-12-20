package com.dsh.comic

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 静态防回归：用户可见的纯文本（AlertDialog.setMessage / TextView.text / 反馈条等）不渲染 Markdown，
 * 字符串字面量里不应再出现字面 `**`，否则星号会原样显示给用户（v0.13.373 / .374 清理过同类问题）。
 *
 * 唯一允许出现在字符串里的 `**` 是 UpdateChecker 剥 Release 正文 Markdown 时用的
 * 判定/替换常量本身（分隔线 `***`、待替换标记 `**`），不是展示给用户的文案。
 */
class UserFacingTextStarTest {

    private val sourceRoot: File? =
        listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.exists() }

    @Test
    fun userFacingStringLiteralsHaveNoLiteralMarkdownStars() {
        val root = sourceRoot ?: return
        val offenders = mutableListOf<String>()
        root.walk().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            file.readLines().forEachIndexed { index, raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("//") ||
                    trimmed.startsWith("*") || trimmed.startsWith("/*")
                ) return@forEachIndexed
                // 去掉行内注释（本项目文案字符串内不含 `//`，按首个 `//` 切即可）
                val code = stripLineComment(raw)
                Regex("\"([^\"]*)\"").findAll(code).forEach { m ->
                    val segment = m.groupValues[1]
                    if ("**" in segment && segment !in ALLOWED_SEGMENTS) {
                        offenders.add("${file.name}:${index + 1}: $segment")
                    }
                }
            }
        }
        assertTrue(offenders.joinToString("\n"), offenders.isEmpty())
    }

    private fun stripLineComment(line: String): String {
        val idx = line.indexOf("//")
        return if (idx >= 0) line.substring(0, idx) else line
    }

    private companion object {
        val ALLOWED_SEGMENTS = setOf("***", "**")
    }
}
