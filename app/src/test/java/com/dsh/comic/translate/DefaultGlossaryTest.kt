package com.dsh.comic.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 内置通用术语表的守卫测试。
 *
 * 术语表是**数据资产**，改错一条的代价是"某类句子从此翻错"，而且很难在单页
 * 手测里发现。这里把三类硬约束钉死：
 *
 * 1. **文件完整性** —— 条目可解析、无重复、字段齐全（用户拿到的分享文件也走同一解析）
 * 2. **只收名词** —— 掩码是字面替换，语法词会被切碎（「ありがとうございます」）
 * 3. **不黏词** —— 短词若常出现在别的词里（「パン」→「パンツ」）就会被切碎
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DefaultGlossaryTest {

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    private fun builtin(): List<GlossaryEntry> {
        DefaultGlossary.resetForTest()
        return DefaultGlossary.entries(ctx())
    }

    // ---------- 1. 完整性 ----------

    @Test
    fun `内置表能解析且规模够用`() {
        val es = builtin()
        assertTrue("内置表应有几百条，实际 ${es.size}", es.size >= 300)
        assertEquals("日文形式不能重复", es.size, es.distinctBy { it.ja }.size)
    }

    @Test
    fun `条目字段齐全且是干净的日文与中文`() {
        for (e in builtin()) {
            assertTrue("ja 不能为空", e.ja.isNotBlank())
            assertTrue("zh 不能为空：${e.ja}", e.zh.isNotBlank())
            assertFalse("ja 不能带占位符：${e.ja}", e.ja.contains("__T"))
            assertFalse("zh 不能带占位符：${e.zh}", e.zh.contains("__T"))
            assertTrue("ja 必须是日文：${e.ja}", e.ja.any { it.isJapanese() })
            assertTrue(
                "zh 必须是中文（或 NTR/H 这类通行缩写）：${e.ja} → ${e.zh}",
                e.zh.any { it.code in 0x4E00..0x9FFF } || e.zh.matches(Regex("[A-Za-z0-9]{1,6}")),
            )
            assertFalse("ja 不能带空格：${e.ja}", e.ja.contains(' '))
        }
    }

    private fun Char.isJapanese(): Boolean =
        this in '\u3041'..'\u309F' || this in '\u30A1'..'\u30FF' || this in '\u4E00'..'\u9FFF'

    // ---------- 2. 只收名词 ----------

    @Test
    fun `不收代词与活用词`() {
        val ja = builtin().map { it.ja }.toSet()
        val banned = listOf(
            // 代词：掩码后「俺たち」会变成「<占位符>たち」
            "俺", "僕", "私", "あたし", "お前", "あんた", "貴様", "てめえ",
            // 活用词：掩码后「ありがとうございます」会变成「<占位符>ございます」
            "ありがとう", "ごめん", "やめて", "だめ", "かわいい", "すごい", "痛い",
            "おはよう", "こんにちは", "おやすみ", "がんばって",
        )
        for (b in banned) assertFalse("不该收语法词：$b", ja.contains(b))
    }

    @Test
    fun `不收会切碎别的词的短词`() {
        val ja = builtin().map { it.ja }.toSet()
        // パン→パンツ / そば→そばかす / お茶→お茶碗 / 新婚→新婚旅行 全是实测过的切碎案例
        for (b in listOf("パン", "そば", "お茶", "大家", "新婚", "不良", "変身", "アイス")) {
            assertFalse("不该收黏词短词：$b", ja.contains(b))
        }
    }

    @Test
    fun `长的专名必须比它的前缀先匹配上`() {
        val order = builtin().map { it.ja }
        fun idx(s: String) = order.indexOf(s)
        assertTrue("騎士団 应在 騎士 之前", idx("騎士団") < idx("騎士"))
        assertTrue("魔王城 应在 魔王 之前", idx("魔王城") < idx("魔王"))
        assertTrue("冒険者ギルド 应在 ギルド 之前", idx("冒険者ギルド") < idx("ギルド"))
        assertTrue("チョコレート 应在 チョコ 之前", idx("チョコレート") < idx("チョコ"))
        assertTrue("カレーライス 应在 カレー 之前", idx("カレーライス") < idx("カレー"))
    }

    // ---------- 3. 掩码 / 还原 ----------

    @Test
    fun `常用句掩码后不残留日文关键词且能还原`() {
        val glossary = builtin()
        val lines = listOf(
            "お兄ちゃん、ギルドに行こう！",
            "勇者さまが魔王城へ向かった",
            "中出しはダメだよ…",
        )
        val (masked, legend) = TermMasker.mask(lines, glossary)

        assertTrue(legend.isNotEmpty())
        assertFalse("掩码后不该还看得见 お兄ちゃん", masked[0].contains("お兄ちゃん"))
        assertFalse("掩码后不该还看得见 ギルド", masked[0].contains("ギルド"))
        assertFalse("掩码后不该还看得见 魔王城", masked[1].contains("魔王城"))
        assertFalse("掩码后不该还看得见 中出し", masked[2].contains("中出し"))

        val back = masked.map { TermMasker.unmask(it, legend) }
        assertTrue(back[0].contains("哥哥"))
        assertTrue(back[0].contains("公会"))
        assertTrue(back[1].contains("魔王城"))
        assertTrue(back[2].contains("内射"))
        for (t in back) assertFalse("译文里不能残留占位符：$t", t.contains("__T"))
    }

    @Test
    fun `prompt 只带本批用到的条目`() {
        val glossary = builtin()
        val lines = listOf("お兄ちゃん、ギルドに行こう！")
        val used = TermMasker.entriesUsed(lines, glossary)

        assertTrue(used.isNotEmpty())
        assertTrue("用到 お兄ちゃん", used.any { it.ja == "お兄ちゃん" })
        assertFalse("没用到 女神 就别塞进 prompt", used.any { it.ja == "女神" })
        assertTrue("prompt 里的词条必须远少于整表（否则顶爆提示词预算）", used.size < glossary.size / 10)
    }

    @Test
    fun `unmask 不吃掉 T10 这类序号前缀`() {
        // 引擎常把下划线吃掉（`__T10__` → `T10`）。没有序号边界时，
        // `T1` 的容错正则先命中 `T10` 的前两个字符，剩下 "0" 污染译文。
        val legend = linkedMapOf(
            "__T0__" to "词0",
            "__T1__" to "词1",
            "__T10__" to "词10",
        )
        val back = TermMasker.unmask("T10 与 _T1_ 与 T0", legend)
        assertTrue("T10 必须完整还原：$back", back.contains("词10"))
        assertTrue("T1 也要还原：$back", back.contains("词1"))
        assertTrue("T0 也要还原：$back", back.contains("词0"))
        assertFalse("不能残留占位符残骸：$back", back.contains("__") || back.contains("_"))
    }

    @Test
    fun `mask 里重复出现的词只占一个占位符`() {
        val glossary = (1..12).map { GlossaryEntry("語$it", "词$it") }
        val (masked, legend) = TermMasker.mask(listOf("語1 語10 語1"), glossary)
        assertEquals(2, legend.size)
        assertFalse(masked[0].contains("語"))
        val back = TermMasker.unmask(masked[0], legend)
        assertTrue(back.contains("词1"))
        assertTrue(back.contains("词10"))
    }

    // ---------- 4. 书级覆盖 ----------

    @Test
    fun `书级术语优先且可停用内置条目`() {
        val c = ctx()
        val key = "test:glossary:override"
        GlossaryStore.save(
            c, key,
            listOf(
                GlossaryEntry("お兄ちゃん", "兄长大人"),   // 覆盖内置
                GlossaryEntry("妹さん", ""),               // 停用内置
                GlossaryEntry("佐藤", "佐藤", TermType.NAME), // 本书独有
            ),
        )
        val eff = GlossaryStore.effective(c, key)
        val byJa = eff.associateBy { it.ja }

        assertEquals("书级译法必须赢", "兄长大人", byJa["お兄ちゃん"]?.zh)
        assertFalse("空译文 = 停用内置", byJa.containsKey("妹さん"))
        assertEquals("本书独有条目要在", "佐藤", byJa["佐藤"]?.zh)
        assertEquals("内置其余条目照旧生效", "公会", byJa["ギルド"]?.zh)
    }

    @Test
    fun `保存只落差异 内置条目不入盘`() {
        val c = ctx()
        val key = "test:glossary:diff"
        // 编辑区拿到的是「内置 + 覆盖」全量；保存时应把与内置相同的都丢掉
        val edited = GlossaryStore.effective(c, key)
        assertTrue(edited.size >= 300)
        assertTrue(GlossaryStore.saveOverrides(c, key, edited))
        assertEquals("与内置一致的条目不该落盘", 0, GlossaryStore.load(c, key).size)

        // 用户删掉一条内置 → 落一条空译文当停用标记
        assertTrue(GlossaryStore.saveOverrides(c, key, edited.filterNot { it.ja == "ギルド" }))
        val saved = GlossaryStore.load(c, key)
        assertEquals(1, saved.size)
        assertEquals("ギルド", saved.first().ja)
        assertEquals("", saved.first().zh)
        assertFalse(GlossaryStore.effective(c, key).any { it.ja == "ギルド" })
    }

    @Test
    fun `术语表版本进缓存键 内置改动会失效旧译文`() {
        val v = GlossaryStore.version(ctx(), "test:glossary:version")
        assertTrue("内置表版本必须编进缓存键，实际 $v", v >= 100)
    }

    // ---------- 5. 可传递的文件 ----------

    @Test
    fun `导出的 JSON 能被重新导入`() {
        val c = ctx()
        val key = "test:glossary:roundtrip"
        val eff = GlossaryStore.effective(c, key)
        val json = GlossaryStore.exportJson("分享用", eff)

        val back = GlossaryStore.importJson(json)
        assertEquals(eff.size, back.size)
        assertEquals(eff.associate { it.ja to it.zh }, back.associate { it.ja to it.zh })
    }

    @Test
    fun `分享文件缺字段或留空时跳过那一条而不是整表失败`() {
        val json = """
            {"schemaVersion":1,"version":3,"entries":[
              {"ja":"魔王","zh":"魔王"},
              {"ja":"","zh":"空原文"},
              {"ja":"女神"},
              {"ja":"ギルド","zh":"公会","type":"PLACE","note":"注释"}
            ]}
        """.trimIndent()
        val back = GlossaryStore.importJson(json)
        assertEquals(2, back.size)
        assertEquals("PLACE", back.first { it.ja == "ギルド" }.type.name)
        assertEquals("注释", back.first { it.ja == "ギルド" }.note)
    }
}
