package com.dsh.comic

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.dsh.comic.novel.Novel
import com.dsh.comic.novel.NovelCoverLoader
import com.dsh.comic.novel.NovelText
import com.google.android.material.card.MaterialCardView
import kotlin.math.roundToInt

/**
 * 独立小说书架适配器（不复用漫画 [LibraryAdapter]，数据是 [Novel]）。
 *
 * 卡片：封面 3:4（高度由宿主按列宽算好传入，保证等比）+ 书名两行 + 「N 章 · X 万字」+
 * 右下角进度胶囊（0% 不显示、100% 显示「已读」）；长按进入多选，选中描边 + 左上勾。
 */
class NovelShelfAdapter(
    private val onClick: (Novel) -> Unit,
    private val onLongClick: (Novel) -> Unit,
) : RecyclerView.Adapter<NovelShelfAdapter.VH>() {

    var items: List<Novel> = emptyList()
        private set

    /** 每本书的阅读进度百分比（0..100），由 Activity 从 `novel_progress_*` 读取后传入。 */
    var progressOf: (String) -> Int = { 0 }

    var selectionMode: Boolean = false
        private set

    val selected: MutableSet<String> = HashSet()

    /** 封面像素高度（0 = 用布局默认值）；由宿主按 3:4 比例计算。 */
    var coverHeightPx: Int = 0
        set(v) {
            if (field != v) {
                field = v
                notifyDataSetChanged()
            }
        }

    fun submit(list: List<Novel>) {
        items = list
        val alive = list.map { it.id }.toSet()
        selected.retainAll(alive)
        notifyDataSetChanged()
    }

    fun setSelectionMode(on: Boolean) {
        if (selectionMode == on && !on && selected.isEmpty()) return
        selectionMode = on
        if (!on) selected.clear()
        notifyDataSetChanged()
    }

    fun toggle(id: String): Boolean {
        val now = if (selected.contains(id)) {
            selected.remove(id)
            false
        } else {
            selected.add(id)
            true
        }
        notifyDataSetChanged()
        return now
    }

    fun toggleAll() {
        val allIds = items.map { it.id }
        if (selected.size == allIds.size) selected.clear() else {
            selected.clear()
            selected.addAll(allIds)
        }
        notifyDataSetChanged()
    }

    fun selectedNovels(): List<Novel> = items.filter { it.id in selected }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val card: MaterialCardView = view.findViewById(R.id.novel_card)
        val cover: ImageView = view.findViewById(R.id.cover)
        val badge: TextView = view.findViewById(R.id.badge)
        val title: TextView = view.findViewById(R.id.title)
        val sub: TextView = view.findViewById(R.id.sub)
        val check: ImageView = view.findViewById(R.id.check_badge)
        var coverBindToken: Int = 0
    }

    private companion object {
        /** R12：书架封面解码单线程队列（低优先级），避免在 onBindViewHolder 主线程做 disk IO + PNG 解码。 */
        val coverExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "novel-cover").apply { isDaemon = true }
            }
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_novel, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val n = items[position]
        val ctx = holder.itemView.context
        holder.title.text = n.title.ifBlank { ctx.getString(R.string.novel_unnamed) }
        val authorPart = n.author.takeIf { it.isNotBlank() }?.let {
            ctx.getString(R.string.novel_card_author_suffix, it)
        }.orEmpty()
        holder.sub.text = ctx.getString(
            R.string.novel_card_sub,
            n.chapterCount,
            NovelText.formatWords(n.totalChars),
            authorPart,
        )

        if (coverHeightPx > 0) {
            val lp = holder.cover.layoutParams
            if (lp.height != coverHeightPx) {
                lp.height = coverHeightPx
                holder.cover.layoutParams = lp
            }
        }
        holder.cover.setImageDrawable(null)
        // R12：封面解码（两次 decodeFile + PNG 解码）移出主线程；同步命中内存缓存的仍直接贴图。
        holder.coverBindToken++
        val token = holder.coverBindToken
        val d = ctx.resources.displayMetrics
        if (n.hasCover) {
            val reqW = (120 * d.density).roundToInt().coerceAtLeast(1)
            val reqH = (160 * d.density).roundToInt().coerceAtLeast(1)
            val hit = NovelCoverLoader.cached(n.id, reqW, reqH)
            if (hit != null) {
                holder.cover.setImageBitmap(hit)
            } else {
                val appCtx = ctx.applicationContext
                coverExecutor.execute {
                    val bmp = NovelCoverLoader.load(appCtx, n, reqW, reqH)
                    if (bmp != null) mainHandler.post {
                        // 列表复用/快速滚动：回主线程时 holder 已绑定给别的书就丢弃旧结果
                        if (holder.coverBindToken == token) holder.cover.setImageBitmap(bmp)
                    }
                }
            }
        }

        val p = progressOf(n.id).coerceIn(0, 100)
        if (p <= 0) {
            holder.badge.visibility = View.GONE
        } else {
            holder.badge.visibility = View.VISIBLE
            holder.badge.text = if (p >= 100) ctx.getString(R.string.novel_read_done)
                else ctx.getString(R.string.novel_progress_percent, p)
            // R12：圆角底色由 item_novel.xml 的 @drawable/bg_badge_pill 提供，bind 里不再 new/重设 drawable
        }

        val sel = selectionMode && n.id in selected
        holder.check.visibility = if (sel) View.VISIBLE else View.GONE
        holder.card.strokeWidth = if (sel) (2 * d.density).roundToInt() else 0
        holder.card.strokeColor = androidx.core.content.ContextCompat.getColor(ctx, R.color.accent)
        holder.card.alpha = if (selectionMode && !sel) 0.86f else 1f

        holder.itemView.setOnClickListener { onClick(n) }
        holder.itemView.setOnLongClickListener {
            onLongClick(n)
            true
        }
    }
}
