package com.dsh.comic.novel

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.dsh.comic.AtomicWrite
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max

/**
 * 小说封面生成（TXT 等无内嵌封面的格式）：Canvas 画 600×800 文字封面。
 *
 * 底色由 [id] 哈希从一组低饱和暖色里选，避免每本撞色；书名居中大字（最多 4 行）、
 * 作者小字，无作者时省略。封面一律存为 `files/novels/covers/<id>.png`，与漫画封面目录隔离。
 */
object NovelCoverFactory {

    const val WIDTH = 600
    const val HEIGHT = 800
    private const val MAX_COVER_SIDE = 960

    /** 低饱和暖色底（深色书封质感，文字用暖白保证对比度）。 */
    private val PALETTE = intArrayOf(
        0xFF3B3532.toInt(), // 暖炭
        0xFF4A3B34.toInt(), // 深棕
        0xFF35434A.toInt(), // 墨蓝灰
        0xFF3F4A3C.toInt(), // 橄榄墨绿
        0xFF4A3F4C.toInt(), // 暗紫棕
        0xFF53423A.toInt(), // 焦糖棕
    )
    private val GRADIENT_END = intArrayOf(
        0xFF221E1C.toInt(),
        0xFF2B211D.toInt(),
        0xFF1F282D.toInt(),
        0xFF262E24.toInt(),
        0xFF2C252E.toInt(),
        0xFF2F2621.toInt(),
    )
    private const val TEXT_COLOR = 0xFFF2ECE6.toInt()
    private const val SUB_COLOR = 0xFFCDBFB6.toInt()

    /** 纯函数：按 id 哈希选调色板下标（单测可锁分布稳定性）。 */
    internal fun paletteIndex(id: String): Int {
        var h = 0
        for (c in id) h = 31 * h + c.code
        return Math.floorMod(h, PALETTE.size)
    }

    /** 生成文字封面（不落盘）。 */
    fun generate(id: String, title: String, author: String): Bitmap {
        val w = WIDTH
        val h = HEIGHT
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pi = paletteIndex(id)
        val bg = Paint().apply {
            shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                PALETTE[pi], GRADIENT_END[pi], Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)

        // 细边框装饰
        val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(70, 242, 236, 230)
        }
        canvas.drawRoundRect(RectF(28f, 28f, w - 28f, h - 28f), 18f, 18f, frame)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 242, 236, 230)
            strokeWidth = 2f
        }
        canvas.drawLine(90f, 548f, 150f, 548f, line)

        val name = title.trim().ifEmpty { "未命名小说" }
        val authorText = author.trim()
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TEXT_COLOR
            textSize = 58f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        val maxTextWidth = w - 120f
        val lines = wrapTitle(name, titlePaint, maxTextWidth, maxLines = 4)
        var y = 280f - (lines.size - 1) * 36f
        for (ln in lines) {
            val tw = titlePaint.measureText(ln)
            if (tw > maxTextWidth) {
                // 单字仍超宽时按可用宽度缩放本行，避免出框
                titlePaint.textSize = titlePaint.textSize * (maxTextWidth / tw)
            }
            canvas.drawText(ln, 60f, y, titlePaint)
            y += 78f
        }
        if (authorText.isNotEmpty()) {
            val authorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = SUB_COLOR
                textSize = 30f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            }
            val shown = if (authorPaint.measureText(authorText) > maxTextWidth) {
                ellipsize(authorText, authorPaint, maxTextWidth)
            } else authorText
            canvas.drawText(shown, 60f, 610f, authorPaint)
        }
        val fmtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(150, 242, 236, 230)
            textSize = 22f
            letterSpacing = 0.12f
        }
        canvas.drawText("喵阅 · 小说", 60f, h - 62f, fmtPaint)
        return bmp
    }

    /** 纯函数：按宽度折行（中文按字、英文按词优先），最多 [maxLines] 行，超出用省略号。 */
    internal fun wrapTitle(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
        if (text.isEmpty() || maxLines <= 0) return emptyList()
        val lines = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val ch = String(Character.toChars(cp))
            i += Character.charCount(cp)
            if (ch == "\n") {
                lines.add(cur.toString())
                cur.setLength(0)
                if (lines.size == maxLines) break
                continue
            }
            if (cur.isNotEmpty() && paint.measureText(cur.toString() + ch) > maxWidth) {
                lines.add(cur.toString())
                cur.setLength(0)
                if (lines.size == maxLines) {
                    // 已经占满行数：把剩下的（含当前字）拼到末行省略
                    val rest = ch + text.substring(i)
                    lines[lines.size - 1] = ellipsize(lines[lines.size - 1] + rest, paint, maxWidth)
                    return lines
                }
            }
            cur.append(ch)
        }
        if (cur.isNotEmpty() && lines.size < maxLines) lines.add(cur.toString())
        else if (cur.isNotEmpty()) {
            lines[lines.size - 1] = ellipsize(lines[lines.size - 1] + cur, paint, maxWidth)
        }
        if (lines.isEmpty()) lines.add("")
        return lines
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        val s = text.trim()
        if (paint.measureText(s) <= maxWidth) return s
        var end = s.length
        while (end > 1 && paint.measureText(s.substring(0, end) + "…") > maxWidth) end--
        return s.substring(0, end) + "…"
    }

    /** 把封面位图以 PNG 原子写入目标文件。 */
    fun savePng(bitmap: Bitmap, file: File): Boolean {
        val bytes = runCatching {
            ByteArrayOutputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return false
                out.toByteArray()
            }
        }.getOrNull() ?: return false
        return AtomicWrite.writeBytes(file, bytes)
    }

    /** 生成并保存文字封面。 */
    fun generateTo(file: File, id: String, title: String, author: String): Boolean {
        val bmp = runCatching { generate(id, title, author) }.getOrNull() ?: return false
        val ok = savePng(bmp, file)
        runCatching { bmp.recycle() }
        return ok
    }

    /**
     * 解码内嵌封面字节 → 长边压到 ~960px → 存 PNG。
     * 损坏/非图片字节返回 false（调用方回退文字封面）。
     */
    fun saveImageBytesTo(bytes: ByteArray, file: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, MAX_COVER_SIDE)
        }
        val decoded = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
            ?: return false
        val scaled = scaleDown(decoded, MAX_COVER_SIDE)
        val ok = savePng(scaled, file)
        if (scaled !== decoded) runCatching { scaled.recycle() }
        runCatching { decoded.recycle() }
        return ok
    }

    internal fun sampleSizeFor(w: Int, h: Int, maxSide: Int): Int {
        var s = 1
        var lw = max(w, h)
        while (lw / 2 >= maxSide) { lw /= 2; s *= 2 }
        return max(1, s)
    }

    private fun scaleDown(src: Bitmap, maxSide: Int): Bitmap {
        val side = max(src.width, src.height)
        if (side <= maxSide) return src
        val ratio = maxSide.toFloat() / side
        val nw = (src.width * ratio).toInt().coerceAtLeast(1)
        val nh = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }
}
