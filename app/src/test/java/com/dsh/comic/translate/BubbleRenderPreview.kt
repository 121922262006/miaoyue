package com.dsh.comic.translate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * 一次性目视验证：造一页"假漫画"（黑线 + 网点 + 各种形状的气泡），
 * 左边原图、右边译文，导出 PNG 用肉眼比。
 *
 * 不是断言型用例，留着当排障工具用。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BubbleRenderPreview {

    @Test
    fun preview() {
        val w = 900
        val h = 1300
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        c.drawColor(Color.WHITE)

        // ── 假画面：斜黑线 ──
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        for (i in 0 until 14) c.drawLine(0f, i * 40f, 900f, i * 40f + 140f, ink)
        // ── 假画面：网点 ──
        val tone = Paint().apply { color = Color.rgb(150, 150, 150) }
        for (y in 700 until 1050 step 6) {
            for (x in 60 until 860 step 6) {
                if ((x / 6 + y / 6) % 2 == 0) c.drawRect(x.toFloat(), y.toFloat(), x + 3f, y + 3f, tone)
            }
        }
        // ── 假画面：一块深色阴影 ──
        c.drawRect(0f, 380f, 120f, 700f, Paint().apply { color = Color.rgb(60, 60, 60) })

        val bubbles = listOf(
            // A 竖长条 60×400：必须撑开
            Bubble(Rect(700, 200, 760, 600), "ああああああああ", emptyList(), true),
            // B 小方气泡 90×80：最容易退到最小字号
            Bubble(Rect(120, 120, 210, 200), "いいいいいい", emptyList(), false),
            // C / D 相邻（左右各留 5px）：检验撑开不会撞进邻居、不会互相压字
            Bubble(Rect(380, 250, 560, 330), "うううううううううう", emptyList(), false),
            Bubble(Rect(565, 262, 720, 342), "ええええええええええ", emptyList(), false),
            // E 框压在网点上：检验擦除不再把整框刷白
            Bubble(Rect(150, 720, 420, 900), "おおおおおおおおおおおお", emptyList(), false),
        )
        val zh = mapOf(
            "ああああああああ" to "我一直在说话",
            "いいいいいい" to "怎么办 怎么办?",
            "うううううううううう" to "不对，玩过玩具可不够满足哦绝对",
            "ええええええええええ" to "既然你都这么说了那就试试",
            "おおおおおおおおおおおお" to "嗯……难得嘛，想让你也用手试试",
        )

        val out = BubbleRenderer.renderPage(src, bubbles, zh) ?: error("renderPage 返回 null")

        // 左：原图 / 右：译文
        val sheet = Bitmap.createBitmap(w * 2 + 20, h, Bitmap.Config.ARGB_8888)
        val sc = Canvas(sheet)
        sc.drawColor(Color.DKGRAY)
        sc.drawBitmap(src, 0f, 0f, null)
        sc.drawBitmap(out, (w + 20).toFloat(), 0f, null)

        val f = File("build/preview_render.png")
        f.parentFile?.mkdirs()
        FileOutputStream(f).use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("PREVIEW_SAVED=" + f.absolutePath)
    }
}
