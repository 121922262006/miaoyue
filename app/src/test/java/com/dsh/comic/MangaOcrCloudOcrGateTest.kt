package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 云端 OCR 文本闸门与本机路径对齐的定向测试。
 *
 * 本机 [MangaOcr.recognize] 对每个块走 clean → hasContent → 含假名三道闸门；
 * 云端路径之前只 `trim()` + 判空，装饰符/中文层噪声会一路进译文与缓存。
 * [MangaOcr.normalizeCloudText] 把两条链路的归一化口径收齐，这里钉住它的放行/丢弃边界。
 *
 * 走 Robolectric 与既有 MangaOcr 测试同一 runner；helper 本身只依赖 OcrText / JapaneseText。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MangaOcrCloudOcrGateTest {

    @Test
    fun `带装饰符的日文被清洗后保留`() {
        val raw = "あれ2年の東雲さんだろ...>"
        val out = MangaOcr.normalizeCloudText(raw)
        assertTrue("含假名的日文应放行", out != null)
        assertTrue("装饰尖括号应被清掉", !out!!.contains(">"))
        // 多空格收敛
        assertEquals("おはよう ございます", MangaOcr.normalizeCloudText("おはよう  ございます"))
    }

    @Test
    fun `纯装饰符清洗后为空返回 null`() {
        assertNull(MangaOcr.normalizeCloudText(">>"))
        assertNull(MangaOcr.normalizeCloudText("  |^`  "))
        assertNull(MangaOcr.normalizeCloudText(""))
    }

    @Test
    fun `不含假名的中文块返回 null`() {
        assertNull(MangaOcr.normalizeCloudText("可恶的远神坡"))
    }

    @Test
    fun `纯汉字无假名返回 null`() {
        assertNull(MangaOcr.normalizeCloudText("勇者"))
    }

    @Test
    fun `已经干净的日文原样返回`() {
        assertEquals("おはよう", MangaOcr.normalizeCloudText("おはよう"))
    }

    @Test
    fun `云端OCR默认关闭即使配置了地址也不返回端点`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.setCloudOcrUrl(ctx, "http://192.168.1.2:8770/ocr")
        Prefs.setCloudOcrUrlLan(ctx, "")
        Prefs.setCloudOcrUrlWan(ctx, "")
        Prefs.setCloudOcrManualOn(ctx, false)
        assertTrue("总开关关闭时不能上传", Prefs.cloudOcrEndpoints(ctx).isEmpty())
        Prefs.setCloudOcrManualOn(ctx, true)
        assertEquals(listOf("http://192.168.1.2:8770/ocr"), Prefs.cloudOcrEndpoints(ctx))
        Prefs.setCloudOcrManualOn(ctx, false)
        Prefs.setCloudOcrUrl(ctx, "")
    }
}
