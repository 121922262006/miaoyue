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
        assertTrue("内置表应覆盖常见题材，实际 ${es.size}", es.size >= 2000)
        assertEquals("日文形式不能重复", es.size, es.distinctBy { it.ja }.size)
    }

    @Test
    fun `条目字段齐全且是干净的日文与中文`() {
        for (e in builtin()) {
            assertTrue("ja 不能为空", e.ja.isNotBlank())
            assertTrue("zh 不能为空：${e.ja}", e.zh.isNotBlank())
            assertFalse("ja 不能带占位符：${e.ja}", e.ja.contains("__T"))
            assertFalse("zh 不能带占位符：${e.zh}", e.zh.contains("__T"))
            assertTrue(
                "ja 必须是日文（或 DM/NTR 这类字母缩写）：${e.ja}",
                e.ja.any { it.isJapanese() } || e.ja.matches(Regex("[A-Za-z0-9]{1,6}")),
            )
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
    fun `不收代词与不能独立成词的活用形`() {
        val ja = builtin().map { it.ja }.toSet()
        val banned = listOf(
            // 代词：掩码后「俺たち」会变成「<占位符>たち」，只剩词尾没法翻
            "俺", "僕", "私", "あたし", "お前", "あんた", "貴様", "てめえ",
            // 只能接在词尾的活用形（やめて→やめろ 这类变体无法穷举）
            "やめて", "痛い", "おいしい", "たのしい",
        )
        for (b in banned) assertFalse("不该收：$b", ja.contains(b))
    }

    @Test
    fun `招呼语与俗语必须成套收录`() {
        val order = builtin().map { it.ja }
        fun idx(s: String) = order.indexOf(s)
        fun pair(long: String, short: String) {
            assertTrue("缺条目：$long", idx(long) >= 0)
            assertTrue("缺条目：$short", idx(short) >= 0)
            assertTrue("$long 必须排在 $short 之前", idx(long) < idx(short))
        }
        // 「ありがとう」只收短形，会把「ありがとうございます」切成「谢谢ございます」
        pair("ありがとうございました", "ありがとうございます")
        pair("ありがとうございます", "ありがとう")
        pair("おはようございます", "おはよう")
        pair("おやすみなさい", "おやすみ")
        pair("ごめんなさい", "ごめん")
        pair("お願いします", "お願い")
        pair("よろしくお願いします", "お願いします")
        pair("お疲れ様でした", "お疲れ様")
        pair("ごちそうさまでした", "ごちそうさま")
        pair("頑張ります", "頑張る")
        pair("無理やり", "無理")
        pair("うそつき", "うそ")
        // 俗语/拟声也要在表里（语气词如「マジ」故意不收：见「多义词与语气词留在表外」）
        for (w in listOf("やばい", "大丈夫", "なるほど", "ドキドキ", "ふわふわ")) {
            assertTrue("缺常见俗语/拟声：$w", idx(w) >= 0)
        }
    }

    @Test
    fun `整句招呼语掩码后不留语法残片`() {
        val glossary = builtin()
        val line = "ありがとうございます！お兄ちゃん、大丈夫？"
        val (masked, legend) = TermMasker.mask(listOf(line), glossary)

        assertFalse("不能剩「ございます」：${masked[0]}", masked[0].contains("ございます"))
        assertFalse("不能剩「お兄ちゃん」：${masked[0]}", masked[0].contains("お兄ちゃん"))
        val back = TermMasker.unmask(masked[0], legend)
        assertTrue(back, back.contains("谢谢您"))
        assertTrue(back, back.contains("哥哥"))
        assertTrue(back, back.contains("没关系"))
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
    fun `任何条目都不能排在它更长形式的后面`() {
        // 掩码是按表顺序做字面替换：只要「短串出现在长串里」且短串排前面，
        // 长串就会被切成「<占位符>+残片」（ありがとうさん  gums ございます）。
        // 排序规则（长度降序）本身就是这条不变量，这里全量校验一遍。
        val ja = builtin().map { it.ja }
        val idx = ja.withIndex().associate { (i, s) -> s to i }
        val bad = mutableListOf<String>()
        for (long in ja) {
            for (short in ja) {
                if (short == long || !long.contains(short)) continue
                if (idx.getValue(short) < idx.getValue(long)) bad += "$short 排在 $long 之前"
            }
        }
        assertTrue("有 ${bad.size} 处会被切碎：${bad.take(5)}", bad.isEmpty())
    }

    @Test
    fun `场景词汇抽查 汉化组常用面面俱到`() {
        val ja = builtin().map { it.ja }.toSet()
        val must = listOf(
            // 称谓/身份
            "おじさん", "おばさん", "花嫁", "先輩", "生徒会長", "お局様",
            // 校园/职场
            "時間割", "席替え", "文化祭", "就活", "内定", "履歴書", "忘年会", "左遷",
            // 城市/交通/店铺
            "横断歩道", "終電", "乗り換え", "コンビニ", "銭湯", "市役所",
            // 家居/饮食
            "布団", "冷蔵庫", "茶碗", "おにぎり", "食べ放題", "二日酔い",
            // 身体/医疗
            "熱中症", "救急車", "レントゲン", "麻酔", "医者",
            // 刑侦/法律
            "容疑者", "アリバイ", "裁判所", "執行猶予", "探偵",
            // 奇幻/战斗
            "賢者", "魔王軍", "召喚士", "転移陣", "魔獣", "バフ", "ラスボス",
            // 恋爱/成人
            "婚約指輪", "親権", "寝取られ", "アナル",
            // 网络/梗
            "マナーモード", "炎上", "リア充", "ネタバレ", "ツッコミ", "壁ドン",
            // 拟声
            "ドキドキ", "ゴゴゴ", "キラキラ", "ふわふわ", "ニッコリ",
            // 时间/和製漢語/熟语/惯用句/网络
            "月曜日", "気持ち", "自業自得", "猫の手も借りたい", "既読スルー",
        ).filter { it.isNotBlank() }
        val missing = must.filter { it !in ja }
        assertTrue("缺 ${missing.size} 条：$missing", missing.isEmpty())
    }

    @Test
    fun `单体字只保留历史白名单`() {
        // 单体字会被复合词切碎（庭→家庭、亀→亀甲縛り），新词一律不收。
        // 这 14 条是内置表第一版就有的，均在真机验证过，暂保留。
        val legacy = setOf(
            "盾", "鎧", "兜", "膣", "唇", "瞳", "虹",
            "駅", "靴", "机", "鞄", "罠", "鍵", "絆",
        )
        val singles = builtin().map { it.ja }.filter { it.length < 2 }.toSet()
        assertEquals("单体字集合变了：新增 ${singles - legacy}，移除 ${legacy - singles}", legacy, singles)
    }

    @Test
    fun `专名长形优先`() {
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
    fun `短流行语不吃掉常用词`() {
        val glossary = builtin()
        // 「すこ」若先命中，会把「すこし」切成「喜欢し」；「ぬい」会切碎「ぬいぐるみ」
        val (m1, l1) = TermMasker.mask(listOf("すこし待って"), glossary)
        val b1 = TermMasker.unmask(m1[0], l1)
        assertTrue(b1, b1.contains("一点"))
        assertFalse("短词吃掉了すこし：$b1", b1.contains("喜欢し"))

        val (m2, l2) = TermMasker.mask(listOf("ぬいぐるみを抱く"), glossary)
        val b2 = TermMasker.unmask(m2[0], l2)
        assertTrue(b2, b2.contains("毛绒玩偶"))
    }

    @Test
    fun `整页冒烟 逐句掩码与还原`() {
        val glossary = builtin()
        // 覆盖校园/职场/生活/奇幻/刑侦/交通七类典型对白
        val cases = listOf(
            Triple("すみません、駅はどこですか？", listOf("駅"), listOf("不好意思", "车站")),
            Triple("今日の会議、部長が怒ってた", listOf("会議", "部長"), listOf("今天", "会议", "部长")),
            Triple("お腹すいた…コンビニでおにぎり買おう", listOf("お腹", "コンビニ"), listOf("肚子", "便利店", "饭团")),
            Triple("勇者さま、魔王軍が攻めてきました！", listOf("勇者", "魔王軍"), listOf("勇者", "魔王军")),
            Triple("ごめん、明日デート行けなくなった", listOf("ごめん", "明日", "デート"), listOf("抱歉", "明天", "约会")),
            Triple("先輩、この書類の確認お願いします", listOf("先輩", "書類", "確認", "お願い"), listOf("前辈", "文件", "确认", "拜托")),
            Triple("終電に乗り遅れた…タクシーで帰ろう", listOf("終電", "タクシー"), listOf("末班车", "出租车")),
            Triple("容疑者はアリバイを主張している", listOf("容疑者", "アリバイ"), listOf("嫌疑人", "不在场证明")),
        )
        for ((line, mustMask, mustZh) in cases) {
            val (masked, legend) = TermMasker.mask(listOf(line), glossary)
            for (ja in mustMask) {
                assertFalse("「$line」里的 $ja 没被掩掉：${masked[0]}", masked[0].contains(ja))
            }
            val back = TermMasker.unmask(masked[0], legend)
            for (zh in mustZh) assertTrue("「$line」还原后缺 $zh：$back", back.contains(zh))
            assertFalse("占位符残留：$back", back.contains("__T"))
        }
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
        // 即便调用方把「内置 + 覆盖」全量传进来，与内置相同的也必须丢掉
        val edited = GlossaryStore.effective(c, key)
        assertTrue(edited.size >= 300)
        assertTrue(GlossaryStore.saveOverrides(c, key, edited))
        assertEquals("与内置一致的条目不该落盘", 0, GlossaryStore.load(c, key).size)

        // 编辑区只列书级覆盖，内置条目根本不在里面 ——
        // "没出现在 edited 里" 不等于 "用户删掉了"，不能补停用标记。
        // （旧实现补了，导致用户保存任意一条自定义术语就把内置全部停用。）
        assertTrue(GlossaryStore.saveOverrides(c, key, edited.filterNot { it.ja == "ギルド" }))
        assertEquals(
            "删掉内置条目不应产生停用标记",
            0, GlossaryStore.load(c, key).size,
        )
        assertTrue(
            "内置条目仍然生效",
            GlossaryStore.effective(c, key).any { it.ja == "ギルド" },
        )

        // 显式停用：编辑区里保留该条、中文留空（collectEditable 会生成 note=停用）
        val disabled = edited.map { if (it.ja == "ギルド") it.copy(zh = "") else it }
        assertTrue(GlossaryStore.saveOverrides(c, key, disabled))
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

    // ---------- 6. 敬称剥离 ----------

    @Test
    fun `名字后的敬称被剥掉 词汇化的不剥`() {
        val out = TermMasker.stripHonorifics(
            listOf(
                "田中さん、おはよう",
                "佐藤くんと山田様が来た",
                "鈴木氏はもう帰った",
                "その様子を見ていた",
                "氏名を書いてください",
                "ご飯ちゃんと食べた？",
                "さくらさんに会った",
                "__T0__さん",
            )
        )
        assertEquals("田中、おはよう", out[0])
        assertEquals("佐藤と山田が来た", out[1])
        assertEquals("鈴木はもう帰った", out[2])
        assertEquals("様子 里的 様 不是敬称", "その様子を見ていた", out[3])
        assertEquals("氏名 里的 氏 不是敬称", "氏名を書いてください", out[4])
        assertEquals("ちゃん 不剥：ちゃんと＝好好地", "ご飯ちゃんと食べた？", out[5])
        assertEquals("平假名名字不剥：否则 の様 会被切碎", "さくらさんに会った", out[6])
        assertEquals("占位符末字符是下划线，不是名字", "__T0__さん", out[7])
    }

    @Test
    fun `先掩码再剥敬称 已词汇化的词条不会被切碎`() {
        val g = listOf(
            GlossaryEntry("奥さん", "太太"),
            GlossaryEntry("皆さん", "大家"),
            GlossaryEntry("神様", "神明"),
            GlossaryEntry("彼氏", "男朋友"),
        )
        val lines = listOf("奥さんと皆さんが神様に祈った", "彼氏ができた")
        val (masked, legend) = TermMasker.mask(lines, g)
        val stripped = TermMasker.stripHonorifics(masked)
        assertEquals("占位符不能被剥", masked, stripped)
        assertEquals(
            listOf("太太と大家が神明に祈った", "男朋友ができた"),
            stripped.map { TermMasker.unmask(it, legend) },
        )
        // 反例钉死顺序：先剥再掩码会得到「奥と皆が神に…」这种残字
        val wrong = TermMasker.stripHonorifics(lines)
        assertTrue("顺序反了就会切出残字，实际 ${wrong[0]}", wrong[0].startsWith("奥と"))
    }

    @Test
    fun `内置表收齐了词汇化的敬称词`() {
        val byJa = builtin().associateBy { it.ja }
        for (k in listOf(
            "奥さん", "奥様", "皆さん", "みんな", "神様", "王様", "仏様", "彼氏",
            "爺さん", "婆さん", "伯父さん", "伯母さん", "叔父さん", "叔母さん",
            "ご苦労さん", "ご苦労さま", "殿様", "お嬢様", "姫様", "諸君",
        )) {
            assertTrue("内置表缺「$k」：剥敬称会从它身上切出残字", byJa.containsKey(k))
        }
    }

    // ---------- 7. 多义词与语气词不进表 ----------

    /**
     * 掩码是**字面替换**，一词一译。下面两类必须留在表外，否则每一处都会翻错：
     * - 语气词/ナ形容词（`マジ`/`ウソ`/`ダメ`/`ムリ`/`ホント`）：是句子成分不是名词，
     *   模型按上下文处理远好于锁死一个词；
     * - 多义词（`タンク`=坦克/水槽、`ヒール`=高跟鞋/治疗）：锁一个译法必然一半场景错。
     * 短词若确实要收，必须先把复合词收进来（`ダメージ` 收进来才敢收 `ダメ`——这里干脆都不收）。
     */
    @Test
    fun `多义词与语气词留在表外 交给模型按上下文翻`() {
        val byJa = builtin().associateBy { it.ja }
        for (k in listOf(
            "マジ", "ウソ", "ダメ", "ムリ", "ホント", "タンク", "ヒール", "ガチャ",
            // 2026-10-20 多义审计（version 10）新增四例，理由见下：
            "ヤバい",   // 糟糕 / 超赞，极性相反，锁死必错一半
            "フラグ",   // 字面是 flag，漫画里多是「必然发生的征兆」，锁字面等于留英文
            "フォロー", // SNS 关注 / 帮腔接话，漫画对白里后者更常见
            "フェイク", // 假消息只是其中一个意思（还有 假货/伪造/伪装）
        )) {
            assertFalse("「$k」是语气词/多义词，锁死译法会误伤（如 ダメージ、ウソップ）", byJa.containsKey(k))
        }
        assertEquals("长形优先：伤害", "伤害", byJa["ダメージ"]?.zh)
        assertEquals("坦克用无歧义的词", "坦克", byJa["戦車"]?.zh)
        assertEquals("エコー = 回声，不是 B 超", "回声", byJa["エコー"]?.zh)
    }
}
