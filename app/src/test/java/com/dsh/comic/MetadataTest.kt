package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 元数据刮削的纯逻辑部分（P2-⑲）。
 *
 * 两个最容易出错的地方：
 * 1. **本地文件名 → 搜索词**的清洗（不清干净，搜索必然搜不到）；
 * 2. **真实 API 响应的字段形状**（Bangumi 的 infobox 值可能是字符串也可能是列表、
 *    AniList 的标题有三个字段……这些都拿真实响应样例钉住）。
 */
class MetadataTest {

    // ---------------- 标题清洗 ----------------

    @Test
    fun cleanTitleStripsCommonNoise() {
        assertEquals(
            "漫画名",
            Metadata.cleanTitle("[某汉化组] 漫画名 第01话 (C99) [作者名].cbz")
        )
        assertEquals("书名", Metadata.cleanTitle("书名 - 第 12 卷.pdf"))
        assertEquals("Series Name", Metadata.cleanTitle("Series Name Vol.3.zip"))
        assertEquals("区间测试", Metadata.cleanTitle("区间测试 999973-1565374"))
    }

    @Test
    fun cleanTitleNeverReturnsGarbage() {
        assertEquals("", Metadata.cleanTitle("[汉化组].cbz"))
        assertEquals("", Metadata.cleanTitle(""))
    }

    @Test
    fun volumeNumberIsNotMistakenForExtension() {
        // 真机踩到的坑：书架里的标题**已经不带扩展名**了，无脑 substringBeforeLast('.')
        // 会把 "Berserk vol.1" 变成 "Berserk vol"，卷号规则匹配不到 → 查询词里留个孤立 "vol"
        // → 两个源都返回 0 条，看起来像"刮不到"，其实是查询词被自己弄坏了。
        assertEquals("Berserk", Metadata.cleanTitle("Berserk vol.1"))
        assertEquals("Berserk", Metadata.cleanTitle("Berserk vol.1.cbz"))
        assertEquals("书名", Metadata.cleanTitle("书名 第 12 卷"))
        // 真扩展名还是要能去掉
        assertEquals("Series Name", Metadata.cleanTitle("Series Name.zip"))
    }

    @Test
    fun queryVariantsKeepBracketedSeriesName() {
        // 真实案例：方括号里是**系列名**，不是汉化组 —— 只删括号会把最有辨识度的词丢掉
        val raw = "994173 [Kunkakunka Teikoku] Cosplay Taimashi Seina-chan no Junan"
        val variants = Metadata.queryVariants(raw)
        assertTrue("至少要给出一个候选", variants.isNotEmpty())
        assertTrue(
            "去括号版与保留括号版都要在候选里：$variants",
            variants.any { it.contains("Kunkakunka") }
        )
        assertTrue("长数字 id 应当被清掉：$variants", variants.none { it.contains("994173") })
    }

    @Test
    fun queryVariantsDropNoiseGroups() {
        val variants = Metadata.queryVariants("[某汉化组] 漫画名 第01话 (C99).cbz")
        assertTrue("汉化组名不该作为候选：$variants", variants.none { it.contains("汉化组") })
        assertTrue(variants.contains("漫画名"))
        // 展会码 C99 属于噪声组名
        assertTrue(variants.none { it.equals("C99", ignoreCase = true) })
    }

    // ---------------- 相似度 ----------------

    @Test
    fun similarityHandlesContainmentAndPartialMatch() {
        assertEquals(100, Metadata.similarity("進撃の巨人", "進撃の巨人"))
        assertEquals("包含关系给高分", 88, Metadata.similarity("進撃の巨人 第1巻", "進撃の巨人"))
        assertTrue("半匹配应在 40~90 之间", Metadata.similarity("進撃の巨人", "進撃の巨人 番外編") in 40..90)
        assertEquals("完全无关", 0, Metadata.similarity("完全不同的东西", "進撃の巨人"))
        assertEquals("空串不崩", 0, Metadata.similarity("", "x"))
    }

    @Test
    fun similarityIsFullWidthInsensitive() {
        // 全角/半角、大小写、标点差异不该影响判断
        assertEquals(100, Metadata.similarity("ＡＢＣ　漫画", "abc 漫画"))
    }

    // ---------------- Bangumi 解析 ----------------

    private val bangumiSample = """
    {"results":2,"list":[
      {"id":12345,"name":"Kunkakunka Teikoku","name_cn":"某个中文名",
       "images":{"large":"https://lain.bgm.tv/pic/cover/l/xx.jpg"},
       "summary":"这是简介。","air_date":"2004-01-01","rating":{"score":8.1},
       "tags":[{"name":"漫画"},{"name":"搞笑"}],
       "infobox":[{"key":"作者","value":"某作者"},{"key":"出版社","value":[{"v":"某社"}]}]},
      {"id":6789,"name":"別の本","name_cn":"","images":{},"summary":null,
       "air_date":"","rating":{},"tags":[],"infobox":[]}
    ]}
    """.trimIndent()

    @Test
    fun parseBangumiReadsAllFields() {
        val list = Metadata.parseBangumi(bangumiSample)
        assertEquals(2, list.size)
        val a = list[0]
        assertEquals("bangumi", a.source)
        assertEquals("12345", a.id)
        assertEquals("某个中文名", a.title)
        assertEquals("Kunkakunka Teikoku", a.originalTitle)
        assertEquals("某作者", a.author)
        assertEquals("这是简介。", a.summary)
        assertEquals(listOf("漫画", "搞笑"), a.tags)
        assertEquals(2004, a.year)
        assertEquals(8.1, a.score, 0.001)
        assertTrue(a.coverUrl.endsWith(".jpg"))
        assertEquals("https://bgm.tv/subject/12345", a.url)
    }

    @Test
    fun parseBangumiHandlesMissingAndListValuedInfobox() {
        val list = Metadata.parseBangumi(bangumiSample)
        val b = list[1]
        assertEquals("name_cn 为空时回退 name", "別の本", b.title)
        assertEquals(0, b.year)
        assertEquals(0.0, b.score, 0.001)
        assertTrue(b.tags.isEmpty())
        // 第二个没有作者，回退到出版社（这里是空）
        assertEquals("", b.author)
        // infobox 的 value 是列表时也要能读
        assertEquals("某作者", Metadata.parseBangumi(bangumiSample)[0].author)
    }

    @Test
    fun parseBangumiSurvivesJunk() {
        assertTrue(Metadata.parseBangumi(null).isEmpty())
        assertTrue(Metadata.parseBangumi("").isEmpty())
        assertTrue(Metadata.parseBangumi("不是 JSON").isEmpty())
        assertTrue(Metadata.parseBangumi("""{"results":0}""").isEmpty())
    }

    // ---------------- AniList 解析 ----------------

    private val anilistSample = """
    {"data":{"Page":{"media":[
      {"id":30002,"title":{"romaji":"Berserk","native":"ベルセルク","english":"Berserk"},
       "description":"Guts is a <br> branded swordsman.",
       "coverImage":{"large":"https://s4.anilist.co/file/x.jpg"},
       "startDate":{"year":1989},"averageScore":92,"genres":["Action","Drama"],
       "staff":{"edges":[{"node":{"name":{"full":"Miura Kentaro"}}}]}}
    ]}}}
    """.trimIndent()

    @Test
    fun parseAniListReadsAllFields() {
        val list = Metadata.parseAniList(anilistSample)
        assertEquals(1, list.size)
        val a = list[0]
        assertEquals("anilist", a.source)
        assertEquals("Berserk", a.title)
        assertEquals("ベルセルク", a.originalTitle)
        assertEquals("Miura Kentaro", a.author)
        assertTrue("简介里的标签要去掉", !a.summary.contains("<br>"))
        assertEquals(1989, a.year)
        assertEquals("92 分要换算成 10 分制", 9.2, a.score, 0.001)
        assertEquals(listOf("Action", "Drama"), a.tags)
        assertEquals("https://anilist.co/manga/30002", a.url)
    }

    @Test
    fun parseAniListSurvivesJunk() {
        assertTrue(Metadata.parseAniList(null).isEmpty())
        assertTrue(Metadata.parseAniList("""{"data":{}}""").isEmpty())
        assertTrue(Metadata.parseAniList("[]").isEmpty())
    }

    // ---------------- 排序 ----------------

    @Test
    fun rankPutsBestMatchFirst() {
        val list = listOf(
            Metadata.Candidate("bangumi", "1", "完全无关的作品"),
            Metadata.Candidate("bangumi", "2", "進撃の巨人"),
            Metadata.Candidate("bangumi", "3", "進撃の巨人 番外編"),
        )
        val ranked = Metadata.rank("進撃の巨人", list)
        assertEquals("2", ranked.first().id)
    }

    @Test
    fun rankDedupesSameWorkAcrossSources() {
        val list = listOf(
            Metadata.Candidate("bangumi", "1", "Berserk"),
            Metadata.Candidate("anilist", "2", "Berserk"),
        )
        assertEquals("同一部作品只留一条", 1, Metadata.rank("Berserk", list).size)
    }
}
