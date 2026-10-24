package com.dsh.comic

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LibraryAdapter(
    private val activity: AppCompatActivity,
    private val onClick: (Comic) -> Unit,
    private val onLongClick: (Comic) -> Unit,
    /** 是否处于多选模式 */
    private val selecting: () -> Boolean = { false },
    /** 当前已选中的 key 集合 */
    private val selectedKeys: () -> Set<String> = { emptySet() },
    /** 显示标题解析：刮削到的正式书名优先于文件名 */
    private val titleOf: (Comic) -> String = { it.title },
    /** 是否私密；解锁后显示「私密」标记，防止用户忘了当前正处于解锁态 */
    private val privateOf: (Comic) -> Boolean = { false },
    /** 当前书架搜索词：用于给书名里的命中片段加高亮（空串=不高亮） */
    private val queryOf: () -> String = { "" },
    /** 瀑布流：封面按图片原始比例撑高（StaggeredGrid）；关时固定 190dp */
    private val waterfall: () -> Boolean = { false },
    /** 收藏位：删了离线副本但保留的书（无本地内容） */
    private val ghostOf: (Comic) -> Boolean = { false },
    /** 新书：7 天内加入且未读过 */
    private val isNewOf: (Comic) -> Boolean = { false },
) : RecyclerView.Adapter<LibraryAdapter.VH>() {

    private val items = ArrayList<Comic>()

    fun submit(list: List<Comic>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_comic, parent, false)
        return VH(v)
    }

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val comic = items[position]
        holder.title.text = highlightedTitle(titleOf(comic))

        val last = Prefs.lastPage(activity, comic.key)
        val total = comic.pageCount
        val multi = selecting()
        val picked = multi && comic.key in selectedKeys()

        if (multi) {
            // 多选模式下角标让位给勾选态，避免两组信息打架
            holder.badge.visibility = View.VISIBLE
            holder.badge.text = if (picked) "✓ 已选" else "未选"
            holder.badge.setBackgroundColor(
                if (picked) 0xE6FF7A59.toInt() else 0x99000000.toInt()
            )
            holder.itemView.alpha = if (picked) 1f else 0.62f
        } else {
            holder.itemView.alpha = 1f
            if (ReadProgress.isFinished(last, total)) {
                // 读完的书给一个与「进行中」不同的角标与颜色，一眼能从一堆 12/40 里分出来
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = if (privateOf(comic)) "私密 · 已读" else "已读"
                holder.badge.setBackgroundColor(FINISHED_BG)
            } else if (last > 0) {
                holder.badge.visibility = View.VISIBLE
                val progress = if (total > 0) "${last + 1}/$total" else "${last + 1}"
                holder.badge.text = if (privateOf(comic)) "私密 · $progress" else progress
                holder.badge.setBackgroundColor(0xB3000000.toInt())
            } else if (privateOf(comic) && ghostOf(comic)) {
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = "私密 · 收藏"
                holder.badge.setBackgroundColor(0xB3000000.toInt())
            } else if (privateOf(comic)) {
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = "私密"
                holder.badge.setBackgroundColor(0xB3000000.toInt())
            } else if (ghostOf(comic)) {
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = "收藏"
                holder.badge.setBackgroundColor(0xB37C4AFF.toInt())
            } else if (isNewOf(comic)) {
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = "新"
                holder.badge.setBackgroundColor(0xCC2E7D32.toInt())
            } else {
                holder.badge.visibility = View.GONE
            }
        }

        holder.cover.tag = comic.key
        holder.cover.setImageBitmap(null)
        // 先按占位比例撑住高度，避免图片加载完才跳动
        applyCoverHeight(holder, null)

        // ★ 2026-10-11：尺寸档必须与下面 load() 的 320 一致，否则这里永远读不到
        //   内存缓存（内存键 = "key@sizePx"），每次都白跑一趟磁盘/回源。
        val cached = CoverLoader.cached(comic.key, CoverLoader.GRID_COVER_SIZE)
        if (cached != null) {
            holder.cover.setImageBitmap(cached)
            applyCoverHeight(holder, cached)
        } else {
            activity.lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching { CoverLoader.load(activity, comic, CoverLoader.GRID_COVER_SIZE) }.getOrNull()
                }
                if (holder.cover.tag == comic.key && bmp != null) {
                    holder.cover.setImageBitmap(bmp)
                    applyCoverHeight(holder, bmp)
                }
            }
        }

        holder.itemView.setOnClickListener { onClick(comic) }
        holder.itemView.setOnLongClickListener { onLongClick(comic); true }
        holder.offline.visibility = if (comic.cached) View.VISIBLE else View.GONE
        Feedback.pressEffect(holder.itemView)
    }

    /**
     * 书名 + 搜索命中高亮（2026-10-17 用户体验轮）。
     *
     * 搜「火影」时把命中的字加上半透明底色，长书名/被刮削改名的书一眼能看到命中在哪。
     * 命中区间由纯逻辑 [SearchHighlight.ranges] 算（有单测），这里只负责往上贴 Span。
     */
    private fun highlightedTitle(title: String): CharSequence {
        val q = queryOf()
        if (q.isBlank()) return title
        val ranges = SearchHighlight.ranges(title, q)
        if (ranges.isEmpty()) return title
        return android.text.SpannableString(title).apply {
            for (r in ranges) {
                setSpan(
                    android.text.style.BackgroundColorSpan(HIGHLIGHT_BG),
                    r.start, r.end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
    }

    /**
     * 瀑布流：按封面原始宽高比撑开高度；非瀑布流固定 190dp。
     *
     * 复用安全：每次 bind 都重设高度（而不是只在瀑布流分支里设），
     * 所以从瀑布流切回普通网格时，复用的旧 View 不会残留上一次的怪高度。
     * 比例夹在 [MIN_RATIO, MAX_RATIO]：长条漫封面可能 1:10，不夹会把一行撑成整屏。
     */
    private fun applyCoverHeight(holder: VH, bmp: Bitmap?) {
        val lp = holder.cover.layoutParams ?: return
        val h = if (!waterfall()) {
            dp(190)
        } else {
            val rv = holder.itemView.parent as? View
            val parentW = rv?.width?.takeIf { it > 0 }
                ?: activity.resources.displayMetrics.widthPixels
            // 两列 + 每列左右各 6dp 边距
            val colW = (parentW / 2 - dp(12)).coerceAtLeast(dp(80))
            val ratio = if (bmp != null && bmp.width > 0) {
                bmp.height.toFloat() / bmp.width
            } else PLACEHOLDER_RATIO
            (colW * ratio.coerceIn(MIN_RATIO, MAX_RATIO)).toInt()
        }
        if (lp.height != h) {
            lp.height = h
            holder.cover.layoutParams = lp
        }
    }

    private fun dp(v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val title: TextView = v.findViewById(R.id.title)
        val badge: TextView = v.findViewById(R.id.badge)
        val offline: TextView = v.findViewById(R.id.offline_badge)
    }

    private companion object {
        /** 命中高亮底色：半透明琥珀色，深浅主题下都能看见。 */
        const val HIGHLIGHT_BG = 0x66FFB300

        /** 「已读」角标底色：半透明绿，与进行中的黑角标区分开。 */
        const val FINISHED_BG = 0xB3247A4B.toInt()

        /** 瀑布流占位比例（图未加载时），接近常见漫画封面 1.45。 */
        const val PLACEHOLDER_RATIO = 1.45f
        const val MIN_RATIO = 0.8f
        const val MAX_RATIO = 2.4f
    }
}
