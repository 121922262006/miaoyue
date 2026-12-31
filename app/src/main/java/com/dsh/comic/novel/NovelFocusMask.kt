package com.dsh.comic.novel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.dsh.comic.R

/**
 * R73 / D-11：小说阅读器「专注模式」上下遮罩的纯几何与钳位逻辑。
 *
 * 设计（参考 kira `novel_focus_mask.dart` / `focusTopRatio · focusBottomRatio` 的边界钳位）：
 * - 遮罩只压暗屏幕上下两条带，中间留出「阅读带」；上 / 下遮罩高度按屏高百分比计（0..[MAX_PERCENT]）；
 * - 两条相加不得超过 [MAX_SUM_PERCENT]（至少留 20% 阅读带），越界时收缩下遮罩；
 * - 判定与拖动都是纯函数（不碰 View / SP），便于单测钉住：`grab()` 命中哪条边界、`dragTo()` 拖到哪就是哪。
 *
 * 说明：本对象只负责「比例 / 命中 / 拖动换算」；绘制与手势在 [NovelFocusMaskView]，读写偏好在
 * `NovelReaderPrefs`（`novel_focus_on / novel_focus_top / novel_focus_bottom`）。
 */
object NovelFocusMask {

    /** 单侧遮罩上限（%）。 */
    const val MAX_PERCENT = 45

    /** 上下遮罩之和上限（%），保证中间至少留 20% 阅读带。 */
    const val MAX_SUM_PERCENT = 80

    const val DEFAULT_TOP = 15
    const val DEFAULT_BOTTOM = 15

    const val WHICH_NONE = 0
    const val WHICH_TOP = 1
    const val WHICH_BOTTOM = 2

    fun normalizeTop(v: Int): Int = v.coerceIn(0, MAX_PERCENT)
    fun normalizeBottom(v: Int): Int = v.coerceIn(0, MAX_PERCENT)

    /** 把 (上, 下) 夹回合法区间：各自 0..[MAX_PERCENT]，且之和 ≤ [MAX_SUM_PERCENT]（先保上遮罩）。 */
    fun clampPair(top: Int, bottom: Int): Pair<Int, Int> {
        val t = normalizeTop(top)
        var b = normalizeBottom(bottom)
        if (t + b > MAX_SUM_PERCENT) b = (MAX_SUM_PERCENT - t).coerceAtLeast(0)
        return t to b
    }

    /** 上遮罩像素高（按屏高百分比向下取整）。 */
    fun topPx(height: Int, topPercent: Int): Int =
        if (height <= 0) 0 else height * normalizeTop(topPercent) / 100

    /** 下遮罩像素高。 */
    fun bottomPx(height: Int, bottomPercent: Int): Int =
        if (height <= 0) 0 else height * normalizeBottom(bottomPercent) / 100

    /**
     * 判断触点（视图内 y）是否落在可拖动的边界附近：
     * - 返回 [WHICH_TOP]（上遮罩下沿）/ [WHICH_BOTTOM]（下遮罩上沿）/ [WHICH_NONE]；
     * - 只在 [slopPx] 内命中；上下都命中时取更近的一边。
     */
    fun grab(y: Int, height: Int, topPercent: Int, bottomPercent: Int, slopPx: Int): Int {
        if (height <= 0 || slopPx < 0) return WHICH_NONE
        val ty = topPx(height, topPercent)
        val by = height - bottomPx(height, bottomPercent)
        val dt = kotlin.math.abs(y - ty)
        val db = kotlin.math.abs(y - by)
        val hitT = dt <= slopPx
        val hitB = db <= slopPx
        if (!hitT && !hitB) return WHICH_NONE
        return if (hitT && (!hitB || dt <= db)) WHICH_TOP else WHICH_BOTTOM
    }

    /**
     * 拖动 [which] 边界到 y：上边界 → 比例 = y / height；下边界 → 比例 = (height - y) / height；
     * 结果过 [clampPair]（单侧不超 45%，之和 ≤ 80%）。[which] 非法 / 高度非法时原样（钳位后）返回。
     */
    fun dragTo(which: Int, y: Int, height: Int, topPercent: Int, bottomPercent: Int): Pair<Int, Int> {
        if (height <= 0) return clampPair(topPercent, bottomPercent)
        val yy = y.coerceIn(0, height)
        return when (which) {
            WHICH_TOP -> clampPair(Math.round(yy * 100f / height), bottomPercent)
            WHICH_BOTTOM -> clampPair(topPercent, Math.round((height - yy) * 100f / height))
            else -> clampPair(topPercent, bottomPercent)
        }
    }
}

/**
 * R73 / D-11：专注模式遮罩视图 —— 上下两条压暗带 + 边界细线 / 抓手；拖动边界实时改比例，抬手回调 [onChanged]。
 *
 * 层级契约：本视图由 `NovelReaderActivity` 插在内容（滚动 / 翻页视图）之上、顶/底栏（`novel_top_bar` /
 * `novel_bottom_bar`）之下 —— 顶底栏与状态组件永远画在遮罩上面，不被遮罩压暗，也不被遮罩挡点击。
 * 手势契约：只在自己命中的那 20dp 边界带内消费事件（拖动边界）；其余位置 `onTouchEvent` 返回 false，
 * 事件照常落到下层阅读视图（点按显隐工具栏、滑动滚动 / 翻页都不受影响）。
 */
class NovelFocusMaskView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    /** 命中边界的热区半宽（dp）。 */
    private val slopPx = 20f * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 遮罩压暗色：黑色 45% —— 与夜间模式的「压暗档位」（页面底色）互不叠加，只盖内容。 */
    private val dimColor = 0x73000000.toInt()
    private val lineColor = (ContextCompat.getColor(context, R.color.accent) and 0x00FFFFFF) or (0x99 shl 24)
    private val gripColor = ContextCompat.getColor(context, R.color.accent)

    var topPercent: Int = NovelFocusMask.DEFAULT_TOP
        private set
    var bottomPercent: Int = NovelFocusMask.DEFAULT_BOTTOM
        private set

    /** 抬手（或取消）时回调最终 (上, 下) 比例，供 Activity 落盘。 */
    var onChanged: ((Int, Int) -> Unit)? = null

    private var dragging = NovelFocusMask.WHICH_NONE

    init {
        // 无障碍：纯装饰 + 手势层，不对读屏暴露成可点控件（拖动由设置里的两项比例替代）
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** 设置两条遮罩比例（钳位后生效重绘）。 */
    fun setBands(top: Int, bottom: Int) {
        val (t, b) = NovelFocusMask.clampPair(top, bottom)
        if (t == topPercent && b == bottomPercent) return
        topPercent = t
        bottomPercent = b
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = height
        val w = width
        if (h <= 0 || w <= 0) return
        val tp = NovelFocusMask.topPx(h, topPercent)
        val bp = NovelFocusMask.bottomPx(h, bottomPercent)
        paint.style = Paint.Style.FILL
        paint.color = dimColor
        if (tp > 0) canvas.drawRect(0f, 0f, w.toFloat(), tp.toFloat(), paint)
        if (bp > 0) canvas.drawRect(0f, (h - bp).toFloat(), w.toFloat(), h.toFloat(), paint)

        // 边界线 + 居中抓手（提示「这里可以拖」）；拖动中抓手加粗
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        if (topPercent > 0) drawGrip(canvas, w, tp.toFloat(), dragging == NovelFocusMask.WHICH_TOP)
        if (bottomPercent > 0) drawGrip(canvas, w, (h - bp).toFloat(), dragging == NovelFocusMask.WHICH_BOTTOM)
    }

    private fun drawGrip(canvas: Canvas, w: Int, y: Float, active: Boolean) {
        paint.color = lineColor
        paint.strokeWidth = 1f * density
        canvas.drawLine(0f, y, w.toFloat(), y, paint)
        val gw = (if (active) 40f else 28f) * density
        val gh = (if (active) 4.5f else 3f) * density
        paint.color = gripColor
        paint.strokeWidth = gh
        val cx = w / 2f
        canvas.drawLine(cx - gw / 2f, y, cx + gw / 2f, y, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = NovelFocusMask.grab(
                    event.y.toInt(), height, topPercent, bottomPercent, slopPx.toInt(),
                )
                if (hit == NovelFocusMask.WHICH_NONE) {
                    dragging = NovelFocusMask.WHICH_NONE
                    return false
                }
                dragging = hit
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging == NovelFocusMask.WHICH_NONE) return false
                applyDrag(event.y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging == NovelFocusMask.WHICH_NONE) return false
                applyDrag(event.y)
                dragging = NovelFocusMask.WHICH_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                performClick()
                onChanged?.invoke(topPercent, bottomPercent)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging == NovelFocusMask.WHICH_NONE) return false
                dragging = NovelFocusMask.WHICH_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                onChanged?.invoke(topPercent, bottomPercent)
                return true
            }
        }
        return false
    }

    private fun applyDrag(y: Float) {
        val (t, b) = NovelFocusMask.dragTo(dragging, y.toInt(), height, topPercent, bottomPercent)
        if (t != topPercent || b != bottomPercent) {
            topPercent = t
            bottomPercent = b
            invalidate()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
