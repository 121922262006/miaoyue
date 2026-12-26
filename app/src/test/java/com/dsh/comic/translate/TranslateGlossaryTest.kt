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

    // ---------- 译文质量闸门 ----------

    @Test
    fun `坏译文判定 空串回声道与占位符残留`() {
        assertTrue(TranslationQuality.broken("おはよう", ""))
        assertTrue(TranslationQuality.broken("おはよう", "   "))
        assertTrue("原样吐回来算坏", TranslationQuality.broken("おはよう", "おはよう"))
        assertTrue("占位符残骸", TranslationQuality.broken("__T0__が来る", "他来了 __T0__"))
        assertTrue("占位符残骸（掉下划线）", TranslationQuality.broken("__T0__が来る", "T0 来了"))
        assertTrue(
            "假名过半 = 没译",
            TranslationQuality.broken("おはようございます", "おはようございます、先生"),
        )
    }

    @Test
    fun `正常译文不误杀`() {
        assertFalse(TranslationQuality.broken("おはよう", "早上好"))
        assertFalse("拉丁缩写是合法译文", TranslationQuality.broken("NTR", "NTR 剧情"))
        assertFalse("保留少量原文/外来语不算坏", TranslationQuality.broken("カラオケに行こう", "去唱卡拉OK吧"))
        assertFalse(TranslationQuality.broken("Tシャツ", "T恤"))
        assertFalse(TranslationQuality.broken("Hな話", "H的话题"))
    }

    @Test
    fun `坏行过半才整批判失败`() {
        assertFalse(TranslationQuality.mostlyBroken(emptyList()))
        assertFalse(
            "只有一句坏 —— 不该整页退回在线",
            TranslationQuality.mostlyBroken(listOf("あ" to "啊", "い" to "い", "う" to "呜")),
        )
        assertTrue(
            "系统性坏掉才换通道",
            TranslationQuality.mostlyBroken(listOf("あ" to "あ", "い" to "い", "う" to "呜")),
        )
    }

    @Test
    fun `单页疑似专名 剥称谓且剔除已入表的`() {
        // 一页里各只出现一次：整书口径（minFreq=2）会全军覆没，单页提示必须能看见
        val page = listOf(
            "佐藤さん、待って！",
            "「黒龍波」を食らえ！",
            "ナルトが来るぞ",
            "ギルドで会おう",
        )
        val known = setOf("ギルド", "冒険者ギルド")
        val got = TermExtractor.unmatched(page, known)
        assertTrue("名字要剥掉さん：$got", got.contains("佐藤"))
        assertFalse("已入表的词不该再提示", got.contains("ギルド"))
        assertFalse("被已知词条包含的也不要", got.contains("冒険者ギルド"))
        assertFalse("称谓不能留在候选里", got.any { it.endsWith("さん") })
        assertTrue("片假名专名要能提示：$got", got.contains("ナルト"))
    }

    @Test
    fun `单页疑似专名 受 limit 约束且去掉重复`() {
        val page = (1..40).map { "ドラゴン$it が来た" } + listOf("佐藤さんと佐藤さん")
        val got = TermExtractor.unmatched(page, emptySet(), limit = 5)
        assertTrue(got.size <= 5)
        assertEquals("不能出现重复项", got.size, got.distinct().size)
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

    @Test
    fun `跟随内置 只删指定那条覆盖 其余原样保留`() {
        val c = ctx()
        val key = "book_test_rebase"
        // 两条内置覆盖（其一曾被改成空=停用）+ 一条本书独有
        GlossaryStore.save(
            c, key, listOf(
                GlossaryEntry(ja = "お兄ちゃん", zh = "兄长大人"),
                GlossaryEntry(ja = "ギルド", zh = ""),
                GlossaryEntry(ja = "佐藤", zh = "佐藤", type = TermType.NAME),
            )
        )

        assertTrue(GlossaryStore.dropOverride(c, key, "お兄ちゃん"))
        val left = GlossaryStore.load(c, key).associateBy { it.ja }
        assertFalse("被恢复的那条要从书级文件消失", left.containsKey("お兄ちゃん"))
        assertTrue("停用标记不能被动", left.containsKey("ギルド"))
        assertTrue("本书独有条目不能被动", left.containsKey("佐藤"))

        // 恢复后 effective 该词重新跟内置
        assertEquals("哥哥", GlossaryStore.effective(c, key).first { it.ja == "お兄ちゃん" }.zh)
        // 不存在/已删的条目：返回 false，不误报成功
        assertFalse(GlossaryStore.dropOverride(c, key, "お兄ちゃん"))
    }

    @Test
    fun `编辑区中文留空且命中内置时存成停用标记`() {
        val builtin = setOf("ギルド", "お兄ちゃん")
        val got = GlossaryStore.collectEditable(
            listOf(
                "ギルド" to "",          // 留空 + 命中内置 → 停用标记
                "お兄ちゃん" to "兄长",   // 正常覆盖
                "佐藤" to "",            // 留空 + 不在内置 → 丢弃（书级空条目无意义）
                "" to "只有中文",         // 日文空 → 丢弃
                "  " to "  ",            // 全空白 → 丢弃
            ),
            builtin,
        )
        val byJa = got.associateBy { it.ja }
        assertEquals(2, got.size)
        assertEquals("", byJa.getValue("ギルド").zh)
        assertEquals("兄长", byJa.getValue("お兄ちゃん").zh)
        assertFalse(byJa.containsKey("佐藤"))
    }

    // ---------- 失效覆盖清理 ----------

    @Test
    fun `失效覆盖只认中文为空且内置已无该词`() {
        val book = listOf(
            // 内置删词后残留的停用标记 → 失效，该清
            GlossaryEntry(ja = "ガチャ", zh = "", type = TermType.TERM, note = "停用内置术语"),
            // 停用标记但内置仍有 → 用户主动停用，绝不能清
            GlossaryEntry(ja = "ギルド", zh = "", type = TermType.TERM, note = "停用内置术语"),
            // 用户自己改的译法 → 是资产，绝不能清
            GlossaryEntry(ja = "お兄ちゃん", zh = "兄长"),
            // 用户自建词条（内置没有）→ 正常条目，不是失效
            GlossaryEntry(ja = "佐藤", zh = "佐藤"),
        )
        val builtin = setOf("ギルド", "お兄ちゃん")
        val stale = GlossaryStore.staleEntries(book, builtin)
        assertEquals(listOf("ガチャ"), stale.map { it.ja })
    }

    @Test
    fun `书级为空或全部有效时没有失效覆盖`() {
        assertEquals(0, GlossaryStore.staleEntries(emptyList(), setOf("ギルド")).size)
        val ok = listOf(
            GlossaryEntry(ja = "ギルド", zh = "公会"),
            GlossaryEntry(ja = "ギルド長", zh = "", note = "停用内置术语"),
        )
        assertEquals(0, GlossaryStore.staleEntries(ok, setOf("ギルド", "ギルド長")).size)
    }

    @Test
    fun `pruneStale 真落盘：只删失效标记，用户条目和有效停用都留着`() {
        val ctx = ctx()
        val key = "prune-e2e"
        val ok = GlossaryStore.save(
            ctx, key,
            listOf(
                GlossaryEntry(ja = "ガチャ", zh = "", note = "停用内置术语"), // 内置已删 → 失效
                GlossaryEntry(ja = "ギルド", zh = "", note = "停用内置术语"), // 内置仍在 → 有效停用
                GlossaryEntry(ja = "お兄ちゃん", zh = "兄长"),               // 用户译法
            ),
        )
        assertTrue("准备数据要写成功", ok)

        assertEquals(1, GlossaryStore.pruneStale(ctx, key))

        val left = GlossaryStore.load(ctx, key).map { it.ja }
        assertFalse("失效标记应被删掉", left.contains("ガチャ"))
        assertTrue("内置仍存在的停用标记不能删", left.contains("ギルド"))
        assertTrue("用户译法不能删", left.contains("お兄ちゃん"))

        // 幂等：再清一次没有失效项，返回 0（不重复写盘）
        assertEquals(0, GlossaryStore.pruneStale(ctx, key))
    }

    /**
     * 真机数据事故：编辑区只列**书级覆盖**，内置词根本不在里面。
     * `saveOverrides` 原来把"没出现在 edited 里"当成"用户删掉了"，
     * 于是保存任意一条自定义术语 → 给全部内置词写停用标记 →
     * **整张内置表对这本书失效**。这条测试钉住"只保存用户真正编辑过的内容"。
     */
    @Test
    fun `保存自定义术语不会连带停用内置表`() {
        val key = "glossary-regression-" + System.nanoTime()
        val ok = GlossaryStore.saveOverrides(
            ctx(), key,
            listOf(GlossaryEntry(ja = "カイ", zh = "kai")),
        )
        assertTrue("写盘应成功", ok)

        val loaded = GlossaryStore.load(ctx(), key)
        assertEquals("只应落用户那一条", listOf("カイ"), loaded.map { it.ja })
        assertTrue(
            "保存自定义词绝不能产生停用标记（否则内置表整表失效）",
            loaded.none { it.note.contains("停用") },
        )
    }

    /** 显式停用（编辑器里「填日文、中文留空」）必须仍然保留 —— 修 bug 不能把正常语义一起删掉。 */
    @Test
    fun `显式停用内置词仍然保留`() {
        val key = "glossary-disable-" + System.nanoTime()
        val builtin = DefaultGlossary.load(ctx()).byJa.keys.first()
        val ok = GlossaryStore.saveOverrides(
            ctx(), key,
            listOf(GlossaryEntry(ja = builtin, zh = "", note = "停用内置术语")),
        )
        assertTrue(ok)
        val loaded = GlossaryStore.load(ctx(), key)
        assertEquals(listOf(builtin), loaded.map { it.ja })
        assertEquals("", loaded[0].zh)
    }

    /** R22：同一日文在编辑区出现多行时，以最后一行为准，且不落重复条目（与 effective 口径一致）。 */
    @Test
    fun `编辑区重复日文后行覆盖前行`() {
        val got = GlossaryStore.collectEditable(
            listOf("ギルド" to "公会", "カイ" to "凯", "ギルド" to "行会"),
            setOf("ギルド"),
        )
        assertEquals(listOf("ギルド", "カイ"), got.map { it.ja })
        assertEquals("行会", got.first { it.ja == "ギルド" }.zh)
    }

    /** R22：saveOverrides 遇到重复 ja 以最后一行为准（旧实现交给 save 的 distinctBy 会留第一条）。 */
    @Test
    fun `保存重复自定义术语后行生效`() {
        val key = "glossary-dup-" + System.nanoTime()
        val ok = GlossaryStore.saveOverrides(
            ctx(), key,
            listOf(
                GlossaryEntry(ja = "カイ", zh = "旧译"),
                GlossaryEntry(ja = "カイ", zh = "新译"),
            ),
        )
        assertTrue(ok)
        val loaded = GlossaryStore.load(ctx(), key)
        assertEquals(listOf("カイ"), loaded.map { it.ja })
        assertEquals("新译", loaded[0].zh)
    }
}
