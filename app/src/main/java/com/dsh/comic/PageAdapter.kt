package com.dsh.comic

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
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
     * 宿主传 `Prefs.wideSplit() && !continuous`：**连续滚动模式下不拆**——
     * 那里的交互是滚动而不是点击，而「按段高适配」会把半页横向撑出屏幕
     * （实测：适高 + 连续滚动下宽页看起来像被切掉了），交给滚动反而更自然。
     */
    private val wideSplitEnabled: () -> Boolean = { false },
    /** 是否连续滚动模式（决定长条页要不要撑开到整页高） */
    private val continuous: () -> Boolean = { false },
    /**
     * 每一项占几列（双页连续模式是 2）。
     *
     * ⚠ 不能从 `itemView.parent` 去问宽度：**首次 bind 时 ViewHolder 还没挂到 RecyclerView 上**，
     * parent 为 null，只能退回整屏宽 → 长条页高度会算成两倍（画面被拉伸）。
     * 由宿主直接告诉"几列"是确定性的。
     */
    private val columns: () -> Int = { 1 }
) : RecyclerView.Adapter<PageAdapter.VH>() {

    var pageCount: Int = 0
        set(v) { field = v; notifyDataSetChanged() }

    /**
     * 每页各自记住「当前看到第几段」（纵切用）。
     * 视图被回收/重绑后如果直接归零，用户刚翻到的第 2、3 段会丢，只能重新点回来。
     */
    private val slicePos = HashMap<Int, Int>()

    fun sliceIndexOf(position: Int): Int = slicePos[position] ?: 0

    fun setSliceIndexOf(position: Int, index: Int) {
        if (index <= 0) slicePos.remove(position) else slicePos[position] = index
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_page, parent, false)
        return VH(v)
    }

    override fun getItemCount() = pageCount

    override fun onBindViewHolder(holder: VH, position: Int) {
        val iv = holder.iv
        val l = loader() ?: return
        iv.bitmap = null
        iv.fitMode = fitMode()
        iv.edgeDragEnabled = edgeDragEnabled()
        iv.sliceCount = sliceCount()
        // 宽页拆分：宽高比 ≥1.25 的双页扫描图自动横拆（判定在 ZoomImageView 拿到位图后做）
        iv.wideSplit = wideSplitEnabled()
        iv.wideSplitReversed = rtlReading()
        // 墨水屏单色：灰度渲染（黑白电纸书上减少彩转灰的噪点观感、残影也更淡）
        iv.colorFilter = if (Prefs.einkGray(activity)) GRAY_FILTER else null
        // 画质增强（超分）：放大到超过原图分辨率时后台锐化（见 SuperRes / ZoomImageView）
        iv.superResLevel = Prefs.superResLevel(activity)
        // 恢复该页上次停留的段位（视图回收后不能丢）
        iv.restoreSlice(sliceIndexOf(position))
        iv.onSliceChanged = { idx -> setSliceIndexOf(position, idx) }
        iv.onLongPress = { onLongPress() }
        iv.onEdgeVerticalDrag = { side, dy -> onEdgeDrag(side, dy) }
        // 传归一化坐标（0..1），避免依赖 displayMetrics 与控件实际尺寸不一致
        iv.onTap = { x, y ->
            val w = if (iv.width > 0) iv.width.toFloat() else 1f
            val h = if (iv.height > 0) iv.height.toFloat() else 1f
            onTap(x / w, y / h)
        }
        iv.tag = position

        // 条漫「先占位、不跳动」：连续+适宽时，长条页按「宽度 × 高宽比」把 item 撑到整页高，
        // 图片解出来正好填满 → 图片到达时布局不再跳（这是条漫最高频的体验问题）。
        // 尺寸未知（还没读到）就退回原来的一屏一项，绝不让占位本身成为新问题。
        //
        // ⚠ 必须改 **item 根容器（itemView）** 的高度，不能只改里面 ImageView 的：
        //   item 的 layout_height 是 match_parent，RecyclerView 按父容器把每一项都量成一屏，
        //   只把子 View 撑高的话会被裁掉、看起来毫无变化（实测踩到）。
        // ⚠ 可用宽度要按"这一项实际占多宽"算：双页连续模式下每项只有半屏宽，
        //   用整屏宽算出来的长条页高度会**翻倍**（画面被拉伸/只看到一半）。
        val avail = (activity.resources.displayMetrics.widthPixels / columns().coerceAtLeast(1))
            .coerceAtLeast(1)
        val wantH = PageSizing.itemHeight(
            l.pageSizeCached(position), avail, continuous(), fitMode() == ZoomImageView.FitMode.FIT_WIDTH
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

        activity.lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching { l.get(position) }.getOrNull()
            }
            if (iv.tag == position && bmp != null) {
                iv.bitmap = bmp
                // 顺带预取相邻页，翻页更顺
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    l.prefetch(position + 1)
                    l.prefetch(position - 1)
                }
            }
        }
    }


    override fun onViewRecycled(holder: VH) {
        super.onViewRecycled(holder)
        holder.iv.bitmap = null
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val iv: ZoomImageView = v.findViewById(R.id.page)
    }

    private companion object {
        /** 饱和度 0 = 灰度。只建一次，避免每页绑定都 new 一个 filter。 */
        val GRAY_FILTER = android.graphics.ColorMatrixColorFilter(
            android.graphics.ColorMatrix().apply { setSaturation(0f) }
        )
    }
}
