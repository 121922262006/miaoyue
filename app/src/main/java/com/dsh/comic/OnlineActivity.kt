package com.dsh.comic

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dsh.comic.source.Book
import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.HttpFetcher
import com.dsh.comic.source.RepoClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

/**
 * 在线漫画（书源）：管理用户自备的源、搜索/发现、看详情章节，
 * 把某一章抓下来**落成本地缓存**再用现有阅读器打开。
 *
 * 与 [RemoteActivity]（自己的 WebDAV/HTTP 服务器）是并列的两条「在线入口」：
 * - 网络来源：目录协议，一本一个文件；
 * - 在线漫画：规则引擎书源，一本 N 章、每章一组图。
 *
 * 两者最后都汇到同一个地方 —— [ComicCache] + 书架 + 阅读器，所以在线看过的书
 * 断网也能继续读。**不预置任何社区源**（见 [SourceStore] 的纪律说明）。
 */
class OnlineActivity : AppCompatActivity() {

    private companion object {
        /** 搜索并发度：太高会把目标站/自己都拖垮，6 是实测比较稳的值。 */
        const val SEARCH_CONCURRENCY = 6

        /** 单个源的搜索上限（含解析）；超时算失败，不拖住整批。 */
        const val SEARCH_TIMEOUT_MS = 15_000L

        /** 批量下载时**同时下载的源数上限**；同一个源内部串行（防封，见 KeyedLimiter）。 */
        const val MAX_PARALLEL_SOURCES = 3

        /** 体检：越往后探针越“贵”，单源整体上限放宽一些。 */
        const val PROBE_TIMEOUT_MS = 25_000L

        /** 深度体检的并发（每源 3~4 个请求，比搜索更客气）。 */
        const val HEALTH_DEEP_CONCURRENCY = 4
    }

    private enum class Mode { SOURCES, RESULTS, DETAIL, EXPLORE }

    private sealed class Row {
        class Src(val s: ComicSource) : Row()
        class Bk(val s: ComicSource, val b: Book) : Row()
        class Ch(val s: ComicSource, val b: Book, val c: Chapter) : Row()
        class Tools(val s: ComicSource, val b: Book, val total: Int, val cached: Int) : Row()

        /** 发现页的分类入口（`名称::url`）。 */
        class Entry(val s: ComicSource, val label: String, val url: String) : Row()

        /** 「加载下一页」（源规则给了 UrlNext 时）。 */
        class More(val nextUrl: String) : Row()
        class Info(val text: String) : Row()
    }

    private lateinit var titleView: TextView
    private lateinit var status: TextView
    private lateinit var searchBox: EditText
    private lateinit var searchRow: LinearLayout
    private lateinit var searchBtn: TextView
    private lateinit var listView: RecyclerView
    private lateinit var emptyBox: LinearLayout
    private lateinit var manageBtn: TextView
    private lateinit var healthBtn: TextView
    private lateinit var subsBtn: TextView
    private lateinit var adapter: Adapter

    private val rows = mutableListOf<Row>()
    private var mode = Mode.SOURCES
    private var detailSource: ComicSource? = null
    private var detailBook: Book? = null
    private var detailChapters: List<Chapter> = emptyList()

    /** 正在跑的搜索/体检任务（「停止」按钮与 onDestroy 都要能掐掉它）。 */
    private var taskJob: Job? = null

    /** 正在跑的批量下载任务。 */
    private var downloadJob: Job? = null

    /** 已缓存章节的 origin 集合（避免逐个章节都去读一次索引文件）。 */
    private var cachedOrigins: Set<String> = emptySet()

    /** 搜索结果快照：从详情返回时要回到「结果页」而不是书源列表。 */
    private val resultRows = mutableListOf<Row>()
    private var resultTitle: String = "在线漫画"

    /** 发现页状态：当前源、入口列表、正在浏览的入口（null = 还在看入口列表）。 */
    private var exploreSource: ComicSource? = null
    private var exploreEntries: List<Pair<String, String>> = emptyList()
    private var exploreEntry: Pair<String, String>? = null
    private val exploreRows = mutableListOf<Row>()
    private var exploreNext: String? = null
    private var explorePage = 1

    /**
     * 发现页是否已经到底。
     *
     * ⚠ 只有 `{{page}}` 模板、没有 UrlNext 的源**没有「最后一页」信号**，
     * 只能靠「翻到空页就停」来判断，否则会一直去请求不存在的地 3、4…页。
     */
    private var exploreExhausted = false

    /** 详情是从发现页点进来的吗（决定返回键回发现页还是回搜索结果）。 */
    private var detailFromExplore = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        showSources()
    }

    /**
     * 从阅读器回来时，章节行上的「已缓存」标记要跟着变——
     * 否则刚抓完的一章还写着「点击抓取这一章」，看着像没成功。
     */
    override fun onResume() {
        super.onResume()
        val s = detailSource
        val b = detailBook
        if (mode == Mode.DETAIL && s != null && b != null) renderDetail(s, b, detailChapters)
    }

    @Deprecated("沿用 RemoteActivity 的手写返回逻辑")
    override fun onBackPressed() {
        when (mode) {
            Mode.SOURCES -> finish()
            Mode.DETAIL -> if (detailFromExplore && exploreEntry != null) backToExplore() else backToResults()
            Mode.RESULTS -> showSources()
            Mode.EXPLORE -> if (exploreEntry != null) showExploreEntries() else showSources()
        }
    }

    // ================= 发现页浏览（引擎早有 exploreEntries/explore，这里接 UI）=================

    /** 打开某个源的发现页：先列分类入口，再点进具体分类看封面墙。 */
    private fun openExplore(src: ComicSource) {
        if (!SourceEngine.hasExplore(src)) {
            Feedback.info(this, "「${src.name}」没有配置发现页（规则里没有 findUrl/exploreUrl）", 20)
            return
        }
        exploreSource = src
        exploreEntries = runCatching { SourceEngine.exploreEntries(src) }.getOrDefault(emptyList())
        if (exploreEntries.isEmpty()) {
            Feedback.warn(this, "「${src.name}」的发现页规则解析不出入口", 20)
            return
        }
        showExploreEntries()
    }

    private fun showExploreEntries() {
        val src = exploreSource ?: return showSources()
        mode = Mode.EXPLORE
        exploreEntry = null
        exploreNext = null
        explorePage = 1
        titleView.text = "${src.name} · 发现"
        manageBtn.visibility = View.VISIBLE
        healthBtn.visibility = View.GONE
        subsBtn.visibility = View.GONE
        searchRow.visibility = View.GONE
        rows.clear()
        rows.add(Row.Info("${exploreEntries.size} 个分类 · 点一个开始浏览"))
        exploreEntries.forEach { (label, url) -> rows.add(Row.Entry(src, label, url)) }
        adapter.notifyDataSetChanged()
        status.text = "${src.name} · ${exploreEntries.size} 个分类"
        emptyBox.visibility = View.GONE
    }

    /** 载入某个分类的第 [page] 页；[append] = true 表示「加载更多」追加。 */
    private fun loadExplore(
        src: ComicSource,
        entry: Pair<String, String>,
        page: Int,
        append: Boolean,
        nextUrl: String? = null,
    ) {
        val loader = if (append) null else Feedback.loading(this, "正在读取「${entry.first}」…")
        lifecycleScope.launch {
            val paged = try {
                withContext(Dispatchers.IO) { SourceEngine.explore(src, entry.second, page, nextUrl) }
            } catch (e: Exception) {
                loader?.dismiss()
                if (append) {
                    // 「下一页」取不到（多半是 404 / 没有第 N 页）→ 按「到底了」处理，
                    // 别弹错误吓人：模板翻页的源本来就没有「最后一页」信号。
                    exploreExhausted = true
                    exploreNext = null
                    withContext(Dispatchers.Main) {
                        rows.removeAll { it is Row.More }
                        rows.add(Row.Info("没有更多了（第 $page 页取不到：${e.shortMessage()}）"))
                        adapter.notifyDataSetChanged()
                        status.text = "${entry.first} · 已载入 ${exploreRows.size} 本（没有更多）"
                    }
                } else {
                    SourceStore.reportHealth(this@OnlineActivity, src.id, false, e.shortMessage())
                    Feedback.err(this@OnlineActivity, "浏览失败：${e.shortMessage()}", 20)
                }
                return@launch
            }
            loader?.dismiss()
            SourceStore.reportHealth(this@OnlineActivity, src.id, true)
            exploreEntry = entry
            explorePage = page
            exploreNext = paged.nextPage
            mode = Mode.EXPLORE
            titleView.text = entry.first
            manageBtn.visibility = View.VISIBLE
            healthBtn.visibility = View.GONE
            subsBtn.visibility = View.GONE
            searchRow.visibility = View.GONE
            if (!append) {
                rows.clear()
                exploreRows.clear()
                exploreExhausted = false
                if (paged.items.isEmpty()) {
                    rows.add(Row.Info("这个分类没有内容（源规则可能已失效）"))
                }
            } else {
                rows.removeAll { it is Row.More }
                // 模板翻页的源没有「最后一页」信号：翻到空页就认定到底，别再往下翻
                if (paged.items.isEmpty()) {
                    exploreExhausted = true
                    exploreNext = null
                    rows.add(Row.Info("没有更多了"))
                }
            }
            paged.items.forEach { b ->
                val r = Row.Bk(src, b)
                rows.add(r)
                exploreRows.add(r)
            }
            if (exploreCanLoadMore()) {
                // 源给了 UrlNext 就用它；否则靠入口 URL 里的 {{page}} 模板翻页
                rows.add(Row.More(paged.nextPage ?: entry.second))
            }
            adapter.notifyDataSetChanged()
            status.text = "${entry.first} · 第 $page 页 · 已载入 ${exploreRows.size} 本" +
                if (exploreCanLoadMore()) "" else "（没有更多）"
            emptyBox.visibility = View.GONE
        }
    }

    /** 还能不能继续翻页：要么源给了 UrlNext，要么入口 URL 带 `{{page}}` 模板；且尚未到底。 */
    private fun exploreCanLoadMore(): Boolean =
        !exploreExhausted && (exploreNext != null || (exploreEntry?.second?.contains("{{page}}") == true))

    /** 从详情回到上一个搜索结果页（而不是把结果丢掉回书源列表）。 */
    private fun backToResults() {
        downloadJob?.cancel()
        downloadJob = null
        mode = Mode.RESULTS
        titleView.text = resultTitle
        manageBtn.visibility = View.VISIBLE
        healthBtn.visibility = View.VISIBLE
        subsBtn.visibility = View.VISIBLE
        searchRow.visibility = View.VISIBLE
        rows.clear()
        rows.addAll(resultRows)
        adapter.notifyDataSetChanged()
        status.text = "${resultRows.size} 条结果"
        emptyBox.visibility = if (resultRows.isEmpty()) View.VISIBLE else View.GONE
    }

    /** 从详情回到发现页（保留已载入的封面墙，不重新抓）。 */
    private fun backToExplore() {
        downloadJob?.cancel()
        downloadJob = null
        val entry = exploreEntry ?: return showExploreEntries()
        mode = Mode.EXPLORE
        titleView.text = entry.first
        manageBtn.visibility = View.VISIBLE
        healthBtn.visibility = View.GONE
        subsBtn.visibility = View.GONE
        searchRow.visibility = View.GONE
        rows.clear()
        rows.addAll(exploreRows)
        if (exploreCanLoadMore()) rows.add(Row.More(exploreNext ?: entry.second))
        adapter.notifyDataSetChanged()
        status.text = "${entry.first} · 第 $explorePage 页 · 已载入 ${exploreRows.size} 本"
        emptyBox.visibility = View.GONE
    }

    // ================= 界面搭建（全部代码构建，避免新增 layout 资源） =================

    private fun dp(v: Int): Int = UiKit.dp(this, v)

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@OnlineActivity, R.color.bg_page))
        }

        // 顶栏：返回 / 标题 / 管理
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(4))
        }
        bar.addView(textButton("返回") { onBackPressed() })
        titleView = TextView(this).apply {
            text = "在线漫画"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(UiKit.cTitle(this@OnlineActivity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, dp(10), 0)
        }
        bar.addView(titleView)
        subsBtn = textButton("订阅") { subsDialog() }
        bar.addView(subsBtn)
        healthBtn = textButton("体检") { healthCheck() }
        bar.addView(healthBtn)
        manageBtn = textButton("管理") { showSources() }
        bar.addView(manageBtn)
        root.addView(bar)

        // 搜索行
        searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        searchBox = EditText(this).apply {
            hint = "搜书名 / 作者"
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchRow.addView(searchBox)
        searchBtn = textButton("搜索") {
            if (taskJob?.isActive == true) stopTask() else doSearch(searchBox.text.toString().trim())
        }
        searchRow.addView(searchBtn)
        root.addView(searchRow)

        status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(UiKit.cValue(this@OnlineActivity))
            setPadding(dp(14), dp(2), dp(14), dp(6))
        }
        root.addView(status)

        listView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@OnlineActivity)
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        adapter = Adapter()
        listView.adapter = adapter
        root.addView(listView)

        emptyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        root.addView(emptyBox)
        return root
    }

    private fun textButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(this@OnlineActivity, R.color.accent_deep))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isClickable = true
            setOnClickListener { Feedback.pressEffect(this); onClick() }
        }

    private fun iconButton(res: Int, tint: Int, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(res)
            background = null
            setColorFilter(ContextCompat.getColor(this@OnlineActivity, tint))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { Feedback.pressEffect(this); onClick() }
        }

    // ================= 书源列表 =================

    private fun showSources() {
        taskJob?.cancel()
        taskJob = null
        mode = Mode.SOURCES
        detailSource = null
        detailBook = null
        exploreSource = null
        exploreEntry = null
        exploreEntries = emptyList()
        exploreRows.clear()
        exploreNext = null
        titleView.text = "在线漫画"
        manageBtn.visibility = View.GONE
        healthBtn.visibility = View.VISIBLE
        subsBtn.visibility = View.VISIBLE
        searchRow.visibility = View.VISIBLE
        searchBtn.text = "搜索"

        val srcs = SourceStore.list(this)
        rows.clear()
        srcs.forEach { rows.add(Row.Src(it)) }
        adapter.notifyDataSetChanged()

        val enabled = srcs.count { it.enabled }
        val bad = srcs.count { it.isUnhealthy }
        status.text = when {
            srcs.isEmpty() -> "还没有书源"
            bad > 0 -> "${srcs.size} 个书源 · $enabled 个启用 · $bad 个可能失效"
            else -> "${srcs.size} 个书源 · $enabled 个启用"
        }

        emptyBox.visibility = if (srcs.isEmpty()) View.VISIBLE else View.GONE
        emptyBox.removeAllViews()
        if (srcs.isEmpty()) {
            emptyBox.addView(
                UiKit.stateCard(
                    this, R.drawable.ic_discover, "还没有书源",
                    "喵阅自己不带任何书源。把你自己在用的书源 JSON 粘贴进来，\n" +
                        "就能搜书、按章抓图，抓下来的章节会存进书架，断网也能看。",
                    "导入书源", R.drawable.ic_download
                ) { importDialog() }
            )
        }
    }

    private fun importDialog() {
        AlertDialog.Builder(this)
            .setTitle("导入书源")
            .setItems(arrayOf("粘贴书源 JSON", "从网址导入")) { _, which ->
                if (which == 0) pasteDialog() else urlDialog()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pasteDialog() {
        val et = EditText(this).apply {
            hint = "支持单个源、源数组，或 {\"sources\":[…]} 快照"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minLines = 6
            gravity = Gravity.TOP
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴书源 JSON")
            .setView(et)
            .setPositiveButton("导入") { _, _ -> acceptImport(et.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun urlDialog() {
        val et = EditText(this).apply { hint = "https://…/sources.json" }
        AlertDialog.Builder(this)
            .setTitle("从网址导入")
            .setView(et)
            .setPositiveButton("导入") { _, _ ->
                val url = et.text.toString().trim()
                if (url.isEmpty()) return@setPositiveButton
                val loader = Feedback.loading(this, "正在下载书源…")
                lifecycleScope.launch {
                    val text = try {
                        withContext(Dispatchers.IO) {
                            HttpFetcher(HttpFetcher.defaultClient()).getString(url)
                        }
                    } catch (e: Exception) {
                        loader.dismiss()
                        Feedback.err(this@OnlineActivity, "下载失败：${e.message}", 20)
                        return@launch
                    }
                    loader.dismiss()
                    acceptImport(text)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun acceptImport(text: String) {
        // 483 条源的 JSON 有 5 MB，解析必须离开主线程，否则直接 ANR
        val loader = Feedback.loading(this, "正在解析书源…")
        lifecycleScope.launch {
            val incoming = withContext(Dispatchers.IO) { SourceStore.parseImport(text) }
            if (incoming.isEmpty()) {
                loader.dismiss()
                Feedback.err(this@OnlineActivity, "没解析出可用的书源（至少要有 searchUrl/searchList 之类的规则）", 20)
                return@launch
            }
            val added = withContext(Dispatchers.IO) { SourceStore.add(this@OnlineActivity, incoming) }
            loader.dismiss()
            showSources()
            Feedback.ok(this@OnlineActivity, "导入成功：新增 $added 个，本次 ${
                incoming.size} 个，共 ${SourceStore.list(this@OnlineActivity).size} 个", 24)
        }
    }

    // ================= 搜索 =================

    private fun doSearch(key: String) {
        if (key.isEmpty()) {
            Feedback.warn(this, "先输入要搜的书名", 20)
            return
        }
        val srcs = SourceStore.enabled(this)
        if (srcs.isEmpty()) {
            Feedback.warn(this, if (SourceStore.list(this).isEmpty()) "还没有书源，先导入一个" else "所有书源都被禁用了", 20)
            return
        }
        startTask("「$key」的结果", srcs.size)
        val done = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val hits = AtomicInteger(0)
        val health = java.util.Collections.synchronizedList(mutableListOf<Triple<String, Boolean, String>>())
        val errs = java.util.Collections.synchronizedList(mutableListOf<String>())

        taskJob = lifecycleScope.launch {
            val gate = Semaphore(SEARCH_CONCURRENCY)
            val jobs = srcs.map { s ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        var books: List<Book> = emptyList()
                        try {
                            books = withTimeout(SEARCH_TIMEOUT_MS) { SourceEngine.search(s, key) }
                            health.add(Triple(s.id, true, ""))
                        } catch (e: Exception) {
                            val msg = e.shortMessage()
                            health.add(Triple(s.id, false, msg))
                            errs.add("${s.name}：$msg")
                            failed.incrementAndGet()
                        }
                        withContext(Dispatchers.Main) {
                            if (books.isNotEmpty()) {
                                val at = rows.size
                                books.forEach {
                                    val row = Row.Bk(s, it)
                                    rows.add(row)
                                    resultRows.add(row)
                                }
                                adapter.notifyItemRangeInserted(at, books.size)
                                hits.addAndGet(books.size)
                            }
                            done.incrementAndGet()
                            status.text = taskStatus(done.get(), srcs.size, hits.get(), failed.get())
                        }
                    }
                }
            }
            jobs.joinAll()
            withContext(Dispatchers.IO) { SourceStore.reportHealthBatch(this@OnlineActivity, health) }
            finishTask(failed.get(), hits.get(), srcs.size, errs.toList(), key)
        }
    }

    // ================= 体检（三档探针，得分写回源；0 分自动禁用） =================

    private fun healthCheck() {
        val srcs = SourceStore.list(this)
        if (srcs.isEmpty()) {
            Feedback.warn(this, "还没有书源可体检", 20)
            return
        }
        val key = Prefs.healthKeyword(this)
        AlertDialog.Builder(this)
            .setTitle("体检 ${srcs.size} 个书源")
            .setItems(
                arrayOf(
                    "深度体检（推荐）：搜一次 + 探目录 + 真取第一张图",
                    "快速体检：每个源只搜一次",
                    "改体检关键词（当前「$key」）",
                )
            ) { _, which ->
                when (which) {
                    0 -> runHealthCheck(srcs, key, quick = false)
                    1 -> runHealthCheck(srcs, key, quick = true)
                    else -> askHealthKeyword()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun askHealthKeyword() {
        val et = EditText(this).apply { setText(Prefs.healthKeyword(this@OnlineActivity)) }
        AlertDialog.Builder(this)
            .setTitle("体检关键词")
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val k = et.text.toString().trim().ifEmpty { "漫画" }
                Prefs.setHealthKeyword(this, k)
                Feedback.ok(this, "体检关键词：$k", 20)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runHealthCheck(srcs: List<ComicSource>, key: String, quick: Boolean) {
        val total = srcs.size
        startTask(if (quick) "快速体检中" else "深度体检中", total)
        val done = AtomicInteger(0)
        val full = AtomicInteger(0)
        val partial = AtomicInteger(0)
        val deadIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        val deadNotes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val reports = java.util.Collections.synchronizedList(mutableListOf<SourceStore.ProbeReport>())

        taskJob = lifecycleScope.launch {
            // 深度体检每个源要发 3~4 个请求，并发压低一点，对源站友好
            val gate = Semaphore(if (quick) SEARCH_CONCURRENCY else HEALTH_DEEP_CONCURRENCY)
            val jobs = srcs.map { s ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        val probe = try {
                            withTimeout(PROBE_TIMEOUT_MS) { SourceEngine.probe(s, key, quick = quick) }
                        } catch (e: Exception) {
                            SourceEngine.Probe(0, if (quick) 1 else 3, "超时：${e.shortMessage()}")
                        }
                        reports.add(SourceStore.ProbeReport(s.id, probe.score, probe.total, probe.note))
                        if (probe.score == 0) {
                            deadIds.add(s.id)
                            deadNotes.add("${s.name}：${probe.note}")
                        } else if (probe.score == probe.total) {
                            full.incrementAndGet()
                        } else {
                            partial.incrementAndGet()
                        }
                        withContext(Dispatchers.Main) {
                            done.incrementAndGet()
                            status.text = "体检 ${done.get()}/$total · 正常 ${full.get()} · 部分 ${partial.get()} · 失败 ${deadIds.size}"
                        }
                    }
                }
            }
            jobs.joinAll()
            withContext(Dispatchers.IO) {
                SourceStore.reportProbeBatch(this@OnlineActivity, reports)
                // 只禁「一档都没过」的源；部分可用的留给用户自己决定
                SourceStore.setEnabledMany(this@OnlineActivity, deadIds.toSet(), false)
            }
            withContext(Dispatchers.Main) {
                finishTask(deadIds.size, full.get(), total, emptyList(), "")
                val modeLabel = if (quick) "快速体检" else "深度体检"
                AlertDialog.Builder(this@OnlineActivity)
                    .setTitle("${modeLabel}完成")
                    .setMessage(
                        "$total 个源：\n" +
                            "· 完全可用 ${full.get()} 个\n" +
                            "· 部分可用 ${partial.get()} 个（搜索能出结果，但目录/取图有问题）\n" +
                            "· 失败 ${deadIds.size} 个（已自动禁用，可在书源管理里重新启用）\n" +
                            if (deadNotes.isEmpty()) "" else "\n失败原因示例：\n" + deadNotes.take(5).joinToString("\n")
                    )
                    .setPositiveButton("看书源列表") { _, _ -> showSources() }
                    .setNegativeButton("知道了", null)
                    .show()
            }
        }
    }

    // ================= 任务状态 =================

    private fun startTask(title: String, total: Int) {
        taskJob?.cancel()
        mode = Mode.RESULTS
        titleView.text = title
        resultTitle = title
        resultRows.clear()
        manageBtn.visibility = View.GONE
        healthBtn.visibility = View.GONE
        subsBtn.visibility = View.GONE
        searchRow.visibility = View.VISIBLE
        searchBtn.text = "停止"
        rows.clear()
        adapter.notifyDataSetChanged()
        emptyBox.visibility = View.GONE
        status.text = "0/$total 个源…"
    }

    private fun stopTask() {
        taskJob?.cancel()
        taskJob = null
        searchBtn.text = "搜索"
        healthBtn.visibility = View.VISIBLE
        subsBtn.visibility = View.VISIBLE
        manageBtn.visibility = View.VISIBLE
        // 体检/更新这类「任务型标题」停下后要复位，否则标题一直挂着「体检中」
        if (titleView.text in setOf("体检中", "快速体检中", "深度体检中", "检查订阅更新")) {
            titleView.text = "在线漫画"
        }
        status.text = status.text.toString() + " ·（已停止）"
    }

    private fun finishTask(failed: Int, hits: Int, total: Int, errs: List<String>, keyword: String) {
        searchBtn.text = "搜索"
        healthBtn.visibility = View.VISIBLE
        subsBtn.visibility = View.VISIBLE
        manageBtn.visibility = View.VISIBLE
        if (mode != Mode.RESULTS) return
        val found = rows.count { it is Row.Bk }
        status.text = when {
            found == 0 && failed == 0 -> "没有找到${if (keyword.isEmpty()) "" else "「$keyword」"}"
            found == 0 -> "$total 个源全部失败" + if (errs.isEmpty()) "" else "：${errs.first()}"
            else -> "$found 条结果 · $total 个源" + if (failed > 0) " · $failed 个失败" else ""
        }
        if (keyword.isNotEmpty() && found == 0) {
            emptyBox.visibility = View.VISIBLE
            emptyBox.removeAllViews()
            emptyBox.addView(
                UiKit.stateCard(
                    this, R.drawable.ic_warn,
                    if (failed == 0) "没有结果" else "源报错了",
                    if (errs.isEmpty()) "换个关键词试试，或者给这个关键词换个源。"
                    else errs.take(8).joinToString("\n"),
                    "管理书源", R.drawable.ic_settings
                ) { showSources() }
            )
        }
    }

    private fun taskStatus(done: Int, total: Int, hits: Int, failed: Int): String =
        "$done/$total 个源 · $hits 条结果" + if (failed > 0) " · 失败 $failed" else ""

    private fun Exception.shortMessage(): String {
        val m = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName
        return m.take(120)
    }

    // ================= 书源：导出 / 分享 / 锁定 =================

    /**
     * 书源长按菜单。
     *
     * ⚠ 合规：导出/分享的是**用户自己设备上的源**；App 不做任何源商店、不托管、不代发。
     */
    private fun showSourceMenu(s: ComicSource) {
        val all = SourceStore.list(this)
        val items = mutableListOf(
            if (s.locked) "解锁（允许删除）" else "锁定（防误删）",
            "复制这个源到剪贴板",
            "分享这个源",
            "导出全部 ${all.size} 个源…",
        )
        AlertDialog.Builder(this)
            .setTitle(s.name.ifEmpty { s.id })
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        SourceStore.setLocked(this, s.id, !s.locked)
                        showSources()
                        Feedback.ok(this, if (!s.locked) "已锁定「${s.name}」" else "已解锁「${s.name}」", 20)
                    }
                    1 -> {
                        copyToClipboard(SourceStore.exportJson(this, listOf(s)))
                        Feedback.ok(this, "已复制「${s.name}」的 JSON", 20)
                    }
                    2 -> shareText("喵阅书源 · ${s.name}", SourceStore.exportJson(this, listOf(s)))
                    3 -> exportAllDialog(all)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 导出全部：给出条数/大小，然后复制或分享。 */
    private fun exportAllDialog(all: List<ComicSource>) {
        val json = SourceStore.exportJson(this, all)
        val sizeKb = json.toByteArray(Charsets.UTF_8).size / 1024
        AlertDialog.Builder(this)
            .setTitle("导出全部书源")
            .setMessage("${all.size} 个源，约 $sizeKb KB。\n导出的是**你自己设备上的源**，喵阅不内置也不代发任何源。")
            .setPositiveButton("复制到剪贴板") { _, _ ->
                copyToClipboard(json)
                Feedback.ok(this, "已复制 ${all.size} 个源（$sizeKb KB）", 24)
            }
            .setNeutralButton("分享") { _, _ -> shareText("喵阅书源备份（${all.size} 个）", json) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("miaoyue-sources", text))
    }

    private fun shareText(title: String, text: String) {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_SUBJECT, title)
            putExtra(android.content.Intent.EXTRA_TEXT, text)
        }
        startActivity(android.content.Intent.createChooser(intent, title))
    }

    // ================= 源订阅（仓库 / 源列表 URL） =================

    private fun repoClient(): RepoClient = RepoClient(HttpFetcher(HttpFetcher.defaultClient()))

    private fun subsDialog() {
        val subs = SourceSubs.all(this)
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        items.add("＋ 添加订阅（GitHub/Gitee 仓库，或源列表 URL）")
        actions.add { addSubDialog() }
        if (subs.isNotEmpty()) {
            items.add("⟳ 检查更新（${subs.size} 个订阅）")
            actions.add { checkUpdates(subs.keys.toList()) }
            subs.forEach { (repo, ver) ->
                items.add("　$repo　·　本地版本 $ver")
                actions.add { updateOne(repo) }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("源订阅")
            .setItems(items.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun addSubDialog() {
        val et = EditText(this).apply {
            hint = "github.com/用户/仓库　或　https://…/store.json"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        AlertDialog.Builder(this)
            .setTitle("添加源订阅")
            .setView(et)
            .setPositiveButton("订阅") { _, _ ->
                val input = et.text.toString().trim()
                if (input.isNotEmpty()) fetchSub(input, force = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 拉一个订阅并合并进书源。
     *
     * [force] = false 时先比 `meta.ruleVersion`（只拉几 KB），版本没涨就不拉全量——
     * 这就是「增量更新」的成本控制点。
     */
    private fun fetchSub(input: String, force: Boolean, onDone: ((String) -> Unit)? = null) {
        val loader = Feedback.loading(this, "正在读取订阅…")
        lifecycleScope.launch {
            try {
                val client = repoClient()
                val remote = withContext(Dispatchers.IO) { client.fetchMeta(input) }
                val local = SourceSubs.all(this@OnlineActivity)[input] ?: -1L
                if (!force && remote.ruleVersion in 1..local) {
                    loader.dismiss()
                    onDone?.invoke("$input：已是最新（v$local）")
                    return@launch
                }
                loader.setText("正在拉取源列表…")
                val bundle = withContext(Dispatchers.IO) { client.subscribe(input) }
                loader.setText("正在合并 ${bundle.sources.size} 个源…")
                val added = withContext(Dispatchers.IO) {
                    SourceStore.add(this@OnlineActivity, bundle.sources)
                }
                val track = when (bundle.track) {
                    "A" -> "明文"
                    "B-partial" -> "加密仓库·部分提取"
                    else -> bundle.track ?: "?"
                }
                SourceSubs.set(this@OnlineActivity, input, bundle.meta.ruleVersion)
                loader.dismiss()
                showSources()
                val msg = "$input：${bundle.sources.size} 个源（新增 $added，$track，v${bundle.meta.ruleVersion}）"
                Feedback.ok(this@OnlineActivity, msg, 24)
                onDone?.invoke(msg)
            } catch (e: Exception) {
                loader.dismiss()
                val msg = "${e.message?.take(120) ?: e.javaClass.simpleName}"
                Feedback.err(this@OnlineActivity, "订阅失败：$msg", 24)
                onDone?.invoke("$input：失败（$msg）")
            }
        }
    }

    private fun updateOne(repo: String) = fetchSub(repo, force = true)

    private fun checkUpdates(repos: List<String>) {
        if (repos.isEmpty()) return
        startTask("检查订阅更新", repos.size)
        val summary = java.util.Collections.synchronizedList(mutableListOf<String>())
        val done = AtomicInteger(0)
        taskJob = lifecycleScope.launch {
            for (repo in repos) {
                fetchSub(repo, force = false) { line -> summary.add(line) }
                done.incrementAndGet()
                status.text = "检查更新 ${done.get()}/${repos.size}"
            }
            finishTask(0, 0, repos.size, emptyList(), "")
            AlertDialog.Builder(this@OnlineActivity)
                .setTitle("订阅更新结果")
                .setMessage(summary.joinToString("\n").ifEmpty { "没有可更新的订阅" })
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    // ================= 详情 + 章节 =================

    private fun openBook(s: ComicSource, b: Book) {
        detailFromExplore = (mode == Mode.EXPLORE)
        val loader = Feedback.loading(this, "正在读取详情…")
        lifecycleScope.launch {
            val res = try {
                withContext(Dispatchers.IO) { SourceEngine.detail(s, b) }
            } catch (e: Exception) {
                loader.dismiss()
                SourceStore.reportHealth(this@OnlineActivity, s.id, false, e.message ?: "详情失败")
                Feedback.err(this@OnlineActivity, "读取详情失败：${e.message}", 20)
                return@launch
            }
            loader.dismiss()
            SourceStore.reportHealth(this@OnlineActivity, s.id, true)
            val (book, chapters) = res
            detailSource = s
            detailBook = book
            detailChapters = chapters
            renderDetail(s, book, chapters)
        }
    }

    /** 渲染详情页（列表 + 状态栏）；[onResume] 复用它刷新「已缓存」标记。 */
    private fun renderDetail(s: ComicSource, book: Book, chapters: List<Chapter>) {
        mode = Mode.DETAIL
        titleView.text = book.name.ifEmpty { s.name }
        manageBtn.visibility = View.GONE
        healthBtn.visibility = View.GONE
        subsBtn.visibility = View.GONE
        searchRow.visibility = View.GONE
        cachedOrigins = ComicCache.list(this).map { it.originUri }.toHashSet()
        rows.clear()
        val cachedCount = chapters.count { SourceEngine.originOf(s, it.url) in cachedOrigins }
        val info = listOf(book.author, book.kind, book.lastChapter, book.updateTime, s.name)
            .filter { it.isNotEmpty() }.joinToString(" · ")
        rows.add(Row.Info(if (info.isEmpty()) s.name else info))
        rows.add(Row.Tools(s, book, chapters.size, cachedCount))
        if (chapters.isEmpty()) {
            rows.add(Row.Info("这个源没给出章节列表（chapterList 规则可能不适用）"))
        } else {
            chapters.forEach { rows.add(Row.Ch(s, book, it)) }
        }
        adapter.notifyDataSetChanged()
        status.text = "${chapters.size} 章 · 已缓存 $cachedCount 章 · 点一章即抓图入库"
        emptyBox.visibility = View.GONE
    }

    // ================= 批量下载 =================

    /**
     * 批量抓章。
     *
     * **并发策略：同一个源串行、不同源并行**（[KeyedLimiter]，上限 3）。
     * 目标站基本都按 IP 限速/封禁，同源并发抓章是最容易被封的行为；
     * Mihon 也是「单源禁止并发 + 最多 5 个源并行」。章内取图本身已是串行（见 `SourceEngine.fetchChapter`）。
     *
     * 每章独立成败，失败不中断整批；期间可点「停止」。
     */
    private fun downloadChapters(
        s: ComicSource,
        book: Book,
        chapters: List<Chapter>,
        onlyMissing: Boolean,
    ) {
        val todo = if (onlyMissing) {
            chapters.filter { SourceEngine.originOf(s, it.url) !in cachedOrigins }
        } else {
            chapters
        }
        if (todo.isEmpty()) {
            Feedback.info(this, if (onlyMissing) "所有章节都已缓存" else "这个源没有章节", 20)
            return
        }
        // P1-⑪：改为投进**全局下载队列**（跨书排队、可取消/重试、退出页面继续跑）。
        // 队列内部同样是「同源串行、跨源并行」（KeyedLimiter），防封策略不变。
        DownloadQueue.attach(this)
        val n = DownloadQueue.enqueue(s, book.name, todo)
        status.text = "已加入下载队列 $n 章"
        Feedback.ok(this, "已加入下载队列 $n 章，可在「缓存」页查看进度", 24)
    }

    /** 旧的页内直下实现（保留：队列不可用时的兜底与将来「立即下载」用） */
    private fun downloadChaptersInline(
        s: ComicSource,
        book: Book,
        chapters: List<Chapter>,
        onlyMissing: Boolean,
    ) {
        val todo = if (onlyMissing) {
            chapters.filter { SourceEngine.originOf(s, it.url) !in cachedOrigins }
        } else {
            chapters
        }
        if (todo.isEmpty()) {
            Feedback.info(this, if (onlyMissing) "所有章节都已缓存" else "这个源没有章节", 20)
            return
        }
        downloadJob?.cancel()
        val done = AtomicInteger(0)
        val ok = AtomicInteger(0)
        val fail = AtomicInteger(0)
        val errs = java.util.Collections.synchronizedList(mutableListOf<String>())
        status.text = "准备下载 ${todo.size} 章…"

        downloadJob = lifecycleScope.launch {
            // 同源串行（防封）；跨源并行由 limiter 的全局许可控制，以后加多书队列即可复用
            val limiter = KeyedLimiter(MAX_PARALLEL_SOURCES)
            val jobs = todo.map { ch ->
                launch(Dispatchers.IO) {
                    limiter.withKey(s.id) {
                        var success = false
                        try {
                            SourceEngine.fetchChapter(this@OnlineActivity, s, book.name, ch)
                            success = true
                            ok.incrementAndGet()
                        } catch (e: Exception) {
                            fail.incrementAndGet()
                            errs.add("${ch.title.ifEmpty { ch.url.takeLast(24) }}：${e.shortMessage()}")
                        }
                        withContext(Dispatchers.Main) {
                            if (success) cachedOrigins = cachedOrigins + SourceEngine.originOf(s, ch.url)
                            done.incrementAndGet()
                            val idx = rows.indexOfFirst { it is Row.Ch && it.c.url == ch.url }
                            if (idx >= 0) adapter.notifyItemChanged(idx)
                            status.text = "下载 ${done.get()}/${todo.size} · 成功 ${ok.get()} · 失败 ${fail.get()}"
                        }
                    }
                }
            }
            jobs.joinAll()
            // 自动登记：下载过章节 = 用户在意这本书 → 替他把新章盯着（见 OnlineBooks）
            runCatching {
                val cachedNow = chapters.count { SourceEngine.originOf(s, it.url) in cachedOrigins }
                OnlineBooks.register(
                    this@OnlineActivity, s.id, book.bookUrl, book.name, book.coverUrl,
                    chapterCount = chapters.size, cachedCount = cachedNow,
                )
                OnlineUpdateWorker.reschedule(this@OnlineActivity)
            }
            withContext(Dispatchers.Main) {
                // 重新渲染详情：这样「下载未读（N）」的计数和每行的「已缓存」都同步刷新
                renderDetail(s, book, chapters)
                status.text = "下载完成：成功 ${ok.get()} / 失败 ${fail.get()}（共 ${todo.size} 章）"
                val msg = if (fail.get() == 0) {
                    "全部下载完成：${ok.get()} 章已进书架"
                } else {
                    "下载完成：成功 ${ok.get()}，失败 ${fail.get()}\n" + errs.take(5).joinToString("\n")
                }
                if (fail.get() == 0) Feedback.ok(this@OnlineActivity, msg, 24)
                else Feedback.warn(this@OnlineActivity, msg, 24)
            }
        }
    }

    private fun openChapter(s: ComicSource, book: Book, c: Chapter) {
        val origin = SourceEngine.originOf(s, c.url)
        if (origin in cachedOrigins) {
            ComicCache.list(this).firstOrNull { it.originUri == origin }?.let { openCached(it) }
            return
        }
        val loader = Feedback.loading(this, "正在抓取章节…")
        lifecycleScope.launch {
            try {
                val e = withContext(Dispatchers.IO) {
                    SourceEngine.fetchChapter(this@OnlineActivity, s, book.name, c) { msg ->
                        runOnUiThread { loader.setText(msg) }
                    }
                }
                loader.dismiss()
                if (e == null) {
                    Feedback.err(this@OnlineActivity, "这一章没能落盘", 20)
                } else {
                    cachedOrigins = cachedOrigins + origin
                    // 自动登记（同批量下载）：抓过一章就算"在意这本书"，替他盯着新章
                    runCatching {
                        val cachedNow = detailChapters.count { SourceEngine.originOf(s, it.url) in cachedOrigins }
                        OnlineBooks.register(
                            this@OnlineActivity, s.id, book.bookUrl, book.name, book.coverUrl,
                            chapterCount = detailChapters.size, cachedCount = cachedNow,
                        )
                        OnlineUpdateWorker.reschedule(this@OnlineActivity)
                    }
                    Feedback.ok(this@OnlineActivity, "已收进喵阅：${e.title}", 20)
                    openCached(e)
                }
            } catch (ex: Exception) {
                loader.dismiss()
                Feedback.err(this@OnlineActivity, "抓取失败：${ex.message}", 20)
            }
        }
    }

    private fun openCached(e: ComicCache.Entry) {
        val comic = ComicCache.toComic(this, e)
        startActivity(
            Intent(this, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_URI, comic.uri.toString())
                putExtra(ReaderActivity.EXTRA_TITLE, comic.title)
                putExtra(ReaderActivity.EXTRA_KIND, comic.kind.name)
            }
        )
    }

    // ================= 列表 =================

    private fun rowCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(ContextCompat.getColor(this@OnlineActivity, R.color.bg_row))
        setPadding(dp(14), dp(12), dp(10), dp(12))
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Src -> 0
            is Row.Bk -> 1
            is Row.Ch -> 2
            is Row.Tools -> 4
            is Row.Entry -> 5
            is Row.More -> 6
            else -> 3
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val card = rowCard()
            card.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(1) }
            val col = LinearLayout(this@OnlineActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this@OnlineActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(UiKit.cTitle(this@OnlineActivity))
            }
            val sub = TextView(this@OnlineActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(UiKit.cValue(this@OnlineActivity))
                setPadding(0, dp(2), 0, 0)
            }
            col.addView(title)
            col.addView(sub)

            return when (viewType) {
                0 -> {
                    val cover = coverView()
                    card.addView(cover)
                    card.addView(col)
                    val browse = textButton("浏览") {}
                    card.addView(browse)
                    val sw = SwitchCompat(this@OnlineActivity)
                    card.addView(sw)
                    val del = iconButton(R.drawable.ic_delete, R.color.icon_tint) {}
                    card.addView(del)
                    SrcVH(card, title, sub, sw, del, browse)
                }
                1 -> {
                    val cover = coverView()
                    card.addView(cover)
                    card.addView(col)
                    card.addView(iconButton(R.drawable.ic_chevron, R.color.icon_tint) {})
                    BkVH(card, cover, title, sub)
                }
                2 -> {
                    card.addView(col)
                    ChVH(card, title, sub)
                }
                4 -> {
                    val bar = LinearLayout(this@OnlineActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                    }
                    val all = textButton("下载全部") {}
                    val missing = textButton("下载未读") {}
                    val stop = textButton("停止") {}
                    // 追更（P1-⑩）：详情页直接开关，比让用户去设置页找合理
                    val follow = textButton("追更") {}
                    bar.addView(all)
                    bar.addView(missing)
                    bar.addView(stop)
                    bar.addView(follow)
                    ToolsVH(bar, all, missing, stop, follow)
                }
                5 -> {
                    // 发现页的分类入口：名称 + url + 箭头
                    card.addView(col)
                    card.addView(iconButton(R.drawable.ic_chevron, R.color.icon_tint) {})
                    EntryVH(card, title, sub)
                }
                6 -> {
                    val more = TextView(this@OnlineActivity).apply {
                        text = "加载下一页"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTextColor(ContextCompat.getColor(this@OnlineActivity, R.color.accent_deep))
                        gravity = Gravity.CENTER
                        setPadding(dp(14), dp(14), dp(14), dp(14))
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        isClickable = true
                    }
                    MoreVH(more)
                }
                else -> {
                    TextView(this@OnlineActivity).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(UiKit.cValue(this@OnlineActivity))
                        setPadding(dp(14), dp(10), dp(14), dp(10))
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }.let { InfoVH(it) }
                }
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val r = rows[position]) {
                is Row.Src -> {
                    val h = holder as SrcVH
                    h.title.text = (if (r.s.locked) "🔒 " else "") + r.s.name.ifEmpty { r.s.id }
                    val bad = if (r.s.isUnhealthy) " · ⚠ 可能失效" else ""
                    val score = if (r.s.healthCheckedAt > 0) " · 可用 ${r.s.healthScore}/${r.s.healthTotal}" else ""
                    h.sub.text = (if (r.s.group.isNotEmpty()) "${r.s.group} · " else "") +
                        (r.s.url.ifEmpty { r.s.id }) + score + bad
                    // 只有配了 findUrl/exploreUrl 的源才有「发现页」可浏览
                    h.browse.visibility = if (SourceEngine.hasExplore(r.s)) View.VISIBLE else View.GONE
                    h.browse.setOnClickListener { openExplore(r.s) }
                    // 长按：导出 / 分享 / 锁定（皮皮猫有「来源锁定 + 导出分享」，我们补上）
                    h.itemView.setOnLongClickListener { showSourceMenu(r.s); true }
                    h.sw.setOnCheckedChangeListener(null)
                    h.sw.isChecked = r.s.enabled
                    h.sw.setOnCheckedChangeListener { _, on ->
                        SourceStore.setEnabled(this@OnlineActivity, r.s.id, on)
                        status.text = "${SourceStore.list(this@OnlineActivity).count { it.enabled }} 个源启用"
                    }
                    h.del.setOnClickListener {
                        if (r.s.locked) {
                            Feedback.warn(this@OnlineActivity, "「${r.s.name}」已锁定，先解锁再删", 20)
                        } else {
                            AlertDialog.Builder(this@OnlineActivity)
                                .setTitle("删除书源")
                                .setMessage("删除「${r.s.name}」？已下载的章节不受影响。")
                                .setPositiveButton("删除") { _, _ ->
                                    SourceStore.remove(this@OnlineActivity, r.s.id)
                                    showSources()
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    }
                }
                is Row.Bk -> {
                    val h = holder as BkVH
                    h.title.text = r.b.name.ifEmpty { r.b.bookUrl }
                    h.sub.text = listOf(r.b.author, r.s.name)
                        .filter { it.isNotEmpty() }.joinToString(" · ")
                    h.cover.tag = r.b.coverUrl
                    h.cover.setImageDrawable(null)
                    h.cover.setBackgroundColor(
                        ContextCompat.getColor(this@OnlineActivity, R.color.bg_cover_ph)
                    )
                    if (r.b.coverUrl.isNotEmpty()) {
                        lifecycleScope.launch {
                            val bmp = OnlineCover.load(r.b.coverUrl)
                            if (bmp != null && h.cover.tag == r.b.coverUrl) {
                                h.cover.setBackgroundColor(Color.TRANSPARENT)
                                h.cover.setImageBitmap(bmp)
                            }
                        }
                    }
                    h.itemView.setOnClickListener { openBook(r.s, r.b) }
                }
                is Row.Ch -> {
                    val h = holder as ChVH
                    h.title.text = r.c.title.ifEmpty { "第 ? 话" }
                    val done = SourceEngine.originOf(r.s, r.c.url) in cachedOrigins
                    val bits = listOfNotNull(
                        r.c.time.takeIf { it.isNotEmpty() },
                        r.c.group.takeIf { it.isNotEmpty() },
                        "已缓存".takeIf { done },
                    )
                    h.sub.text = if (bits.isEmpty()) "点击抓取这一章" else bits.joinToString(" · ")
                    h.itemView.setOnClickListener { openChapter(r.s, r.b, r.c) }
                }
                is Row.Tools -> {
                    val h = holder as ToolsVH
                    val missing = (r.total - r.cached).coerceAtLeast(0)
                    h.all.text = "下载全部（${r.total}）"
                    h.missing.text = "下载未读（$missing）"
                    h.all.isEnabled = r.total > 0
                    h.missing.isEnabled = missing > 0
                    h.stop.isEnabled = downloadJob?.isActive == true
                    h.all.setOnClickListener {
                        downloadChapters(r.s, r.b, detailChapters, onlyMissing = false)
                        adapter.notifyDataSetChanged()
                    }
                    h.missing.setOnClickListener {
                        downloadChapters(r.s, r.b, detailChapters, onlyMissing = true)
                        adapter.notifyDataSetChanged()
                    }
                    h.stop.setOnClickListener {
                        // 现在下载都进了全局队列，这里的「停止」等价于取消本源的排队任务
                        DownloadQueue.attach(this@OnlineActivity)
                        DownloadQueue.cancelAll()
                        status.text = "已取消队列里的下载"
                        adapter.notifyDataSetChanged()
                    }
                    val followed = Follow.isFollowed(this@OnlineActivity, r.s.id, r.b.bookUrl)
                    h.follow.text = if (followed) "✓ 已追更" else "追更"
                    h.follow.setOnClickListener {
                        Follow.toggle(
                            this@OnlineActivity, r.s.id, r.b.bookUrl, r.b.name,
                            r.b.coverUrl, r.total
                        )
                        adapter.notifyDataSetChanged()
                    }
                }
                is Row.Info -> (holder as InfoVH).view.text = r.text
                is Row.Entry -> {
                    val h = holder as EntryVH
                    h.title.text = r.label
                    h.sub.text = r.url
                    h.itemView.setOnClickListener {
                        loadExplore(r.s, r.label to r.url, page = 1, append = false)
                    }
                }
                is Row.More -> {
                    val h = holder as MoreVH
                    h.view.text = "加载下一页"   // 复用时把「正在加载…」复位
                    h.view.setOnClickListener {
                        val src = exploreSource ?: return@setOnClickListener
                        val entry = exploreEntry ?: return@setOnClickListener
                        h.view.text = "正在加载…"
                        loadExplore(
                            src, entry,
                            page = explorePage + 1,
                            append = true,
                            nextUrl = exploreNext,
                        )
                    }
                }
            }
        }
    }

    private fun coverView(): ImageView = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(58)).apply { marginEnd = dp(10) }
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(ContextCompat.getColor(this@OnlineActivity, R.color.bg_cover_ph))
    }

    private class SrcVH(
        v: View, val title: TextView, val sub: TextView,
        val sw: SwitchCompat, val del: ImageButton, val browse: TextView,
    ) : RecyclerView.ViewHolder(v)

    private class EntryVH(v: View, val title: TextView, val sub: TextView) : RecyclerView.ViewHolder(v)

    private class MoreVH(val view: TextView) : RecyclerView.ViewHolder(view)

    private class BkVH(
        v: View, val cover: ImageView, val title: TextView, val sub: TextView,
    ) : RecyclerView.ViewHolder(v)

    private class ChVH(v: View, val title: TextView, val sub: TextView) : RecyclerView.ViewHolder(v)

    private class ToolsVH(
        v: View, val all: TextView, val missing: TextView, val stop: TextView,
        val follow: TextView,
    ) : RecyclerView.ViewHolder(v)

    private class InfoVH(val view: TextView) : RecyclerView.ViewHolder(view)
}

/** 搜索结果的封面缩略图：内存 LRU + OkHttp，失败就静默留在占位色块。 */
private object OnlineCover {
    private val cache = LruCache<String, Bitmap>(60)

    suspend fun load(url: String): Bitmap? {
        cache.get(url)?.let { return it }
        return try {
            val bytes = HttpFetcher(HttpFetcher.defaultClient()).getBytes(url)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            cache.put(url, bmp)
            bmp
        } catch (_: Throwable) {
            null
        }
    }
}

/** 让 `FrameLayout` 在需要时也能当占位容器用（避免未使用导入告警）。 */
