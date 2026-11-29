package com.dsh.comic.translate

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * 用**真机真实页面**离线跑一遍 [BubbleRenderer]，导出 PNG 目视验收。
 *
 * 样本放在外部目录（截图 + OCR/译文 JSON，路径由 `MIAO_PREVIEW_DIR` 指定，
 * 默认 `preview_samples/`），没有样本就直接跳过 —— 这样 CI 上不会因为缺文件而红。
 *
 * 样本生成方式：
 * 1. 手机截屏 → 裁出漫画页 → `page_real.png`
 * 2. POST 给 `tools/manga_ocr_server.py` 拿气泡
 * 3. Sakura 翻译 → 合并成 `ocr_zh.json`（`{bubbles:[...], zh:{日文:中文}}`）
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BubbleRealPagePreview {

    private val dir = File(System.getenv("MIAO_PREVIEW_DIR") ?: "preview_samples")

    @Test
    fun renderRealPage() {
        val img = File(dir, "page_real.png")
        val json = File(dir, "ocr_zh.json")
        if (!img.isFile || !json.isFile) {
            println("SKIP: 没有真机样本")
            return
        }
        val src = BitmapFactory.decodeFile(img.path) ?: return
        val root = org.json.JSONObject(json.readText(Charsets.UTF_8))
        val arr = root.getJSONArray("bubbles")
        val zhObj = root.getJSONObject("zh")

        val bubbles = ArrayList<Bubble>(arr.length())
        val zh = HashMap<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val r = o.getJSONArray("rect")
            val t = o.getString("text")
            bubbles += Bubble(
                rect = Rect(r.getInt(0), r.getInt(1), r.getInt(2), r.getInt(3)),
                text = t,
                lines = listOf(t),
                vertical = o.optBoolean("vertical", true),
            )
            val z = if (zhObj.has(t)) zhObj.getString(t) else ""
            if (z.isNotBlank()) zh[t] = z
        }

        val out = BubbleRenderer.renderPage(src, bubbles, zh) ?: run {
            println("SKIP: renderPage 返回 null")
            return
        }
        val f = File("build/page_real_rendered.png")
        f.parentFile?.mkdirs()
        FileOutputStream(f).use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("RENDERED=" + f.absolutePath + "  bubbles=" + bubbles.size + " zh=" + zh.size)
    }
}
