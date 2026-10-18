package com.dsh.comic.translate

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 术语表与占位符掩码的纯逻辑测试。
 *
 * ★ 为什么需要：
 * 「全书译法统一」是这个功能的**第一需求**，而它靠两件事保证 ——
 * 术语表存得住、掩码换得对。这两处一旦写错，症状是"同一个角色在不同页
 * 名字不一样"，而这类 bug 在单页手动测试里**看不出来**（只有翻到后面才暴露），
 * 必须靠测试钉死。
 */
@RunWith(RobolectricTestRunner::class)
class TranslateGlossaryTest {

    private fun ctx() = ApplicationProvider.getApplicationContext<android.content.Context>()

    // ---------- 术语抽取 ----------

    @Test
    fun `抽取重复的片假名人名`() {
        val blocks = listOf(
            "ナルト:「くそっ…なんて術だ…」",
            "サクラちゃん、大丈夫？",
            "ナルト、もう一度いくぞ！",
        )
        val got = TermExtractor.extract(blocks, limit = 30)
        assertTrue("应抽到ナルト", got.contains("ナルト"))
    }

    @Test
    fun `只保留出现两次以上的候选`() {
        // 「一回だけ」只出现一次 → 不该进候选
        val blocks = listOf("一回だけの言葉", "ナルトが来る", "ナルトが来た")
        val got = TermExtractor.extract(blocks, limit = 30)
        assertTrue(got.contains("ナルト"))
        assertFalse("单次出现的不该入选", got.contains("一回だけ"))
    }

    @Test
    fun `抽取带称谓的汉字名`() {
        val blocks = listOf("佐藤さん、待って", "佐藤さんは強い")
        val got = TermExtractor.extract(blocks, limit = 30)
        assertTrue("应抽到佐藤さん", got.contains("佐藤さん"))
    }

    @Test
    fun `忽略页码等纯数字`() {
        val blocks = listOf("005", "005", "042", "042")
        val got = TermExtractor.extract(blocks, limit = 30)
        assertTrue("纯数字不该入选", got.none { it.all { c -> c.isDigit() } })
    }

    @Test
    fun `抽取结果受 limit 约束`() {
        val blocks = (1..50).map { "ナルト$it" }.map { "$it ナルト$it" }
        val got = TermExtractor.extract(blocks, limit = 5)
        assertTrue(got.size <= 5)
    }

    @Test
    fun `空输入返回空列表`() {
        assertTrue(TermExtractor.extract(emptyList()).isEmpty())
    }

    // ---------- 占位符掩码 ----------

    @Test
    fun `掩码后原文里不再出现术语`() {
        val glossary = listOf(GlossaryEntry(ja = "ナルト", zh = "鸣人"))
        val (masked, legend) = TermMasker.mask(listOf("ナルトが来る"), glossary)
        assertFalse("掩码后不该还有原词", masked[0].contains("ナルト"))
        assertEquals(1, legend.size)
    }

    @Test
    fun `长词优先_避免短词把长词切碎`() {
        // 术语表里长短都有，「佐藤さん」必须整体被替换，而不是切成「佐藤」+「さん」
        val glossary = listOf(
            GlossaryEntry(ja = "佐藤", zh = "佐藤"),
            GlossaryEntry(ja = "佐藤さん", zh = "佐藤先生"),
        )
        val (masked, legend) = TermMasker.mask(listOf("佐藤さんが来る"), glossary)
        assertFalse("不该残留さん", masked[0].contains("さん"))
        assertEquals("应命中长词的译法", "佐藤先生", legend.values.first())
    }

    @Test
    fun `掩码后再还原得到锁定译法`() {
        val glossary = listOf(GlossaryEntry(ja = "ナルト", zh = "鸣人"))
        val (masked, legend) = TermMasker.mask(listOf("ナルトが来る"), glossary)
        // 模拟"引擎原样搬运了占位符"
        val engineOut = masked[0].replace("来る", "来了")
        val restored = TermMasker.unmask(engineOut, legend)
        assertTrue(restored.contains("鸣人"))
    }

    @Test
    fun `未填译文的条目不参与掩码`() {
        // 只抽取到、还没定译法的条目，不能先把原文挖掉（会把句子切碎且无法还原）
        val glossary = listOf(GlossaryEntry(ja = "ナルト", zh = ""))
        val (masked, legend) = TermMasker.mask(listOf("ナルトが来る"), glossary)
        assertEquals("原文应原样保留", "ナルトが来る", masked[0])
        assertTrue(legend.isEmpty())
    }

    @Test
    fun `空术语表不做任何改动`() {
        val (masked, legend) = TermMasker.mask(listOf("ナルトが来る"), emptyList())
        assertEquals("ナルトが来る", masked[0])
        assertTrue(legend.isEmpty())
    }

    @Test
    fun `无占位符时 unmask 原样返回`() {
        assertEquals("你好", TermMasker.unmask("你好", emptyMap()))
    }

    // ---------- 术语表持久化 ----------

    @Test
    fun `保存后再读回一致`() {
        val c = ctx()
        val key = "book_test_roundtrip"
        val entries = listOf(
            GlossaryEntry(ja = "ナルト", zh = "鸣人", type = TermType.NAME),
            GlossaryEntry(ja = "うちはイタチ", zh = "宇智波鼬", type = TermType.NAME, note = "统一用鼬"),
        )
        GlossaryStore.save(c, key, entries)
        val back = GlossaryStore.load(c, key)
        assertEquals(2, back.size)
        assertEquals("鸣人", back.first { it.ja == "ナルト" }.zh)
        assertEquals(TermType.NAME, back.first { it.ja == "ナルト" }.type)
        assertEquals("统一用鼬", back.first { it.ja == "うちはイタチ" }.note)
    }

    @Test
    fun `合并候选不覆盖用户已填译法`() {
        val c = ctx()
        val key = "book_test_merge"
        val userEdited = listOf(GlossaryEntry(ja = "ナルト", zh = "漩涡鸣人"))
        GlossaryStore.save(c, key, userEdited)

        // 自动抽取又抽到「ナルト」和「サクラ」，合并时不能把"漩涡鸣人"冲掉
        val merged = GlossaryStore.mergeCandidates(
            GlossaryStore.load(c, key), listOf("ナルト", "サクラ")
        )
        val naruto = merged.first { it.ja == "ナルト" }
        assertEquals("用户改过的译法必须保留", "漩涡鸣人", naruto.zh)
        assertTrue("新候选要加进来", merged.any { it.ja == "サクラ" })
    }

    @Test
    fun `书 key 含路径分隔符时文件名安全`() {
        val c = ctx()
        val f = GlossaryStore.file(c, "some/path with spaces/to book")
        assertTrue("不能含路径分隔符", !f.name.contains("/"))
        assertTrue(f.name.endsWith(".json"))
    }

    @Test
    fun `术语表存在时版本号可读`() {
        val c = ctx()
        val key = "book_test_version"
        GlossaryStore.save(c, key, listOf(GlossaryEntry(ja = "a", zh = "b")))
        assertTrue(GlossaryStore.version(c, key) >= 1)
    }
}
