package com.dsh.comic

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dsh.comic.source.Book
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.Json
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * R67：书源插件内页（皮皮喵式 Tab 页）。
 *
 * 顶部源名 + 横向 Tab（由 exploreEntries 清洗/归类/默认选最新）；内容三列封面网格，
 * 支持下拉刷新、滚动到底自动加载下一页、失败重试；点书进在线详情并计入常用源。
 * 无 explore 入口的源不空跑：顶部换成搜索栏，直接在这个源里按书名搜（搜索兜底）。
 */
class SourcePluginActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOURCE_ID = "plugin_source_id"
        private const val GRID_COLS = 3
    }

    private var src: ComicSource? = null
    private var tabs: List<SourcePluginModel.PluginTab> = emptyList()
    private var currentTab = -1
    private var searchMode = false
    private var lastQuery: String? = null

    private var page = 1
    private var nextUrl: String? = null
    private var exhausted = false
    private var loading = false
    private val books = mutableListOf<Book>()

    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var tabsScroll: android.widget.HorizontalScrollView
    private lateinit var tabsRow: LinearLayout
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var scroll: PullRefreshScrollView
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sid = intent.getStringExtra(EXTRA_SOURCE_ID).orEmpty()
        src = SourceStore.list(this).firstOrNull { it.id == sid }
        if (src == null) {
            finish()
            return
        }
        setContentView(buildUi())
        bindSource()
    }

    private fun dp(v: Int): Int = UiKit.dp(this, v)

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@SourcePluginActivity, R.color.bg_page))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(12), dp(6))
        }
        head.addView(TextView(this).apply {
            text = "‹"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(UiKit.cTitle(this@SourcePluginActivity))
            setPadding(dp(10), dp(2), dp(10), dp(2))
            contentDescription = "返回"
            setOnClickListener { finish() }
        })
        val titleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = UiKit.text(this, "", 17f, UiKit.cTitle(this), true)
        subView = UiKit.text(this, "", 11f, UiKit.cValue(this))
        titleBox.addView(titleView)
        titleBox.addView(subView)
        head.addView(titleBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(this).apply {
            text = "刷新"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(this@SourcePluginActivity, R.color.accent_deep))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { refreshFromUser() }
        })
        root.addView(head)

        tabsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabsScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(10), 0, dp(10), dp(6))
            addView(tabsRow)
        }
        root.addView(tabsScroll)

        // 搜索兜底栏：只有「没有发现页入口」的源才显示（见 showSearchFallback）
        searchInput = EditText(this).apply {
            hint = "输入书名，在这个源里搜"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiKit.cTitle(this@SourcePluginActivity))
            setHintTextColor(UiKit.cValue(this@SourcePluginActivity))
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    submitSearch()
                    true
                } else false
            }
        }
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(2), dp(10), dp(6))
            addView(searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@SourcePluginActivity).apply {
                text = "搜索"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ContextCompat.getColor(this@SourcePluginActivity, R.color.accent_deep))
                setPadding(dp(12), dp(8), dp(8), dp(8))
                setOnClickListener { submitSearch() }
            })
        }
        root.addView(searchBar)

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(16))
        }
        scroll = PullRefreshScrollView(this).apply {
            isFillViewport = true
            onRefresh = { refreshFromUser() }
            setOnScrollChangeListener { _, _, _, _, _ ->
                val child = getChildAt(0) ?: return@setOnScrollChangeListener
                if (child.height > 0 && scrollY > 0 && scrollY + height >= child.height - dp(160)) {
                    if (!loading && !exhausted && canLoadMore()) loadPage(append = true)
                }
            }
        }
        scroll.addView(content, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun bindSource() {
        val s = src ?: return
        val usage = CommonSourceStore.usage(this, s.id)
        val card = SourcePluginModel.PluginCard(
            source = s,
            usage = usage,
            pinned = s.id in CommonSourceStore.pinned(this),
            hidden = false,
            healthPct = SourcePluginModel.healthPct(s),
        )
        titleView.text = s.name.ifBlank { s.id }
        subView.text = "常用 $usage 次 · ${SourcePluginModel.healthLabel(card)}"
        tabs = runCatching { SourcePluginModel.buildTabs(SourceEngine.exploreEntries(s)) }
            .getOrDefault(emptyList())
        if (tabs.isEmpty()) {
            tabsScroll.visibility = View.GONE
            showSearchFallback()
            return
        }
        currentTab = SourcePluginModel.defaultTabIndex(tabs).coerceAtLeast(0)
        buildTabsUi()
        refreshFromUser()
    }

    /** 没有发现页入口的源：不出空页面，换成搜索栏 + 说明，直接在这个源里搜书名。 */
    private fun showSearchFallback() {
        searchMode = true
        searchBar.visibility = View.VISIBLE
        content.removeAllViews()
        content.addView(UiKit.text(
            this,
            "「${src?.name ?: "这个源"}」没有配置发现页入口（规则里没有 findUrl / exploreUrl）。\n在上面输入书名，直接在这个源里搜。",
            13f, UiKit.cValue(this)
        ).apply { setPadding(dp(4), dp(20), dp(4), dp(12)) })
    }

    private fun submitSearch() {
        val key = searchInput.text?.toString()?.trim().orEmpty()
        if (key.isEmpty()) {
            Feedback.warn(this, "先输入要搜的书名", 20)
            return
        }
        runCatching {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
        searchInSource(key)
    }

    /** 单源搜索（无发现页入口时的兜底）：结果同样走三列网格渲染。 */
    private fun searchInSource(key: String) {
        val s = src ?: return
        if (loading) return
        lastQuery = key
        loading = true
        content.removeAllViews()
        content.addView(UiKit.text(this, "正在搜索「$key」…", 12f, UiKit.cValue(this)).apply {
            setPadding(dp(4), dp(20), dp(4), dp(20))
        })
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { SourceEngine.search(s, key) } }
            loading = false
            scroll.finishRefresh()
            if (isDestroyed || isFinishing) return@launch
            res.onSuccess { list ->
                runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, true) }
                books.clear()
                books.addAll(list)
                if (books.isEmpty()) {
                    content.removeAllViews()
                    content.addView(UiKit.text(
                        this@SourcePluginActivity,
                        "没搜到「$key」（${s.name.ifBlank { s.id }}）；换个关键词，或去别的源试试。",
                        12f, UiKit.cValue(this@SourcePluginActivity)
                    ).apply { setPadding(dp(4), dp(20), dp(4), dp(20)) })
                } else {
                    renderBooks()
                }
            }.onFailure { e ->
                val msg = e.message?.take(60) ?: e.javaClass.simpleName
                runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, false, msg) }
                renderError(msg) { searchInSource(key) }
            }
        }
    }

    private fun buildTabsUi() {
        tabsRow.removeAllViews()
        for ((i, t) in tabs.withIndex()) {
            val on = i == currentTab
            tabsRow.addView(TextView(this).apply {
                text = t.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(
                    if (on) Color.WHITE else UiKit.cTitle(this@SourcePluginActivity)
                )
                setPadding(dp(13), dp(7), dp(13), dp(7))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(
                        ContextCompat.getColor(
                            this@SourcePluginActivity,
                            if (on) R.color.accent else R.color.bg_row
                        )
                    )
                    if (!on) setStroke(dp(1), ContextCompat.getColor(this@SourcePluginActivity, R.color.hairline))
                }
                setOnClickListener { selectTab(i) }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            })
        }
    }

    private fun selectTab(i: Int) {
        if (i !in tabs.indices) return
        if (i == currentTab && (books.isNotEmpty() || loading)) return
        currentTab = i
        buildTabsUi()
        refreshFromUser()
    }

    private fun refreshFromUser() {
        if (src == null || currentTab !in tabs.indices) {
            scroll.finishRefresh()
            // 搜索兜底模式：下拉 / 点「刷新」= 重搜上一次关键词
            if (searchMode) lastQuery?.let { searchInSource(it) }
            return
        }
        page = 1
        nextUrl = null
        exhausted = false
        books.clear()
        loadPage(append = false)
    }

    private fun canLoadMore(): Boolean {
        if (searchMode) return false
        val t = tabs.getOrNull(currentTab) ?: return false
        return nextUrl != null || t.templatePaged
    }

    private fun loadPage(append: Boolean) {
        val s = src ?: return
        val tab = tabs.getOrNull(currentTab) ?: return
        if (loading) {
            scroll.finishRefresh()
            return
        }
        loading = true
        if (!append) {
            content.removeAllViews()
            content.addView(UiKit.text(this, "正在加载「${tab.label}」…", 12f, UiKit.cValue(this)).apply {
                setPadding(dp(4), dp(20), dp(4), dp(20))
            })
        } else {
            renderFooter("加载中…", retry = false)
        }
        val reqPage = page
        val reqNext = nextUrl
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { SourceEngine.explore(s, tab.url, reqPage, reqNext) }
            }
            loading = false
            scroll.finishRefresh()
            if (isDestroyed || isFinishing) return@launch
            res.onSuccess { paged ->
                runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, true) }
                if (!append) books.clear()
                val seen = books.map { it.bookUrl.ifBlank { it.name } }.toHashSet()
                for (b in paged.items) {
                    val key = b.bookUrl.ifBlank { b.name }
                    if (seen.add(key)) books.add(b)
                }
                nextUrl = paged.nextPage
                page = reqPage + 1
                if (paged.items.isEmpty()) exhausted = true
                if (books.isEmpty()) {
                    content.removeAllViews()
                    content.addView(UiKit.text(
                        this@SourcePluginActivity,
                        "这个 Tab 暂时没有内容（源规则可能已失效）",
                        12f, UiKit.cValue(this@SourcePluginActivity)
                    ).apply { setPadding(dp(4), dp(20), dp(4), dp(20)) })
                } else {
                    renderBooks()
                }
            }.onFailure { e ->
                val msg = e.message?.take(60) ?: e.javaClass.simpleName
                runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, false, msg) }
                if (append && books.isNotEmpty()) {
                    renderFooter("加载失败：$msg · 点此重试", retry = true)
                } else {
                    renderError(msg) { refreshFromUser() }
                }
            }
        }
    }

    private fun renderError(msg: String, retry: () -> Unit) {
        content.removeAllViews()
        content.addView(UiKit.text(this, "加载失败：$msg", 13f, UiKit.cValue(this)).apply {
            setPadding(dp(4), dp(24), dp(4), dp(10))
        })
        content.addView(MaterialButton(this).apply {
            text = "重试"
            setOnClickListener { retry() }
        })
    }

    /** 三列封面网格：每行三格等宽，末行补空位避免封面被拉伸。 */
    private fun renderBooks() {
        content.removeAllViews()
        for (chunk in books.chunked(GRID_COLS)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((i, b) in chunk.withIndex()) {
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                if (i < chunk.size - 1) lp.marginEnd = dp(8)
                row.addView(bookCell(b), lp)
            }
            repeat(GRID_COLS - chunk.size) {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            content.addView(row)
        }
        renderFooter(
            when {
                exhausted || !canLoadMore() -> "没有更多了"
                else -> "上拉加载更多"
            },
            retry = false
        )
    }

    private fun renderFooter(text: String, retry: Boolean) {
        content.findViewWithTag<View>("footer")?.let { content.removeView(it) }
        val tv = UiKit.text(
            this, text, 12f,
            if (retry) ContextCompat.getColor(this, R.color.accent_deep) else UiKit.cValue(this)
        ).apply {
            tag = "footer"
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(14), dp(4), dp(14))
            if (retry) setOnClickListener { loadPage(append = true) }
            else if (text == "上拉加载更多") setOnClickListener { loadPage(append = true) }
        }
        content.addView(tv)
    }

    private fun bookCell(b: Book): View {
        val s = src ?: return View(this)
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(2), dp(2), dp(2), dp(6))
            contentDescription = buildString {
                append(b.name.ifBlank { "无标题" })
                if (b.author.isNotBlank()) append(" · ").append(b.author)
                if (b.lastChapter.isNotBlank()) append(" · 最新 ").append(b.lastChapter)
            }
            setOnClickListener { openDetail(s, b) }
        }
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(ContextCompat.getColor(this@SourcePluginActivity, R.color.bg_row))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        cell.addView(cover, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(136)))
        cell.addView(UiKit.text(this, b.name.ifBlank { "（无标题）" }, 12f, UiKit.cTitle(this), true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        })
        val sub = b.lastChapter.ifBlank { b.author }
        if (sub.isNotBlank()) {
            cell.addView(UiKit.text(this, sub, 10f, UiKit.cValue(this)).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        if (b.coverUrl.isNotBlank()) {
            lifecycleScope.launch {
                val bmp = runCatching { OnlineCover.load(b.coverUrl) }.getOrNull()
                if (bmp != null && !isDestroyed) cover.setImageBitmap(bmp)
            }
        }
        return cell
    }

    private fun openDetail(s: ComicSource, b: Book) {
        // 从插件内页打开详情 = 明确兴趣信号，计入常用源
        CommonSourceStore.hit(this, s.id, 2)
        startActivity(Intent(this, OnlineActivity::class.java).apply {
            putExtra(OnlineIntent.EXTRA_SOURCE_ID, s.id)
            putExtra(OnlineIntent.EXTRA_BOOK_JSON, Json.encode(b.toJson()))
        })
    }
}

/** 轻量下拉刷新 ScrollView：在顶部继续下拉超过阈值即触发刷新（不引入新依赖）。 */
private class PullRefreshScrollView(context: Context) : ScrollView(context) {
    var onRefresh: (() -> Unit)? = null
    private var refreshing = false
    private var downY = 0f
    private var armed = false

    fun finishRefresh() {
        refreshing = false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = ev.y
                armed = scrollY <= 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (armed && !refreshing && ev.y - downY > resources.displayMetrics.density * 64) {
                    armed = false
                    refreshing = true
                    onRefresh?.invoke()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> armed = false
        }
        return super.onTouchEvent(ev)
    }
}
