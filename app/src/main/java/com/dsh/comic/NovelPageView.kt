package com.dsh.comic

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.StaticLayout
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.dsh.comic.novel.NovelPaging
import com.dsh.comic.novel.NovelReaderStyle
import kotlin.math.abs

/**
 * 小说左右翻页视图（基于 `StaticLayout` 分页，不依赖 WebView / ViewPager）。
 *
 * 渲染与分页共用同一份 [StaticLayout]：切页后按当前页起始行顶部平移画布并裁剪内容区，
 * 因此页边界与排版严格一致。手势：左右拖动/滑动翻页，左 1/3 上一页、右 1/3 下一页、
 * 中间点按回调 [onCenterTap]（显隐工具栏）。
 */
class NovelPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var chapterText: String = ""
    private var layout: StaticLayout? = null
    private var pages: List<Int> = listOf(0)
    /** 单栏视角的换栏起点（双栏时 2p / 2p+1 栏拼成一页；单栏与 [pages] 相同）。 */
    private var columns: List<Int> = listOf(0)
    private var pageIndex: Int = 0
    private var bgColor: Int = 0xFFFAF7F3.toInt()
    private var textColor: Int = 0xFF2B2B2B.toInt()
    private var paddingPx: Int = 0
    private var cfg: NovelPaging.Config? = null

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    var onPageChanged: ((page: Int, total: Int) -> Unit)? = null
    var onCenterTap: (() -> Unit)? = null
    var onBeyondLast: (() -> Unit)? = null
    var onBeforeFirst: (() -> Unit)? = null

    /** 点击/滑动判定的最小位移（dp） */
    private val slopPx: Float = 12f * resources.displayMetrics.density
    private val flingPx: Float = 48f * resources.displayMetrics.density

    fun setColors(colors: NovelReaderStyle.Colors) {
        if (bgColor != colors.bg || textColor != colors.text) {
            bgColor = colors.bg
            textColor = colors.text
            invalidate()
        }
    }

    /**
     * 载入一章并定位到 [startOffset] 所在页。
     * @return 是否成功（尺寸为 0 或文本空时返回 false）
     */
    fun loadChapter(text: String, cfg: NovelPaging.Config, startOffset: Int, colors: NovelReaderStyle.Colors): Boolean {
        this.cfg = cfg
        this.chapterText = text
        this.paddingPx = cfg.paddingPx
        this.bgColor = colors.bg
        this.textColor = colors.text
        if (cfg.widthPx <= 0 || cfg.heightPx <= 0) {
            layout = null
            pages = listOf(0)
            columns = listOf(0)
            pageIndex = 0
            invalidate()
            return false
        }
        // 正文颜色跟当前配色走（v0.13.464）：此前布局用写死的黑字，夜间黑压黑不可读
        val l = NovelPaging.buildLayout(text, cfg.copy(textColor = colors.text))
        layout = l
        // R55 / D-02：双栏 = 两栏拼一页；每栏都按内容区高度切，再用 spreadPages 两两合并成页起点
        columns = if (text.isEmpty()) listOf(0) else NovelPaging.paginateColumns(l, cfg)
        pages = if (cfg.twoColumn) NovelPaging.spreadPages(columns) else columns
        pageIndex = NovelPaging.pageOfOffset(pages, startOffset.coerceAtLeast(0))
        invalidate()
        onPageChanged?.invoke(pageIndex, pages.size)
        return true
    }

    fun currentOffset(): Int = pages.getOrElse(pageIndex) { 0 }

    /** 当前页字符区间 `[start, end)`（书签判定用）。 */
    fun currentPageRange(): Pair<Int, Int> = NovelPaging.pageRange(chapterText, pages, pageIndex)

    fun currentPage(): Int = pageIndex

    fun pageCount(): Int = pages.size

    /** 当前章分页后的总字符数（用于末页判定/调试）。 */
    fun chapterLength(): Int = chapterText.length

    /** 跳到指定字符偏移所在页（不触发越界回调）。 */
    fun seekToOffset(offset: Int) {
        val idx = NovelPaging.pageOfOffset(pages, offset.coerceAtLeast(0))
        if (idx != pageIndex) {
            pageIndex = idx
            invalidate()
            onPageChanged?.invoke(pageIndex, pages.size)
        }
    }

    /** 下一页；已是末页时触发 [onBeyondLast] 并返回 false。 */
    fun nextPage(): Boolean {
        if (pageIndex < pages.size - 1) {
            pageIndex++
            invalidate()
            onPageChanged?.invoke(pageIndex, pages.size)
            return true
        }
        onBeyondLast?.invoke()
        return false
    }

    /** 上一页；已是首页时触发 [onBeforeFirst] 并返回 false。 */
    fun prevPage(): Boolean {
        if (pageIndex > 0) {
            pageIndex--
            invalidate()
            onPageChanged?.invoke(pageIndex, pages.size)
            return true
        }
        onBeforeFirst?.invoke()
        return false
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)
        val l = layout ?: return
        if (w() <= 0 || h() <= 0) return
        val c = cfg ?: return
        val hp = NovelPaging.horizontalPadding(c)
        val vp = paddingPx
        if (c.twoColumn) {
            // R55 / D-02 双栏：整章是一份「栏宽 × 两倍页高」的 layout；
            // 第 p 页画第 2p、2p+1 栏，各自把该栏起始行顶部对齐内容区上沿并裁剪到本栏矩形
            val colW = NovelPaging.columnWidth(c)
            val gutter = c.gutterPx.coerceAtLeast(0)
            val maxLen = maxOf(0, chapterText.length)
            for (col in 0..1) {
                val start = columns.getOrNull(pageIndex * 2 + col) ?: break
                val line = l.getLineForOffset(start.coerceIn(0, maxLen))
                val top = l.getLineTop(line)
                val left = hp + col * (colW + gutter)
                canvas.save()
                canvas.clipRect(left, vp, left + colW, h() - vp)
                canvas.translate(left.toFloat(), vp - top.toFloat())
                l.draw(canvas)
                canvas.restore()
            }
            return
        }
        val start = pages.getOrElse(pageIndex) { 0 }.coerceIn(0, maxOf(0, chapterText.length))
        val line = l.getLineForOffset(start)
        val top = l.getLineTop(line)
        canvas.save()
        canvas.clipRect(hp, vp, w() - hp, h() - vp)
        canvas.translate(hp.toFloat(), vp - top.toFloat())
        l.draw(canvas)
        canvas.restore()
    }

    private fun w() = width
    private fun h() = height

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTime = event.eventTime
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val dy = event.y - downY
                val dt = event.eventTime - downTime
                if (abs(dx) > flingPx && abs(dx) > abs(dy)) {
                    if (dx < 0) nextPage() else prevPage()
                    performClick()
                    return true
                }
                if (abs(dx) < slopPx && abs(dy) < slopPx && dt < 600) {
                    val third = w() / 3f
                    when {
                        event.x < third -> prevPage()
                        event.x > w() - third -> nextPage()
                        else -> {
                            onCenterTap?.invoke()
                            performClick()
                        }
                    }
                    return true
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
