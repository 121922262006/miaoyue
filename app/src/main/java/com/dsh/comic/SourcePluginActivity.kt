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
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dsh.comic.source.Book
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.Json
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * R67：书源插件内页（横向 Tab + 三列封面网格）。
 *
 * 顶部源名 + 横向 Tab（由 exploreEntries 清洗/归类/默认选最新）；内容三列封面网格，
 * 支持下拉刷新、滚动到底自动加载下一页（增量追加不重建已有行）、失败/空态重试；点书进在线详情并计入常用源。
 * 无 explore 入口的源不空跑：顶部换成搜索栏，直接在这个源里按书名搜（搜索兜底）。
 *
 * R118：并发竞态与前端交互打磨——用 `SourcePluginModel.RequestGate` 代际 + `loadJob` 取消保证
 * 切 Tab 不被 loading 静默吞掉、慢回调不串台、下拉刷新绝不卡 refreshing；append 走增量行切片；
 * 选中 Tab 胶囊自动滚到可视区中央；补居中空态重试卡、下拉「正在刷新…」提示与 44dp 返回热区。
 *
 * R123：纯视觉精修——封面圆角裁剪 + `bg_cover_ph` 占位底 + 按实测列宽乘 `CoverVisualSpec.GRID_RATIO` 动态算高；
 * 格子字级/留白重排；顶部刷新改浅底胶囊；加载/空态/错误卡统一走 `UiKit.card`（`bg_card_round`）。业务逻辑不变。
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

    private val gate = SourcePluginModel.RequestGate()
    private val loading: Boolean get() = gate.loading
    private var loadJob: Job? = null
    private var page = 1
    private var nextUrl: String? = null
    private var exhausted = false
    private val books = mutableListOf<Book>()
    private var renderedCount = 0

    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var tabsScroll: android.widget.HorizontalScrollView
    private lateinit var tabsRow: LinearLayout
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var refreshHint: TextView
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

    override fun onDestroy() {
        gate.cancelAll()
        loadJob?.cancel()
        loadJob = null
        if (::scroll.isInitialized) scroll.finishRefresh()
        super.onDestroy()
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
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(UiKit.cTitle(this@SourcePluginActivity))
            minimumWidth = dp(44)
            minimumHeight = dp(44)
            contentDescription = "返回"
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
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
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(ContextCompat.getColor(this@SourcePluginActivity, R.color.accent_soft))
            }
            Feedback.pressEffect(this)
            setOnClickListener { refreshFromUser(userRefresh = true) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
            gravity = Gravity.CENTER_VERTICAL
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

        refreshHint = UiKit.text(this, "正在刷新…", 11f, ContextCompat.getColor(this, R.color.accent_deep)).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(4), dp(0), dp(4), dp(4))
        }
        root.addView(refreshHint)

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(16))
        }
        scroll = PullRefreshScrollView(this).apply {
            isFillViewport = true
            onRefresh = { refreshFromUser(userRefresh = true) }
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
        centerTabCapsule(currentTab)
        refreshFromUser()
    }

    /** 没有发现页入口的源：不出空页面，换成搜索栏 + 说明，直接在这个源里搜书名。 */
    private fun showSearchFallback() {
        searchMode = true
        searchBar.visibility = View.VISIBLE
        renderedCount = 0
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
        lastQuery = key
        val decision = gate.requestFirstPage("search:$key")
        if (decision.action == SourcePluginModel.RequestGate.Action.COALESCE) {
            // 同关键词已在搜索：不另起请求也不 finishRefresh，由在途请求完成时统一 endRefreshUi()。
            return
        }
        if (decision.cancelPrevious) loadJob?.cancel()
        val gen = decision.generation
        page = 1
        nextUrl = null
        exhausted = true
        books.clear()
        renderedCount = 0
        content.removeAllViews()
        addLoadingCard("正在搜索「$key」…")
        loadJob = lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { runCatching { SourceEngine.search(s, key) } }
                if (!gate.complete(gen)) return@launch
                endRefreshUi()
                if (isDestroyed || isFinishing) return@launch
                res.onSuccess { list ->
                    runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, true) }
                    val seen = HashSet<String>()
                    for (b in list) {
                        if (seen.add(b.bookUrl.ifBlank { b.name })) books.add(b)
                    }
                    if (books.isEmpty()) {
                        renderEmptyState(
                            message = "没搜到「$key」（${s.name.ifBlank { s.id }}）；换个关键词，或重试一次。",
                            retryLabel = "重试搜索",
                            onRetry = { searchInSource(key) },
                            secondaryLabel = "清空关键词重输",
                            onSecondary = {
                                searchInput.text.clear()
                                searchInput.requestFocus()
                            },
                        )
                    } else {
                        renderBooks()
                    }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    val msg = e.message?.take(60) ?: e.javaClass.simpleName
                    runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, false, msg) }
                    renderError(msg) { searchInSource(key) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (gate.complete(gen) && !isDestroyed && !isFinishing) {
                    endRefreshUi()
                    val msg = t.message?.take(60) ?: t.javaClass.simpleName
                    renderError(msg) { searchInSource(key) }
                }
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
                    cornerRadius = resources.getDimension(R.dimen.radius_pill)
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

    private fun centerTabCapsule(i: Int) {
        if (!::tabsScroll.isInitialized) return
        tabsScroll.post {
            if (i !in 0 until tabsRow.childCount) return@post
            val tabView = tabsRow.getChildAt(i) ?: return@post
            val target = SourcePluginModel.tabCenterScrollX(
                tabLeft = tabView.left,
                tabWidth = tabView.width,
                viewportWidth = tabsScroll.width,
                contentWidth = tabsRow.width,
            )
            tabsScroll.smoothScrollTo(target, 0)
        }
    }

    private fun selectTab(i: Int) {
        if (i !in tabs.indices) return
        if (i == currentTab && (books.isNotEmpty() || loading)) {
            centerTabCapsule(i)
            return
        }
        currentTab = i
        buildTabsUi()
        centerTabCapsule(i)
        refreshFromUser(userRefresh = false)
    }

    private fun refreshFromUser(userRefresh: Boolean = false) {
        if (searchMode || currentTab !in tabs.indices) {
            if (searchMode && lastQuery != null) {
                if (userRefresh) showRefreshHint()
                searchInSource(lastQuery!!)
            } else {
                // 未输入过关键词时下拉/点刷新：立即收尾，绝不留下永久 refreshing。
                endRefreshUi()
            }
            return
        }
        page = 1
        nextUrl = null
        exhausted = false
        val keepBooks = userRefresh && books.isNotEmpty()
        if (userRefresh || keepBooks) showRefreshHint()
        loadPage(append = false, keepBooks = keepBooks)
    }

    private fun showRefreshHint() {
        refreshHint.text = "正在刷新…"
        refreshHint.visibility = View.VISIBLE
    }

    private fun endRefreshUi() {
        if (::scroll.isInitialized) scroll.finishRefresh()
        if (::refreshHint.isInitialized) refreshHint.visibility = View.GONE
    }

    private fun canLoadMore(): Boolean {
        if (searchMode) return false
        val t = tabs.getOrNull(currentTab) ?: return false
        return nextUrl != null || t.templatePaged
    }

    private fun loadPage(append: Boolean, keepBooks: Boolean = false) {
        val s = src ?: return
        val tab = tabs.getOrNull(currentTab) ?: return
        val tabIndex = currentTab
        val key = "tab:$tabIndex"
        val decision = if (append) gate.requestAppend(key) else gate.requestFirstPage(key)
        if (decision.action == SourcePluginModel.RequestGate.Action.COALESCE) {
            // 首屏/同 Tab 刷新在途：本次下拉合并到在途请求，刷新提示由在途请求完成时收尾。
            if (!append && keepBooks) showRefreshHint()
            return
        }
        if (decision.cancelPrevious) loadJob?.cancel()
        val gen = decision.generation
        if (!append) resetPaging()
        val holdExisting = !append && keepBooks && books.isNotEmpty()
        if (!append && !holdExisting) {
            books.clear()
            renderedCount = 0
            content.removeAllViews()
            addLoadingCard("正在加载「${tab.label}」…")
        } else if (!append) {
            // 下拉刷新保留已显示封面，仅顶部轻提示，避免整屏闪白。
            renderFooter("正在刷新…", retry = false)
        } else {
            renderFooter("加载中…", retry = false)
        }
        val reqPage = page
        val reqNext = nextUrl
        loadJob = lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    runCatching { SourceEngine.explore(s, tab.url, reqPage, reqNext) }
                }
                // 代际已过期（切 Tab / 新搜索 / 下拉重开）时绝不能碰 books、loading 或 refreshing。
                if (!gate.complete(gen)) return@launch
                endRefreshUi()
                if (isDestroyed || isFinishing) return@launch
                res.onSuccess { paged ->
                    runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, true) }
                    if (!append) books.clear()
                    val seen = books.map { it.bookUrl.ifBlank { it.name } }.toHashSet()
                    for (b in paged.items) {
                        val bKey = b.bookUrl.ifBlank { b.name }
                        if (seen.add(bKey)) books.add(b)
                    }
                    nextUrl = paged.nextPage
                    page = reqPage + 1
                    if (paged.items.isEmpty()) exhausted = true
                    if (books.isEmpty()) {
                        renderEmptyState(
                            message = "这个 Tab 暂时没有内容（源规则可能已失效或本页为空）",
                            retryLabel = "重试本 Tab",
                            onRetry = { refreshFromUser(userRefresh = false) },
                        )
                    } else if (append) {
                        appendBooks()
                    } else {
                        renderBooks()
                    }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    val msg = e.message?.take(60) ?: e.javaClass.simpleName
                    runCatching { SourceStore.reportHealth(this@SourcePluginActivity, s.id, false, msg) }
                    if (append && books.isNotEmpty()) {
                        renderFooter("加载失败：$msg · 点此重试", retry = true) { loadPage(append = true) }
                    } else if (!append && holdExisting && books.isNotEmpty()) {
                        renderBooks()
                        renderFooter("刷新失败：$msg · 点此重试", retry = true) { refreshFromUser(userRefresh = true) }
                    } else {
                        renderError(msg) { refreshFromUser(userRefresh = false) }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (gate.complete(gen) && !isDestroyed && !isFinishing) {
                    endRefreshUi()
                    val msg = t.message?.take(60) ?: t.javaClass.simpleName
                    if (books.isNotEmpty()) {
                        renderBooks()
                        renderFooter("请求异常：$msg · 点此重试", retry = true) { refreshFromUser(userRefresh = false) }
                    } else {
                        renderError(msg) { refreshFromUser(userRefresh = false) }
                    }
                }
            }
        }
    }

    private fun resetPaging() {
        page = 1
        nextUrl = null
        exhausted = false
    }

    private fun addLoadingCard(label: String) {
        val card = UiKit.card(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(24), dp(20), dp(24))
            addView(ProgressBar(this@SourcePluginActivity).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this@SourcePluginActivity, R.color.accent)
                )
            }, LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(UiKit.text(this@SourcePluginActivity, label, 12.5f, UiKit.cValue(this@SourcePluginActivity)).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
            })
        }
        content.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(20); leftMargin = dp(4); rightMargin = dp(4) })
    }

    private fun renderEmptyState(
        message: String,
        retryLabel: String,
        onRetry: () -> Unit,
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null,
    ) {
        content.removeAllViews()
        renderedCount = 0
        val card = UiKit.card(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(24), dp(20), dp(22))
        }
        card.addView(UiKit.text(this, message, 13f, UiKit.cValue(this)).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        card.addView(MaterialButton(this).apply {
            text = retryLabel
            minWidth = 0
            minimumWidth = 0
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(24), 0, dp(24), 0)
            setOnClickListener { onRetry() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(18) })
        if (secondaryLabel != null && onSecondary != null) {
            card.addView(TextView(this).apply {
                text = secondaryLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(ContextCompat.getColor(this@SourcePluginActivity, R.color.accent_deep))
                gravity = Gravity.CENTER
                minimumHeight = dp(40)
                setPadding(dp(12), dp(8), dp(12), 0)
                Feedback.pressEffect(this)
                setOnClickListener { onSecondary() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            })
        }
        content.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(24); leftMargin = dp(4); rightMargin = dp(4) })
    }

    private fun renderError(msg: String, retry: () -> Unit) {
        renderEmptyState(
            message = "加载失败：$msg",
            retryLabel = "重试",
            onRetry = retry,
        )
    }

    /** 三列封面网格全量渲染：首次/刷新/搜索成功时调用。 */
    private fun renderBooks() {
        content.removeAllViews()
        val slices = SourcePluginModel.gridAppendPlan(0, books.size, GRID_COLS)?.newRows.orEmpty()
        for (slice in slices) content.addView(buildGridRow(slice))
        renderedCount = books.size
        renderFooter(footerLabel(), retry = false)
    }

    /** 加载更多增量渲染：已满行原样保留，只重建可能不满的最后一行与新增整行。 */
    private fun appendBooks() {
        val plan = SourcePluginModel.gridAppendPlan(renderedCount, books.size, GRID_COLS)
        if (plan == null) {
            renderBooks()
            return
        }
        if (plan.rebuildFromRow >= 0) {
            while (content.childCount > plan.rebuildFromRow) {
                content.removeViewAt(plan.rebuildFromRow)
            }
            for (slice in plan.newRows) content.addView(buildGridRow(slice))
        }
        renderedCount = books.size
        renderFooter(footerLabel(), retry = false)
    }

    private fun footerLabel(): String = when {
        exhausted || !canLoadMore() -> "没有更多了"
        else -> "上拉加载更多"
    }

    private fun buildGridRow(slice: IntRange): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = "grid_row"
        }
        val indices = slice.toList()
        for ((i, idx) in indices.withIndex()) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (i < indices.size - 1) lp.marginEnd = dp(8)
            row.addView(bookCell(books[idx]), lp)
        }
        repeat(GRID_COLS - indices.size) {
            row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        }
        return row
    }

    private fun renderFooter(text: String, retry: Boolean, onClick: (() -> Unit)? = null) {
        content.findViewWithTag<View>("footer")?.let { content.removeView(it) }
        val tv = UiKit.text(
            this, text, 12f,
            if (retry) ContextCompat.getColor(this, R.color.accent_deep) else UiKit.cValue(this)
        ).apply {
            tag = "footer"
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(14), dp(4), dp(14))
            when {
                onClick != null -> setOnClickListener { onClick() }
                retry || text == "上拉加载更多" -> setOnClickListener { loadPage(append = true) }
            }
        }
        content.addView(tv)
    }

    private fun bookCell(b: Book): View {
        val s = src ?: return View(this)
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(2), dp(4), dp(2), dp(12))
            contentDescription = buildString {
                append(b.name.ifBlank { "无标题" })
                if (b.author.isNotBlank()) append(" · ").append(b.author)
                if (b.lastChapter.isNotBlank()) append(" · 最新 ").append(b.lastChapter)
            }
            Feedback.pressEffect(this)
            setOnClickListener { openDetail(s, b) }
        }
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(ContextCompat.getColor(this@SourcePluginActivity, R.color.bg_cover_ph))
            UiKit.roundedOutline(this, resources.getDimension(R.dimen.radius_cover))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val coverLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(168))
        // 首次布局拿到实测格宽后按统一高宽比更新一次高度（不子类化 View，避开 lint AppCompatCustomView）
        cover.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                val h = CoverVisualSpec.heightForSlotWidth(right - left, CoverVisualSpec.GRID_RATIO)
                if (h > 0) {
                    if (coverLp.height != h) {
                        coverLp.height = h
                        v.layoutParams = coverLp
                    }
                    v.removeOnLayoutChangeListener(this)
                }
            }
        })
        cell.addView(cover, coverLp)
        cell.addView(UiKit.text(this, b.name.ifBlank { "（无标题）" }, 12.5f, UiKit.cTitle(this), true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        })
        val sub = b.lastChapter.ifBlank { b.author }
        cell.addView(UiKit.text(this, sub, 10.5f, UiKit.cValue(this)).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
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

    val isRefreshing: Boolean get() = refreshing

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
