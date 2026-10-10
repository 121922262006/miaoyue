package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.min

/**
 * 漫画页显示控件：适配模式 + 双指缩放 + 拖动 + 双击放大 + 单击回调。
 * 缩放后会把触摸事件"扣下"（requestDisallowInterceptTouchEvent），避免被外层 ViewPager 抢去翻页。
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    enum class FitMode { FIT_SCREEN, FIT_WIDTH, FIT_HEIGHT, ORIGINAL }

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            autoWide = false
            invalidateEnhanced()
            recomputeAutoWide()
            resetToFit()
        }

    var fitMode: FitMode = FitMode.FIT_SCREEN
        set(value) { field = value; resetToFit() }

    /**
     * 纵切：把「一张超长图」按垂直方向切成 N 段分别显示（0/1 = 不切）。
     * 皮皮猫的「纵切」就是给条漫那种一图几千 px 的页面用，避免整页缩成一条细线。
     * 切段后每次只显示当前段的画面，靠内部翻段切换。
     */
    var sliceCount: Int = 0
        set(value) { field = value.coerceIn(0, 8); resetToFit() }

    /**
     * 宽页拆分：**宽高比 ≥ [WIDE_RATIO] 的页面自动横向拆成左右两半**。
     *
     * 为什么复用「切段」机制而不是给 adapter 加虚拟页：双页扫描图（一张图里并排两页）
     * 用「同一页内左右切换」就能看，不需要改 `itemCount`，
     * 也就不会牵动 ViewPager2/RecyclerView 的索引、进度、预加载一整套逻辑。
     *
     * 判定在拿到位图后做（`bitmap` 的 setter 里，见 [recomputeAutoWide]）。
     */
    var wideSplit: Boolean = true
        set(value) {
            field = value
            recomputeAutoWide()
            resetToFit()
        }

    /** 本页是否被判定为「宽页」并已自动横拆。 */
    private var autoWide = false

    /** 右→左阅读：宽页先看右半（宿主从翻页方向设置里传进来）。 */
    var wideSplitReversed: Boolean = false
        set(value) {
            field = value
            if (autoWide) resetToFit()
        }

    private fun recomputeAutoWide() {
        val bmp = bitmap
        autoWide = bmp != null && PageSlicing.isWidePage(bmp.width, bmp.height, wideSplit)
    }

    /** 当前显示的是第几段（0-based）；切片数 <=1 时恒为 0 */
    var sliceIndex: Int = 0
        internal set

    /** 段位变化回调，宿主用它把「看到第几段」记到每页上 */
    var onSliceChanged: ((index: Int) -> Unit)? = null

    /** 单击回调：(x, y, 是否位于中间 1/3) */
    var onTap: ((x: Float, y: Float) -> Unit)? = null

    /** 长按：阅读器用它弹"保存这一页 / 跳到第 N 页" */
    var onLongPress: (() -> Unit)? = null

    /**
     * 左/右垂直滑动回调（2026-10-09 新增）：(边, 归一化纵向位移)
     * side = -1 左缘，+1 右缘；dy 为手指**向上**移动的归一化比例（>0 = 向上 = 变亮）
     */
    var onEdgeVerticalDrag: ((side: Int, dy: Float) -> Unit)? = null

    /** 是否启用边缘纵向滑动手势（缩放状态下不触发，避免和拖动冲突） */
    var edgeDragEnabled: Boolean = true

    private var downX = 0f
    private var downY = 0f
    private var edgeSide = 0
    private var dragging = false

    private val matrix = Matrix()
    private val fitMatrix = Matrix()

    /** 绘制增强图时用的临时矩阵（复用，避免每帧 new）。见 [onDraw]。 */
    private val tmpMatrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /**
     * 颜色滤镜（墨水屏单色 = 灰度矩阵）。设 null 恢复正常。
     * 直接落到绘制用的 [paint] 上，不需要重建位图。
     */
    var colorFilter: android.graphics.ColorFilter?
        get() = paint.colorFilter
        set(v) {
            paint.colorFilter = v
            invalidate()
        }
    private val tmpRect = RectF()

    // ==================== 画质增强（超分）====================
    //
    // 目标：修掉「放大发虚」——低分辨率页放大后线条糊、边缘起锯齿。
    // 做法：当**画面被放得比原图还大**（显示倍率 ≥ SuperRes.MIN_GAIN）时，
    //       在后台把这张位图做一次 USM 锐化（见 SuperResFilter），算好缓存住，
    //       之后一直用增强版绘制；翻回来不重算。
    //
    // ⚠ 为什么不做成 GPU shader：见 SuperResRenderer 的类注释（要重写 GL 渲染循环，不值当）。

    /** 档位（见 [SuperRes]）。宿主从 Prefs 读；改档会丢弃已算好的增强图。 */
    var superResLevel: Int = SuperRes.LEVEL_OFF
        set(value) {
            if (field == value) return
            field = value
            invalidateEnhanced()
            invalidate()
        }

    /**
     * 已算好的增强图。null = 还没算或不需要。
     *
     * ⚠ 它**不一定与 [bitmap] 同尺寸**：增强是「先放大到显示分辨率、再锐化」，
     * 所以放大倍率 >1 时这张图更大。绘制时要用 [enhanceScale] 补偿矩阵（见 [onDraw]）。
     */
    private var enhanced: Bitmap? = null

    /**
     * [enhanced] 是按几倍放大算出来的（1f = 与源图同尺寸）。
     * 用来把绘制矩阵反向缩放，保证"换了张更大的图"不会让画面尺寸跳动。
     */
    private var enhanceScale = 1f

    /**
     * 「现在该不该提交一次后台增强」的状态机。
     * 抽成 [SuperResGate] 是为了**可单测** —— 这段逻辑写漏过一次：
     * 只靠「正在算」挡不住「算完了但没结果」（如位图超过像素上限），
     * 会导致每次重绘都重复提交。详见 [SuperResGate] 的注释与单测。
     */
    private val enhanceGate = SuperResGate()

    /**
     * 当前显示倍率（屏幕像素 / 位图像素），矩阵每次变化后同步更新。
     * 缓存成字段是因为 [onDraw] 每帧都要读它，而 `matrix.getValues(FloatArray(9))`
     * 每帧都要 new 一个数组（60fps 下纯属浪费）。
     */
    private var curScale = 1f

    /** 丢弃增强图（换页 / 改档 / 被回收时）。 */
    private fun invalidateEnhanced() {
        val e = enhanced
        enhanced = null
        enhanceScale = 1f
        enhanceGate.reset()
        if (e != null && e !== bitmap && !e.isRecycled) e.recycle()
    }

    /** 回收"没被采用"的增强结果（换页/改档期间算完的、或结果就是原图时的多余对象）。 */
    private fun recycleIfUnused(b: Bitmap?, src: Bitmap) {
        if (b != null && b !== src && b !== bitmap && !b.isRecycled) b.recycle()
    }

    /**
     * 按需触发后台增强。只在「确实在放大」且还没算过时提交一次。
     *
     * 判定用 [SuperRes.shouldApplyForScale]（纯函数、有单测）：喂进去的是**当前绘制倍率**，
     * 而不是"控件尺寸 ÷ 位图尺寸"——后者在宽页拆分/纵切下并不等于真实放大倍率。
     *
     * 另外还要判断"已有的增强图对这个倍率还合不合适"：增强是按**当时的倍率**算的，
     * 用户从 1× 捏到 3× 后，那张按 1× 锐化的图频率就不对了，得重算。
     */
    private fun ensureEnhanced() {
        val src = bitmap ?: return
        if (src.isRecycled) return

        val ratio = if (enhanceScale > 0f) curScale / enhanceScale else 1f
        val resultStillFits = enhanced != null &&
            ratio <= REEHNANCE_RATIO && ratio >= 1f / REEHNANCE_RATIO

        if (enhanced != null && !resultStillFits) {
            // 倍率变化太大：允许重算。**不丢弃**当前增强图 —— 继续显示，等新结果到了再换，
            // 否则用户会看到画面先变糊再变清。
            // 手势进行中不重算（捏合时倍率每帧都变，否则会把执行器队列刷满）。
            if (!scaleDetector.isInProgress) enhanceGate.allowRetry()
        }

        if (!enhanceGate.canSubmit(superResLevel, curScale, resultStillFits)) return

        enhanceGate.markSubmitted()
        val lvl = superResLevel
        val gain = curScale
        android.util.Log.i(
            "SuperRes",
            "提交增强: ${src.width}x${src.height} level=$lvl gain=$gain"
        )
        SuperResRenderer.submit {
            // 用 applicationContext：增强是异步的，别把 Activity 带进后台线程
            val appCtx = context.applicationContext
            val result = runCatching {
                SuperResRenderer.enhance(appCtx, src, lvl, gain)
            }.getOrNull()
            post {
                val sameLevel = superResLevel == lvl
                // 只有"档位没变"才记「已尝试」；变了的话新档位还得重新试
                enhanceGate.markFinished(sameLevel)
                val r = result?.bitmap
                // 结果期间可能已换页 / 改档 / 被回收 —— 只在"还是同一张源图 + 档位没变"时采用
                if (sameLevel && r != null && r !== src && bitmap === src && !src.isRecycled) {
                    val old = enhanced
                    if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
                    enhanced = r
                    enhanceScale = result.scale
                    invalidate()
                } else {
                    // 没采用就回收，别漏内存
                    recycleIfUnused(r, src)
                }
            }
        }
    }

    private var minScale = 1f
    private var maxScale = 6f

    // 当前段的屏幕矩形（切段时 onDraw 用它裁剪，避免相邻段渗出）
    private var clipX = 0f
    private var clipY = 0f
    private var clipW = 0f
    private var clipH = 0f

    val isZoomed: Boolean
        get() = run {
            if (bitmap != null) {
                val cur = FloatArray(9).also { matrix.getValues(it) }[Matrix.MSCALE_X]
                val fit = FloatArray(9).also { fitMatrix.getValues(it) }[Matrix.MSCALE_X]
                cur > fit * 1.02f
            } else false
        }

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                var s = d.scaleFactor
                val cur = currentScale()
                if (cur * s < minScale) s = minScale / cur
                if (cur * s > maxScale) s = maxScale / cur
                if (s.isFinite() && s > 0f) {
                    matrix.postScale(s, s, d.focusX, d.focusY)
                    clamp()
                    curScale = currentScale()
                    invalidate()
                }
                return true
            }

            /**
             * 捏合结束：主动重绘一帧。
             *
             * 因为「倍率变化后要不要按新倍率重算增强」的判定放在 [ensureEnhanced]（由 onDraw 驱动），
             * 而手势进行中我们刻意不重算。手势结束后如果没人触发重绘，这个判定就不会发生 ——
             * 用户会停在"按旧倍率锐化"的画面上。
             */
            override fun onScaleEnd(d: ScaleGestureDetector) {
                invalidate()
            }
        })

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap?.invoke(e.x, e.y)
                return true
            }

            /**
             * 长按：交给阅读器弹"这一页能做什么"（保存图片 / 跳到第 N 页）。
             *
             * ★ 2026-10-10：阅读器此前**没有任何长按入口** —— 用户想存一张图
             *   只能截图（还带着工具栏），想翻到第 200 页只能一页页划。
             */
            override fun onLongPress(e: MotionEvent) {
                onLongPress?.invoke()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isZoomed) resetToFit()
                else zoomTo(2.5f, e.x, e.y)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (!isZoomed && !scaleDetector.isInProgress) return false
                matrix.postTranslate(-dx, -dy)
                clamp()
                invalidate()
                return true
            }
        })

    init {
        isClickable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(isZoomed || dragging)
        val handled = handleEdgeDrag(event)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return handled || true
    }

    /**
     * 左/右缘上下滑动手势（亮度/音量）。只在**未缩放**时生效：
     *  - 只有按下点落在屏幕左右各 1/4 区域，且纵向位移明显大于横向，才判定为边缘拖动
     *  - 判定为拖动后立刻拦截事件，不让 ViewPager 拿去翻页
     */
    private fun handleEdgeDrag(e: MotionEvent): Boolean {
        if (!edgeDragEnabled || isZoomed || onEdgeVerticalDrag == null) return false
        val w = width.toFloat()
        val quadrant = w * 0.25f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                edgeSide = if (e.x <= quadrant) -1 else if (e.x >= w - quadrant) +1 else 0
                dragging = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (edgeSide == 0) return false
                val dx = abs(e.x - downX)
                val dyUp = downY - e.y          // 向上为正
                if (!dragging) {
                    // 纵向位移超过 24px 且明显大于横向 → 进入拖动
                    if (abs(dyUp) > 24f && abs(dyUp) > dx * 1.5f) dragging = true
                    else return false
                }
                val norm = (downY - e.y) / (height.toFloat().coerceAtLeast(1f))
                onEdgeVerticalDrag?.invoke(edgeSide, norm)
                downY = e.y
                downX = e.x
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val was = dragging
                dragging = false
                edgeSide = 0
                return was
            }
        }
        return false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetToFit()
    }

    /**
     * 视图离开窗口（RecyclerView 回收 / 页面销毁）时，把已算好的增强图还掉。
     * 增强图是**独立于原图**的一份位图，不还就是纯泄漏。
     */
    override fun onDetachedFromWindow() {
        invalidateEnhanced()
        super.onDetachedFromWindow()
    }

    fun resetToFit() {
        val bmp = bitmap ?: return
        if (width == 0 || height == 0) return

        // 切段：纵切按高分段；宽页拆分按宽分半（同一套绘制逻辑，只是换轴）
        val segH = if (!autoWide && sliceCount > 1) bmp.height.toFloat() / sliceCount else bmp.height.toFloat()
        val segW = if (autoWide) bmp.width.toFloat() / WIDE_SEGMENTS else bmp.width.toFloat()
        val sx = width.toFloat() / segW
        val sy = height.toFloat() / segH
        val s = when (fitMode) {
            FitMode.FIT_SCREEN -> min(sx, sy)
            FitMode.FIT_WIDTH -> sx
            FitMode.FIT_HEIGHT -> sy
            FitMode.ORIGINAL -> 1f
        }
        fitMatrix.reset()
        fitMatrix.postScale(s, s)
        // 居中对齐「当前段」：
        // - 纵向：整图高 bmp.height*s，当前段顶边在 -sliceIndex*segH*s
        // - 横向：整图宽 bmp.width*s，当前段左边在 -sliceIndex*segW*s
        val segTop = segH * s
        val segLeft = segW * s
        val segs = sliceSegments
        val drawSeg = PageSlicing.drawSegment(autoWide, sliceIndex, wideSplitReversed, segs)
        val dx = (width - segLeft) / 2f - (if (autoWide) drawSeg * segLeft else 0f)
        val dy = (height - segTop) / 2f - (if (autoWide) 0f else sliceIndex * segTop)
        fitMatrix.postTranslate(dx, dy)
        matrix.set(fitMatrix)
        curScale = s
        minScale = min(s, min(sx, sy)).coerceAtLeast(0.05f)
        // 记下「当前段在屏幕上的矩形」，onDraw 里据此裁剪
        // （不裁的话，缩放比例由另一边决定时相邻段会渗进画面——宽页拆分尤其明显）
        clipW = segLeft
        clipH = segTop
        clipX = if (autoWide) (width - segLeft) / 2f else 0f
        clipY = if (autoWide) 0f else (height - segTop) / 2f
        invalidate()
    }

    /** 当前页总段数（>1 时有效），供宿主判断是否要保留自己的翻页逻辑 */
    val sliceSegments: Int
        get() = PageSlicing.segments(autoWide, sliceCount)

    /** 恢复此前停留的段位（视图被回收重绑时用），不触发回调 */
    fun restoreSlice(index: Int) {
        val clamped = index.coerceIn(0, (sliceSegments - 1).coerceAtLeast(0))
        sliceIndex = clamped
        resetToFit()
    }

    /** 切到下一段；返回 true 表示还在本页内（宿主不要翻页） */
    fun nextSlice(): Boolean {
        if (sliceSegments <= 1) return false
        if (sliceIndex < sliceSegments - 1) {
            sliceIndex++; resetToFit(); onSliceChanged?.invoke(sliceIndex); return true
        }
        return false
    }

    /** 切到上一段；返回 true 表示还在本页内 */
    fun prevSlice(): Boolean {
        if (sliceSegments <= 1) return false
        if (sliceIndex > 0) {
            sliceIndex--; resetToFit(); onSliceChanged?.invoke(sliceIndex); return true
        }
        return false
    }

    private fun zoomTo(scale: Float, fx: Float, fy: Float) {
        val cur = currentScale()
        var target = scale
        if (cur * target > maxScale) target = maxScale / cur
        if (target.isFinite() && target > 0f) {
            matrix.postScale(target, target, fx, fy)
            clamp()
            curScale = currentScale()
            invalidate()
        }
    }

    private fun currentScale(): Float = FloatArray(9).also { matrix.getValues(it) }[Matrix.MSCALE_X]

    /** 限制平移：放大后图片不能被拖出屏幕外（留 25% 余量） */
    private fun clamp() {
        val bmp = bitmap ?: return
        tmpRect.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        matrix.mapRect(tmpRect)
        var dx = 0f
        var dy = 0f
        val slackX = width * 0.25f
        val slackY = height * 0.25f
        if (tmpRect.width() <= width) {
            dx = (width - tmpRect.width()) / 2f - tmpRect.left
        } else {
            if (tmpRect.left > slackX) dx = slackX - tmpRect.left
            if (tmpRect.right < width - slackX) dx = (width - slackX) - tmpRect.right
        }
        if (tmpRect.height() <= height) {
            dy = (height - tmpRect.height()) / 2f - tmpRect.top
        } else {
            if (tmpRect.top > slackY) dy = slackY - tmpRect.top
            if (tmpRect.bottom < height - slackY) dy = (height - slackY) - tmpRect.bottom
        }
        if (abs(dx) > 0.5f || abs(dy) > 0.5f) matrix.postTranslate(dx, dy)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        // 画质增强：一旦「放大到超过原图分辨率」就按需在后台算一次增强图。
        // 算好之前照常画原图（不卡、不闪），算好后自动换成增强版。
        ensureEnhanced()
        val draw = enhanced ?: bmp

        // 增强图是「先放大再锐化」的产物，可能比源图大 k 倍。
        // 直接用同一个矩阵画会**放大 k 倍**（画面尺寸跳变），所以要反向补偿。
        //
        // ★ 必须用 preScale 而不是 postScale —— 这里踩过一次，记下来：
        //   Android 的 `postConcat(S)` 是 `M' = S · M`（**S 后作用**），
        //   而 `preConcat(S)` 才是 `M' = M · S`（**S 先作用**）。
        //   我们要的是「把"位图坐标"先除以 k，再走原来的矩阵」，
        //   即 `M' = M · S(1/k)` → **preScale**。
        //   用成 postScale 会得到 `screen = coord'/k + t/k`（t 也被除了 k），
        //   画面整体**向上偏**一大截 —— 实测 gain=3.2 时页面被上移了约 600px，
        //   看到的已经不是同一个区域了。这个 bug 只在"真的在放大"时才显形。
        val m = if (draw !== bmp && enhanceScale > 1f) {
            tmpMatrix.set(matrix)
            tmpMatrix.preScale(1f / enhanceScale, 1f / enhanceScale)
            tmpMatrix
        } else matrix

        // 切段时只画当前段：否则缩放由另一边（宽/高）决定时，相邻段会露出来
        if (sliceSegments > 1 && clipW > 0f && clipH > 0f) {
            canvas.save()
            canvas.clipRect(clipX, clipY, clipX + clipW, clipY + clipH)
            canvas.drawBitmap(draw, m, paint)
            canvas.restore()
        } else {
            canvas.drawBitmap(draw, m, paint)
        }
    }

    private companion object {
        /** 宽高比阈值等判定逻辑集中在 [PageSlicing]，这里只留绘制所需常量。 */
        const val WIDE_SEGMENTS = PageSlicing.WIDE_SEGMENTS

        /**
         * 倍率偏离"增强时所用的倍率"超过这个比例就重算一次。
         * 1.5 是折中：太小会在缓慢捏合时反复重算，太大则放大后锐化频率明显不对。
         */
        const val REEHNANCE_RATIO = 1.5f
    }
}
