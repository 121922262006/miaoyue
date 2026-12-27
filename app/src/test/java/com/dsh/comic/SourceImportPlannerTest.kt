package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.source.SourceImportPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R39：统一书源导入识别/兼容分析/结果统计单测。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SourceImportPlannerTest {

    @Before
    fun clearSources() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        SourceStore.save(ctx, emptyList())
    }

    @Test
    fun snapshotAndNestedSourceRecognized() {
        val text = """{"version":1,"sources":[
            {"id":"s1","name":"源一","url":"https://a.example","rules":{"searchUrl":"/s?q={key}","searchList":"li","chapterList":"a","contentUrl":"img"}}
        ]}"""
        val p = SourceImportPlanner.analyzeText(text)
        assertEquals(SourceImportPlanner.Kind.MIAOYUE_SNAPSHOT, p.kind)
        assertEquals(1, p.items.size)
        assertEquals("源一", p.items[0].source.name)
        assertFalse(p.items[0].partial)
        assertTrue(p.rejected.isEmpty())
    }

    @Test
    fun legadoFlatSourceMapsRulesAndReportsUnsupportedFields() {
        val text = """[{"bookSourceName":"皮皮源","bookSourceUrl":"https://b.example","ruleSearchUrl":"/search?q={{key}}",
            "ruleSearchList":"div.book","ruleSearchName":"a@title","ruleBookName":"h1",
            "ruleChapterList":"ul@li","ruleBookContent":"img@src","loginUrl":"https://login.example","jsLib":"alert(1)"}]"""
        val p = SourceImportPlanner.analyzeText(text)
        assertEquals(SourceImportPlanner.Kind.LEGADO_FLAT, p.kind)
        assertEquals(1, p.items.size)
        val item = p.items[0]
        assertEquals("皮皮源", item.source.name)
        assertEquals("https://b.example", item.source.url)
        assertTrue(item.source.rules.searchList.isNotEmpty())
        assertTrue(item.partial)
        assertTrue(item.unsupportedFields.contains("loginUrl"))
        assertTrue(item.unsupportedFields.contains("jsLib"))
    }

    @Test
    fun legadoAliasFieldsMapToRuleSetAndDisappearFromUnsupported() {
        val text = """{"bookSourceName":"别名源","bookSourceUrl":"https://c.example","bookSourceComment":"说明",
            "bookSourceIcon":"https://c/icon.png","ruleSearchUrl":"/s?q={{key}}","ruleSearchList":"li",
            "ruleExploreUrl":"/explore","ruleSearchBookUrl":"a@href","ruleFindBookUrl":"a@href",
            "ruleBookCoverUrl":"img@src","ruleBookIntroduce":"p@text","ruleBookLastChapterName":"span",
            "ruleChapterList":"ul","ruleBookContent":"img@src"}"""
        val p = SourceImportPlanner.analyzeText(text)
        assertEquals(SourceImportPlanner.Kind.LEGADO_FLAT, p.kind)
        val s = p.items.single().source
        assertEquals("说明", s.comment)
        assertEquals("https://c/icon.png", s.icon)
        assertTrue(s.rules.exploreUrl.isNotEmpty())
        assertTrue(s.rules.searchBookUrl.isNotEmpty())
        assertTrue(s.rules.findBookUrl.isNotEmpty())
        assertTrue(s.rules.bookCoverUrl.isNotEmpty())
        assertTrue(s.rules.bookIntroduce.isNotEmpty())
        assertTrue(s.rules.bookLastChapter.isNotEmpty())
        assertTrue(p.items.single().unsupportedFields.isEmpty())
    }

    @Test
    fun mihonIndexObjectAndArrayAreRecognizedNotImportedAsSources() {
        val obj = """{"extensionList":{"extensions":[{"name":"X","packageName":"p.x","resources":{"apkUrl":"https://e/x.apk"},"sources":[]}]}}"""
        val po = SourceImportPlanner.analyzeText(obj)
        assertEquals(SourceImportPlanner.Kind.MIHON_REPO_INDEX, po.kind)
        assertTrue(po.isMihonRepo)
        assertTrue(po.items.isEmpty())
        val arr = """[{"name":"Y","pkg":"p.y","apk":"https://e/y.apk","lang":"zh","version":"1","sources":[]}]"""
        val pa = SourceImportPlanner.analyzeText(arr)
        assertEquals(SourceImportPlanner.Kind.MIHON_REPO_INDEX, pa.kind)
    }

    @Test
    fun badInputGivesActionableReason() {
        assertEquals(SourceImportPlanner.Kind.UNKNOWN, SourceImportPlanner.analyzeText("hello world").kind)
        assertNotNull(SourceImportPlanner.analyzeText("{bad json").error)
        val noRules = SourceImportPlanner.analyzeText("""[{"id":"x","name":"只有名字"}]""")
        assertTrue(noRules.items.isEmpty())
        assertTrue(noRules.error!!.contains("没解析出可用的书源"))
        assertTrue(noRules.rejected.isNotEmpty())
    }

    @Test
    fun urlClassificationAndSafety() {
        val repo = SourceImportPlanner.classifyUrl("github.com/u/r")
        assertEquals(SourceImportPlanner.UrlKind.REPO_ADDRESS, repo.kind)
        assertEquals("https://github.com/u/r", repo.url)
        val blob = SourceImportPlanner.classifyUrl("https://github.com/u/r/blob/main/repo/index.json")
        assertEquals(SourceImportPlanner.UrlKind.DIRECT_URL, blob.kind)
        assertEquals("https://raw.githubusercontent.com/u/r/main/repo/index.json", blob.url)
        val direct = SourceImportPlanner.classifyUrl("example.com/sources.json")
        assertEquals(SourceImportPlanner.UrlKind.DIRECT_URL, direct.kind)
        assertEquals("https://example.com/sources.json", direct.url)
        assertEquals(SourceImportPlanner.UrlKind.INVALID, SourceImportPlanner.classifyUrl("javascript:alert(1)").kind)
        assertEquals(SourceImportPlanner.UrlKind.INVALID, SourceImportPlanner.classifyUrl("file:///etc/passwd").kind)
        assertTrue(SourceImportPlanner.looksLikeUrl("https://x.example/a.json"))
        assertFalse(SourceImportPlanner.looksLikeUrl("""{"a":1}"""))
        assertEquals(2, SourceImportPlanner.fetchCandidates("https://raw.githubusercontent.com/u/r/main/index.json").size)
    }

    @Test
    fun recentImportsRememberNewestDedupAndCapAtFive() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("source_import_recent", Context.MODE_PRIVATE).edit().clear().commit()
        for (i in 1..6) SourceStore.rememberImport(ctx, "https://e.example/$i.json")
        val list = SourceStore.recentImports(ctx)
        assertEquals(5, list.size)
        assertEquals("https://e.example/6.json", list.first())
        SourceStore.rememberImport(ctx, "https://e.example/3.json")
        assertEquals("https://e.example/3.json", SourceStore.recentImports(ctx).first())
        assertEquals(5, SourceStore.recentImports(ctx).size)
    }

    @Test
    fun addWithReportCountsAddedUpdatedSkipped() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val s1 = SourceImportPlanner.analyzeText(
            """{"id":"s1","name":"源一","url":"https://a.example","rules":{"searchUrl":"/s","searchList":"li","chapterList":"a","contentUrl":"img"}}"""
        ).items.single().source
        val r1 = SourceStore.addWithReport(ctx, listOf(s1))
        assertEquals(SourceStore.AddReport(1, 0, 0), r1)
        val r2 = SourceStore.addWithReport(ctx, listOf(s1))
        assertEquals(SourceStore.AddReport(0, 0, 1), r2)
        val s2 = SourceImportPlanner.analyzeText(
            """{"id":"s1","name":"源一改名","url":"https://a.example","rules":{"searchUrl":"/s","searchList":"li","chapterList":"a","contentUrl":"img"}}"""
        ).items.single().source
        val r3 = SourceStore.addWithReport(ctx, listOf(s2))
        assertEquals(SourceStore.AddReport(0, 1, 0), r3)
        assertEquals(1, SourceStore.list(ctx).size)
        assertEquals("源一改名", SourceStore.list(ctx).single().name)
    }
}