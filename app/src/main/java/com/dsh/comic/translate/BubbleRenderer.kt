package com.dsh.comic.translate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.max
import kotlin.math.min

/**
 * 把译文**覆盖渲染**回原气泡（而不是浮在页外）。
 *
 * ## 三步走
 * 1. **采样底色** —— 从文本框内圈取出现最多的"亮色"，当作气泡底色（漫画气泡基本是白/浅灰，
 *    但偶尔有色调，直接写死白色会在网点和浅灰底上留下补丁）。
 * 2. **擦掉原文** —— 只擦文本框内**比底色明显暗**的像素（墨迹），保留网点/描边；
 *    再对框内做一次 3×3 中值，去掉擦除后的毛边。
 * 3. **排中文** —— 字号从大到小二分，直到"排得进框"；竖排原文就按竖排排（右→左逐列），
 *    横排就按横排。最小字号仍放不下时，画一块圆角白底把边界撑开一点点，
 *    **宁可略微压边也不截断**（截断是明确要避免的）。
 *
 * ## 为什么不用系统排版引擎
 * `StaticLayout` 只处理水平方向，且对"必须塞进一个小矩形"这种约束支持很差；
 * 竖排中文在 Android 上没有开箱方案。自己二分 + 逐字排反而简单可控。
 */
object BubbleRenderer {

    /** 译文最小字号（px 由调用方按页面缩放，这里用相对值）。 */
    private const val MIN_FONT_RATIO = 0.009f

    /**
     * 窄气泡的判定：平均每行字数低于这个值，就认为"气泡比文字窄得多"，
     * 必须走撑开而不是硬塞。
     *
     * 1.6 的来处：正常气泡里中文一行至少能放 2 个字（含标点）。
     * 低于它说明气泡是窄竖条 —— 那种框里横排只会被 wrap 成一列，
     * 视觉上就是"字间距很大、排成一条线"。
     */
    private const val NARROW_LINE_CHARS = 1.6f

    /** 最大字号相对页面短边的比例。 */
    private const val MAX_FONT_RATIO = 0.075f

    /**
     * 擦除阈值：低于底色的这个比例就视为墨迹。
     *
     * 从 0.72 → 0.85 → **0.92**（2026-10-20 第三次调）。
     * 每一档都是被真机截图逼出来的：
     * - 0.72：只擦掉墨迹主体，抗锯齿边缘（亮度 0.75~0.9）留着 → 白气泡上有浅灰残影
     * - 0.85：抹掉大部分边缘，但**细笔画的抗锯齿尾巴**（亮度 0.88~0.95）还在，
     *   叠加中文之后仍然能隐约看见日文轮廓（jp_fit 截图里「また負けた…」的淡痕）
     * - 0.92：把这一层也吃掉。日漫气泡内部基本是纯底色 + 文字，网点/渐变主要在
     *   气泡外的画面上，所以这个阈值不会误伤网点。
     *
     * 再往上（>0.95）就没意义了：那是"底色本身"的范围，会把整个气泡抹成纯色。
     */
    private const val INK_RATIO = 0.92f

    /**
     * 渲染一页。
     *
     * @param src      原页（不改动它）
     * @param bubbles  OCR 结构
     * @param zh       原文 → 译文
     * @return 渲染后的新位图；没有任何可渲染内容时返回 null
     */
    fun renderPage(src: Bitmap, bubbles: List<Bubble>, zh: Map<String, String>): Bitmap? {
        val targets = bubbles.filter { !zh[it.text].isNullOrBlank() }
        if (targets.isEmpty()) return null

        val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        val canvas = Canvas(out)
        val pageMin = min(out.width, out.height).toFloat()

        for (b in targets) {
            val text = zh[b.text]?.trim().orEmpty()
            if (text.isEmpty()) continue
            val rect = inflate(b.rect, 6, out.width, out.height)
            if (rect.width() < 8 || rect.height() < 8) continue

            val fill = sampleFillColor(out, rect)
            eraseText(out, rect, fill)
            drawText(canvas, text, rect, b.vertical, fill, pageMin)
        }
        return out
    }

    private fun inflate(r: Rect, pad: Int, w: Int, h: Int): Rect = Rect(
        max(0, r.left - pad),
        max(0, r.top - pad),
        min(w, r.right + pad),
        min(h, r.bottom + pad),
    )

    // ---------------- 底色采样 ----------------

    /**
     * 取框内"出现最多的亮色"。
     * 为什么用众数而不是均值：均值会被文字墨迹拉暗，导致擦除后是一片灰。
     */
    private fun sampleFillColor(bmp: Bitmap, rect: Rect): Int {
        val step = max(1, min(rect.width(), rect.height()) / 40)
        val bins = HashMap<Int, Int>()
        var y = rect.top
        while (y < rect.bottom) {
            var x = rect.left
            while (x < rect.right) {
                val c = bmp.getPixel(x, y)
                val lum = luminance(c)
                // 只统计偏亮的像素（底色候选）
                if (lum >= 0.72f) {
                    val key = ((Color.red(c) shr 3) shl 10) or ((Color.green(c) shr 3) shl 5) or (Color.blue(c) shr 3)
                    bins[key] = (bins[key] ?: 0) + 1
                }
                x += step
            }
            y += step
        }
        val best = bins.maxByOrNull { it.value }?.key ?: return Color.WHITE
        val r = ((best shr 10) and 0x1F) shl 3
        val g = ((best shr 5) and 0x1F) shl 3
        val b = (best and 0x1F) shl 3
        return Color.rgb(r, g, b)
    }

    private fun luminance(c: Int): Float {
        val r = Color.red(c) / 255f
        val g = Color.green(c) / 255f
        val b = Color.blue(c) / 255f
        return 0.2126f * r + 0.7152f * g + 0.0722f * b
    }

    // ---------------- 擦除 ----------------

    /**
     * 只擦"墨迹"：亮度低于 底色×[INK_RATIO] 的像素。
     * 这样网点、灰色描边、背景图案都能留下，不会把气泡擦成一块死白。
     */
    /**
     * 擦除框内文字。
     *
     * ★ 2026-10-20 重写：原来"逐像素按亮度擦 + 3×3 中值滤波"，
     *   真机截图里**日文残影始终消不掉**（「おはよう。どこへ行くの?」的淡痕
     *   压在中文译文底下）。提高阈值到 0.92 也没用 —— 因为**残影是中值滤波
     *   自己造出来的**：它把"已擦白的像素"和"边缘没擦干净的灰像素"平均，
     *   又生成一片新的浅灰。
     *
     *   现在的做法是**墨迹膨胀**：先按亮度标出墨迹，再把墨迹的 8 邻域一起擦掉。
     *   抗锯齿边缘本来就紧贴笔画，膨胀一圈正好覆盖，不需要后处理平滑。
     *   气泡内部是纯底色，多擦一圈没有副作用。
     */
    private fun eraseText(bmp: Bitmap, rect: Rect, fill: Int) {
        val fillLum = luminance(fill)
        val threshold = fillLum * INK_RATIO
        val w = rect.width()
        val h = rect.height()
        if (w <= 0 || h <= 0) return

        // 第一步：标记墨迹（整块读入，避免逐像素 getPixel 的开销）
        val src = IntArray(w * h)
        bmp.getPixels(src, 0, w, rect.left, rect.top, w, h)

        // 第一步：归一化"接近底色"的淡色像素。
        // 它们可能是日文细笔画的抗锯齿尾巴（亮度 0.88~0.95），也可能是中文
        // 大字在浅灰气泡上的羽化。两者都表现为"淡淡的、扫不净的痕迹"，
        // 而气泡内部本来就是底色 + 文字，归一化不会误伤什么。
        // 阈值比 INK_RATIO 松（0.85）：这是"看起来像底色的都统一成底色"，
        // 不是"是墨迹的都擦掉"，两个方向分开判。
        val flat = fillLum * 0.85f
        for (i in 0 until w * h) {
            if (luminance(src[i]) >= flat) src[i] = fill
        }

        // 第二步：标记墨迹（剩余里真正比底色暗的），再膨胀 1px 填底色。
        // 膨胀是为吃掉笔画与底色交界处的抗锯齿像素。
        val ink = BooleanArray(w * h)
        for (i in 0 until w * h) {
            if (luminance(src[i]) < threshold) ink[i] = true
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (!ink[y * w + x]) continue
                val y0 = max(0, y - 1)
                val y1 = min(h - 1, y + 1)
                val x0 = max(0, x - 1)
                val x1 = min(w - 1, x + 1)
                for (ny in y0..y1) {
                    val base = ny * w
                    for (nx in x0..x1) src[base + nx] = fill
                }
            }
        }
        bmp.setPixels(src, 0, w, rect.left, rect.top, w, h)
    }

    // ---------------- 排版 ----------------

    private fun drawText(
        canvas: Canvas,
        text: String,
        rect: Rect,
        vertical: Boolean,
        fill: Int,
        pageMin: Float,
    ) {
        val maxSize = maxFontSize(pageMin)
        val minSize = minFontSize(pageMin)
        // ★ 竖排气泡里也**用横排画中文译文**（2026-10-20 真机实测）
        //
        // 原文是日文竖排，但这里画的是**中文译文**。中文竖排需要一套自己的
        // 列宽/禁则/拉丁数字横倒处理，而且译文字数普遍比日文原文多
        // （「ずっと俺は言ってる」8 字 → 「我一直在说，凡歌，我是喜欢你的！」17 字），
        // 竖长条气泡里塞不下，字号被压到最小，最后挤成一团 —— 真机截图里
        // 三处竖排全部糊掉，比不覆盖还糟。
        // 中文横排在同样的框里能多放 30~50% 的字，可读性也更好。
        // 判断依据是**文本本身**而不是 original 的 vertical：这里只画译文。
        val useVertical = vertical && text.any { it in '\u3040'..'\u30FF' }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            color = inkColor(fill)
            textAlign = Paint.Align.LEFT
        }

        // 二分：找"塞得进框"的最大字号
        var lo = minSize
        var hi = maxSize
        var best = -1f
        repeat(12) {
            val mid = (lo + hi) / 2f
            if (fits(text, rect, mid, useVertical)) {
                best = mid
                lo = mid
            } else {
                hi = mid
            }
        }

        // 排版区域：默认就是气泡框；下面"塞不下"时会横向撑开
        var drawRect = rect
        if (best < 0f) {
            // 最小字号都塞不下：**不截断**，改成撑开一块圆角底再排
            best = minSize
            val pad = max(6f, minSize * 0.6f)
            // ★ 背景要按**文字实际需要的宽度**撑开，不能只往外扩 6px：
            //   窄竖条气泡（宽 60px 左右）里 14 个字的译文，只扩 6px 根本放不下，
            //   文字仍会被 wrap 成每行一两个字、纵向堆成一条线。
            //   以气泡中心为轴左右扩展 —— 宁可盖住一点画面，也不要排成竖线。
            val needW = wrap(text, Float.MAX_VALUE, best).maxOfOrNull { measure(it, best) } ?: 0f
            val halfW = maxOf(rect.width() / 2f, needW / 2f + pad)
            val cx = rect.exactCenterX()
            val left = cx - halfW
            val right = cx + halfW
            // 撑开后**重新求字号**：直接用 minSize 的话，框是宽了但字还是最小号，
            // 结果是几行短横线堆在一起，比竖线好不了多少（真机截图「约好东 /
            // 所以就 去吧!」就是这个）。
            // 宽度按"不超过撑开范围 + 高度不超气泡高度"二分，和上面的 fits 同一套规则。
            val wide = Rect(left.toInt(), rect.top, right.toInt(), rect.bottom)
            var wl = minSize
            var wh = maxSize
            var wb = -1f
            repeat(12) {
                val mid = (wl + wh) / 2f
                if (fits(text, wide, mid, useVertical)) {
                    wb = mid
                    wl = mid
                } else {
                    wh = mid
                }
            }
            best = if (wb > 0f) wb else minSize
            val bg = RectF(left, rect.top - pad, right, rect.bottom + pad)
            val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
            canvas.drawRoundRect(bg, pad, pad, bp)
            // 排版也用撑开后的宽度，否则 wrap 仍按原窄框算
            drawRect = wide
        }

        paint.textSize = best
        if (useVertical) drawVertical(canvas, paint, text, drawRect) else drawHorizontal(canvas, paint, text, drawRect)
    }

    /** 底色亮的用黑字，底色暗的用白字。 */
    private fun inkColor(fill: Int): Int =
        if (luminance(fill) > 0.55f) Color.BLACK else Color.WHITE

    /**
     * 字号上下限。抽成函数是为了让单测能复算"会不会撑开"：
     * 撑开分支的触发条件就是 [fits] 在 [minFontSize] 下返回 false。
     */
    internal fun minFontSize(pageMin: Float): Float = max(8f, pageMin * MIN_FONT_RATIO)

    internal fun maxFontSize(pageMin: Float): Float = max(10f, pageMin * MAX_FONT_RATIO)

    internal fun fits(text: String, rect: Rect, size: Float, vertical: Boolean): Boolean {
        if (size <= 0f) return false
        return if (vertical) {
            val perCol = maxOf(1, (rect.height() / (size * 1.04f)).toInt())
            val cols = verticalColumns(text, perCol)
            val width = cols.size * size * 1.08f
            val height = cols.maxOfOrNull { it.length }?.toFloat()?.times(size * 1.04f) ?: 0f
            width <= rect.width() && height <= rect.height()
        } else {
            val lines = wrap(text, rect.width().toFloat(), size)
            val height = lines.size * size * 1.25f
            val widest = lines.maxOfOrNull { measure(it, size) } ?: 0f
            // ★ 气泡是窄竖条时，"塞得下高度"是假象 —— 高度够是因为行数被 wrap 撑出来的，
            //   结果就是一列字。这里判"每行平均字数"，不足就交给调用方撑开。
            val avgPerLine = if (lines.isEmpty()) 0f else text.length.toFloat() / lines.size
            if (avgPerLine < NARROW_LINE_CHARS) return false
            height <= rect.height() && widest <= rect.width()
        }
    }

    internal fun measure(s: String, size: Float): Float {
        // CJK 全角近似 1 个字宽；ASCII 近似 0.55
        var w = 0f
        for (c in s) w += if (c.code < 0x2E80) size * 0.55f else size
        return w
    }

    internal fun wrap(text: String, maxWidth: Float, size: Float): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var w = 0f
        for (c in text) {
            if (c == '\n') {
                out += sb.toString(); sb.setLength(0); w = 0f; continue
            }
            val cw = if (c.code < 0x2E80) size * 0.55f else size
            if (w + cw > maxWidth && sb.isNotEmpty()) {
                out += sb.toString(); sb.setLength(0); w = 0f
            }
            sb.append(c); w += cw
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return if (out.isEmpty()) listOf(text) else out
    }

    private fun drawHorizontal(canvas: Canvas, paint: Paint, text: String, rect: Rect) {
        val size = paint.textSize
        val lines = wrap(text, rect.width().toFloat(), size)
        val lineH = size * 1.25f
        // 垂直居中
        var y = rect.top + (rect.height() - lines.size * lineH) / 2f + size
        for (line in lines) {
            val lw = measure(line, size)
            val x = rect.left + (rect.width() - lw) / 2f
            canvas.drawText(line, x, y, paint)
            y += lineH
        }
    }

    /** 竖排：逐列，从右往左；列内自上而下。 */
    private fun drawVertical(canvas: Canvas, paint: Paint, text: String, rect: Rect) {
        val size = paint.textSize
        val perCol = maxOf(1, (rect.height() / (size * 1.04f)).toInt())
        val cols = verticalColumns(text, perCol)
        val colW = size * 1.08f
        val totalW = cols.size * colW
        val maxLen = cols.maxOfOrNull { it.length } ?: 1
        val totalH = maxLen * size * 1.04f
        var xRight = rect.left + (rect.width() + totalW) / 2f
        var yTop = rect.top + (rect.height() - totalH) / 2f
        for (col in cols) {
            var y = yTop
            for (ch in col) {
                canvas.drawText(ch.toString(), xRight - colW, y + size, paint)
                y += size * 1.04f
            }
            xRight -= colW
        }
    }

    /**
     * 竖排切列：每列最多 [perCol] 个字（由框高除字号得出），换行符强制换列。
     *
     * 带**禁则**处理：句号、逗号、问号等不能出现在列首（中文竖排的硬规矩）。
     * 做法是把落在列首的标点拉回上一列末尾，允许该列略微超出一个字 ——
     * 宁可挤一点，也不要让「。」孤零零站在最上面（真机实测过这个错位）。
     */
    private fun verticalColumns(text: String, perCol: Int): List<String> {
        val n = max(1, perCol)
        val out = ArrayList<String>()
        for (seg in text.split('\n')) {
            if (seg.isEmpty()) {
                out += ""
                continue
            }
            var i = 0
            while (i < seg.length) {
                var end = minOf(i + n, seg.length)
                // 列尾后紧跟的标点一并拉进本列，避免它成为下一列的开头
                while (end < seg.length && isNoColumnStart(seg[end])) end++
                out += seg.substring(i, end)
                i = end
            }
        }
        return out
    }

    /** 不能出现在竖排列首的标点。 */
    private fun isNoColumnStart(c: Char): Boolean =
        c in "。、，．！？：；）〕】》」』”’·…—ー"
}
