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
 * 但偶尔有色调，直接写死白色会在网点和浅灰底上留下补丁）。
 * 2. **擦掉原文** —— 只擦文本框内**比底色明显暗**的像素（墨迹），保留网点/描边；
 * 再对框内做一次 3×3 中值，去掉擦除后的毛边。
 * 3. **排中文** —— 字号从大到小二分，直到"排得进框"；竖排原文就按竖排排（右→左逐列），
 * 横排就按横排。最小字号仍放不下时，画一块圆角白底把边界撑开一点点，
 * **宁可略微压边也不截断**（截断是明确要避免的）。
 *
 * ## 为什么不用系统排版引擎
 * `StaticLayout` 只处理水平方向，且对"必须塞进一个小矩形"这种约束支持很差；
 * 竖排中文在 Android 上没有开箱方案。自己二分 + 逐字排反而简单可控。
 */
object BubbleRenderer {

    /** 译文最小字号（px 由调用方按页面缩放，这里用相对值）。 */
    private const val MIN_FONT_RATIO = 0.009f

    /**
     * 「看得清」的目标字号：页面短边的比例。
     *
     * [MIN_FONT_RATIO] = 0.009 只是**几何下限**
     * （再小二分就没意义），不是可读标准 —— 它在 2048 页面上是 18.4px，
     * 而页面是按屏宽缩放显示的，缩到 1080 宽只剩 9.7px。真机截图里
     * 「怎么办 怎么办?」「既然你都这么说了」那种糊字就是它。
     *
     * 二分出来的字号低于这个目标时，**宁可撑开气泡换大字号**，不再满足于
     * 「塞得下就行」。0.021 在 2048 页面上是 43px、1080 上是 22.7px，
     * 缩到屏宽约 22px，与日漫原文字号（约 1.5~2mm）相当。
     */
    private const val COMFORT_RATIO = 0.021f

    /**
     * 硬下限：撑开到上限仍达不到 [COMFORT_RATIO] 时的兜底字号。
     *
     * 低于它就别指望看清了。这里选择**略微溢出气泡也要按这个字号画**，
     * 而不是退回 8px 碎字 —— 底块是跟着文字块走的，溢出不会变成大白框。
     */
    private const val HARD_MIN_RATIO = 0.014f

    /**
     * 窄气泡的判定：平均每行字数低于这个值，就认为"气泡比文字窄得多"，
     * 必须走撑开而不是硬塞。
     *
     * 1.6 的来处：正常气泡里中文一行至少能放 2 个字（含标点）。
     * 低于它说明气泡是窄竖条 —— 那种框里横排只会被 wrap 成一列，
     * 视觉上就是"字间距很大、排成一条线"。
     */
    private const val NARROW_LINE_CHARS = 1.6f

    /**
     * 可读性下限：横排中文**每行至少几个字**。
     *
     * `NARROW_LINE_CHARS = 1.6` 只拦「一列字」的极端竖线，拦不住真机截图里
     * 「笨拙 / 但是如果 / 用手的 / 话，应该 / 会勃起 / 吧」这种每行 3~4 字、
     * 五六行堆成方块的排版 —— 它**塞得下**，只是不好读。
     *
     * 5 字是中文阅读的下限：低于它，视线每行都要重新起头，读起来像竖排假名。
     * 与 `NARROW_LINE_CHARS` 分开是有意的：那是「几何上是否还有救」，
     * 这是「读起来是否顺」，后者必须同时约束**撑开之后**的二分，否则框撑宽了
     * 字号又被放大回去，碎字原样复活。
     */
    private const val MIN_CHARS_PER_LINE = 5f

    /** 短于这个字数的句子不套行宽下限（4 个字本来就不可能达到 5 字/行）。 */
    private const val MIN_BODY_CHARS = 8

    /** 最大字号相对页面短边的比例。 */
    private const val MAX_FONT_RATIO = 0.075f

    /**
     * 擦除阈值：低于底色的这个比例就视为墨迹。
     *
     * 从 0.72 → 0.85 → **0.92**（第三次调）。
     * 每一档都是被真机截图逼出来的：
     * - 0.72：只擦掉墨迹主体，抗锯齿边缘（亮度 0.75~0.9）留着 → 白气泡上有浅灰残影
     * - 0.85：抹掉大部分边缘，但**细笔画的抗锯齿尾巴**（亮度 0.88~0.95）还在，
     * 叠加中文之后仍然能隐约看见日文轮廓（jp_fit 截图里「また負けた…」的淡痕）
     * - 0.92：把这一层也吃掉。日漫气泡内部基本是纯底色 + 文字，网点/渐变主要在
     * 气泡外的画面上，所以这个阈值不会误伤网点。
     *
     * 再往上（>0.95）就没意义了：那是"底色本身"的范围，会把整个气泡抹成纯色。
     */
    private const val INK_RATIO = 0.92f

    /**
     * 一个气泡的"渲染计划"：先把所有气泡的排版都算完，再统一画。
     *
     * 拆成"算"和"画"两阶段是为了解决真机上的白框互相覆盖 —— 见 [renderPage]。
     */
    private class Plan(
        /** 气泡框（OCR 给的，已 inflate）；擦除和居中都以它为准 */
        val rect: Rect,
        /** 采样出来的气泡底色 */
        val fill: Int,
        val text: String,
        /** 原文是否竖排 */
        val vertical: Boolean,
    ) {
        /** 译文是否按竖排画（含假名才竖排；中文译文不竖排） */
        var useVertical: Boolean = false
        var size: Float = 0f
        /** 实际排版区：可能被撑开，默认等于 [rect] */
        var drawRect: Rect = rect
    }

    /**
     * 渲染一页。
     *
     * @param src 原页（不改动它）
     * @param bubbles OCR 结构
     * @param zh 原文 → 译文
     * @return 渲染后的新位图；没有任何可渲染内容时返回 null
     */
    fun renderPage(src: Bitmap, bubbles: List<Bubble>, zh: Map<String, String>): Bitmap? {
        val targets = bubbles.filter { !zh[it.text].isNullOrBlank() }
        if (targets.isEmpty()) return null

        val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        val canvas = Canvas(out)
        val pageMin = min(out.width, out.height).toFloat()

        // ── 第一遍：采底色 + 擦原文。**全部擦完再统一画**，理由见第三遍。
        val plans = ArrayList<Plan>(targets.size)
        for (b in targets) {
            val text = zh[b.text]?.trim().orEmpty()
            if (text.isEmpty()) continue
            val rect = inflate(b.rect, 4, out.width, out.height)
            if (rect.width() < 8 || rect.height() < 8) continue
            // 底色从**原图**采样：out 上已经有前面气泡擦出来的纯色区，
            // 从 out 采样会让后一个气泡的底色被前一个污染（浅灰气泡被带成纯白）。
            val fill = sampleFillColor(src, rect)
            eraseText(out, rect, fill)
            plans += Plan(rect, fill, text, b.vertical)
        }
        if (plans.isEmpty()) return out

        // ── 第二遍：逐个排版（可能撑开）。此时一笔都还没画到画布上。
        // 把**所有**气泡框一起传进去：撑开时要知道邻居在哪，否则相邻两个气泡
        // 各撑各的，译文必然撞在一起（真机上的"白框互相覆盖"）。
        val rects = plans.map { it.rect }
        for (p in plans) layout(p, pageMin, out.width, out.height, rects)

        // ── 第三遍：先铺所有底，再画所有字。
        // 顺序不能反，也不能一个气泡「铺底+写字」一气呵成。
        // 原来那样写，只要相邻气泡的底块压过来，先画好的译文就被后画的底盖住 ——
        // 真机截图里就是「白框互相覆盖，已翻译的文字被遮挡」。
        // 拆成两个循环之后，任何一块底都不可能盖住任何一句译文。
        // R22：整页复用同一套 Paint / 字体 / 临时矩形 —— 旧写法每个气泡都 new Paint 和 Typeface.create，
        // 一页 20+ 气泡就是几十次分配与字体查找。两条循环都是同步的，复用无并发。
        val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textAlign = Paint.Align.LEFT
        }
        val bgRect = RectF()
        for (p in plans) drawBackdrop(canvas, p, backdropPaint, bgRect)
        for (p in plans) drawTextOnly(canvas, p, textPaint)
        return out
    }

    private fun inflate(r: Rect, pad: Int, w: Int, h: Int): Rect = Rect(
        max(0, r.left - pad),
        max(0, r.top - pad),
        min(w, r.right + pad),
        min(h, r.bottom + pad),
    )

    // - ----- ----- ----- 底色采样 - ----- ----- -----

    /**
     * 取框内"出现最多的亮色"。
     * 为什么用众数而不是均值：均值会被文字墨迹拉暗，导致擦除后是一片灰。
     */
    private fun sampleFillColor(bmp: Bitmap, rect: Rect): Int {
        val w = rect.width()
        val h = rect.height()
        if (w <= 0 || h <= 0) return Color.WHITE
        val step = max(1, min(w, h) / 40)
        val bins = HashMap<Int, Int>()
        // 按行一次读一整行（`getPixels` 一次 JNI 拿 w 个像素），避免逐点 `getPixel`
        // 每次都走一次 JNI；采样点不变，调用次数从 W×H 降到最多 H 行。临时数组只有一行宽。
        val row = IntArray(w)
        var y = rect.top
        while (y < rect.bottom) {
            bmp.getPixels(row, 0, w, rect.left, y, w, 1)
            var x = 0
            while (x < w) {
                val c = row[x]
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
        val c = Color.rgb(r, g, b)
        // 5bit 量化会把纯白 255 压成 **248** —— 铺在 255 的纸面上
        // 就是一块看得见的浅灰矩形（真机截图的 RGB 正是 248,248,248）。
        // 亮到接近白就直接用纯白，让底块和纸面无缝。
        return if (luminance(c) >= 0.96f) Color.WHITE else c
    }

    private fun luminance(c: Int): Float {
        val r = Color.red(c) / 255f
        val g = Color.green(c) / 255f
        val b = Color.blue(c) / 255f
        return 0.2126f * r + 0.7152f * g + 0.0722f * b
    }

    // - ----- ----- ----- 擦除 - ----- ----- -----

    /**
     * 只擦"墨迹"：亮度低于 底色×[INK_RATIO] 的像素。
     * 这样网点、灰色描边、背景图案都能留下，不会把气泡擦成一块死白。
     */
    /**
     * 擦掉框内的原文墨迹。
     *
     * 重写：**只擦墨迹，不碰亮像素**。
     *
     * 旧实现是两步：先"把接近底色的像素归一化成底色"（阈值 `底色×0.85`），
     * 再"把比底色暗的像素当墨迹擦掉"（阈值 `底色×0.92`）。两步覆盖的亮度
     * 区间是 `[0.85, 1.0]` 和 `[0, 0.92)` —— **并起来是整个亮度范围**，
     * 等价于"把整个 OCR 框刷成纯底色"。旧注释里"保留网点/描边"的意图
     * 从来没生效过。
     *
     * 后果在真机上非常显眼：OCR 框通常比气泡本身大一圈（有时干脆框在画面上），
     * 于是整页被刷出一个个硬边矩形，人物、网点、线条全被盖掉 —— 用户原话
     * 「白框覆盖原对话框，导致漫画细节被遮挡」。实测截图里这些块的 RGB 是
     * `(248,248,248)`（正是 [sampleFillColor] 5bit 量化出来的底色），
     * 边界是**直角**（`setPixels` 的矩形），而不是 `drawRoundRect` 的圆角 ——
     * 据此确认了问题出在这一步。
     *
     * 现在只做一件事：亮度低于 `底色 × [INK_RATIO]` 的像素视为墨迹，填底色，
     * 再膨胀 1px 吃掉抗锯齿边缘。**亮像素原样保留** —— 纸面本来是 255 的地方
     * 依然是 255，矩形边界自然消失。残留的极淡边缘由译文底块（贴着文字块）盖住。
     */
    internal fun eraseText(bmp: Bitmap, rect: Rect, fill: Int) {
        val fillLum = luminance(fill)
        val threshold = fillLum * INK_RATIO
        val w = rect.width()
        val h = rect.height()
        if (w <= 0 || h <= 0) return

        // 第一步：标记墨迹（整块读入，避免逐像素 getPixel 的开销）
        val src = IntArray(w * h)
        bmp.getPixels(src, 0, w, rect.left, rect.top, w, h)

        // 第二步：标记墨迹（真正比底色暗的），再膨胀 1px 填底色。
        // 膨胀是为吃掉笔画与底色交界处的抗锯齿像素。
        val ink = BooleanArray(w * h)
        var any = false
        for (i in 0 until w * h) {
            if (luminance(src[i]) < threshold) {
                ink[i] = true
                any = true
            }
        }
        if (!any) return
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

    // - ----- ----- ----- 排版 - ----- ----- -----

    /**
     * 排版：定字号、定排版区（可能撑开）。**只算不画**。
     *
     * 真正的绘制在 [drawBackdrop]（底）和 [drawTextOnly]（字）里，而且所有气泡
     * 是统一「先全部铺底、再全部写字」—— 见 [renderPage] 第三遍的注释。
     */
    private fun layout(p: Plan, pageMin: Float, pageW: Int, pageH: Int, others: List<Rect>) {
        val text = p.text
        val rect = p.rect
        val maxSize = maxFontSize(pageMin)
        val minSize = minFontSize(pageMin)
        val comfort = comfortFontSize(pageMin)
        // ★ 竖排气泡里也**用横排画中文译文**（真机实测）
        //
        // 原文是日文竖排，但这里画的是**中文译文**。中文竖排需要一套自己的
        // 列宽/禁则/拉丁数字横倒处理，而且译文字数普遍比日文原文多
        // （「ずっと俺は言ってる」8 字 → 「我一直在说，凡歌，我是喜欢你的！」17 字），
        // 竖长条气泡里塞不下，字号被压到最小，最后挤成一团 —— 真机截图里
        // 三处竖排全部糊掉，比不覆盖还糟。
        // 中文横排在同样的框里能多放 30~50% 的字，可读性也更好。
        // 判断依据是**文本本身**而不是 original 的 vertical：这里只画译文。
        val useVertical = p.vertical && text.any { it in '\u3040'..'\u30FF' }
        p.useVertical = useVertical

        // 二分：找"塞得进框、且每行字数够读"的最大字号。
        // 这里必须用 [fitsReadable] 而不是 [fits]。只用 fits 的话，
        // 窄框里二分会停在「每行 3 字」的字号上（塞得下 = 通过），正是真机截图
        // 里那一块块碎字。加了行宽下限后，窄框在 minSize 下也过不了 → best=-1
        // → 自动走进下面的撑开分支，不需要另写触发条件。
        val direct = fittingSize(text, rect, minSize, maxSize, useVertical)

        // 竖排气泡 + 横排中文：**不看塞不塞得下，按形状强制撑开**。
        //
        // 起因：`3948727-[fu-ta] SUCCUDOKI!` 第 9 页，竖排日文气泡里的中文被排成
        // 每行 2 个字的竖条，读起来是「明明天 的 要简 洁 晚 哦」这种碎字。
        //
        // 为什么只调"每行字数门槛"没用（试过，被单测当场打回）：
        // `fits` 是二分找**最大可用字号**，门槛抬高只会让二分退回更小的字号，
        // 2 字/行照样成立 —— 字变小、竖条依旧，撑开分支还是不走。
        //
        // 所以判据改成**形状**：竖长条（高 > 宽×2）里的横排中文，
        // 直接当作"塞不下"处理，强制进入撑开分支。
        val forceWide = needsWidenForHorizontalZh(rect, p.vertical, useVertical)

        // 塞得下、也够清楚，而且不是必须撑开的竖长条 → 就地排，不用撑。
        // `direct >= comfort` 是这次新加的判据。
        // 以前只判"塞得下"（best >= 0），于是二分很乐意退到 minSize 去凑，
        // 真机上就是一堆 9~11px 的糊字（「怎么办 怎么办?」那种）。
        // 现在塞得下但看不清，一样要撑开换字号。
        if (!forceWide && direct >= comfort) {
            p.size = direct
            p.drawRect = rect
            return
        }

        // ── 撑开 ──
        val (wideRect, wideSize) = searchWidened(p, pageMin, pageW, pageH, minSize, maxSize, comfort, others)
        p.drawRect = wideRect
        var s = if (wideSize > 0f) wideSize else maxOf(direct, minSize)
        // ★ 硬下限：撑到上限还是小得看不清，就按 [HARD_MIN_RATIO] 画。
        // 文字会略微溢出气泡，但底块跟着文字块走、不会变成大白框 ——
        // 总比整块 8px 碎字强。
        s = maxOf(s, min(hardMinFontSize(pageMin), maxSize))
        p.size = s
        fitBlockOnPage(p, pageW, pageH)
    }

    /**
     * 在「撑开后的候选框」里找字号。
     *
     * 思路和旧实现不同：旧实现是**先把框按"整句排成一行"的宽度撑开**，再在宽框里
     * 二分字号 —— 一句 20 字的话会被撑成一条横贯版面的白带（真机截图里那块
     * 160×230 的白矩形就是这么来的）。现在改成**从小到大试宽度**，
     * 取第一个"字号够大、每行字数也够"的宽度：够读就停，不多撑一寸。
     *
     * ## 两个约束缺一不可
     * - `bestS >= comfort`：**看得清**。只看这一条的话，竖长条 60px 宽的气泡
     * 会被判"通过"—— 30px 的字在里面 2 字一行，字够大但排成一条竖线
     * （真机截图里「我一 / 直在 / 说话」）。所以还要下面一条。
     * - `bestW >= 每行字数 × 字号`：**读得顺**。这是 [needsWidenForHorizontalZh]
     * 真正生效的地方：它把"形状上必须撑开"翻译成了"宽度必须够排 N 个字"。
     *
     * ## 为什么不用邻居的框
     * [freeBox] 把可撑开范围限制在"左右/上下邻居之间的空档"里。没有它，
     * 相邻两个气泡各自撑开就会撞在一起，译文互相压字 —— 用户说的
     * 「白框互相覆盖，导致已经翻译过的文本被遮挡」正是这个。
     */
    private fun searchWidened(
        p: Plan,
        pageMin: Float,
        pageW: Int,
        pageH: Int,
        minSize: Float,
        maxSize: Float,
        comfort: Float,
        others: List<Rect>,
    ): Pair<Rect, Float> {
        val base = p.rect
        val cx = base.exactCenterX()
        val cy = base.exactCenterY()
        // 邻居让出来的空档：撑开不能越过它们，还要留一点空隙
        val box = freeBox(base, others, pageW, pageH, max(4f, comfort * 0.4f))
        val halfW = maxOf(min(cx - box.left, box.right - cx), base.width() / 2f)
        val halfH = maxOf(min(cy - box.top, box.bottom - cy), base.height() / 2f)
        // 撑开上限：邻居空档 / 相对尺寸 / 版面比例，三者取小
        val capW = min(
            min(pageW.toFloat(), halfW * 2f),
            min(max(base.width() * 3.0f, comfort * 5.5f), pageMin * 0.62f),
        )
        val capH = min(
            min(pageH.toFloat(), halfH * 2f),
            min(max(base.height() * 2.2f, comfort * 4.0f), pageMin * 0.55f),
        )

        // 每行至少要排几个字：短句按自己的字数算，别为了凑 5 字强行撑开
        val body = p.text.count { !it.isWhitespace() }
        val needChars = min(MIN_CHARS_PER_LINE, body.toFloat()).coerceAtLeast(1f)

        var bestRect = base
        var bestS = -1f

        fun probe(w: Float, h: Float) {
            val cand = centeredOn(cx, cy, w, h, pageW, pageH)
            // ★ 字号上限按**宽度**算：`宽度 / 每行字数` 就是这个框里"每行还能
            // 排够字数"的最大字号。不这么卡的话，二分永远会选到"刚好 2 字/行"
            // 的最大字号 —— 竖长条撑开后反而变成大字竖线（真机踩过）。
            val hi = if (p.useVertical) {
                maxSize
            } else {
                maxOf(minSize, min(maxSize, cand.width() / needChars))
            }
            val s = fittingSize(p.text, cand, minSize, hi, p.useVertical)
            if (s > bestS) {
                bestS = s
                bestRect = cand
            }
        }

        // 达标 = 字号够大。行宽约束已经通过上面的 hi 预先满足了。
        fun ok(): Boolean = bestS >= comfort

        probe(base.width().toFloat(), base.height().toFloat())
        if (ok()) return bestRect to bestS

        // 先只横向撑：绝大多数情况这一档就够了
        var w = base.width().toFloat()
        var guard = 0
        while (w < capW - 0.5f && guard++ < 14) {
            w = min(capW, max(w * 1.30f, w + comfort))
            probe(w, base.height().toFloat())
            if (ok()) return bestRect to bestS
        }
        // 横向到顶仍不够 → 再纵向撑（矮气泡的瓶颈在高度，不在宽度）
        var h = base.height().toFloat()
        guard = 0
        while (h < capH - 0.5f && guard++ < 12) {
            h = min(capH, max(h * 1.30f, h + comfort))
            probe(w, h)
            if (ok()) return bestRect to bestS
        }
        return bestRect to bestS
    }

    /**
     * 该气泡周围"不被别的气泡挡住"的空档。
     *
     * 只算**贴着**的那一侧：左右邻居（垂直方向有交叠、水平方向不交叠）限制横向，
     * 上下邻居（水平有交叠、垂直不交叠）限制纵向。斜对角的框不挡路。
     *
     * @param margin 和邻居之间要留的空隙。没有它，两个气泡各自撑到极限会**贴死**，
     * 两块译文连成一行读（真机对照图上「…可不够满足哦绝对」和「既然你都这么…」
     * 就是并排贴着，看着像一句话）。
     */
    private fun freeBox(
        rect: Rect,
        others: List<Rect>,
        pageW: Int,
        pageH: Int,
        margin: Float,
    ): RectF {
        var l = 0f
        var t = 0f
        var r = pageW.toFloat()
        var b = pageH.toFloat()
        for (o in others) {
            if (o === rect) continue
            val vOverlap = o.bottom > rect.top && o.top < rect.bottom
            val hOverlap = o.right > rect.left && o.left < rect.right
            if (vOverlap && !hOverlap) {
                if (o.right <= rect.left) l = max(l, o.right + margin)
                else if (o.left >= rect.right) r = min(r, o.left - margin)
            } else if (hOverlap && !vOverlap) {
                if (o.bottom <= rect.top) t = max(t, o.bottom + margin)
                else if (o.top >= rect.bottom) b = min(b, o.top - margin)
            }
        }
        return RectF(l, t, r, b)
    }

    /** 以 (cx,cy) 为中心、w×h 的框，**整体平移**进页面而不是裁切。 */
    private fun centeredOn(cx: Float, cy: Float, w: Float, h: Float, pageW: Int, pageH: Int): Rect {
        var l = cx - w / 2f
        var t = cy - h / 2f
        var r = l + w
        var b = t + h
        // 裁切会让可用宽度变小、二分又退回更小字号；平移则完整保留尺寸。
        if (l < 0f) {
            r -= l; l = 0f
        }
        if (r > pageW) {
            l -= (r - pageW); r = pageW.toFloat()
            if (l < 0f) l = 0f
        }
        if (t < 0f) {
            b -= t; t = 0f
        }
        if (b > pageH) {
            t -= (b - pageH); b = pageH.toFloat()
            if (t < 0f) t = 0f
        }
        return Rect(l.toInt(), t.toInt(), r.toInt(), b.toInt())
    }

    /** 二分找「塞得下且读得顺」的最大字号；一个都不成立时返回 -1。 */
    private fun fittingSize(
        text: String,
        rect: Rect,
        minSize: Float,
        maxSize: Float,
        vertical: Boolean,
    ): Float {
        var lo = minSize
        var hi = maxSize
        var best = -1f
        repeat(12) {
            val mid = (lo + hi) / 2f
            if (fitsReadable(text, rect, mid, vertical)) {
                best = mid
                lo = mid
            } else {
                hi = mid
            }
        }
        return best
    }

    /** 兜底：硬下限撑出来的文字块万一超出页面，按比例降字号，别让字被页面裁掉。 */
    private fun fitBlockOnPage(p: Plan, pageW: Int, pageH: Int) {
        for (i in 0 until 3) {
            val blk = blockFor(p) ?: return
            if (blk.width() <= 0f || blk.height() <= 0f) return
            val kw = if (blk.width() > pageW) pageW / blk.width() else 1f
            val kh = if (blk.height() > pageH) pageH / blk.height() else 1f
            val k = min(kw, kh)
            if (k >= 0.995f) return
            p.size *= k * 0.98f
        }
    }

    /**
     * 文字**实际占**的矩形（排版结果，不是气泡框）。
     *
     * 底块、以及"会不会溢出气泡"的判定都基于它 —— 这是这次改动的核心：
     * **底跟着文字走**，而不是跟着气泡框走。
     */
    private fun blockFor(p: Plan): RectF? {
        if (p.size <= 0f) return null
        val r = p.drawRect
        return if (p.useVertical) {
            val perCol = maxOf(1, (r.height() / (p.size * 1.04f)).toInt())
            val cols = verticalColumns(p.text, perCol)
            if (cols.isEmpty()) return null
            val colW = p.size * 1.08f
            val totalW = cols.size * colW
            val maxLen = cols.maxOfOrNull { it.length } ?: 1
            val totalH = maxLen * p.size * 1.04f
            val left = r.left + (r.width() - totalW) / 2f
            val top = r.top + (r.height() - totalH) / 2f
            RectF(left, top, left + totalW, top + totalH)
        } else {
            val lines = wrap(p.text, r.width().toFloat(), p.size)
            if (lines.isEmpty()) return null
            val lineH = p.size * 1.25f
            val totalH = lines.size * lineH
            val widest = lines.maxOfOrNull { measure(it, p.size) } ?: 0f
            val left = r.left + (r.width() - widest) / 2f
            val top = r.top + (r.height() - totalH) / 2f
            RectF(left, top, left + widest, top + totalH)
        }
    }

    /**
     * 铺译文底块。
     *
     * 底块**必须贴着文字块**，不能铺满整个气泡框。
     * 旧写法是 `RectF(left, rect.top - pad, right, rect.bottom + pad)` ——
     * 竖长条气泡一旦撑开，那就是一整条又宽又高的白带，真机截图上直接把人物、
     * 网点、背景全盖掉（用户原话：「白框覆盖原对话框，导致漫画细节被遮挡」）。
     * 改成"文字块 + 一圈小内边距"之后，白底永远只比文字大一点点。
     */
    private fun drawBackdrop(canvas: Canvas, p: Plan, bp: Paint, bg: RectF) {
        val block = blockFor(p) ?: return
        val pad = max(2f, p.size * 0.22f)
        bg.set(
            block.left - pad,
            block.top - pad,
            block.right + pad,
            block.bottom + pad,
        )
        // 圆角跟着尺寸走：小字小圆角、大字大圆角，别让直角太扎眼
        val radius = min(bg.width(), bg.height()) * 0.22f
        bp.color = p.fill
        canvas.drawRoundRect(bg, radius, radius, bp)
    }

    /** 只画字（底已经在 [drawBackdrop] 里铺完了）。 */
    private fun drawTextOnly(canvas: Canvas, p: Plan, paint: Paint) {
        if (p.size <= 0f) return
        paint.color = inkColor(p.fill)
        paint.textSize = p.size
        if (p.useVertical) {
            drawVertical(canvas, paint, p.text, p.drawRect)
        } else {
            drawHorizontal(canvas, paint, p.text, p.drawRect)
        }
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

    /**
     * 「看得清」的目标字号。二分结果低于它就不将就，改去撑开气泡换字号。
     *
     * 抽成函数是为了让单测能直接钉住这条线 —— 它才是"字太小看不清"的真正开关，
     * [minFontSize] 只是二分的几何下限。
     */
    internal fun comfortFontSize(pageMin: Float): Float = max(14f, pageMin * COMFORT_RATIO)

    /** 撑到上限仍达不到 [comfortFontSize] 时的兜底字号（宁可溢出气泡）。 */
    internal fun hardMinFontSize(pageMin: Float): Float = max(11f, pageMin * HARD_MIN_RATIO)



    /**
     * 竖长条气泡里的横排中文是否**强制撑开**。
     *
     * 判据是形状而不是"塞不塞得下"。历史上 `fits` 会二分到很小的字号勉强塞下，
     * 「每行 2 个字、往下堆十几行」永远能通过 —— 真机上读起来就是
     * 「明明天 的 要简 洁 晚 哦」那种碎字排版。
     *
     * 充：两次二分现在都走 [fitsReadable]，纯几何的碎字已经被
     * 行宽下限挡掉了。这条**形状**判据仍然要留，只是职责变了 —— 它保证竖长条
     * 不会被迫退到 minSize 去凑每行 5 字（那样字小得看不清），而是宁可横向
     * 撑开一块底、换来正常字号。两条判据一个管「读得顺」、一个管「看得清」。
     *
     * @param rect 气泡框
     * @param vertical 原文是否是竖排（气泡本身是不是竖长条）
     * @param useVertical 译文是否按竖排画（含假名才竖排；中文译文不竖排）
     */
    internal fun needsWidenForHorizontalZh(
        rect: Rect,
        vertical: Boolean,
        useVertical: Boolean,
    ): Boolean =
        vertical && !useVertical && rect.height() > rect.width() * FORCE_WIDE_ASPECT

    /** 竖长条判据：高 > 宽 × 该值。真机竖排气泡实测约 3.6，留余量取 2。 */
    private const val FORCE_WIDE_ASPECT = 2f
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
            // 结果就是一列字。这里判"每行平均字数"，不足就交给调用方撑开。
            val avgPerLine = if (lines.isEmpty()) 0f else text.length.toFloat() / lines.size
            if (avgPerLine < NARROW_LINE_CHARS) return false
            height <= rect.height() && widest <= rect.width()
        }
    }

    /**
     * 「塞得下**且**读得顺」：[fits] 只管几何，这里再加一层中文行宽下限。
     *
     * ## 为什么不能只改 [NARROW_LINE_CHARS]
     * 把 1.6 直接抬到 5 确实能让 `fits` 判掉碎字，但 `BubbleLayoutTest` 里
     * 一整组用例都是拿「短句 + 窄框」钉 `fits` 的边界的（4~6 字的句子，
     * 平均每行字数**永远**达不到 5），改门槛会把它们全打成 false，
     * 连「撑开后确实能放大字号」这种有效契约也一起丢掉。
     *
     * 所以保留 [fits] 作为纯几何判据，把可读性单列出来，只在 [layout] 的
     * 两次二分里用。短句（[MIN_BODY_CHARS] 以下）豁免 —— 它们本来一行就写完了，
     * 为了凑 5 字/行去撑开反而会把白底盖到画面上。
     */
    internal fun fitsReadable(text: String, rect: Rect, size: Float, vertical: Boolean): Boolean {
        if (!fits(text, rect, size, vertical)) return false
        if (vertical) return true
        val body = text.count { !it.isWhitespace() }
        if (body < MIN_BODY_CHARS) return true
        val lines = wrap(text, rect.width().toFloat(), size)
        if (lines.isEmpty()) return true
        return body.toFloat() / lines.size >= MIN_CHARS_PER_LINE
    }

    internal fun measure(s: String, size: Float): Float = CjkWrap.measure(s, size)

    /**
     * 断行。
     *
     * （B3）：原来这里是「逐字符量宽、超了就断」，中文排版的三条硬规矩全没管：
     * 断点会落在「，」「。」前面（下一行以标点开头）、「（」被留在行尾、`Story` 被拆成
     * `Sto`/`ry`。现在委托给 [CjkWrap]（可断点 + 贪心 + 追い出し），
     * 顺带把「行首/行尾禁则表」集中到一处维护。
     *
     * 口径不变：CJK 1em / ASCII 0.55em，不丢字。`BubbleLayoutTest.measureAndWrapConventions`
     * 钉住的「20px 宽放 2 个 10px 汉字」仍然成立。
     */
    internal fun wrap(text: String, maxWidth: Float, size: Float): List<String> =
        CjkWrap.wrap(text, maxWidth, size)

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
     *
     * 禁则表改成与横排共用 [CjkWrap.isNoLineStart]。
     * 原来这里只有 12 个字符，缺了 `…` `々` 与半角 `,.;!?`，
     * 而横排那边一张表都没有 —— 两边各写一份、各漏一半，是这类表最典型的死法。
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
                while (end < seg.length && CjkWrap.isNoLineStart(seg[end])) end++
                out += seg.substring(i, end)
                i = end
            }
        }
        return out
    }
}
