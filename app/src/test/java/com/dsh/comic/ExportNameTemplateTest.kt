package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ExportNameTemplate] 纯 JVM 单测：
 * 钉住默认模板与旧导出命名一致、占位符展开、未知占位符保留、跨平台非法字符/空白/尾部清洗、
 * Windows 保留设备名规避、按码点安全截断与空模板规范化。
 */
class ExportNameTemplateTest {

    @Test
    fun blankOrDefaultTemplateMatchesLegacyTitleNaming() {
        assertEquals("书名", ExportNameTemplate.render("", ExportNameTemplate.Context("书名")))
        assertEquals("书名", ExportNameTemplate.render("   ", ExportNameTemplate.Context("书名")))
        assertEquals("书名", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("书名")))
        // 非法字符替换、尾部换行/下划线剪掉、全空白书名兜底「漫画」——与旧 CbzExport.fileName 同口径
        assertEquals("a_b_c", ExportNameTemplate.render("", ExportNameTemplate.Context("a/b:c")))
        assertEquals("标题", ExportNameTemplate.render("", ExportNameTemplate.Context("标题\n")))
        assertEquals("漫画", ExportNameTemplate.render("", ExportNameTemplate.Context("   ")))
    }

    @Test
    fun expandsTitleAuthorDateTokens() {
        val ctx = ExportNameTemplate.Context(title = "星海", author = "某作者", date = "20270102")
        assertEquals("星海-某作者-20270102", ExportNameTemplate.render("{title}-{author}-{date}", ctx))
        // 占位符大小写不敏感
        assertEquals("星海_某作者", ExportNameTemplate.render("{TITLE}_{Author}", ctx))
        // 可用书名号等普通符号包裹
        assertEquals("《星海》", ExportNameTemplate.render("《{title}》", ctx))
    }

    @Test
    fun unknownTokensKeptLiteralAndMissingFieldsExpandEmpty() {
        val ctx = ExportNameTemplate.Context(title = "只读书", author = "", date = "")
        assertEquals("只读书{unknown}", ExportNameTemplate.render("{title}{unknown}", ctx))
        assertEquals("只读书", ExportNameTemplate.render("{title}{author}", ctx))
        assertEquals("书名 作者", ExportNameTemplate.render("{title}  {author}", ExportNameTemplate.Context("书名", "作者")))
    }

    @Test
    fun sanitizeIllegalCharsAndCollapseWhitespace() {
        assertEquals("a_b_c_d", ExportNameTemplate.render("{author}", ExportNameTemplate.Context("x", "a/b\\c:d")))
        assertEquals("A B_C", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("  A   B\tC  ")))
        assertEquals("名字", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("名字...")))
        assertEquals("漫画", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("///...")))
    }

    @Test
    fun windowsReservedDeviceNamesGetUnderscoreSuffix() {
        assertEquals("con_", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("con")))
        assertEquals("COM1_", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("COM1")))
        assertEquals("CON_.v2", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("CON.v2")))
        assertEquals("CONSOLE", ExportNameTemplate.render("{title}", ExportNameTemplate.Context("CONSOLE")))
    }

    @Test
    fun longNamesTruncatedByCodePointWithoutBreakingSurrogates() {
        val zh = ExportNameTemplate.render("{title}", ExportNameTemplate.Context("漫".repeat(200)))
        assertEquals(CbzExport.TITLE_SAFE_MAX, zh.length)
        // 代理对：60 字符上限下应落在完整码点边界，不产生孤立高代理
        val emoji = ExportNameTemplate.render("{title}", ExportNameTemplate.Context("\uD83D\uDCDA".repeat(80)))
        assertTrue(emoji.length <= CbzExport.TITLE_SAFE_MAX)
        assertTrue(emoji.isNotEmpty())
        assertFalse(Character.isHighSurrogate(emoji.last()))
    }

    @Test
    fun templateNormalizationCollapsesWhitespaceAndLength() {
        assertEquals("", ExportNameTemplate.normalizeTemplate(null))
        assertEquals("", ExportNameTemplate.normalizeTemplate("   "))
        assertEquals("", ExportNameTemplate.normalizeTemplate("{title}"))
        assertEquals("{title} - {author}", ExportNameTemplate.normalizeTemplate("  {title}\n - \t{author}  "))
        assertEquals(ExportNameTemplate.MAX_TEMPLATE_LEN, ExportNameTemplate.normalizeTemplate("x".repeat(200)).length)
    }

    @Test
    fun comicExportAppliesTemplatePerFormat() {
        val tpl = "{author}-{title}-{date}"
        assertEquals(
            "作者-书名-20270102.cbz",
            ComicExport.fileName("书名", ComicExport.Format.CBZ, tpl, "作者", "20270102"),
        )
        assertEquals(
            "作者-书名-20270102.zip",
            ComicExport.fileName("书名", ComicExport.Format.ZIP, tpl, "作者", "20270102"),
        )
        assertEquals(
            "作者-书名-20270102",
            ComicExport.fileName("书名", ComicExport.Format.FOLDER, tpl, "作者", "20270102"),
        )
        // 不传模板时与旧调用完全一致
        assertEquals("书名.cbz", ComicExport.fileName("书名", ComicExport.Format.CBZ))
        assertEquals("a_b_c.zip", ComicExport.fileName("a/b:c", ComicExport.Format.ZIP))
    }
}
