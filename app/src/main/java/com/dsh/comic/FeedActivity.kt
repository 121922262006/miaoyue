package com.dsh.comic

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch

/** 订阅源的文章列表：头部搜索 + 筛选（未读 / 已读 / 今天 / 近 7 天） */
class FeedActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "feed_url"
        const val EXTRA_NAME = "feed_name"
        const val EXTRA_FILTER = "feed_filter"
        const val EXTRA_SEARCH = "feed_search"

        const val FILTER_ALL = 0
        const val FILTER_UNREAD = 1
        const val FILTER_READ = 2
        const val FILTER_TODAY = 3
        const val FILTER_WEEK = 4

        private val FILTER_LABELS = arrayOf("全部", "未读", "已读", "今天", "近 7 天")
    }

    private lateinit var list: RecyclerView
    private lateinit var loading: View
    private lateinit var empty: LinearLayout
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var filterRow: LinearLayout
    private lateinit var adapter: Adapter

    private var feedUrl = ""
    private var feed: Feed? = null
    private var filter = FILTER_ALL
    private var query = ""
    private var lastError: String? = null
    private var filtered: List<FeedItem> = emptyList()
    private val chips = ArrayList<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_feed)

        feedUrl = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
        val feedName = intent.getStringExtra(EXTRA_NAME) ?: "订阅源"
        // ★ 2026-10-30：夹紧到合法档位。`EXTRA_FILTER` 是 intent 里的裸 int，
        //   而 `renderNoMatch()` 里直接 `FILTER_LABELS[filter]` —— 越界就是 AIOOBE。
        //   这和设置页那批「旧版本残留的值越界 → `FIT_LABELS[i]` 崩」是同一类问题，
        //   只是入口从 SharedPreferences 换成了 Intent。夹紧是零成本的。
        filter = intent.getIntExtra(EXTRA_FILTER, FILTER_ALL)
            .coerceIn(0, FILTER_LABELS.lastIndex)
        val focusSearch = intent.getBooleanExtra(EXTRA_SEARCH, false)

        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        empty = findViewById(R.id.empty)
        status = findViewById(R.id.status)
        search = findViewById(R.id.search)
        filterRow = findViewById(R.id.filter_row)
        findViewById<TextView>(R.id.title).text = feedName

        adapter = Adapter()
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btn_refresh).setOnClickListener {
            Feedback.pressEffect(it); load(true)
        }
        // 顶栏只留「刷新」和「更多」。缓存全部 / 全部已读 / 搜索原来各占一个图标，
        // 5 个图标共 224dp，把标题挤到 122dp，长源名必被截断 —— 收进「更多」后标题有 200dp 以上。
        findViewById<ImageButton>(R.id.btn_more).setOnClickListener { v ->
            Feedback.pressEffect(v)
            showMoreActions(v)
        }

        buildFilterChips()
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim() ?: ""
                applyFilter()
            }
        })

        if (focusSearch) focusSearchBox()

        load(false)
    }

    /**
     * 顶栏「更多」：把低频动作收进菜单。
     *
     * 这几项（搜索、缓存全部正文、全部标为已读）原先各占顶栏一个图标，
     * 加上返回和刷新一共 5 个，硬编码 marginEnd 4/48/92/136 排开，
     * 在 360dp 屏上把标题压到 122dp —— 稍长的订阅源名字就只剩省略号。
     * 收进菜单后顶栏只留 2 个动作，标题拿到全部剩余宽度。
     */
    private fun showMoreActions(anchor: View) {
        val popup = android.widget.PopupMenu(this, anchor)
        popup.menu.add(0, 0, 0, "搜索文章")
        popup.menu.add(0, 1, 1, "缓存全部正文")
        popup.menu.add(0, 2, 2, "全部标为已读")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                0 -> focusSearchBox()
                1 -> if (feed?.items.isNullOrEmpty()) flash("还没有内容可以缓存") else cacheAll()
                else -> feed?.let { f ->
                    Prefs.markAllRead(this, feedUrl, f.items.map { i -> i.guid })
                    applyFilter()
                    flashOk("已全部标为已读")
                }
            }
            true
        }
        popup.show()
    }

    override fun onResume() {
        super.onResume()
        if (feed != null) applyFilter()
    }

    private fun focusSearchBox() {
        search.requestFocus()
        search.postDelayed({
            runCatching {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(search, InputMethodManager.SHOW_IMPLICIT)
            }
        }, 220)
    }

    // ================= 筛选 / 搜索 =================

    private fun buildFilterChips() {
        filterRow.removeAllViews()
        chips.clear()
        for (i in FILTER_LABELS.indices) {
            val tv = TextView(this).apply {
                text = FILTER_LABELS[i]
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener {
                    filter = i
                    styleChips()
                    applyFilter()
                    Feedback.bump(it)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
            }
            chips.add(tv)
            filterRow.addView(tv)
        }
        styleChips()
    }

    private fun styleChips() {
        val ctx = this
        for (i in chips.indices) {
            val on = i == filter
            chips[i].setTextColor(ContextCompat.getColor(ctx, if (on) R.color.on_accent else R.color.text_title))
            chips[i].background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ContextCompat.getColor(ctx, if (on) R.color.accent else R.color.bg_page))
                if (!on) setStroke(dp(1), ContextCompat.getColor(ctx, R.color.hairline))
            }
        }
    }

    private fun visibleItems(): List<FeedItem> {
        val f = feed ?: return emptyList()
        val now = System.currentTimeMillis()
        val read = Prefs.readSet(this, feedUrl)
        return f.items.filter { item ->
            val okFilter = when (filter) {
                FILTER_UNREAD -> item.guid !in read
                FILTER_READ -> item.guid in read
                FILTER_TODAY -> item.date > 0 && now - item.date < 86_400_000L
                FILTER_WEEK -> item.date > 0 && now - item.date < 7 * 86_400_000L
                else -> true
            }
            okFilter && (query.isEmpty() ||
                item.title.contains(query, true) ||
                item.summary.contains(query, true))
        }
    }

    private fun applyFilter() {
        filtered = visibleItems()
        adapter.notifyDataSetChanged()
        updateStatus()
        val f = feed ?: return
        when {
            f.items.isEmpty() -> renderState(lastError)
            filtered.isEmpty() -> renderNoMatch()
            else -> empty.visibility = View.GONE
        }
    }

    /** 筛选/搜索之后没有结果：说清是筛掉的，别让用户以为源空了 */
    private fun renderNoMatch() {
        empty.removeAllViews()
        empty.visibility = View.VISIBLE
        val desc = buildString {
            append("这个源共 ${feed?.items?.size ?: 0} 条")
            if (query.isNotEmpty()) append("，没有标题或摘要含「$query」的")
            if (filter != FILTER_ALL) append("，当前筛选：${FILTER_LABELS[filter]}")
            append("。")
        }
        val card = UiKit.stateCard(
            this, R.drawable.ic_search, "没有符合条件的文章", desc,
            "看全部", R.drawable.ic_info
        ) {
            filter = FILTER_ALL
            query = ""
            search.setText("")
            styleChips()
            applyFilter()
        }
        empty.addView(card)
        Feedback.swapIn(card)
    }

    // ================= 加载 =================

    private fun load(force: Boolean) {
        loading.visibility = View.VISIBLE
        empty.visibility = View.GONE
        status.text = if (force) "正在刷新…" else "正在加载…"
        lifecycleScope.launch {
            val r = FeedRepository.load(this@FeedActivity, feedUrl, force)
            loading.visibility = View.GONE
            feed = r.feed
            lastError = r.error
            applyFilter()
            if (r.error != null && r.fromCache) {
                status.text = status.text.toString() + " · 离线缓存"
            }
            if (force) {
                if (r.error == null) flashOk("已刷新，共 ${r.feed.items.size} 条")
                else flashErr("刷新失败：${r.error}")
            }
        }
    }

    /** 空 / 错误状态。错误时给「重试」而不是只甩一句报错 */
    private fun renderState(error: String?) {
        empty.removeAllViews()
        empty.visibility = View.VISIBLE
        val card = if (error.isNullOrEmpty()) {
            UiKit.stateCard(
                this, R.drawable.ic_info, "这个订阅源暂时没有内容",
                "可能是站点还没发布，或者这个地址不是一个 RSS/Atom。",
                "重新加载", R.drawable.ic_scan
            ) { load(true) }
        } else {
            UiKit.stateCard(
                this, R.drawable.ic_warn, "加载失败了",
                "网络错误：$error\n\n如果这个源之前成功过，刷新失败时会自动用本地缓存。",
                "重试", R.drawable.ic_scan
            ) { load(true) }
        }
        empty.addView(card)
        Feedback.swapIn(card)
    }

    /** 把本订阅源所有文章的正文存到本地，断网也能看 */
    private fun cacheAll() {
        val f = feed ?: return
        val loader = Feedback.loading(this, "正在缓存 0/${f.items.size}…")
        lifecycleScope.launch {
            var saved = 0
            for ((i, item) in f.items.withIndex()) {
                loader.setText("正在缓存 ${i + 1}/${f.items.size}…")
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    item.content.isNotBlank() && ArticleCache.save(this@FeedActivity, item.guid, item.content)
                }
                if (ok) saved++
            }
            loader.dismiss()
            applyFilter()
            if (saved > 0) flashOk("已缓存 $saved 篇正文，离线可读")
            else flash("正文都已经在本地了")
        }
    }

    /** 状态行：显示条数 / 未读 / 已存正文 / 更新时间 */
    private fun updateStatus() {
        val f = feed ?: return
        val unread = Prefs.unreadCount(this, feedUrl, f.items.map { it.guid })
        val cached = f.items.count { ArticleCache.has(this, it.guid) }
        val at = FeedRepository.cachedAt(this, feedUrl)
        status.text = buildString {
            if (filtered.size != f.items.size) append("显示 ${filtered.size}/${f.items.size} 条")
            else append("${f.items.size} 条")
            append(" · 未读 $unread · 已存正文 $cached/${f.items.size}")
            if (at > 0) append(" · ").append(RssParser.relTime(at)).append("更新")
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun flash(msg: String) = Feedback.info(this, msg, bottomMarginDp = 20)
    private fun flashOk(msg: String) = Feedback.ok(this, msg, bottomMarginDp = 20)
    private fun flashErr(msg: String) = Feedback.err(this, msg, bottomMarginDp = 20)

    private fun openArticle(item: FeedItem) {
        Prefs.markRead(this, feedUrl, item.guid)
        // 优先用本地已缓存的正文（离线可读），没有就用订阅源给的内容并顺手存下来
        val html = ArticleCache.load(this, item.guid) ?: run {
            ArticleCache.save(this, item.guid, item.content)
            item.content
        }
        applyFilter()
        startActivity(Intent(this, ArticleActivity::class.java).apply {
            putExtra(ArticleActivity.EXTRA_TITLE, item.title)
            putExtra(ArticleActivity.EXTRA_LINK, item.link)
            putExtra(ArticleActivity.EXTRA_HTML, html)
        })
    }

    private fun openInBrowser(item: FeedItem) {
        if (item.link.isEmpty()) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.link))) }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_article, parent, false))

        override fun getItemCount() = filtered.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = filtered[position]
            val read = item.guid in Prefs.readSet(this@FeedActivity, feedUrl)
            holder.title.text = item.title
            holder.title.alpha = if (read) 0.55f else 1f
            holder.time.text = RssParser.relTime(item.date)
            holder.summary.text = item.summary
            holder.summary.visibility = if (item.summary.isEmpty()) View.GONE else View.VISIBLE
            holder.dot.visibility = if (read) View.INVISIBLE else View.VISIBLE

            holder.itemView.setOnClickListener { openArticle(item) }
            holder.itemView.setOnLongClickListener { openInBrowser(item); true }
            Feedback.pressEffect(holder.itemView)
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.title)
            val time: TextView = v.findViewById(R.id.time)
            val summary: TextView = v.findViewById(R.id.summary)
            val dot: View = v.findViewById(R.id.dot)
        }
    }
}
