package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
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
            if (value != null) animated = null   // 静态图到位：动画页让位（复用错位防护）
            autoWide = false
            invalidateEnhanced()
            recomputeAutoWide()
            resetToFit()
        }

    /**
     * 动画页（动画 WebP 等）：非空时 onDraw 走 Drawable 播放路径，
     * 几何仍走 resetToFit 的同一套矩阵（尺寸取 Drawable 的内在尺寸）。
     * 位图管线的增强（超分/裁边）与宽页拆分对动画不适用 —— 适配即全部。
     */
    var animated: android.graphics.drawable.AnimatedImageDrawable? = null
        set(value) {
            field?.stop()   // 换页/回收时停掉旧动画，别让它空转耗电
            field = value?.apply {
                // ⚠ 三件套缺一不可（实测缺任何一件都"停在第一帧"）：
                // 1. callback —— 自定义 View 直接持有 Drawable 时，没人替它触发重绘；
                // View 天然实现了 Drawable.Callback（invalidate/schedule 都对）。
                // 2. start —— decodeDrawable 出来的动画不会自动播。
                // 3. 创建线程必须带 Looper（见 PageLoader.decodeAnimated 的主线程要求）。
                callback = this@ZoomImageView
                start()
            }
            recomputeAutoWide()   // bitmap 为空 → autoWide 恒 false（动画页不拆分）
            resetToFit()
        }

    var fitMode: FitMode = FitMode.FIT_SCREEN
        set(value) { field = value; resetToFit() }

    /**
     * 适宽时若画面**纵向溢出**（会裁掉内容）是否退为「完整显示」。
     *
     * 默认 true。原因：适宽 = 宽度撑满，一旦页面比屏幕更"细长"（sy < sx），
     * 图就会高出屏幕，顶部/底部的对话框直接被裁掉 —— 用户的要求是
     * "适宽下**不手动移动**也能看到全部内容"，所以这里自动退成完整显示。
     *
     * 关掉则恢复"宽度撑满、上下超出"的行为，此时靠 [canPanVertically] 支持纵向拖动查看。
     * 连续滚动模式不受影响：那里的 item 高度是按图高撑开的（见 PageSizing），本来就不溢出。
     */
    var fitWidthNoCrop: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            resetToFit()
        }

    /**
     * 纵切：把「一张超长图」按垂直方向切成 N 段分别显示（0/1 = 不切）。
     * 条漫的「纵切」是针对一图几千 px 的页面，避免整页缩成一条细线。
     * 切段后每次只显示当前段的画面，靠内部翻段切换。
     */
    var sliceCount: Int = 0
        set(value) {
            field = value.coerceIn(0, 8)
            // 段数变了必须把当前段位也夹回来。
            // 原来只 `resetToFit`，不动 sliceIndex —— 用户从「纵切 4 段」调到「不切（1 段）」
            // 时 sliceIndex 还停在 2/3，绘制时按 segTop = bmp.height/1 偏移，
            // 画面直接偏出可视区（表现为整页空白 / 只剩一条边）。
            // 段数**变小时**这一段尤其明显；用 coerceIn 一并覆盖变大的情况（本无害）。
            sliceIndex = sliceIndex.coerceIn(0, (sliceSegments - 1).coerceAtLeast(0))
            resetToFit()
        }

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

    /**
     * 宽图自动放大：宽页在「整页适配」下放大到高度撑满，横向溢出靠拖动看。
     *
     * 宿主传 `Prefs.autoZoomWide && !continuous`——连续滚动下 item 高度是按图高撑开的，
     * 再放大没有意义（见 [PageAdapter] 里 wideSplit 的同类说明）。
     * 已启用宽页拆分（[wideSplit]）时以拆分为准：半页适配比"放大后拖来拖去"更好读。
     */
    var autoZoomWide: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            resetToFit()
        }

    /**
     * 缩放/溢出时的起始位置是否对齐**阅读起点边缘**。
     *
     * 居中在宽页上必然停在两页接缝处，等于每次都要多拖一次；对齐起点后
     * 打开即从该读的那半边开始。关掉则恢复居中（旧行为）。
     */
    var zoomStartAtEdge: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            resetToFit()
        }

    /** 阅读起点是否在右侧（右→左=日漫默认）。宿主从翻页方向设置传进来。 */
    var startAtRight: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            resetToFit()
        }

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
     * 左/右垂直滑动回调（新增）：(边, 归一化纵向位移)
     * side = -1 左缘，+1 右缘；dy 为手指**向上**移动的归一化比例（>0 = 向上 = 变亮）
     */
    var onEdgeVerticalDrag: ((side: Int, dy: Float) -> Unit)? = null

    /** 是否启用边缘纵向滑动手势（缩放状态下不触发，避免和拖动冲突） */
    var edgeDragEnabled: Boolean = true

    /**
     * C-11 翻页保持缩放：本页绑定时要套用的缩放快照（null = 回适配视图）。
     * 宿主（PageAdapter）在 bind 时设好；[resetToFit] 把适配矩阵算完后会立即套用，
     * 因此图还没解码完（bitmap == null）时设置也不会丢，等图到位后自然生效。
     */
    var pendingZoomSnap: ZoomKeep.Snap? = null

    /**
     * C-11：用户手势改变缩放/平移后的回调（参数为当前快照；未放大 / 切段页 / 动画页为 null）。
     * 适配矩阵自身变化（resetToFit）**不**触发，避免把刚清空的状态又写回去。
     */
    var onZoomStateChanged: ((ZoomKeep.Snap?) -> Unit)? = null

    private var downX = 0f
    private var downY = 0f
    private var edgeSide = 0
    private var dragging = false

    private val matrix = Matrix()
    private val fitMatrix = Matrix()

    /** 绘制增强图时用的临时矩阵（复用，避免每帧 new）。见 [onDraw]。 */
    private val tmpMatrix = Matrix()

    /** 求逆矩阵用（A3 算可见区域）；与 [tmpMatrix] 分开，避免嵌套调用时互相踩。 */
    private val tmpInvert = Matrix()

    /** 视口矩形（屏幕坐标）临时变量，A3 / [cropStillValid] 复用。 */
    private val tmpRectF2 = RectF()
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
    // 在后台把这张位图做一次 USM 锐化（见 SuperResFilter），算好缓存住，
    // 之后一直用增强版绘制；翻回来不重算。
    //
    // ⚠ 为什么不做成 GPU shader：见 SuperResRenderer 的类注释（要重写 GL 渲染循环，不值当）。

    /** 档位（见 [SuperRes]）。宿主从 Prefs 读；改档会丢弃已算好的增强图。 */
    var superResLevel: Int = SuperRes.LEVEL_OFF
        set(value) {
            if (field == value) return
            field = value
            // R50 / C-04：档位刚改 → 150ms 去抖，别在设置页连环切换时把增强执行器刷满
            enhanceReadyAtMs = android.os.SystemClock.uptimeMillis() + SuperResBudget.SETTLE_MS
            suppressedStatus = null   // 档位变了，缓存的状态对象失效
            invalidateEnhanced()
            // A1：改档的瞬间就把"这一页现在能不能超分"讲清楚 ——
            // 用户开完没效果时最想看的就是这句话
            publishStatus()
            invalidate()
        }

    /**
     * R53 / C-05：锐化强度（0~100%，5% 步进）。宿主从 Prefs 读；只缩放锐化 USM 系数
     * （[SuperRes.sharpenStrength]），不影响 AI 超分档本身。改强度会丢弃增强图并按 150ms 去抖重算。
     */
    /** R87：双击放大倍率（由宿主按 Prefs.doubleTapZoom 传入；默认 2.5× 与旧版一致）。 */
    var doubleTapZoom: Float = 2.5f
        set(value) { field = value.coerceIn(1.2f, 4f) }

    var sharpenPct: Int = SuperRes.SHARPEN_PCT_DEFAULT
        set(value) {
            val n = SuperRes.normalizeSharpenPct(value)
            if (field == n) return
            field = n
            // 与档位一致：滑杆连续拖动时走去抖，停手 150ms 后只重算一次
            enhanceReadyAtMs = android.os.SystemClock.uptimeMillis() + SuperResBudget.SETTLE_MS
            suppressedStatus = null
            invalidateEnhanced()
            publishStatus()
            invalidate()
        }

    /**
     * R53 / C-05：「原图对比」临时旁路增强。
     *
     * 为 true 时 [onDraw] 改画未增强的原图、[ensureEnhanced] 不再提交新任务；
     * 已算好的增强图与缓存**不丢弃**，关掉后立刻恢复。纯会话态（不写 Prefs）。
     */
    var compareOriginal: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * AI 档触发阈值（A4，见 [SuperRes.GPU_MIN_GAIN_DEFAULT]）。
     * 宿主从 Prefs 读（1.0~1.5 可调，默认 1.2）；其余档忽略。
     */
    var gpuMinGain: Float = SuperRes.GPU_MIN_GAIN_DEFAULT
        set(value) {
            if (field == value) return
            field = value
            // R50 / C-04：触发倍率也是设置项，同样走去抖
            enhanceReadyAtMs = android.os.SystemClock.uptimeMillis() + SuperResBudget.SETTLE_MS
            suppressedStatus = null
            invalidateEnhanced()
            invalidate()
        }

    /**
     * A1：增强状态回调（UI 线程）。宿主（ReaderActivity）用它把
     * "这一页有没有超分、为什么"显示给用户。
     *
     * 只在**有意义的变化**时回调：增强真正生效、GPU 回落、改档重判。
     * 刻意不在"每次翻页都没触发"时回调 —— 那会变成每翻一页一条 toast。
     */
    var onEnhanceStatus: ((SuperRes.EnhanceStatus) -> Unit)? = null
    private var lastStatus: SuperRes.EnhanceStatus? = null

    /**
     * 已算好的增强图。null = 还没算或不需要。
     *
     * ⚠ 它**不一定与 [bitmap] 同尺寸**：增强是「先放大到显示分辨率、再锐化」，
     * 所以放大倍率 >1 时这张图更大。绘制时要用 [enhanceScale] 补偿矩阵（见 [onDraw]）。
     */
    private var enhanced: Bitmap? = null

    /**
     * B1：当前页的**内容 key**（宿主 `PageAdapter` 设，= 「阅读会话命名空间 # 页号」）。
     * 用于超分结果缓存；null = 这一页不参与缓存。
     */
    var contentKey: String? = null

    /**
     * C1：这一页读的是**已落盘的预增强结果** —— 别再实时增强一次。
     *
     * 落盘图已经按阅读增益增强（并放大）过了；再走一遍锐化是"锐化两遍"，画面会发脏。
     * 宿主在采用离线页时置 true（见 `PageAdapter.loadInto`）。
     */
    var enhanceSuppressed: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            suppressedStatus = null   // 状态要重算（见 [suppressedStatus]）
        }

    /**
     * 「离线预增强页」的状态对象（缓存）。
     *
     * `onDraw → ensureEnhanced` 对这类页**每帧**都会走
     * `publishStatus(SuperRes.applied(...))`，而 `applied` 每次都 new 一个
     * `EnhanceStatus`（data class，还带一次 `minGainFor` 计算），然后立刻拿去和
     * `lastStatus` 比相等、丢掉。同一档位下这个对象是**常量**，建一次就够。
     *
     * 注：缓存里的 `gain` 是第一次建它时的倍率。对"已增强"状态，`SuperRes.describe`
     * 用的是 `scale` / `appliedLevel`，不读 `gain`，所以倍率变化不会让文案出错。
     */
    private var suppressedStatus: SuperRes.EnhanceStatus? = null

    /**
     * [enhanced] 是否**由缓存持有**（B1）。
     *
     * 为 true 时视图**不许 recycle 它**：同一个对象可能同时躺在 [SuperResCache] 里，
     * 视图回收它就会让缓存里的那份变成"已回收"，翻回来一点就崩。
     */
    private var enhancedFromCache = false

    /**
     * [enhanced] 是按几倍放大算出来的（1f = 与源图同尺寸）。
     * 用来把绘制矩阵反向缩放，保证"换了张更大的图"不会让画面尺寸跳动。
     */
    private var enhanceScale = 1f

    /**
     * A3：[enhanced] 只是源图的一个**子区域**时，子区域左上角在源图中的像素坐标。
     * 0/0 = 整幅增强。绘制时连同 [enhanceScale] 一起补偿（见 [onDraw]）。
     */
    private var enhanceCropX = 0
    private var enhanceCropY = 0

    /** 提交中的那一发增强所裁的区域（null = 整幅）。结果到达时按它验"过期没有"。 */
    private var pendingCrop: Rect? = null

    /**
     * 「现在该不该提交一次后台增强」的状态机。
     * 抽成 [SuperResGate] 是为了**可单测** —— 这段逻辑写漏过一次：
     * 只靠「正在算」挡不住「算完了但没结果」（如位图超过像素上限），
     * 会导致每次重绘都重复提交。详见 [SuperResGate] 的注释与单测。
     */
    private val enhanceGate = SuperResGate()

    /**
     * R50 / C-04：档位 / 触发倍率刚改过时，延后到这个时刻（uptimeMillis）再提交后台增强（[SuperResBudget.SETTLE_MS] 去抖）。
     * 初始 0 → 首次打开页面立即增强，不额外等。
     */
    private var enhanceReadyAtMs = 0L

    /**
     * 当前显示倍率（屏幕像素 / 位图像素），矩阵每次变化后同步更新。
     * 缓存成字段是因为 [onDraw] 每帧都要读它，而 `matrix.getValues(FloatArray(9))`
     * 每帧都要 new 一个数组（60fps 下纯属浪费）。
     */
    private var curScale = 1f

    /**
     * 读矩阵用的临时数组（复用）。
     *
     * `isZoomed` / `currentScale` / `canPanVertically` / `canPanHorizontally`
     * 原来各自 `FloatArray(9).also { matrix.getValues(it) }` —— 一次 `ACTION_MOVE`
     * 会经过 `onTouchEvent → isZoomed`、`handleEdgeDrag → isZoomed`、
     * `onScroll → isZoomed + canPanVertically + canPanHorizontally`，
     * 累计 **7~9 个 `FloatArray(9)`**（每个 56 字节 + 对象头）。按住拖一秒就是几十 KB 纯垃圾，
     * 而且全部发生在「手指 → 画面」这条最敏感的路径上。
     * 这四个函数都是"读一下就走"的叶子函数、彼此不嵌套，共用两个 scratch 数组是安全的。
     */
    private val valsM = FloatArray(9)
    private val valsFit = FloatArray(9)

    /**
     * 当前显示倍率（B2）：邻页预热要读它，用**本页的倍率**估算邻页倍率
     * （同一章相邻页尺寸接近，同桶即命中；不同桶则只是没命中，不会出错）。
     */
    val currentScale: Float get() = curScale

    /** 丢弃增强图（换页 / 改档 / 被回收时）。 */
    private fun invalidateEnhanced() {
        val e = enhanced
        val ownedByCache = enhancedFromCache
        enhanced = null
        enhancedFromCache = false
        enhanceScale = 1f
        enhanceCropX = 0
        enhanceCropY = 0
        pendingCrop = null
        enhanceGate.reset()
        // B1：缓存持有的位图**不能回收**（它可能还在缓存里、被别的页复用）
        if (e != null && e !== bitmap && !e.isRecycled && !ownedByCache) e.recycle()
    }

    /** 回收"没被采用"的增强结果（换页/改档期间算完的、或结果就是原图时的多余对象）。 */
    private fun recycleIfUnused(b: Bitmap?, src: Bitmap) {
        if (b != null && b !== src && b !== bitmap && !b.isRecycled) b.recycle()
    }

    /**
     * A1：发布一次状态（内容没变就别打扰宿主）。
     *
     * @param status 直接给状态；null = 按"当前档位 + 当前倍率"现算一个
     * （用于改档瞬间的解释：这一页现在会不会触发、为什么）
     */
    private fun publishStatus(status: SuperRes.EnhanceStatus? = null) {
        val s = status ?: SuperRes.notTriggered(superResLevel, curScale, gpuMinGain)
        if (s == lastStatus) return
        lastStatus = s
        onEnhanceStatus?.invoke(s)
    }

    /**
     * 当前视口对应的**源图矩形**（位图像素坐标）。A3 用它决定"只增强看得见的那块"。
     *
     * 做法：把矩阵求逆，映射视口四角，再与位图范围求交。向外取整（floor/ceil）保证
     * 不切掉看得见的内容 —— 少裁一点只是少省一点，裁少了会花。
     */
    private fun visibleSrcRect(): Rect? {
        val bmp = bitmap ?: return null
        if (width == 0 || height == 0) return null
        if (!matrix.invert(tmpInvert)) return null   // 矩阵不可逆（理论不上，防脏数据）
        tmpRectF2.set(0f, 0f, width.toFloat(), height.toFloat())
        tmpInvert.mapRect(tmpRectF2)
        val l = floor(tmpRectF2.left).toInt().coerceIn(0, bmp.width - 1)
        val t = floor(tmpRectF2.top).toInt().coerceIn(0, bmp.height - 1)
        val r = ceil(tmpRectF2.right).toInt().coerceIn(l + 1, bmp.width)
        val b = ceil(tmpRectF2.bottom).toInt().coerceIn(t + 1, bmp.height)
        return Rect(l, t, r, b)
    }

    /**
     * 裁剪增强的结果到达时，用户看到的地方还在不在裁剪区域内。
     *
     * 不在（捏大/捏小/拖走）就**丢弃结果**回调 null：裁剪图只包含那一块的像素，
     * 硬画会缺内容。留 20% 余量，避免"边缘轻微移动就白算"。
     */
    private fun cropStillValid(crop: Rect?): Boolean {
        if (crop == null) return true                // 整幅增强，无此问题
        val now = visibleSrcRect() ?: return false
        val mx = (crop.width() * 0.2f).toInt()
        val my = (crop.height() * 0.2f).toInt()
        return now.left >= crop.left - mx && now.right <= crop.right + mx &&
            now.top >= crop.top - my && now.bottom <= crop.bottom + my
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
        // C1：离线预增强页不再实时增强（否则等于锐化两遍）
        if (enhanceSuppressed) {
            // 每帧都会走到这里（onDraw 驱动）→ 状态对象只建一次，别每帧 new（见 [suppressedStatus]）
            val s = suppressedStatus
                ?: SuperRes.applied(superResLevel, superResLevel, 1f, curScale)
                    .also { suppressedStatus = it }
            publishStatus(s)
            return
        }
        // R53 / C-05：原图对比（临时旁路增强）—— 不提交新增强，也不丢已有增强图
        if (compareOriginal) return

        val ratio = if (enhanceScale > 0f) curScale / enhanceScale else 1f
        val resultStillFits = enhanced != null &&
            ratio <= REEHNANCE_RATIO && ratio >= 1f / REEHNANCE_RATIO

        if (enhanced != null && !resultStillFits) {
            // 倍率变化太大：允许重算。**不丢弃**当前增强图 —— 继续显示，等新结果到了再换，
            // 否则用户会看到画面先变糊再变清。
            // 手势进行中不重算（捏合时倍率每帧都变，否则会把执行器队列刷满）。
            if (!scaleDetector.isInProgress) enhanceGate.allowRetry()
        }

        // B1：先查缓存 —— 这一页（同档位、同倍率桶）算过的增强图直接复用，省掉一次重算。
        // 放在 canSubmit 之前：命中就不该再提交后台任务。
        if (!resultStillFits && tryAdoptFromCache()) return

        // R50 / C-04：设置刚改 → 去抖窗口内先不提交，到点再重绘触发一次（不丢、只延后）
        val settleLeft = SuperResBudget.settleRemainingMs(
            android.os.SystemClock.uptimeMillis(), enhanceReadyAtMs
        )
        if (settleLeft > 0L) {
            postInvalidateDelayed(settleLeft)
            return
        }

        if (!enhanceGate.canSubmit(superResLevel, curScale, resultStillFits, gpuMinGain)) return

        enhanceGate.markSubmitted()
        val lvl = superResLevel
        val pct = SuperRes.normalizeSharpenPct(sharpenPct)
        val gain = curScale
        // A3：只在确实放大时裁剪（捏到 2~3× 时屏幕只看得见图的一小块，
        // 整幅放大的 2/3 算力花在屏幕外）
        val crop = if (gain > 1.02f) visibleSrcRect() else null
        pendingCrop = crop
        android.util.Log.i(
            "SuperRes",
            "提交增强: ${src.width}x${src.height} level=$lvl pct=$pct gain=$gain" +
                if (crop != null) " crop=${crop.width()}x${crop.height()}@${crop.left},${crop.top}" else ""
        )
        SuperResRenderer.submit {
            // 用 applicationContext：增强是异步的，别把 Activity 带进后台线程
            val appCtx = context.applicationContext
            val result = runCatching {
                SuperResRenderer.enhance(appCtx, src, lvl, gain, visible = crop, sharpenPct = pct)
            }.getOrNull()
            post {
                // R53 / C-05：档位或强度变了都算作废（强度也进缓存键）
                val sameLevel = superResLevel == lvl && SuperRes.normalizeSharpenPct(sharpenPct) == pct
                // 只有"档位/强度没变"才记「已尝试」；变了的话新设置还得重新试
                enhanceGate.markFinished(sameLevel)
                val r = result?.bitmap
                val stale = crop != null && !cropStillValid(crop)
                // 结果期间可能已换页 / 改档 / 被回收 / 裁剪区已过期 —— 只在全都对得上时才采用
                if (sameLevel && r != null && r !== src && bitmap === src && !src.isRecycled && !stale) {
                    val old = enhanced
                    if (old != null && old !== bitmap && !old.isRecycled && !enhancedFromCache) old.recycle()
                    enhanced = r
                    enhanceScale = result.scale
                    enhanceCropX = result.cropX
                    enhanceCropY = result.cropY
                    // B1：**整幅**增强（未裁剪）才入缓存 —— 裁剪图只对应当初那块视口，
                    // 视口一变就不可复用（且缓存命中路径不做 cropStillValid 校验）。
                    // 键里的档位用**用户选的** lvl（而不是回落后的 appliedLevel），
                    // 这样下次同档位查询才命中。
                    // ⚠ 先显式复位：上一张可能是"缓存命中"采用来的（flagged true），
                    // 不复位的话这张**新算出来**的图会被误当成缓存所有 → 永不回收。
                    enhancedFromCache = false
                    val ns = contentKey
                    if (crop == null && ns != null && lvl != SuperRes.LEVEL_OFF) {
                        SuperResCache.put(ns, lvl, gain, result, pct)
                        enhancedFromCache = true
                    }
                    // A1：这一页真的增强了 —— 告诉用户"有超分、几倍"
                    publishStatus(
                        SuperRes.applied(lvl, result.appliedLevel, result.scale, gain, result.gpuFallback)
                    )
                    invalidate()
                } else {
                    // 没采用就回收，别漏内存
                    recycleIfUnused(r, src)
                    if (sameLevel && stale) {
                        // 裁剪区过期（用户捏大/拖走了）：清掉"已尝试"，
                        // 下一帧按新区域重新提交；整幅路径无此问题
                        enhanceGate.reset()
                    }
                }
            }
        }
    }

    /**
     * B1：尝试从 [SuperResCache] 复用这一页的增强结果。
     *
     * 命中时直接采用（并把 [enhancedFromCache] 置 true，视图不再回收它），
     * 省掉一次后台重算 —— AI（GPU）档尤其贵。返回是否命中。
     *
     * 只在"还需增强"时调用（调用方已判过 `!resultStillFits`）。缓存里存的是**整幅**结果，
     * 故 [enhanceCropX]/[enhanceCropY] 恒为 0，无需再做 `cropStillValid` 校验。
     */
    private fun tryAdoptFromCache(): Boolean {
        val src = bitmap ?: return false
        if (src.isRecycled) return false
        val ns = contentKey ?: return false
        val lvl = superResLevel
        if (lvl == SuperRes.LEVEL_OFF) return false
        if (!SuperRes.shouldApplyForScale(curScale, lvl, gpuMinGain)) return false
        val pct = SuperRes.normalizeSharpenPct(sharpenPct)
        val hit = SuperResCache.get(ns, lvl, curScale, pct) ?: return false
        if (hit.bitmap === src || hit.bitmap.isRecycled) return false

        val old = enhanced
        if (old != null && old !== bitmap && !old.isRecycled && !enhancedFromCache) old.recycle()
        enhanced = hit.bitmap
        enhanceScale = hit.scale
        enhanceCropX = 0
        enhanceCropY = 0
        enhancedFromCache = true
        pendingCrop = null
        // 记「已尝试」：这一页这一档已经拿到结果，别再排一次后台任务。
        enhanceGate.markSubmitted()
        enhanceGate.markFinished(sameLevel = true)
        publishStatus(SuperRes.applied(lvl, hit.appliedLevel, hit.scale, curScale, hit.gpuFallback))
        android.util.Log.i("SuperRes", "增强缓存命中: $ns level=$lvl gain=$curScale")
        invalidate()
        return true
    }

    private var minScale = 1f
    private var maxScale = 6f

    // 当前段的屏幕矩形（切段时 onDraw 用它裁剪，避免相邻段渗出）
    private var clipX = 0f
    private var clipY = 0f
    private var clipW = 0f
    private var clipH = 0f

    val isZoomed: Boolean
        get() {
            if (bitmap == null) return false
            // 复用 scratch 数组（见 [valsM]）：这个方法每个 MotionEvent 会被调 1~2 次
            matrix.getValues(valsM)
            fitMatrix.getValues(valsFit)
            return valsM[Matrix.MSCALE_X] > valsFit[Matrix.MSCALE_X] * ZoomKeep.ZOOM_EPS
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
                // C-11：捏合结束才记快照（手势进行中每帧回调宿主太吵）
                syncZoomSnapshot()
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
             * 阅读器此前**没有任何长按入口** —— 用户想存一张图
             * 只能截图（还带着工具栏），想翻到第 200 页只能一页页划。
             */
            override fun onLongPress(e: MotionEvent) {
                onLongPress?.invoke()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isZoomed) {
                    // 双击还原 = 主动回适配：必须清掉待套快照，否则 resetToFit 会把刚导出的
                    // 放大快照又套回去，双击就「还原不了」了。
                    pendingZoomSnap = null
                    resetToFit()
                } else {
                    zoomTo(doubleTapZoom, e.x, e.y)
                }
                syncZoomSnapshot()
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scaleDetector.isInProgress) return false
                if (!isZoomed) {
                    // 适宽（以及任何"图比视口高"的适配）下，页面上下会超出屏幕，
                    // 顶部/底部的对话框就永远看不见（用户报的"适宽下对话框跳出屏幕"）。
                    // 这里让**未缩放**时也能纵向拖动查看，但只在「纵向确实可动」且
                    // 「纵向位移占主导」时消费手势 —— 横向为主的滑动仍然留给 ViewPager 翻页，
                    // 左右缘的上下滑（调亮度/音量）也仍然优先（见 [handleEdgeDrag]）。
                    if (dragging) return false                 // 边缘拖动中，不平移
                    val canV = canPanVertically()
                    val canH = canPanHorizontally()
                    if (!canV && !canH) return false
                    // 宽图自动放大后横向溢出——横向滑动是"看另一半"，不是翻页
                    if (abs(dx) > abs(dy)) {
                        if (!canH) return false
                    } else {
                        if (!canV) return false
                    }
                }
                matrix.postTranslate(-dx, -dy)
                clamp()
                invalidate()
                // C-11：拖动改变的是焦点 —— 放大态下同步快照（未放大时导出为 null）
                if (isZoomed) syncZoomSnapshot()
                return true
            }
        })

    init {
        isClickable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 宽图自动放大后 isZoomed 仍是 false（fit 本身就是放大后的比例），
        // 但横向已溢出——此时的横拖是"看另一半"。必须**在移动早期**就把事件从
        // ViewPager 手里扣下，否则手指一横移就被判成翻页（拖不动画面）。
        val holdForPan = !isZoomed && event.actionMasked == MotionEvent.ACTION_MOVE && canPanHorizontally()
        parent?.requestDisallowInterceptTouchEvent(isZoomed || dragging || holdForPan)
        val handled = handleEdgeDrag(event)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return handled || true
    }

    /**
     * 左/右缘上下滑动手势（亮度/音量）。只在**未缩放**时生效：
     * - 只有按下点落在屏幕左右各 1/4 区域，且纵向位移明显大于横向，才判定为边缘拖动
     * - 判定为拖动后立刻拦截事件，不让 ViewPager 拿去翻页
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
        animated?.stop()   // 离屏停动画，别让不可见的页空转耗电
        invalidateEnhanced()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animated?.start()   // 回到屏幕恢复播放
    }

    fun resetToFit() {
        val bmp = bitmap
        val anim = animated
        if (bmp == null && anim == null) return
        if (width == 0 || height == 0) return
        // 动画页：尺寸取 Drawable 的内在尺寸（几何与静态页同一套矩阵数学）
        val srcW = anim?.intrinsicWidth ?: bmp!!.width
        val srcH = anim?.intrinsicHeight ?: bmp!!.height

        // 切段：纵切按高分段；宽页拆分按宽分半（同一套绘制逻辑，只是换轴）
        val segH = if (!autoWide && sliceCount > 1) srcH.toFloat() / sliceCount else srcH.toFloat()
        val segW = if (autoWide) srcW.toFloat() / WIDE_SEGMENTS else srcW.toFloat()
        val sx = width.toFloat() / segW
        val sy = height.toFloat() / segH
        val s = when (fitMode) {
            // 宽页在整页适配下自动放大到「高度撑满」（横向溢出，靠拖动看两半）。
            // 已拆分（autoWide）/已纵切（sliceCount>1）/动画页 时以段适配为准，不再放大。
            FitMode.FIT_SCREEN -> {
                val autoWideZoom = autoZoomWide && !autoWide && sliceCount <= 1 && anim == null &&
                    WideZoom.shouldAutoZoom(srcW, srcH, true)
                if (autoWideZoom) {
                    WideZoom.targetScale(width, height, srcW, srcH).coerceAtMost(maxScale)
                } else {
                    min(sx, sy)
                }
            }
            // 适宽 = 宽度撑满。但 `sy < sx` 说明高度才是限制因素（页面比屏幕更细长），
            // 宽度撑满会让画面纵向溢出、裁掉顶部/底部的对话框。用户要求"不手动移动
            // 也能看到全部内容"，故此时退为完整显示（= 取两边较小的缩放）。
            // 连续滚动模式不受影响：item 高度是按图高撑开的，sy 恒等于 sx。
            FitMode.FIT_WIDTH -> if (fitWidthNoCrop && sy < sx) min(sx, sy) else sx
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
        val dx = if (autoWide) {
            (width - segLeft) / 2f - drawSeg * segLeft
        } else {
            // 横向溢出（适高 / 宽图自动放大）时对齐阅读起点边缘；
            // 不溢出时 startLeft 退化为居中，与原行为一致。
            WideZoom.startLeft(width.toFloat(), srcW * s, zoomStartAtEdge, startAtRight)
        }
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
        // C-11：适配算好后若本页带缩放快照，立即套上（翻页保持倍率与大致焦点）。
        // 切段 / 动画页由 applyZoomSnap 自己跳过（段坐标与整页坐标不可对齐）。
        pendingZoomSnap?.let { applyZoomSnap(it) }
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

    /**
     * C-11：导出当前缩放快照；未放大 / 切段页 / 动画页 / 无图 / 尺寸未知 → null。
     * 切段页不导出：一屏只有整图的 1/N，视口中心对应的「整页坐标」并不是用户以为的焦点，
     * 套到下一页（可能是未切段的普通页）会停在奇怪的角落。
     */
    fun exportZoomSnap(): ZoomKeep.Snap? {
        val bmp = bitmap ?: return null
        if (width == 0 || height == 0) return null
        if (sliceSegments > 1) return null
        matrix.getValues(valsM)
        fitMatrix.getValues(valsFit)
        return ZoomKeep.snapshot(
            scale = valsM[Matrix.MSCALE_X],
            tx = valsM[Matrix.MTRANS_X],
            ty = valsM[Matrix.MTRANS_Y],
            fitScale = valsFit[Matrix.MSCALE_X],
            srcW = bmp.width,
            srcH = bmp.height,
            viewW = width,
            viewH = height,
        )
    }

    /**
     * C-11：把手势后的缩放状态同步给宿主并回写 [pendingZoomSnap]。
     * 回写是为了让后续的 resetToFit（改设置、尺寸变化、重绑）保持当前倍率而不是退到绑定时那一刻。
     */
    private fun syncZoomSnapshot() {
        val snap = exportZoomSnap()
        pendingZoomSnap = snap
        onZoomStateChanged?.invoke(snap)
    }

    /** C-11：在刚算好的 fitMatrix 上套用快照（倍率 + 焦点）；不可套（切段/动画/非法）时保持适配。 */
    private fun applyZoomSnap(snap: ZoomKeep.Snap) {
        val bmp = bitmap ?: return
        if (animated != null || width == 0 || height == 0) return
        if (sliceSegments > 1) return
        fitMatrix.getValues(valsFit)
        val m = ZoomKeep.restoreMatrix(
            snap = snap,
            fitScale = valsFit[Matrix.MSCALE_X],
            fitTx = valsFit[Matrix.MTRANS_X],
            fitTy = valsFit[Matrix.MTRANS_Y],
            maxAbsScale = maxScale,
            srcW = bmp.width,
            srcH = bmp.height,
            viewW = width,
            viewH = height,
        ) ?: return
        matrix.set(fitMatrix)
        matrix.postScale(m[0], m[0])
        matrix.postTranslate(m[1], m[2])
        clamp()
        curScale = currentScale()
        invalidate()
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

    private fun currentScale(): Float {
        matrix.getValues(valsM)
        return valsM[Matrix.MSCALE_X]
    }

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

    /**
     * 当前适配下，图片在**纵向**是否超出了视口（超出才允许未缩放时纵向拖动）。
     *
     * 只看 [fitMatrix] 的缩放、不看 [matrix]：拖动本身不改缩放，
     * 用 fit 缩放算出的"图高"才是"能不能拖"的稳定判据。
     * 切段（纵切 / 宽页拆分）时一屏只显示一段，纵向拖动没有意义 → 返回 false。
     */
    private fun canPanVertically(): Boolean {
        val bmp = bitmap ?: return false
        if (width == 0 || height == 0) return false
        if (sliceSegments > 1) return false
        fitMatrix.getValues(valsFit)
        val drawnH = bmp.height * valsFit[Matrix.MSCALE_Y]
        return drawnH > height + 1f
    }

    /**
     * 当前适配下横向是否溢出（宽图自动放大 / 适高模式的宽页）。
     *
     * 与 [canPanVertically] 同一口径：看 fit 缩放、不看拖动后的矩阵；
     * 切段时一屏只显示一段，横向拖动没有意义 → false。
     */
    private fun canPanHorizontally(): Boolean {
        val bmp = bitmap ?: return false
        if (width == 0 || height == 0) return false
        if (sliceSegments > 1) return false
        fitMatrix.getValues(valsFit)
        val drawnW = bmp.width * valsFit[Matrix.MSCALE_X]
        return drawnW > width + 1f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        animated?.let { ad ->
            // 动画页：同一套矩阵画 Drawable（bounds = 原始尺寸，缩放全交给矩阵）
            ad.setBounds(0, 0, ad.intrinsicWidth, ad.intrinsicHeight)
            canvas.save()
            canvas.concat(matrix)
            ad.draw(canvas)
            canvas.restore()
            return
        }
        val bmp = bitmap ?: return
        // 画质增强：一旦「放大到超过原图分辨率」就按需在后台算一次增强图。
        // 算好之前照常画原图（不卡、不闪），算好后自动换成增强版。
        ensureEnhanced()
        // R53 / C-05：原图对比开启时旁路增强图，直接画原图（增强结果保留，关掉即恢复）
        val draw = if (compareOriginal) bmp else (enhanced ?: bmp)

        // 增强图是「先放大再锐化」的产物，可能比源图大 k 倍。
        // 直接用同一个矩阵画会**放大 k 倍**（画面尺寸跳变），所以要反向补偿。
        //
        // ★ 必须用 preScale 而不是 postScale —— 这里踩过一次，记下来：
        // Android 的 `postConcat(S)` 是 `M' = S · M`（**S 后作用**），
        // 而 `preConcat(S)` 才是 `M' = M · S`（**S 先作用**）。
        // 我们要的是「把"位图坐标"先除以 k，再走原来的矩阵」，
        // 即 `M' = M · S(1/k)` → **preScale**。
        // 用成 postScale 会得到 `screen = coord'/k + t/k`（t 也被除了 k），
        // 画面整体**向上偏**一大截 —— 实测 gain=3.2 时页面被上移了约 600px，
        // 看到的已经不是同一个区域了。这个 bug 只在"真的在放大"时才显形。
        //
        // ★ A3 裁剪版：增强图只是源图子区域 (cx,cy,cw,ch) 放大 k 倍的产物时，
        // 增强图坐标 p 对应的源图坐标是 `c + p/k`。推导：
        // M' = matrix · T(c·k) · S(1/k) → p ↦ matrix( (p + c·k)/k ) = matrix( c + p/k ) ✓
        // 所以先 preScale(1/k)、再 preTranslate(c·k)（乘积里 T 在 S 右侧）。
        // k=1 的裁剪（同尺寸只锐化）同理：M' = matrix · T(c)。
        val cropped = enhanceCropX != 0 || enhanceCropY != 0
        val m = if (draw !== bmp && (enhanceScale > 1f || cropped)) {
            tmpMatrix.set(matrix)
            tmpMatrix.preScale(1f / enhanceScale, 1f / enhanceScale)
            if (cropped) {
                tmpMatrix.preTranslate(enhanceCropX * enhanceScale, enhanceCropY * enhanceScale)
            }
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
