package com.dsh.comic

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
        val h = VH(v)
        // 点击/长按/按压反馈**只装一次**。
        // 原来这三句写在 `onBindViewHolder` 里 —— 每次 bind 都 new 两个 lambda
        // （每个都捕获 `comic`）、两次 `setOnClickListener`（内部会改 clickable 标志位、
        // 进而触发一次 `setFlags`），以及 `pressEffect` 里再 new 一个 OnTouchListener。
        // 滚动时一屏 6 格、每帧若干次重绑，全是同一种垃圾。
        // 改成在 ViewHolder 上按 `bindingAdapterPosition` 取当前书 ——
        // 列表数据变了 `notifyDataSetChanged` 必然重绑，位置与内容始终一致；
        // 动画期间位置为 NO_POSITION 时直接忽略这一次点击（旧写法会点到已经换掉的书面）。
        v.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) items.getOrNull(p)?.let(onClick)
        }
        v.setOnLongClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) items.getOrNull(p)?.let(onLongClick)
            true
        }
        Feedback.pressEffect(v)
        return h
    }

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val comic = items[position]
        holder.title.text = highlightedTitle(LibraryA11y.displayTitle(titleOf(comic)))

        val last = Prefs.lastPage(activity, comic.key)
        val total = comic.pageCount
        val multi = selecting()
        val picked = multi && comic.key in selectedKeys()
        val ghost = ghostOf(comic)

        // ① 封面本体：收藏位没有内容 → 虚线空框 + 封面褪色（框本身就是提示，不挂文字）
        holder.ghostBox.visibility = if (!multi && ghost) View.VISIBLE else View.GONE
        holder.cover.alpha = if (!multi && ghost) 0.55f else 1f

        if (multi) {
            // 多选：角标全部让位，只留勾选态，避免两组信息打架
            holder.lockBadge.visibility = View.GONE
            holder.newDot.visibility = View.GONE
            holder.badge.visibility = View.VISIBLE
            holder.badge.text = activity.getString(
                if (picked) R.string.shelf_badge_selected else R.string.shelf_badge_unselected,
            )
            setBadgeColor(
                holder.badge,
                badgeColor(if (picked) R.color.badge_selected else R.color.badge_unselected),
            )
            holder.itemView.alpha = if (picked) 1f else 0.62f
        } else {
            holder.itemView.alpha = 1f
            // ② 左上：私密。独立判断 —— 以前它被拼进右下角文字里（「私密 · 已读」），
            // 于是私密的书永远显示不了读进度。
            holder.lockBadge.visibility = if (privateOf(comic)) View.VISIBLE else View.GONE
            // ③ 右上：新书
            holder.newDot.visibility = if (isNewOf(comic)) View.VISIBLE else View.GONE
            // ④ 右下：读到哪。未读留空，不用角标说「还没读」
            when {
                ReadProgress.isFinished(last, total) -> {
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.text = activity.getString(R.string.shelf_badge_finished)
                    setBadgeColor(holder.badge, badgeColor(R.color.badge_finished))
                }
                last > 0 -> {
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.text = if (total > 0) activity.getString(R.string.shelf_badge_reading, last + 1, total)
                    else activity.getString(R.string.shelf_badge_reading_single, last + 1)
                    setBadgeColor(holder.badge, badgeColor(R.color.badge_reading))
                }
                else -> holder.badge.visibility = View.GONE
            }
        }

        // ⑤ 封面下的细进度条（UI P1 / v0.13.462）：读过的书才显示，多选态让位给勾选。
        // 进度口径与「继续阅读」横幅、角标页码同源（ShelfCardProgress）。
        // v0.13.464：只读到第 1 页（last=0）但打开过的书也算读过 —— 否则横幅显示 34%、
        // 卡片却没有进度条（MuMu 走查发现）。
        val opened = Prefs.openedAt(activity, comic.key) > 0
        val showBar = !multi && ShelfCardProgress.visible(last, total, opened)
        holder.progress.visibility = if (showBar) View.VISIBLE else View.GONE
        if (showBar) holder.progress.progress = ShelfCardProgress.percent(last, total)

        // 无障碍：封面描述带上私密 / 新书 / 收藏位 / 进度角标状态；纯装饰的圆点与虚影
        // 子树不进读屏播报，避免和封面描述重复。后缀口径与上面的可见分支一致
        // （多选态这些角标被让位隐藏，描述里也不带）。
        holder.cover.contentDescription = LibraryA11y.coverDescription(
            title = titleOf(comic),
            isPrivate = !multi && privateOf(comic),
            isNew = !multi && isNewOf(comic),
            // 多选态角标是「✓ 已选 / 未选」的勾选态，不属于书的属性描述，不并入封面描述
            badgeText = if (multi) "" else holder.badge.text?.toString().orEmpty(),
            isGhost = !multi && ghost,
        )
        holder.lockBadge.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        holder.newDot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        holder.ghostBox.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

        holder.cover.tag = comic.key

        // **先查缓存，再决定要不要清空**。
        // 原来是"无条件 `setImageBitmap(null)` + 占位高度"，命中缓存后再设一次真图 ——
        // 于是每个命中缓存的格子白跑一次 `setImageDrawable(null)`
        // （清 drawable + invalidate，尺寸变化时还要 requestLayout）
        // 和一次 `applyCoverHeight`（里面读 `Prefs.spanCount` 并写 layoutParams）。
        // 命中缓存时"占位"这一步本来就没有意义 —— 瀑布流下占位比例是常量 1.45、
        // 真图是实际比例，先占位再收反而多一次 requestLayout。
        //
        // 尺寸档必须与下面 load 的 GRID_COVER_SIZE 一致，否则这里永远
        // 读不到内存缓存（内存键 = "key@sizePx"），每次都白跑一趟磁盘/回源。
        val cached = CoverLoader.cached(comic.key, CoverLoader.GRID_COVER_SIZE)
        if (cached != null) {
            holder.cover.setImageBitmap(cached)
            applyCoverHeight(holder, cached)
        } else {
            // 未命中：视图是复用的，必须先清掉上一本书的图，再按占位比例撑住高度，
            // 避免图片加载完才跳动。
            holder.cover.setImageBitmap(null)
            applyCoverHeight(holder, null)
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

        // 点击 / 长按 / 按压反馈在 `onCreateViewHolder` 里只装一次（见那里的注释）
    }

    /** 角标 / 高亮色一律从 `colors.xml` 命名资源取（v0.13.464 收口，原来写死在代码里）。 */
    private fun badgeColor(res: Int): Int = ContextCompat.getColor(activity, res)

    /**
     * 角标底色：小标签圆角（token `radius_tag` = 6dp）。
     *
     * 以前用 setBackgroundColor，四个角是死的 —— 11sp 的小方块压在封面上很硬。
     * v0.13.462 起圆角改读 dimens token（原写死 dp(9)，与「小标签 6dp」口径不一致）。
     * 这里缓存 drawable（badge.tag 存颜色），滚动时同一本书不会反复 new GradientDrawable。
     */
    private fun setBadgeColor(tv: TextView, color: Int) {
        // R17 / v0.13.482：复用静态圆角底板 + backgroundTint，不再每次换色都 new GradientDrawable；
        // 同色（跨视图/跨绑定）直接跳过，滚动时几乎零分配。
        if (tv.tag == color && tv.background != null) return
        tv.tag = color
        if (tv.background == null) tv.setBackgroundResource(R.drawable.bg_shelf_badge)
        tv.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
    }

    /**
     * 书名 + 搜索命中高亮（用户体验轮）。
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
                    android.text.style.BackgroundColorSpan(badgeColor(R.color.search_highlight)),
                    r.start, r.end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
    }

    /**
     * 封面高度。
     *
     * 瀑布流：按封面原始宽高比撑开。
     * 普通网格：**按列宽算 3:4**，不再写死 190dp。
     *
     * 写死 190dp 的毛病：卡片宽度是变的（每行 2 本 / 3 本），高度却不变 ——
     * 2 列时是 158×190（偏方），3 列时是 101×190（瘦成一条），
     * 同一本书换个列数就换一个形状，而且 centerCrop 在 3 列下要横着裁掉一大截。
     * 改成按列宽推高之后，两档的封面比例一致，裁切量也一致。
     *
     * 复用安全：每次 bind 都重设高度（而不是只在瀑布流分支里设），
     * 所以从瀑布流切回普通网格时，复用的旧 View 不会残留上一次的怪高度。
     * 比例夹在 [MIN_RATIO, MAX_RATIO]：长条漫封面可能 1:10，不夹会把一行撑成整屏。
     */
    private fun applyCoverHeight(holder: VH, bmp: Bitmap?) {
        val lp = holder.cover.layoutParams ?: return
        val rv = holder.itemView.parent as? View
        val parentW = rv?.width?.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels
        val h = if (!waterfall()) {
            // 与瀑布流分支用同一套列宽公式：RecyclerView 左右 padding 各 10dp，
            // 每列左右 margin 各 6dp（见 item_comic.xml 的 layout_margin）
            val cols = Prefs.spanCount(activity).coerceAtLeast(2)
            val colW = ((parentW - dp(20)) / cols - dp(12)).coerceAtLeast(dp(80))
            (colW * 4f / 3f).toInt()
        } else {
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
        val lockBadge: ImageView = v.findViewById(R.id.lock_badge)
        val newDot: View = v.findViewById(R.id.new_dot)
        val ghostBox: View = v.findViewById(R.id.ghost_box)
        val progress: ProgressBar = v.findViewById(R.id.card_progress)
    }

    private companion object {
        /** 瀑布流占位比例（图未加载时），接近常见漫画封面 1.45。 */
        const val PLACEHOLDER_RATIO = 1.45f
        const val MIN_RATIO = 0.8f
        const val MAX_RATIO = 2.4f
    }
}

/**
 * 书架卡片 / 继续阅读横幅共用的进度口径（UI P1 / v0.13.462）。
 *
 * 为什么要抽出来：同一个「读到哪」原来有三套算法 ——
 *  - 网格角标：`${last + 1}/$total`（LibraryAdapter）
 *  - 继续阅读横幅：`进度 pct%` 用 `last * 100 / total`（LibraryActivity）
 *  - 已读判定：`ReadProgress.isFinished(last, total)`
 * 第一页读完时横幅显示「进度 0%」，与角标的「1/40」自相矛盾。
 *
 * 统一口径（以「已读页数 = last + 1」计）：
 *  - `percent(last, total)` = (last + 1) * 100 / total，夹在 0..100；
 *  - `visible(last, total)` = 读过（last > 0）且总页数已知（total > 0）才画细进度条。
 * 纯函数，无 Android 依赖，单测见 `ShelfCardStyleTest`。
 */
internal object ShelfCardProgress {

    /**
     * 是否画细进度条：总页数已知，且「读过」—— `last > 0`（翻到过第 2 页以后）或
     * `opened`（打开过这本书，含只停在第一页的 last=0）。
     *
     * `opened` 由调用方从 `Prefs.openedAt(key) > 0` 取：单看 `last > 0` 会把
     * 「打开过、停在第 1 页」的书漏掉，横幅有百分比、卡片没进度条（v0.13.464 修正）。
     */
    fun visible(last: Int, total: Int, opened: Boolean): Boolean =
        total > 0 && (last > 0 || opened)

    fun percent(last: Int, total: Int): Int {
        if (total <= 0) return 0
        val read = last + 1
        if (read <= 0) return 0
        // 向上取整：只要读过（read >= 1）就至少显示 1%，不再出现「读了第 1 页却 0%」
        return ((read.toLong() * 100 + total - 1) / total).toInt().coerceIn(0, 100)
    }
}
