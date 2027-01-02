package com.dsh.comic

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 页适配器。同时用于 ViewPager2（横向翻页）与 RecyclerView（纵向连续滚动）。
 * 解码在 IO 线程做，绑定位置变化时用 tag 校验，避免错位。
 */
class PageAdapter(
    private val activity: AppCompatActivity,
    private val loader: () -> PageLoader?,
    private val fitMode: () -> ZoomImageView.FitMode,
    private val onTap: (fx: Float, fy: Float) -> Unit,
    /** 长按页面（保存图片 / 跳页）；默认空实现，保持向后兼容 */
    private val onLongPress: () -> Unit = {},
    /** 左右缘上下滑（调亮度/音量）；默认空实现，保持向后兼容 */
    private val onEdgeDrag: (side: Int, dy: Float) -> Unit = { _, _ -> },
    /** 是否允许边缘拖动（双页模式等场景可关） */
    private val edgeDragEnabled: () -> Boolean = { true },
    /** 纵切段数（0/1 = 不切）；宿主从 Prefs 读 */
    private val sliceCount: () -> Int = { 0 },
    /** 右→左阅读：宽页拆分时先看右半 */
    private val rtlReading: () -> Boolean = { false },
    /**
     * 是否启用宽页自动拆分。
     *
     * 宿主传 `Prefs.wideSplit && !continuous`：**连续滚动模式下不拆**——
     * 那里的交互是滚动而不是点击，而「按段高适配」会把半页横向撑出屏幕
     * （实测：适高 + 连续滚动下宽页看起来像被切掉了），交给滚动反而更自然。
     */
    private val wideSplitEnabled: () -> Boolean = { false },
    /**
     * 宽图自动放大：宽页在整页适配下放大到高度撑满、横向拖动看两半。
     * 宿主传 `Prefs.autoZoomWide && !continuous`——连续滚动下 item 高度本就按图高撑开，
     * 再放大只会把横向溢出变成新的麻烦（同 [wideSplitEnabled] 的说明）。
     */
    private val autoZoomWideEnabled: () -> Boolean = { false },
    /** 缩放/溢出时对齐阅读起点边缘；宿主从 Prefs 读 */
    private val zoomStartAtEdge: () -> Boolean = { true },
    /** 是否连续滚动模式（决定长条页要不要撑开到整页高） */
    private val continuous: () -> Boolean = { false },
    /**
     * 「页间贴合」：连续滚动时**所有页**都按宽度撑高（消除页与页之间的黑幕）。
     * 语义见 [PageSizing.itemHeight] 的 `seamlessAll`；宿主从 Prefs 读。
     */
    private val seamlessAll: () -> Boolean = { false },
    /**
     * 每一项占几列（双页连续模式是 2）。
     *
     * ⚠ 不能从 `itemView.parent` 去问宽度：**首次 bind 时 ViewHolder 还没挂到 RecyclerView 上**，
     * parent 为 null，只能退回整屏宽 → 长条页高度会算成两倍（画面被拉伸）。
     * 由宿主直接告诉"几列"是确定性的。
     */
    private val columns: () -> Int = { 1 },
    /** AI 超分档触发倍率（A4，见 Prefs.gpuMinGain）；宿主从 Prefs 读 */
    private val gpuMinGain: () -> Float = { SuperRes.GPU_MIN_GAIN_DEFAULT },
    /** A1：增强状态回调（这一页有没有超分、为什么）；宿主用它 toast 给用户 */
    private val onEnhanceStatus: (SuperRes.EnhanceStatus) -> Unit = {},
    /** 长条两侧留白的像素值；宿主从 Prefs 读（连续模式才用） */
    private val longStripPadPx: () -> Int = { 0 },
    /**
     * 双页「左右交换」：扫描顺序与阅读方向相反时对调配对内的两页。
     * 只在双页网格（[columns] ≥ 2）里生效；映射规则见 [DualPair]。
     */
    private val dualSwap: () -> Boolean = { false },
    /** 「封面独占一页」：决定配对从哪里起算（0/1 还是 1/2），必须与宿主给网格的 spanSizeLookup 一致 */
    private val coverAloneInDual: () -> Boolean = { true },
    /**
     * 顺带预取的内容页跨度（R8 弱机自适应）：普通机 2（覆盖下一对的开头），
     * 低内存机 1——每多预取一页就多一张几十 MB 的位图压在缓存里，弱机上宁可翻页时现解。
     * 取值由宿主在构造时按 [DecodeSizing.prefetchSpan] 算好传入（同一 lowRam 信号），
     * 不在绑帧时重算。
     */
    private val prefetchSpan: Int = 2,
    /**
     * F2：用户是否**正在快速滚动**（宿主从滚动状态回调里读）。
     * 为 true 时先上低清预览，消掉滚动过程中的整屏黑；停稳/或已缓存全清时直接解全清。
     */
    private val scrolling: () -> Boolean = { false },
    /**
     * 跨章连续滚动的槽位空间。
     *
     * 为 null 时**完全走旧行为**（槽位 = 页号，单章），所以翻页模式与单章书零影响。
     * 宿主只在「连续滚动 + 单列 + 目录有多章」时才传。
     */
    private val window: () -> ChapterWindow? = { null },
    /**
     * 按章取 loader（跨章时每章一个 [PageLoader]）。返回 null 表示该章还没打开。
     */
    private val loaderFor: (Int) -> PageLoader? = { null },
    /** 章标题（分隔条上显示）；只在跨章模式用。 */
    private val chapterTitle: (Int) -> String = { "" },
    /**
     * **已烧录译文的页**解析器 —— 「整本翻译完还是生肉」的真正修复点。
     *
     * 背景：跑批（[com.dsh.comic.tasks.TranslateRunner]）会把渲染好中文的图存进
     * [com.dsh.comic.translate.TranslateStore]，但**显示路径从来不读它**：
     * 全项目只有长按菜单和术语表读过 `TranslateStore.load`，取图只认原图。
     * 于是「整本翻译跑完 155 页成功」但页面上一个字都看不到，翻回来还是日文。
     *
     * 语义：入参是**槽位**（跨章模式含分隔条），返回该页已烧录译文的文件，
     * 返回 null 表示这一页没有译文、照常显示原图。宿主负责换算章 key + 章内页号。
     */
    private val translatedPageFile: (slot: Int) -> java.io.File? = { null },
    /**
     * R52 / C-01：当前章的双页配对「重新起点」（0-based 有序去重，见 [DualPair]）。
     * 双页并排时由宿主按 书 key + 章 key 从 Prefs 读；没配置 / 单页 / 非双页返回空表（默认配对）。
     */
    private val pairingRestarts: () -> List<Int> = { emptyList() },
    /**
     * R76 / C-11：翻页保持缩放开关（宿主传 `Prefs.keepZoomOnPaging && !continuous`）。
     * 开时把会话内最近一次缩放快照（倍率 + 焦点，见 [ZoomKeep]）带给下一张绑定的页；
     * 关时每页回适配视图（老行为）。连续滚动不传开——那里没有"翻页"。
     */
    private val keepZoomOnPaging: () -> Boolean = { false },
    /** R87：双击缩放倍率（宿主传 Prefs.doubleTapZoom）。 */
    private val doubleTapZoom: () -> Float = { 2.5f },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var pageCount: Int = 0
        set(v) { field = v; notifyDataSetChanged() }

    /**
     * R53 / C-05：「原图对比」临时旁路增强（会话态，宿主切换时同步改所有已挂载页面并重绑）。
     * 新绑定的页面在 [bindPage] 里读取它设给 [ZoomImageView.compareOriginal]。
     */
    var compareOriginal: Boolean = false

    /**
     * 每页各自记住「当前看到第几段」（纵切用）。
     * 视图被回收/重绑后如果直接归零，用户刚翻到的第 2、3 段会丢，只能重新点回来。
     */
    private val slicePos = HashMap<Int, Int>()

    /** R117：每页连续读取/解码失败计数（成功显示后清零），驱动失败占位文案升级。 */
    private val failCounter = PageLoadFeedback.FailureCounter()

    /**
     * C-11：会话内最近一次缩放的快照（倍率 + 焦点）。翻页时交给新绑定的页还原；
     * 未放大 / 关开关 / 切段页时为 null。
     */
    private var zoomSnap: ZoomKeep.Snap? = null

    /**
     * B1：本阅读会话在超分结果缓存里的**命名空间**（见 [SuperResCache.newNamespace]）。
     * 每个 adapter 实例取一个，保证换书后旧书的结果不会串到新书上。
     */
    private val superResNamespace = SuperResCache.newNamespace()

    fun sliceIndexOf(position: Int): Int = slicePos[position] ?: 0

    /**
     * R50 / C-04：某个槽位在超分缓存里的键前缀（`"$ns#$chPrefix$shown|"`）。
     * 退后台时宿主拿当前屏与相邻槽位的前缀去 [SuperResCache.retainPrefixes] 只留热缓存；
     * 分隔条 / 越界 / 窗口未就绪返回 null（不参与保留）。
     */
    fun superResPrefixForPosition(position: Int): String? {
        if (position < 0) return null
        if (usingWindow()) {
            val w = window() ?: return null
            val loc = w.locate(position) ?: return null
            if (loc.pageIndex == ChapterWindow.HEADER) return null
            return "$superResNamespace#${w.keyOf(loc.chIndex) ?: loc.chIndex}#${loc.pageIndex}|"
        }
        if (position >= pageCount) return null
        return "$superResNamespace#${shownPage(position)}|"
    }

    fun setSliceIndexOf(position: Int, index: Int) {
        if (index <= 0) slicePos.remove(position) else slicePos[position] = index
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == TYPE_HEADER) {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_chapter_header, parent, false)
            return HeaderVH(v)
        }
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_page, parent, false)
        val h = VH(v)
        // 这三个回调**不依赖页号**（只捕获 adapter 自己的字段），
        // 原来每次 bind 都重新 new 一遍 —— 连续滚动时每屏 1~2 页、每帧都在重绑。
        // 挪到建 VH 时装一次即可。`onSliceChanged` 捕获的是 position，仍留在 bindPage。
        h.iv.onLongPress = { onLongPress() }
        h.iv.onEdgeVerticalDrag = { side, dy -> onEdgeDrag(side, dy) }
        // 传归一化坐标（0..1），避免依赖 displayMetrics 与控件实际尺寸不一致
        h.iv.onTap = { x, y ->
            val w = if (h.iv.width > 0) h.iv.width.toFloat() else 1f
            val ht = if (h.iv.height > 0) h.iv.height.toFloat() else 1f
            onTap(x / w, y / ht)
        }
        // R76 / C-11：手势后的缩放快照写回会话态（关开关 / 连续滚动时不记，避免翻页带过去）
        h.iv.onZoomStateChanged = { snap ->
            zoomSnap = if (keepZoomOnPaging()) snap else null
        }
        return h
    }

    /** 跨章模式是否生效：连续滚动 + 单列 + 窗口里有章。任一不满足就走旧行为。 */
    private fun usingWindow(): Boolean {
        if (!continuous()) return false
        // 双页连续（columns ≥ 2）暂不跨章：配对规则会让上一章末页与下一章首页拼在一起
        if (columns() >= 2) return false
        val w = window() ?: return false
        return !w.isEmpty()
    }

    override fun getItemViewType(position: Int): Int {
        if (!usingWindow()) return TYPE_PAGE
        val loc = window()?.locate(position) ?: return TYPE_PAGE
        return if (loc.pageIndex == ChapterWindow.HEADER) TYPE_HEADER else TYPE_PAGE
    }

    override fun getItemCount() =
        if (usingWindow()) (window()?.totalSlots() ?: pageCount) else pageCount

    /**
     * 这个**槽位**该显示哪一页。
     *
     * 非双页（[columns] < 2）时槽位即页号，恒等映射；双页交换见 [DualPair]。
     * ⚠ 只改画面内容，不挪槽位——进度/书签/跳页/预载的记账口径保持"槽位 = 页号"。
     */
    private fun shownPage(position: Int): Int =
        if (columns() < 2) position
        // R108：双页内容映射要按阅读方向决定行内左右（RTL 默认互换整对，用户「交换左右」再反转一次）
        else DualPair.pageAt(
            position, pageCount, coverAloneInDual(),
            DualPair.effectiveSwap(dualSwap(), rtlReading()),
            pairingRestarts(),
        )

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is HeaderVH) {
            val w = window()
            val loc = w?.locate(position)
            holder.title.text = if (loc != null) chapterTitle(loc.chIndex) else ""
            return
        }
        if (holder !is VH) return
        if (usingWindow()) {
            val w = window()!!
            val loc = w.locate(position) ?: return
            // 理论上 getItemViewType 已把分隔条分走；这里再兜一层，防止位置与类型短暂不一致
            if (loc.pageIndex == ChapterWindow.HEADER) return
            val l = loaderFor(loc.chIndex) ?: return
            // 超分缓存 key 必须带章：两章都有第 3 页，只用页号会撞键（表现为"图串了"）
            bindPage(holder, position, l, loc.pageIndex, "${w.keyOf(loc.chIndex) ?: loc.chIndex}#", w.pagesOf(loc.chIndex))
        } else {
            val l = loader() ?: return
            bindPage(holder, position, l, shownPage(position), "", pageCount)
        }
    }

    /**
     * 绑定一页。
     *
     * @param shown 页号（**章内**页号；窗口模式下由 [ChapterWindow.locate] 给出）
     * @param chPrefix 超分缓存 key 的章前缀（空串 = 单章旧行为，key 保持 `ns#页号`）
     * @param chPages 该页所属章的页数（B2 预热判边界用；单章时 = [pageCount]）
     */
    /**
     * 译文覆盖：翻译完的页直接显示渲染图。
     *
     * 为什么在 Adapter 层替换位图，而不是在页面上叠一层 View：页面用的是 [ZoomImageView]
     * （四种 FitMode + 缩放平移 + 宽页分片），叠 View 复刻不了它的显示逻辑 ——
     * 实测会出现「左半译文、右半原文」的错位。这里只替换「显示哪张图」，
     * 缩放/分片/翻页全部沿用原有逻辑。
     *
     * 仅用于**单页模式**：连续滚动模式下 item 高度由图片尺寸撑开，覆盖会和占位计算打架。
     */
    private var overridePage: Int = -1
    private var overrideBmp: android.graphics.Bitmap? = null

    /** 该页当前是否显示着译文覆盖。 */
    fun hasOverride(page: Int): Boolean = overridePage == page && overrideBmp != null

    /** 设置某页的译文覆盖（[page] 是章内页号）；[bmp] 传 null 表示恢复原文。 */
    fun setOverride(page: Int, bmp: android.graphics.Bitmap?) {
        if (overridePage == page && overrideBmp === bmp) return
        overridePage = if (bmp == null) -1 else page
        overrideBmp = bmp
        // 只重建可见项，避免整表刷新带来的滚动跳动
        notifyDataSetChanged()
    }

    private fun bindPage(
        holder: VH,
        position: Int,
        l: PageLoader,
        shown: Int,
        chPrefix: String,
        chPages: Int,
    ) {
        val iv = holder.iv
        iv.bitmap = null
        iv.fitMode = fitMode()
        iv.doubleTapZoom = doubleTapZoom()
        // 适宽"不裁内容"：溢出时退为完整显示（见 ZoomImageView.fitWidthNoCrop）
        iv.fitWidthNoCrop = Prefs.fitWidthNoCrop(activity)
        iv.edgeDragEnabled = edgeDragEnabled()
        iv.sliceCount = sliceCount()
        // 宽页拆分：宽高比 ≥1.25 的双页扫描图自动横拆（判定在 ZoomImageView 拿到位图后做）
        iv.wideSplit = wideSplitEnabled()
        iv.wideSplitReversed = rtlReading()
        // 宽图自动放大 + 起始位置（宽页拆分启用时以拆分为准，见 ZoomImageView）
        iv.autoZoomWide = autoZoomWideEnabled()
        iv.zoomStartAtEdge = zoomStartAtEdge()
        iv.startAtRight = rtlReading()
        // 墨水屏单色：灰度渲染（黑白电纸书上减少彩转灰的噪点观感、残影也更淡）
        iv.colorFilter = if (Prefs.einkGray(activity)) GRAY_FILTER else null
        // 画质增强（超分）：放大到超过原图分辨率时后台锐化（见 SuperRes / ZoomImageView）
        //
        // 这一次读的值直接透传给 [loadInto]，别让它再读一遍 ——
        // 同一次绑定里同一个设置读两遍没有意义，而且两遍之间理论上可能被改
        // （`iv.superResLevel` 用的是第一遍的值、落盘查找用的是第二遍的，会打架）。
        val srLevel = Prefs.superResLevel(activity)
        iv.superResLevel = srLevel
        iv.sharpenPct = Prefs.sharpenPct(activity)
        iv.compareOriginal = compareOriginal
        iv.gpuMinGain = gpuMinGain()
        // C1：视图会被复用，先复位"离线页"标记；真正的离线页在 loadInto 里再置 true
        iv.enhanceSuppressed = false
        // B1：内容 key 在**全清位图到达时**才设（见 loadInto）—— 低清预览期间必须保持 null，
        // 否则 F2 的预览图会被当成"这一页"提交超分并写进缓存（缓存里存了一张糊图，翻回来更差）。
        // A1：这一页增强/回落时通知宿主（Feedback toast），让"有没有超分"看得见
        iv.onEnhanceStatus = onEnhanceStatus
        // R76 / C-11：翻页保持缩放 —— 关开关清空会话快照；开则把最近一次快照交给本页。
        // 必须在 restoreSlice（内部调 resetToFit）之前设好，否则首帧就按适配画了。
        val keepZoom = keepZoomOnPaging()
        if (!keepZoom) zoomSnap = null
        iv.pendingZoomSnap = if (keepZoom) zoomSnap else null
        // 恢复该页上次停留的段位（视图回收后不能丢）
        iv.restoreSlice(sliceIndexOf(position))
        // ⚠ 只有这个回调与页号有关，必须每次 bind 重设（其余三个已在 onCreateViewHolder 装好）
        iv.onSliceChanged = { idx -> setSliceIndexOf(position, idx) }
        iv.tag = position

        // 先清掉上一轮的失败态（视图回收后复用，不清理会留着重试提示）
        cancelSlowHint(holder)
        holder.loading.visibility = View.GONE
        holder.error.visibility = View.GONE
        holder.error.setOnClickListener(null)

        // 条漫「先占位、不跳动」：连续+适宽时，长条页按「宽度 × 高宽比」把 item 撑到整页高，
        // 图片解出来正好填满 → 图片到达时布局不再跳（这是条漫最高频的体验问题）。
        // 尺寸未知（还没读到）就退回原来的一屏一项，绝不让占位本身成为新问题。
        //
        // ⚠ 必须改 **item 根容器（itemView）** 的高度，不能只改里面 ImageView 的：
        // item 的 layout_height 是 match_parent，RecyclerView 按父容器把每一项都量成一屏，
        // 只把子 View 撑高的话会被裁掉、看起来毫无变化（实测踩到）。
        // ⚠ 可用宽度要按"这一项实际占多宽"算：双页连续模式下每项只有半屏宽，
        // 用整屏宽算出来的长条页高度会**翻倍**（画面被拉伸/只看到一半）。
        //
        // 长条两侧留白：连续滚动时给 item 加左右内边距，
        // ZoomImageView 是 match_parent 子 view，拿到的就是"扣掉留白后的宽"。
        applyItemHeight(holder, position, l, shown)

        // 译文覆盖：放在尺寸计算**之后**，两种模式都安全（连续滚动靠 item 高度撑开）。
        // 只换位图，fit/分片/缩放/手势全部沿用上面刚设好的那套逻辑。
        if (shown == overridePage && overrideBmp != null) {
            iv.bitmap = overrideBmp
            return
        }

        loadInto(holder, position, l, shown, chPrefix, chPages, srLevel = srLevel)
    }

    /**
     * 计算当前绑定页的占位高度并应用到 **item 根容器**（含长条留白的内边距）。
     *
     * bind 时按缓存里的页尺寸定一次；位图上屏后再调一次是「自愈」——
     * 尺寸是解码时才学到的页（预热窗口外），bind 那一刻只能退回整屏占位，
     * 图在整屏黑底里居中，页与页之间露出一大段黑幕（用户报的主症状）；
     * 图一到就把 item 收到图高，黑幕当场消失，无需等任何刷新。
     *
     * 两个调用点必须用同一套口径（可用宽度/适宽判定/贴合开关），
     * 抽成一个函数就是防止两处各写一遍最后写歪（PageSizing 的单测只钉得住纯逻辑那半）。
     *
     * [position] 是槽位（双页落单页补白按槽位判定，见 DualPair.loneRowPadding）；[shown] 是实际显示的页号
     * （两者在双页交换时可能不同，但落单页不参与交换，所以尺寸与补白仍对得上）。
     */
    private fun applyItemHeight(holder: VH, position: Int, l: PageLoader, shown: Int) {
        val iv = holder.iv
        val pad = if (continuous()) longStripPadPx() else 0
        // R110：双页网格里落单页（封面独占 / 奇数尾页）被 GridLayoutManager 给了 span=2 独占整行；
        // 只让内容占半行宽并靠阅读起点对齐（见 DualPair.loneRowPadding），否则它会比成对页宽近一倍、
        // 而在连续 + 页间贴合下占位高度仍按半行宽算，画面被竖向裁掉一半。
        val lone = if (continuous() && columns() >= 2) {
            DualPair.loneRowPadding(
                activity.resources.displayMetrics.widthPixels,
                position, pageCount, coverAloneInDual(),
                pairingRestarts(), rtlReading(),
            )
        } else 0 to 0
        val padL = pad + lone.first
        val padR = pad + lone.second
        if (holder.itemView.paddingLeft != padL || holder.itemView.paddingRight != padR) {
            holder.itemView.setPadding(padL, 0, padR, 0)
        }
        val avail = PageSizing.availWidth(
            activity.resources.displayMetrics.widthPixels,
            columns().coerceAtLeast(1),
            pad * 2,
        )
        val wantH = PageSizing.itemHeight(
            l.pageSizeCached(shown), avail, continuous(),
            fitMode() == ZoomImageView.FitMode.FIT_WIDTH, seamlessAll()
        )
        val newH = if (PageSizing.isSeamless(wantH)) wantH else ViewGroup.LayoutParams.MATCH_PARENT

        val itemLp = holder.itemView.layoutParams
        if (itemLp != null && itemLp.height != newH) {
            itemLp.height = newH
            holder.itemView.layoutParams = itemLp
        }
        val lp = iv.layoutParams
        if (lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            iv.layoutParams = lp
        }
    }

    /**
     * 把某一页解码进 [VH]；失败时给「点按重试」占位。
     *
     * 原来失败只是 `bitmap = null` → 一片纯黑，用户分不清"在加载 / 坏了"。
     * 空白的背后往往是坏索引或损坏文件，重试一次常能过（比如文件刚被系统释放）。
     */
    private fun loadInto(
        holder: VH,
        position: Int,
        l: PageLoader,
        shown: Int,
        chPrefix: String = "",
        chPages: Int = -1,
        forceStatic: Boolean = false,
        /**
         * 本次绑定用的超分档位。宿主 [bindPage] 已经读过一次就传进来，
         * 避免同一次绑定里重复读 prefs；其余调用点（重试、动画页回退）走默认值现读。
         */
        srLevel: Int = Prefs.superResLevel(activity),
        /** R117：点按重试触发时为 true——立即亮加载提示；普通翻页绑定走延迟提示避免闪字。 */
        showLoadingNow: Boolean = false,
    ) {
        val iv = holder.iv
        // 动画 WebP：专用显示路径 —— 位图管线（超分/裁边/预览/切段）只认静态位图，
        // 动画页直接解码 AnimatedImageDrawable 交给 ZoomImageView 播放。
        //
        // v0.13.484（R19-1）：动画判定可能读文件头（zip 解压 64KB；RAR 甚至整页读），
        // 以前在 bind 主线程直接调 isAnimatedPage，首次见到的每一页都会卡一下主线程。
        // 现在：判定已缓存 → 直接走对应路径；全清已在内存缓存 → 必是静态页，直接走快路径；
        // 未知页先到 IO 线程探测一次，写回缓存后带着同一个 token 重入 loadInto。
        val animFlag = l.animatedFlagCached(shown)
        val cachedFull = l.getIfCached(shown)
        if (!forceStatic && animFlag == null && cachedFull == null) {
            holder.decodeJob?.cancel()
            val token = holder.loadToken.next()
            holder.decodeJob = activity.lifecycleScope.launch {
                val isAnim = withContext(Dispatchers.IO) {
                    runCatching { l.isAnimatedPage(shown) }.getOrDefault(false)
                }
                if (iv.tag != position || !holder.loadToken.isCurrent(token)) return@launch
                loadInto(holder, position, l, shown, chPrefix, chPages, forceStatic, srLevel)
            }
            return
        }
        if (!forceStatic && animFlag == true) {
            holder.decodeJob?.cancel()
            val token = holder.loadToken.next()
            val job = activity.lifecycleScope.launch {
                // ⚠ 必须在**主线程**解码：AnimatedImageDrawable 的帧调度需要创建
                // 线程带 Looper，放 IO 线程会抛异常 → 静默回退静态第一帧（实测踩到）。
                // decodeDrawable 只解析容器+首帧，主线程开销可接受。
                val d = runCatching { l.decodeAnimated(shown) }
                    .onFailure { android.util.Log.w("MiaoYue", "动画页解码失败 index=$shown", it) }
                    .getOrNull()
                if (iv.tag != position || !holder.loadToken.isCurrent(token)) return@launch
                if (d == null) {
                    // API < 28 / 解码失败：退回静态路径（第一帧，即旧行为）
                    loadInto(holder, position, l, shown, chPrefix, chPages, forceStatic = true)
                    return@launch
                }
                holder.error.visibility = View.GONE
                iv.bitmap = null
                iv.contentKey = null
                iv.enhanceSuppressed = true
                iv.animated = d
                applyItemHeight(holder, position, l, shown)
            }
            holder.decodeJob = job
            return
        }
        // 重绑快路径：全清已在内存缓存时**同步上屏**。
        // 背景：整章尺寸预热完成后宿主要刷新列表，改设置也会整表重绑 ——
        // 走异步路径的话，bind 先把位图清掉、缓存命中的"解码"要等下一拍才回来，
        // 可见页就闪一帧黑（滚动时看起来一闪一闪）。同步 set bitmap 只是
        // LruCache 查找 + 重拟合，主线程安全。预览/全清的异步路径对缓存未命中照旧。
        // C1 离线预增强用户不走这条：落盘结果可能比缓存里的全清更好，交给下面的完整路径。
        //
        // **有译文的页也不走这条**。快路径直接上原图，
        // 会把已经翻好的页显示成生肉 —— 这正是「整本翻译完还是生肉」在
        // 连读/回看时最容易被撞到的情形。有译文就让下面的异步路径去读译文图。
        val hasTranslation = runCatching { translatedPageFile(position) != null }.getOrDefault(false)
        if (srLevel == SuperRes.LEVEL_OFF && !hasTranslation) {
            val cached = l.getIfCached(shown)
            if (cached != null) {
                holder.decodeJob?.cancel()
                holder.loadToken.next()   // 本轮同步上屏；在途的旧解码结果一律作废
                cancelSlowHint(holder)
                holder.loading.visibility = View.GONE
                failCounter.clear("$chPrefix$shown")
                holder.error.visibility = View.GONE
                iv.contentKey = "$superResNamespace#$chPrefix$shown"
                iv.bitmap = cached
                applyItemHeight(holder, position, l, shown)
                // 预取/邻页预热仍异步：挂在本站位名下，重绑/回收时随之取消（F1 语义不变）
                holder.decodeJob = activity.lifecycleScope.launch {
                    launch(DECODE_DISPATCHER) {
                        val span = prefetchSpan.coerceIn(1, 3)
                        for (d in 1..span) {
                            l.prefetch(shown + d)
                            l.prefetch(shown - d)
                        }
                    }
                    warmNextForEnhance(l, shown, iv, chPrefix, if (chPages > 0) chPages else pageCount)
                }
                return
            }
        }
        // F1：这一轮解码会作废该 VH 上一轮未完成的解码。
        // 快速滑动时同一个 VH 会被反复重绑（甚至同一 position 重绑），旧任务要么还没排上
        // （cancel 直接拦下，不占线程），要么已在解码（cancel 不会中断阻塞的 BitmapFactory，
        // 但回来后凭 token 判定丢弃，不会把旧图塞进新画面）。
        holder.decodeJob?.cancel()
        val token = holder.loadToken.next()
        cancelSlowHint(holder)
        holder.error.visibility = View.GONE
        holder.error.setOnClickListener(null)
        holder.loading.visibility = if (showLoadingNow) View.VISIBLE else View.GONE
        if (showLoadingNow) holder.loading.text = PageLoadFeedback.loadingText(shown)
        scheduleSlowHint(holder, position, shown, token, PageLoadFeedback.SLOW_HINT_DELAY_MS)
        val job = activity.lifecycleScope.launch {
            // **已翻译页优先**。
            //
            // 跑批把渲染好中文的图存进了 TranslateStore，但显示路径原来只认原图，
            // 所以「整本翻译完还是生肉」。这里在取原图之前先问宿主要一次译文图，
            // 有就直接上屏（它已经是烧录了中文的成品图，不需要再叠任何东西）。
            //
            // 放在离线增强之前：译文页是用户最想看到的最终形态，
            // 再叠一层超分/增强没有意义（而且增强结果会盖掉中文）。
            val trFile = runCatching { translatedPageFile(position) }.getOrNull()
            if (trFile != null) {
                val tb = withContext(DECODE_DISPATCHER) {
                    runCatching { l.decodeStored(shown, trFile) }.getOrNull()
                }
                if (iv.tag == position && holder.loadToken.isCurrent(token) && tb != null) {
                    cancelSlowHint(holder)
                    holder.loading.visibility = View.GONE
                    failCounter.clear("$chPrefix$shown")
                    holder.error.visibility = View.GONE
                    iv.contentKey = null        // 译文页不参与在线超分缓存
                    iv.enhanceSuppressed = true // 别再增强一次（会把中文盖掉）
                    iv.bitmap = tb
                    applyItemHeight(holder, position, l, shown)
                    return@launch
                }
                // 译文图坏了（写一半/被清理）→ 落到原图路径，不能卡住这一页
            }
            // C1：这一页若已有**离线预增强**的落盘结果，直接读它 ——
            // 比实时解码+实时超分更清晰（已按阅读增益增强），也省掉一次算力。
            val lvl = srLevel
            val stored = if (lvl != SuperRes.LEVEL_OFF) {
                // 后端 id 必须与离线任务写入时一致（EnhanceBackends.currentId 是唯一来源）
                OfflineEnhanceStore.fileOrNull(
                    activity, l.comicKey, lvl, shown, EnhanceBackends.currentId(activity)
                )
            } else null
            if (stored != null) {
                val ob = withContext(DECODE_DISPATCHER) {
                    runCatching { l.decodeStored(shown, stored) }.getOrNull()
                }
                if (iv.tag != position || !holder.loadToken.isCurrent(token)) return@launch
                if (ob != null) {
                    cancelSlowHint(holder)
                    holder.loading.visibility = View.GONE
                    failCounter.clear("$chPrefix$shown")
                    holder.error.visibility = View.GONE
                    iv.contentKey = null        // 已是增强结果：不参与在线超分缓存
                    iv.enhanceSuppressed = true // 别再实时增强一次
                    iv.bitmap = ob
                    applyItemHeight(holder, position, l, shown)   // 落盘图也可作为尺寸来源（自愈）
                    android.util.Log.i(
                        "SuperRes",
                        "离线预增强页: key=${l.comicKey} level=$lvl index=$shown"
                    )
                    launch(DECODE_DISPATCHER) {
                        val span = prefetchSpan.coerceIn(1, 3)
                        for (d in 1..span) {
                            l.prefetch(shown + d)
                            l.prefetch(shown - d)
                        }
                    }
                    return@launch
                }
                // 落盘图坏了（被截断/损坏）→ 删掉它并退回正常路径，不能让坏文件卡住这一页
                runCatching { stored.delete() }
            }

            // F2 两段式：滚动中且该页全清还没缓存 → 先解一张低清预览顶上去，
            // 用户立刻"看得见页面"，而不是盯着整屏黑等大图。
            if (DecodeSizing.shouldPreview(scrolling(), l.isCachedFull(shown))) {
                val pv = withContext(DECODE_DISPATCHER) {
                    runCatching { l.preview(shown) }.getOrNull()
                }
                if (iv.tag == position && holder.loadToken.isCurrent(token) && pv != null) {
                    iv.contentKey = null      // 预览不参与超分缓存（见 onBindViewHolder 的说明）
                    iv.bitmap = pv
                    // 自愈（黑幕修复）：尺寸可能是解码时才学到的 —— 预览一到就按真实
                    // 高宽比把整屏占位收成图高，滚动途中黑幕当场消失，不等全清。
                    // R117：低清预览已上屏，收起「加载中」提示，不在预览图上压字。
                    cancelSlowHint(holder)
                    holder.loading.visibility = View.GONE
                    applyItemHeight(holder, position, l, shown)
                }
            }
            // 预览本身要花时间；回来时如果用户已经划走（本站位过期），
            // 就没必要再解全清了 —— 这才是"停稳后才解全清"的真实含义。
            if (iv.tag != position || !holder.loadToken.isCurrent(token)) return@launch
            val loadResult = withContext(DECODE_DISPATCHER) {
                runCatching { l.get(shown) }
            }
            val bmp = loadResult.getOrNull()
            // 视图已被回收/复用到别的槽位，或本站位又发起了更新的一轮：这次结果作废
            if (iv.tag != position || !holder.loadToken.isCurrent(token)) return@launch
            cancelSlowHint(holder)
            holder.loading.visibility = View.GONE
            if (bmp == null) {
                val failKey = "$chPrefix$shown"
                val fails = failCounter.record(failKey)
                holder.error.text = PageLoadFeedback.failureText(
                    PageLoadFeedback.classify(loadResult.exceptionOrNull()), fails
                )
                holder.error.visibility = View.VISIBLE
                holder.error.setOnClickListener {
                    loadInto(holder, position, l, shown, chPrefix, chPages, showLoadingNow = true)
                }
                return@launch
            }
            failCounter.clear("$chPrefix$shown")
            holder.error.visibility = View.GONE
            // B1：全清到位，才把这一页的内容 key 挂上（参与超分结果缓存）
            iv.contentKey = "$superResNamespace#$chPrefix$shown"
            iv.bitmap = bmp
            // 自愈（黑幕修复）：bind 时尺寸还没读到、只能整屏占位的页，
            // 全清一到（decode 已把真实尺寸登记进缓存）立即按图高收敛，页间黑幕消失。
            applyItemHeight(holder, position, l, shown)
            // 顺带预取**内容**的相邻页（不是槽位的）：交换后槽位±1 可能是同屏另一页，
            // 看着"下一屏"其实还没解码。跨度覆盖到下一对的开头（默认 2），
            // 低内存设备由宿主收窄到 1（R8）。
            // ⚠ 作为本次任务的**子协程**：本 VH 被重绑/回收时预取随之取消，
            // 否则快速滑动会留下大量"已翻过去"的页还在排队解码。
            launch(DECODE_DISPATCHER) {
                val span = prefetchSpan.coerceIn(1, 3)
                for (d in 1..span) {
                    l.prefetch(shown + d)
                    l.prefetch(shown - d)
                }
            }
            // B2：邻页预热 —— 把「下一页」的超分结果先算好放进 B1 缓存，
            // 用户翻过去时直接命中，不会在翻页瞬间撞上一次冷的 GPU/CPU 增强（尖峰）。
            launch { warmNextForEnhance(l, shown, iv, chPrefix, if (chPages > 0) chPages else pageCount) }
        }
        holder.decodeJob = job
    }

    /**
     * B2：为「下一页」预热超分结果。
     *
     * 只在**没在滚动**、档位非关、且该页值得超分时做；倍率用**本页的** [ZoomImageView.currentScale]
     * 估算（同章相邻页尺寸接近，同桶即命中；不同桶只是没命中，不会算错）。
     * 结果写进 [SuperResCache]，翻页时由 [ZoomImageView.tryAdoptFromCache] 直接复用。
     *
     * ⚠ 作为本 VH 本轮任务的子协程：用户快速划走时随之取消，不会给"已翻过去"的页白算。
     */
    private suspend fun warmNextForEnhance(
        l: PageLoader,
        shown: Int,
        iv: ZoomImageView,
        chPrefix: String = "",
        chPages: Int = 0,
    ) {
        if (scrolling()) return
        val idx = shown + 1
        val pages = if (chPages > 0) chPages else pageCount
        if (idx < 0 || idx >= pages) return
        val level = Prefs.superResLevel(activity)
        if (level == SuperRes.LEVEL_OFF) return
        // R53 / C-05：强度也进缓存键与增强入参（与当前页口径一致）
        val pct = Prefs.sharpenPct(activity)
        val gain = iv.currentScale
        if (!SuperRes.shouldApplyForScale(gain, level, gpuMinGain())) return
        val ns = "$superResNamespace#$chPrefix$idx"
        // C1：这一页若已有离线预增强结果，阅读时会直接读它 —— 再预热在线结果是白算
        if (OfflineEnhanceStore.has(
                activity, l.comicKey, level, idx, EnhanceBackends.currentId(activity)
            )
        ) return
        if (SuperResCache.get(ns, level, gain, pct) != null) return   // 已经热过
        val nb = withContext(DECODE_DISPATCHER) {
            runCatching { l.get(idx) }.getOrNull()
        } ?: return
        // 交给超分自己的单线程执行器：与"当前页的增强"串行，当前页永远排在前面
        SuperResRenderer.submit {
            val r = runCatching {
                SuperResRenderer.enhance(
                    activity.applicationContext, nb, level, gain, visible = null, sharpenPct = pct
                )
            }.getOrNull() ?: return@submit
            // 只有"真的做了增强"的结果才入缓存（原样返回的不算）
            if (r.bitmap !== nb && r.appliedLevel != SuperRes.LEVEL_OFF && !r.bitmap.isRecycled) {
                SuperResCache.put(ns, level, gain, r, pct)
            }
        }
    }


    /** R117：取消挂在 View 上的延迟加载提示（重绑/回收/结果到达时调用，不泄漏 Handler 回调）。 */
    private fun cancelSlowHint(holder: VH) {
        holder.slowHintRunnable?.let { holder.loading.removeCallbacks(it) }
        holder.slowHintRunnable = null
    }

    /** R117：延迟展示「加载中」；只有到点时本槽位仍是最新请求才亮出来（切走/重绑不误亮）。 */
    private fun scheduleSlowHint(holder: VH, position: Int, shown: Int, token: Long, delayMs: Long) {
        cancelSlowHint(holder)
        val r = Runnable {
            if (holder.iv.tag == position && holder.loadToken.isCurrent(token)) {
                holder.loading.text = PageLoadFeedback.loadingText(shown)
                holder.loading.visibility = View.VISIBLE
            }
        }
        holder.slowHintRunnable = r
        holder.loading.postDelayed(r, delayMs)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder !is VH) return   // 分隔条没有解码任务
        // F1：回收即作废未完成的解码（含作为子协程的预取），别让"已经翻过去"的页继续占线程。
        holder.decodeJob?.cancel()
        holder.decodeJob = null
        holder.loadToken.next()   // 递代：即使有在途结果回来，也判为过期
        holder.iv.contentKey = null   // B1：这一槽位不再代表任何页
        holder.iv.bitmap = null
        holder.iv.animated = null     // 动画页：停掉播放（ZoomImageView 的 setter 会 stop）
        cancelSlowHint(holder)
        holder.loading.visibility = View.GONE
        holder.error.visibility = View.GONE
        holder.error.setOnClickListener(null)
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val iv: ZoomImageView = v.findViewById(R.id.page)
        val error: android.widget.TextView = v.findViewById(R.id.page_error)
        val loading: android.widget.TextView = v.findViewById(R.id.page_loading)
        var slowHintRunnable: Runnable? = null
        /** 本轮解码任务（F1）；重绑/回收时取消，避免过期解码继续排队。 */
        var decodeJob: Job? = null
        /** 本站位的「最新请求」代际闸门（F1），用于丢弃过期的解码结果。 */
        val loadToken = LoadToken()
    }

    /**
     * 章节分隔条（跨章连续滚动）。
     *
     * 单独一个 ViewHolder 而不是复用 [VH]：`item_page` 里没有 `page` 控件，
     * 复用会 `findViewById` 返回 null 直接崩。
     */
    class HeaderVH(v: View) : RecyclerView.ViewHolder(v) {
        val title: android.widget.TextView = v.findViewById(R.id.chapter_title)
    }

    private companion object {
        /** 普通页 */
        const val TYPE_PAGE = 0

        /** 章节分隔条 */
        const val TYPE_HEADER = 1
        /** 饱和度 0 = 灰度。只建一次，避免每页绑定都 new 一个 filter。 */
        val GRAY_FILTER = android.graphics.ColorMatrixColorFilter(
            android.graphics.ColorMatrix().apply { setSaturation(0f) }
        )

        /**
         * 解码专用调度器（F1）：**并发上限 2**。
         *
         * 原先每次都 `launch(Dispatchers.IO)`，而 IO 池有 64 个线程 ——
         * 快速 fling 时几十页的解码会同时涌进内存（每页几十 MB），
         * 既抢 CPU 又逼近堆上限，体感就是"越滑越卡"。
         * 限定 2 个并发：解码仍是真并行（不会退化成串行），
         * 但排队深度可控，配合"取消过期解码"只做用户当下真正要看的页。
         */
        val DECODE_DISPATCHER: kotlinx.coroutines.CoroutineDispatcher =
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            Dispatchers.IO.limitedParallelism(2)
    }
}

/**
 * 「最新请求」代际闸门（纯逻辑，可单测）。
 *
 * 用途：回收/重绑后丢弃过期的解码结果（见 [PageAdapter.loadInto]）。
 * 每次发起新解码就 [next] 取一个新代号；结果回来时用 [isCurrent] 判断自己是否仍是最新，
 * 不是就丢弃。比只比 `iv.tag`（页号）更可靠——**同一个页号重绑时 tag 不变**，
 * 只有单调递增的代际号能区分"新一轮"。
 */
class LoadToken {
    private var latest = 0L

    /** 取下一个代号（严格递增）。 */
    fun next(): Long = ++latest

    /** 该代号是否仍是当前最新的。 */
    fun isCurrent(token: Long): Boolean = token == latest
}
