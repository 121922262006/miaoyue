package com.dsh.comic.translate

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P2-5 manifest 导出/导入的安全与合并回归（2026-11-16）。
 *
 * 导入文件来自外部，最怕两件事：① 格式错误读成半份译文，用户以为 PC 修改生效了；
 * ② 畸形坐标/超长文本把渲染打崩。这里把两类都钉住。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManifestIoTest {

    private fun manifest(vararg pages: Pair<Int, JSONObject>): String =
        JSONObject().apply {
            put("schemaVersion", ManifestIo.SUPPORTED_SCHEMA)
            put("bookKey", "test-book")
            put("pages", JSONObject().apply { pages.forEach { put(it.first.toString(), it.second) } })
        }.toString()

    private fun pageObj(
        bubbles: List<JSONObject> = listOf(bubbleObj()),
        zh: Map<String, String> = mapOf("おはよう" to "早上好"),
        rendered: String = "3.jpg",
    ) = JSONObject().apply {
        put("bubbles", org.json.JSONArray().apply { bubbles.forEach { put(it) } })
        put("zh", JSONObject().apply { zh.forEach { (k, v) -> put(k, v) } })
        put("rendered", rendered)
        put("updatedAt", 1000L)
    }

    private fun bubbleObj(
        ja: String = "おはよう",
        l: Int = 10, t: Int = 20, r: Int = 110, b: Int = 70,
    ) = JSONObject().apply {
        put("l", l); put("t", t); put("r", r); put("b", b)
        put("v", false); put("ja", ja)
    }

    @Test
    fun parseValidManifest() {
        val result = ManifestIo.parse(manifest(3 to pageObj()))!!
        assertEquals(1, result.pages.size)
        val p = result.pages[3]!!
        assertEquals("早上好", p.zh["おはよう"])
        assertEquals(10, p.bubbles[0].rect.left)
    }

    @Test
    fun parseRejectsWrongSchema() {
        val bad = JSONObject().apply {
            put("schemaVersion", 999)
            put("pages", JSONObject().apply { put("3", pageObj()) })
        }.toString()
        assertNull("版本不认识要整份拒绝，不能读半份", ManifestIo.parse(bad))
    }

    @Test
    fun parseRejectsBadCoordinates() {
        // right <= left → 渲染会算出负宽
        val bad = manifest(3 to pageObj(bubbles = listOf(bubbleObj(l = 100, r = 50))))
        assertNull(ManifestIo.parse(bad))
    }

    @Test
    fun parseRejectsNegativeCoord() {
        val bad = manifest(3 to pageObj(bubbles = listOf(bubbleObj(l = -1))))
        assertNull(ManifestIo.parse(bad))
    }

    @Test
    fun parseRejectsOversizedCoord() {
        val bad = manifest(3 to pageObj(bubbles = listOf(bubbleObj(r = 999999))))
        assertNull(ManifestIo.parse(bad))
    }

    @Test
    fun parseRejectsTooManyBubbles() {
        val many = (0..200).map { bubbleObj(ja = "第${it}句") }
        val bad = manifest(3 to pageObj(bubbles = many))
        assertNull(ManifestIo.parse(bad))
    }

    @Test
    fun parseSkipsPagesWithNoTranslation() {
        val empty = pageObj(zh = emptyMap())
        val good = pageObj()
        val result = ManifestIo.parse(manifest(3 to empty, 4 to good))!!
        assertEquals(1, result.pages.size)
        assertNull(result.pages[3])
        assertEquals(1, result.skipped)
    }

    @Test
    fun importedPageNeverKeepsRenderedName() {
        val result = ManifestIo.parse(manifest(3 to pageObj(rendered = "pc-edit.jpg")))!!
        assertNull("PC 回传的文件名在本机无意义，且改过气泡后旧图必过期", result.pages[3]!!.rendered)
    }

    @Test
    fun merge_importedPageWins() {
        val local = mapOf(3 to PageTranslation(3, emptyList(), mapOf("おはよう" to "旧译文"), "3.jpg", 1L))
        val imported = ManifestIo.parse(manifest(3 to pageObj()))!!.pages
        val merged = ManifestIo.merge(local, imported)
        assertEquals("早上好", merged[3]!!.zh["おはよう"])
        assertNull("旧 jpg 必须作废，否则盖住新译文", merged[3]!!.rendered)
    }

    @Test
    fun merge_keepsUnimportedPages() {
        val local = mapOf(
            3 to PageTranslation(3, emptyList(), mapOf("a" to "甲"), null, 1L),
            4 to PageTranslation(4, emptyList(), mapOf("b" to "乙"), "4.jpg", 1L),
        )
        val imported = ManifestIo.parse(manifest(3 to pageObj()))!!.pages
        val merged = ManifestIo.merge(local, imported)
        assertEquals("乙", merged[4]!!.zh["b"])
        assertEquals("4.jpg", merged[4]!!.rendered)
        assertTrue(merged.size == 2)
    }

    @Test
    fun parseRejectsMalformedJson() {
        assertNull(ManifestIo.parse("{not json"))
        assertNotNull(ManifestIo.parse(manifest(3 to pageObj())))
    }

    @Test
    fun parseRejectsNonCanonicalPageKey() {
        // "03" / "+3" 与 "3" 指同一页：接受会让同一页被两个键互相覆盖，无法与导出格式互认 → 整份拒绝
        assertNull(ManifestIo.parse(manifest(3 to pageObj()).replace("\"3\"", "\"03\"")))
        assertNull(ManifestIo.parse(manifest(3 to pageObj()).replace("\"3\"", "\"+3\"")))
        assertNotNull("规范页号照常接受", ManifestIo.parse(manifest(3 to pageObj())))
    }

    @Test
    fun parseRejectsWrongBookKey() {
        val json = manifest(3 to pageObj())
        assertNull("导错书要整份拒绝", ManifestIo.parse(json, expectedKey = "别的书"))
        assertNotNull(ManifestIo.parse(json, expectedKey = "test-book"))
        assertNotNull("不传 expectedKey 时不校验（向后兼容）", ManifestIo.parse(json))
    }
}
