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
        val d = ctx.resources.displayMetrics
        val reqW = (120 * d.density).roundToInt().coerceAtLeast(1)
        val reqH = (160 * d.density).roundToInt().coerceAtLeast(1)
        val bmp = NovelCoverLoader.load(ctx, n, reqW, reqH)
        if (bmp != null) holder.cover.setImageBitmap(bmp)

        val p = progressOf(n.id).coerceIn(0, 100)
        if (p <= 0) {
            holder.badge.visibility = View.GONE
        } else {
            holder.badge.visibility = View.VISIBLE
            holder.badge.text = if (p >= 100) ctx.getString(R.string.novel_read_done)
                else ctx.getString(R.string.novel_progress_percent, p)
            holder.badge.background = GradientDrawable().apply {
                cornerRadius = 999f * d.density
                setColor(0xB3000000.toInt())
            }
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
