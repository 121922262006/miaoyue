package com.dsh.comic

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
        holder.title.text = titleOf(comic)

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
            if (last > 0) {
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = if (total > 0) "${last + 1}/$total" else "${last + 1}"
                holder.badge.setBackgroundColor(0xB3000000.toInt())
            } else {
                holder.badge.visibility = View.GONE
            }
        }

        holder.cover.tag = comic.key
        holder.cover.setImageBitmap(null)

        val cached = CoverLoader.cached(comic.key)
        if (cached != null) {
            holder.cover.setImageBitmap(cached)
        } else {
            activity.lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching { CoverLoader.load(activity, comic, 320) }.getOrNull()
                }
                if (holder.cover.tag == comic.key && bmp != null) {
                    holder.cover.setImageBitmap(bmp)
                }
            }
        }

        holder.itemView.setOnClickListener { onClick(comic) }
        holder.itemView.setOnLongClickListener { onLongClick(comic); true }
        holder.offline.visibility = if (comic.cached) View.VISIBLE else View.GONE
        Feedback.pressEffect(holder.itemView)
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val title: TextView = v.findViewById(R.id.title)
        val badge: TextView = v.findViewById(R.id.badge)
        val offline: TextView = v.findViewById(R.id.offline_badge)
    }
}
