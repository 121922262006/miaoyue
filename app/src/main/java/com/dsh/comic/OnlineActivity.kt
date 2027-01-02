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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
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
import com.dsh.comic.source.ImageProbe
import com.dsh.comic.source.Json
import com.dsh.comic.source.RepoClient
import com.dsh.comic.source.SourceImportPlanner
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

    internal companion object {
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

        /** 详情页状态栏文案（纯函数，便于单测）：无章节不挂计数；缓存为 0 时不堆「已缓存 0 章」。 */
        internal fun detailStatus(chapterCount: Int, cachedCount: Int): String = when {
            chapterCount <= 0 -> "暂无章节"
            cachedCount <= 0 -> "$chapterCount 章 · 点一章即抓图入库"
            else -> "$chapterCount 章 · 已缓存 $cachedCount 章 · 点一章即抓图入库"
        }

        /** 详情页标题：书名优先，空着退源名；两者都空兜底「未命名」，避免标题栏空着。 */
        internal fun detailTitle(bookName: String, sourceName: String): String =
            listOf(bookName, sourceName).firstOrNull { it.isNotBlank() }?.trim() ?: "未命名"
    }

    private enum class Mode { SOURCES, RESULTS, DETAIL, EXPLORE }

    /** 从文件导入书源 JSON（SAF）。只在会话内读一次，不申请持久化权限。 */
    private val importFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val loader = Feedback.loading(this, "正在读取书源文件…")
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
            }
            loader.dismiss()
            if (text.isNullOrBlank()) {
                Feedback.err(this@OnlineActivity, "读取失败：文件为空或不可读", 20)
            } else {
                acceptImport(text)
            }
        }
    }

    private sealed class Row {
        class Src(val s: ComicSource) : Row()
        class Bk(val s: ComicSource, val b: Book) : Row()
        class Ch(val s: ComicSource, val b: Book, val c: Chapter) : Row()
        class Tools(val s: ComicSource, val b: Book, val total: Int, val cached: Int) : Row()

        /** 详情页书籍信息头部卡（R128：封面 + 标题 + 按开关拆行的元信息 + 可展开简介）。 */
        class BookHead(val model: OnlineDetailHeaderSpec.HeaderModel) : Row()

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

    /** 是否有一次 `loadExplore` 正在飞 —— 防「加载下一页」连点导致的同一页重复追加。 */
    private var exploreLoading = false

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
        // 从「发现 → 搜漫画」点结果进来时，**直接打开那本书的详情**，
        // 而不是回到源列表让用户再搜一遍（参数由 Pages.buildComicSearch 写入）。
        val sid = intent.getStringExtra(OnlineIntent.EXTRA_SOURCE_ID)
        val bjson = intent.getStringExtra(OnlineIntent.EXTRA_BOOK_JSON)
        val src = sid?.let { id -> SourceStore.list(this).find { it.id == id } }
        val book = bjson?.let { Json.decodeMap(it)?.let(Book::fromJson) }
        when {
            src != null && book != null -> openBook(src, book)
            // 只带了 sourceId（发现页「常用书源」点进来）：直接进该源的发现浏览
            src != null -> openExplore(src)
            else -> showSources()
        }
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

    /**
     * 一屏一层地往回退。全项目只有「顶栏返回按钮」和「系统返回手势」两处触发，
     * 两条入口共用本函数即可保证行为一致。
     */
    private fun goBack() {
        when (mode) {
            Mode.SOURCES -> finish()
            Mode.DETAIL -> if (detailFromExplore && exploreEntry != null) backToExplore() else backToResults()
            Mode.RESULTS -> showSources()
            Mode.EXPLORE -> if (exploreEntry != null) showExploreEntries() else showSources()
        }
    }

    /**
     * Android 13 起 `onBackPressed` 已废弃，但本项目**不引 androidx.activity**（见
     * RemoteActivity 顶部同一段说明），因此这里继续覆写它，只做转发。
     * 告警名是 `OVERRIDE_DEPRECATION`（不是 `DEPRECATION`：后者管的是"调用"已废弃 API，
     * 这里管的是"覆写"已废弃成员）。
     */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = goBack()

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

    /**
     * 载入某个分类的第 [page] 页；[append] = true 表示「加载更多」追加。
     *
     * ⚠ **有 in-flight 守卫**（补）：`append=true` 时没有加载遮罩，
     * 而 `explorePage` 要等请求成功才更新 —— 用户快速双击「加载下一页」会用
     * 同一个 `explorePage+1` 发两次请求，两次都 `rows.removeAll{More}` 后追加，
     * 结果是**同一页的书出现两遍**、后面分页全乱。用 [exploreLoading] 挡住重复请求。
     */
    private fun loadExplore(
        src: ComicSource,
        entry: Pair<String, String>,
        page: Int,
        append: Boolean,
        nextUrl: String? = null,
    ) {
        if (exploreLoading) return
        exploreLoading = true
        val loader = if (append) null else Feedback.loading(this, "正在读取「${entry.first}」…")
        lifecycleScope.launch {
            try {
                loadExploreInner(src, entry, page, append, nextUrl, loader)
            } finally {
                // 无论成功/失败/取消都要复位，否则一次失败会让「加载下一页」永久失效
                exploreLoading = false
            }
        }
    }

    private suspend fun loadExploreInner(
        src: ComicSource,
        entry: Pair<String, String>,
        page: Int,
        append: Boolean,
        nextUrl: String?,
        loader: Feedback.Loading?,
    ) {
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
            return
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

    /** 还能不能继续翻页：要么源给了 UrlNext，要么入口 URL 带 `{{page}}` 模板；且尚未到底。 */
    private fun exploreCanLoadMore(): Boolean =
        !exploreExhausted && (exploreNext != null || (exploreEntry?.second?.contains("{{page}}") == true))

    /** 从详情回到上一个搜索结果页（而不是把结果丢掉回书源列表）。 */
    private fun backToResults() {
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
        bar.addView(topBarButton("返回") { goBack() })
        titleView = TextView(this).apply {
            text = "在线漫画"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(UiKit.cTitle(this@OnlineActivity))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(6), 0, dp(6), 0)
        }
        bar.addView(titleView)
        subsBtn = topBarButton("订阅") { subsDialog() }
        bar.addView(subsBtn)
        bar.addView(topBarButton("导入") { importDialog() })
        healthBtn = topBarButton("体检") { healthCheck() }
        bar.addView(healthBtn)
        manageBtn = topBarButton("管理", last = true) { showSources() }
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
        searchBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) }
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
            gravity = Gravity.CENTER
            minimumHeight = dp(OnlineVisualSpec.BUTTON_MIN_H_DP)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(OnlineVisualSpec.BUTTON_RADIUS_DP).toFloat()
                setColor(ContextCompat.getColor(this@OnlineActivity, R.color.accent_soft))
            }
            setPadding(
                dp(OnlineVisualSpec.BUTTON_H_PAD_DP), dp(OnlineVisualSpec.BUTTON_V_PAD_DP),
                dp(OnlineVisualSpec.BUTTON_H_PAD_DP), dp(OnlineVisualSpec.BUTTON_V_PAD_DP),
            )
            isClickable = true
            setOnClickListener { Feedback.pressEffect(this); onClick() }
        }

    /** 顶栏紧凑胶囊：内边距收窄给标题让位，相邻留 4dp 间距避免胶囊贴在一起。 */
    private fun topBarButton(label: String, last: Boolean = false, onClick: () -> Unit): TextView =
        textButton(label, onClick).apply {
            setPadding(
                dp(OnlineVisualSpec.TOP_BAR_BUTTON_H_PAD_DP), dp(OnlineVisualSpec.BUTTON_V_PAD_DP),
                dp(OnlineVisualSpec.TOP_BAR_BUTTON_H_PAD_DP), dp(OnlineVisualSpec.BUTTON_V_PAD_DP),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(if (last) 0 else OnlineVisualSpec.TOP_BAR_SPACING_DP) }
        }

    private fun iconButton(res: Int, tint: Int, desc: String = "", onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(res)
            background = null
            setColorFilter(ContextCompat.getColor(this@OnlineActivity, tint))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            // 图标按钮没有文字：描述缺失时 TalkBack 只会念"未加标签的按钮"
            if (desc.isNotEmpty()) contentDescription = desc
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
                    "喵阅自己不带任何书源。导入你自己的书源 JSON（粘贴、文件或网址），\n" +
                        "就能搜书、按章抓图，抓下来的章节会存进书架，断网也能看。",
                    "导入书源", R.drawable.ic_download
                ) { importDialog() }
            )
        }
    }

    private fun importDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val et = EditText(this).apply {
            setHint("粘贴书源 JSON、网址或 GitHub/Gitee 仓库地址")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minLines = 5
            gravity = Gravity.TOP
        }
        val pick = TextView(this).apply {
            text = "从文件选（.json / .txt）"
            textSize = 14f
            setTextColor(UiKit.cTitle(this@OnlineActivity))
            setPadding(0, dp(14), 0, dp(8))
            setOnClickListener {
                filePickDialog?.dismiss()
                importFile.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }
        val help = TextView(this).apply {
            text = "不知道格式？看支持的格式与示例"
            textSize = 12f
            setTextColor(UiKit.cValue(this@OnlineActivity))
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { formatHelpDialog() }
        }
        val recent = SourceStore.recentImports(this)
        if (recent.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "最近导入（点击重试）"
                textSize = 12f
                setTextColor(UiKit.cValue(this@OnlineActivity))
                setPadding(0, dp(10), 0, dp(2))
            })
            recent.forEach { url ->
                box.addView(TextView(this).apply {
                    text = url
                    textSize = 12f
                    setTextColor(UiKit.cTitle(this@OnlineActivity))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setPadding(0, dp(6), 0, dp(2))
                    setOnClickListener {
                        filePickDialog?.dismiss()
                        acceptImport(url)
                    }
                })
            }
        }
        box.addView(et); box.addView(pick); box.addView(help)
        filePickDialog = AlertDialog.Builder(this)
            .setTitle("导入书源")
            .setView(box)
            .setPositiveButton("导入") { _, _ -> acceptImport(et.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private var filePickDialog: AlertDialog? = null

    /** 导入格式说明：把「支持什么 / 不支持什么」写在用户看得到的地方。 */
    private fun formatHelpDialog() {
        AlertDialog.Builder(this)
            .setTitle("书源格式")
            .setMessage(
                "自动识别这些输入：\n" +
                    "· 喵阅书源 JSON：单源、源数组或 {\"sources\":[…]}\n" +
                    "· legado / 皮皮喵平铺书源（ruleSearchUrl、bookSourceName 等）\n" +
                    "· 明文 store.json / 社区源列表 JSON\n" +
                    "· 网址：json 直链、GitHub/Gitee 仓库地址\n\n" +
                    "不支持：\n" +
                    "· Mihon / Tachiyomi 的 APK 扩展——那是代码不是 JSON，不能当书源导入\n" +
                    "· 复杂登录/验证码/JS 脚本、加密的 store.json\n" +
                    "· 未映射的字段会标「仅部分支持」，不会静默丢弃\n\n" +
                    "喵阅不预置、不分发任何书源；导入的只是你自己的文件。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    /** R39：统一入口——先按文本/网址自动分流，识别失败给原因与示例。 */
    private fun acceptImport(text: String) {
        val raw = text.trim().removePrefix("\uFEFF").trim()
        if (raw.isEmpty()) {
            Feedback.warn(this, "先粘贴书源 JSON、网址或仓库地址", 20)
            return
        }
        if (raw.length > 20 * 1024 * 1024) {
            Feedback.err(this, "内容太大了（超过 20 MB），请确认这是书源/仓库索引而不是别的文件", 28)
            return
        }
        if (SourceImportPlanner.looksLikeUrl(raw)) {
            val decision = SourceImportPlanner.classifyUrl(raw)
            if (decision.kind == SourceImportPlanner.UrlKind.INVALID) {
                Feedback.err(this, decision.error ?: "地址无效", 28)
                return
            }
            acceptUrlImport(decision)
            return
        }
        acceptTextImport(raw, sourceUrl = null)
    }

    private fun acceptUrlImport(decision: SourceImportPlanner.UrlDecision) {
        val loader = Feedback.loading(this, "正在识别并下载…")
        lifecycleScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    if (decision.kind == SourceImportPlanner.UrlKind.REPO_ADDRESS) {
                        val fetcher = HttpFetcher(HttpFetcher.defaultClient())
                        val bundle = RepoClient(fetcher).subscribe(decision.url)
                        SourceImportPlanner.fromParsed(bundle.sources, SourceImportPlanner.Kind.SOURCE_LIST)
                    } else {
                        val text = fetchImportText(decision.url)
                        SourceImportPlanner.analyzeText(text)
                    }
                }
            }
            loader.dismiss()
            outcome.onSuccess { plan ->
                if (plan.isMihonRepo) {
                    onMihonRepoUrl(decision.url, plan)
                } else {
                    finishImportPlan(plan, sourceUrl = decision.url)
                }
            }.onFailure { e ->
                Feedback.err(this@OnlineActivity, "导入失败：${e.message ?: e.javaClass.simpleName}", 30)
            }
        }
    }

    private suspend fun fetchImportText(url: String): String {
        var last: Throwable? = null
        for (cand in SourceImportPlanner.fetchCandidates(url)) {
            try {
                return HttpFetcher(HttpFetcher.defaultClient()).getString(cand)
            } catch (t: Throwable) {
                last = t
            }
        }
        throw last ?: IllegalStateException("下载失败")
    }

    /** 公开版不内置扩展仓库：Mihon 索引只提示正确入口。 */
    private fun onMihonRepoUrl(url: String, plan: SourceImportPlanner.Plan) {
        Feedback.err(
            this,
            "这是 Mihon 扩展仓库索引（里面是 APK 扩展，不是书源）。请到「Mihon 扩展」页面手动导入扩展 APK。",
            30,
        )
    }

    private fun acceptTextImport(raw: String, sourceUrl: String?) {
        val loader = Feedback.loading(this, "正在识别书源…")
        lifecycleScope.launch {
            val plan = withContext(Dispatchers.IO) { SourceImportPlanner.analyzeText(raw) }
            if (plan.isMihonRepo) {
                loader.dismiss()
                onMihonRepoUrl(sourceUrl ?: "", plan)
                return@launch
            }
            finishImportPlan(plan, sourceUrl)
        }
    }

    private fun finishImportPlan(plan: SourceImportPlanner.Plan, sourceUrl: String?) {
        val loader = Feedback.loading(this, "正在写入书源…")
        lifecycleScope.launch {
            if (plan.items.isEmpty()) {
                loader.dismiss()
                val msg = buildString {
                    append(plan.error ?: "没解析出可用的书源")
                    if (plan.rejected.isNotEmpty()) {
                        append("\n\n不兼容：\n")
                        append(plan.rejected.take(5).joinToString("\n"))
                        if (plan.rejected.size > 5) append("\n…等 ${plan.rejected.size} 个")
                    }
                }
                Feedback.err(this@OnlineActivity, msg, 32)
                return@launch
            }
            val report = withContext(Dispatchers.IO) {
                SourceStore.addWithReport(this@OnlineActivity, plan.items.map { it.source })
            }
            if (sourceUrl != null) withContext(Dispatchers.IO) { SourceStore.rememberImport(this@OnlineActivity, sourceUrl) }
            loader.dismiss()
            showSources()
            val summary = "新增 ${report.added} · 更新 ${report.updated} · 跳过 ${report.skipped} · 不支持 ${plan.rejected.size}"
            val partial = plan.partialItems
            if (partial.isEmpty() && plan.rejected.isEmpty()) {
                Feedback.ok(this@OnlineActivity, "导入完成：$summary", 26)
            } else {
                val details = buildString {
                    append(summary)
                    if (partial.isNotEmpty()) {
                        append("\n\n仅部分支持 ${partial.size} 个：")
                        partial.take(6).forEach { p ->
                            val fields = (p.unsupportedFields + p.missingCore).distinct()
                            append("\n· ${p.source.name.ifBlank { p.source.id }}")
                            if (fields.isNotEmpty()) append("：未映射/缺少 ${fields.joinToString("、")}")
                        }
                        if (partial.size > 6) append("\n…等 ${partial.size} 个")
                    }
                    if (plan.rejected.isNotEmpty()) {
                        append("\n\n不支持 ${plan.rejected.size} 个：")
                        append("\n" + plan.rejected.take(6).joinToString("\n"))
                        if (plan.rejected.size > 6) append("\n…等 ${plan.rejected.size} 个")
                    }
                }
                AlertDialog.Builder(this@OnlineActivity)
                    .setTitle("导入结果")
                    .setMessage(details)
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }
    }

    // ================= 搜索 =================

    private fun doSearch(key: String) {
        if (key.isEmpty()) {
            Feedback.warn(this, "先输入要搜的书名", 20)
            return
        }
        // R67：常用书源优先 —— 置顶 / 用过的源排在前面，结果列表先出现它们
        val srcs = DiscoverSearchModel.planSearch(
            SourceStore.enabled(this),
            CommonSourceStore.usageMap(this),
            CommonSourceStore.pinned(this),
        ).let { it.common + it.normal }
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
            val gate = Semaphore(Prefs.searchConcurrency(this@OnlineActivity))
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
            finishTask(failed.get(), srcs.size, errs.toList(), key)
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
                    "诊断某源首图（Range 探针：带 / 不带 Referer 各探一次）",
                )
            ) { _, which ->
                when (which) {
                    0 -> runHealthCheck(srcs, key, quick = false)
                    1 -> runHealthCheck(srcs, key, quick = true)
                    2 -> askHealthKeyword()
                    else -> pickSourceForImageProbe(srcs, key)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // R74 / B-05：网络诊断探针（图片级）—— 选一个源，用体检查询词解析出首图，再发 Range 0-31 双探

    private fun pickSourceForImageProbe(srcs: List<ComicSource>, key: String) {
        val names = srcs.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("诊断哪个源的首图")
            .setItems(names) { _, i -> runImageProbe(srcs[i], key) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runImageProbe(s: ComicSource, key: String) {
        if (taskJob?.isActive == true) {
            Feedback.warn(this, "当前有任务在跑，先停下再诊断", 20)
            return
        }
        Feedback.warn(this, "正在诊断「${s.name}」首图…", 20)
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                val target = try {
                    withTimeout(PROBE_TIMEOUT_MS) { SourceEngine.firstImageTarget(s, key) }
                } catch (e: Exception) {
                    null
                }
                if (target == null) {
                    "「${s.name}」拿不到首图地址（搜索「$key」/ 详情 / 取图规则没给出图片，或该源目录为空）"
                } else {
                    val report = try {
                        withTimeout(PROBE_TIMEOUT_MS) { ImageProbe.run(target.url, target.headers) }
                    } catch (e: Exception) {
                        null
                    }
                    if (report == null) {
                        "首图地址：${target.url}\n探测超时（${PROBE_TIMEOUT_MS / 1000}s）"
                    } else {
                        // R74 / B-05：每次诊断都写 FailureLog（area=probe），可访问与防盗链也留痕，便于对照
                        runCatching { FailureLog.record(this@OnlineActivity, ImageProbe.AREA, report.logLine) }
                        "书：${target.bookName} · ${target.chapterTitle}\n" + report.text
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            AlertDialog.Builder(this@OnlineActivity)
                .setTitle("首图诊断 · ${s.name}")
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show()
        }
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
        // 网络到不了而**没被判定**的源（见 SourceEngine.Probe.unreachable）：既不禁用也不计失败
        val unreachable = AtomicInteger(0)
        val deadIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        val deadNotes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val reports = java.util.Collections.synchronizedList(mutableListOf<SourceStore.ProbeReport>())

        taskJob = lifecycleScope.launch {
            // 深度体检每个源要发 3~4 个请求，并发压低一点，对源站友好
            val gate = Semaphore(if (quick) Prefs.searchConcurrency(this@OnlineActivity) else HEALTH_DEEP_CONCURRENCY)
            val jobs = srcs.map { s ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        val probe = try {
                            withTimeout(PROBE_TIMEOUT_MS) { SourceEngine.probe(s, key, quick = quick) }
                        } catch (e: Exception) {
                            // 整体超时同样是「没测出来」，不是「源坏了」→ 标 unreachable，后续会跳过
                            SourceEngine.Probe(0, if (quick) 1 else 3, "超时：${e.shortMessage()}", true)
                        }
                        reports.add(SourceStore.ProbeReport(s.id, probe.score, probe.total, probe.note))
                        if (probe.unreachable) {
                            // 网络到不了 → **跳过**，既不禁用也不算失败。
                            // 否则在断网/飞机模式下点一次体检，整个源库会被永久禁用。
                            unreachable.incrementAndGet()
                        } else if (probe.score == 0) {
                            deadIds.add(s.id)
                            deadNotes.add("${s.name}：${probe.note}")
                        } else if (probe.score == probe.total) {
                            full.incrementAndGet()
                        } else {
                            partial.incrementAndGet()
                        }
                        withContext(Dispatchers.Main) {
                            done.incrementAndGet()
                            status.text = "体检 ${done.get()}/$total · 正常 ${full.get()} · 部分 ${partial.get()} · " +
                                "失败 ${deadIds.size}" +
                                if (unreachable.get() > 0) " · 跳过（网络）${unreachable.get()}" else ""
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
                finishTask(deadIds.size, total, emptyList(), "")
                val modeLabel = if (quick) "快速体检" else "深度体检"
                AlertDialog.Builder(this@OnlineActivity)
                    .setTitle("${modeLabel}完成")
                    .setMessage(
                        "$total 个源：\n" +
                            "· 完全可用 ${full.get()} 个\n" +
                            "· 部分可用 ${partial.get()} 个（搜索能出结果，但目录/取图有问题）\n" +
                            "· 失败 ${deadIds.size} 个（已自动禁用，可在书源管理里重新启用）\n" +
                            (if (unreachable.get() > 0)
                                "· 跳过 ${unreachable.get()} 个（网络到不了，没有禁用；连上网再体检一次）\n"
                            else "") +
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
        // 体检 / 检查更新这两类任务**中途停下时没有可用的结果列表**
        // （rows 被 startTask 清空了，只填了一半）—— 原来只复位按钮和标题，
        // 于是界面停在"空的结果页"上，看起来像坏了，得再按一次返回才回书源列表。
        // 这里直接回到书源列表（搜索结果页不受影响：它是 `「x」的结果`，不会命中下面这些标题）。
        val wasTaskTitle = titleView.text in setOf("体检中", "快速体检中", "深度体检中", "检查订阅更新")
        if (wasTaskTitle) {
            showSources()
            // showSources 会把 status 重置成书源统计，这里再补一句"刚才是被停掉的"，
            // 否则用户会以为体检自己没了。
            status.text = status.text.toString() + " ·（体检已停止）"
            return
        }
        status.text = status.text.toString() + " ·（已停止）"
    }

    /**
     * 一轮搜索/体检结束后的收尾。
     *
     * ⚠ 这里的"找到几条"用 [rows] 里实际的 [Row.Bk] 计数（`found`），
     * 而**不是**调用方累加的 `hits` —— 探针命中数和最终渲染出的条目数
     * 可能因为去重/过滤而不等，界面上显示的必须是用户真能看到的那一个。
     * （原来签名里传了 `hits` 但函数体从不读它， 清掉。）
     */
    private fun finishTask(failed: Int, total: Int, errs: List<String>, keyword: String) {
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
            getString(R.string.source_mirror_menu),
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
                        if (s.hasSensitiveCredential()) {
                            Feedback.warn(this, "已复制「${s.name}」的 JSON；可能含 Cookie/请求头等敏感信息，请勿随意分享", 20)
                        } else {
                            Feedback.ok(this, "已复制「${s.name}」的 JSON", 20)
                        }
                    }
                    2 -> shareText("喵阅书源 · ${s.name}", SourceStore.exportJson(this, listOf(s)))
                    3 -> exportAllDialog(all)
                    4 -> showMirrorDialog(s)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * R60 / B-03：镜像与钉住。主域不可达时自动按镜像顺序切换；钉住后只用选中的基址、
     * 不再自动切；设置在源 JSON 快照里持久化，重启保持。
     */
    private fun showMirrorDialog(s: ComicSource) {
        val bases = com.dsh.comic.source.MirrorFailover.knownBases(s.url, s.mirrors)
        val primary = com.dsh.comic.source.MirrorFailover.normalizeBase(s.url)
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        val status = if (s.pinnedMirror.isEmpty()) getString(R.string.source_mirror_status_auto)
        else getString(R.string.source_mirror_pinned, s.pinnedMirror)
        items.add(getString(R.string.source_mirror_auto) + " · $status")
        actions.add {
            SourceStore.setMirrors(this, s.id, s.mirrors, "")
            Feedback.ok(this, getString(R.string.source_mirror_saved), 18)
            showMirrorDialog(s.copyForUi())
        }
        for (b in bases) {
            val label = if (b == primary) getString(R.string.source_mirror_pin_primary, b)
            else getString(R.string.source_mirror_pin_mirror, b)
            val mark = if (s.pinnedMirror == b) " ✓" else ""
            items.add(label + mark)
            actions.add {
                SourceStore.setMirrors(this, s.id, s.mirrors, b)
                Feedback.ok(this, getString(R.string.source_mirror_saved), 18)
                showMirrorDialog(s.copyForUi())
            }
        }
        items.add(getString(R.string.source_mirror_edit))
        actions.add { editMirrorsDialog(s) }
        if (s.mirrors.isEmpty()) items.add(1, getString(R.string.source_mirror_none))
        if (s.mirrors.isEmpty()) actions.add(1) { editMirrorsDialog(s) }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.source_mirror_title))
            .setItems(items.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 重新读一份最新源对象给弹窗刷新用（写入后内存里的 s 是旧对象）。 */
    private fun ComicSource.copyForUi(): ComicSource =
        SourceStore.list(this@OnlineActivity).firstOrNull { it.id == id } ?: this

    private fun editMirrorsDialog(s: ComicSource) {
        val et = EditText(this).apply {
            hint = getString(R.string.source_mirror_edit_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setText(s.mirrors.joinToString("\n"))
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.source_mirror_edit))
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val lines = et.text.toString().split('\n', ',', ' ', '，').map { it.trim() }.filter { it.isNotEmpty() }
                SourceStore.setMirrors(this, s.id, lines, s.pinnedMirror)
                Feedback.ok(this, getString(R.string.source_mirror_saved), 18)
                showMirrorDialog(s.copyForUi())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 导出全部：给出条数/大小，然后复制或分享。 */
    private fun exportAllDialog(all: List<ComicSource>) {
        val json = SourceStore.exportJson(this, all)
        val sizeBytes = json.toByteArray(Charsets.UTF_8).size.toLong()
        AlertDialog.Builder(this)
            .setTitle("导出全部书源")
            .setMessage(
                "${all.size} 个源，约 ${Fmt.bytes(sizeBytes)}。\n" +
                    "导出的是你自己设备上的源，喵阅不内置也不代发任何源。\n" +
                    "JSON 可能包含 Cookie/请求头等自定义配置，对外分享前请先检查。"
            )
            .setPositiveButton("复制到剪贴板") { _, _ ->
                copyToClipboard(json)
                Feedback.ok(this, "已复制 ${all.size} 个源（${Fmt.bytes(sizeBytes)}）", 24)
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
     * 拉一个订阅并合并进书源（**交互式**：自带加载遮罩，失败弹错）。
     *
     * [force] = false 时先比 `meta.ruleVersion`（只拉几 KB），版本没涨就不拉全量——
     * 这就是「增量更新」的成本控制点。
     */
    private fun fetchSub(input: String, force: Boolean, onDone: ((String) -> Unit)? = null) {
        val loader = Feedback.loading(this, "正在读取订阅…")
        lifecycleScope.launch {
            val line = fetchSubCore(input, force, loader)
            loader.dismiss()
            if (line.startsWith("✗")) {
                Feedback.err(this@OnlineActivity, "订阅失败：${line.removePrefix("✗")}", 24)
            } else {
                showSources()
                Feedback.ok(this@OnlineActivity, line, 24)
            }
            onDone?.invoke(line)
        }
    }

    /**
     * 静默版：不弹加载遮罩、不弹反馈，只返回一行结果 —— 给「检查更新」串行 await 用。
     *
     * 原来 checkUpdates 在循环里直接调 [fetchSub]，而后者内部**自己 launch**
     * 一个游离协程 ⇒ 循环没有任何挂起点、瞬间跑完，弹窗读的还是空 summary，
     * 无论有多少订阅都显示「没有可更新的订阅」。改成 suspend 才能真的等。
     */
    private suspend fun fetchSubQuiet(input: String, force: Boolean): String =
        fetchSubCore(input, force, null)

    /**
     * 订阅合并的**核心**（无 UI 壳）：返回一行给人看的结果。
     * 成功形如 `repo：12 个源（新增 3，明文，v42）`；失败以 `✗` 开头。
     */
    private suspend fun fetchSubCore(
        input: String,
        force: Boolean,
        loader: Feedback.Loading?,
    ): String = try {
        val client = repoClient()
        val remote = withContext(Dispatchers.IO) { client.fetchMeta(input) }
        val local = SourceSubs.all(this@OnlineActivity)[input] ?: -1L
        if (!force && remote.ruleVersion in 1..local) {
            "$input：已是最新（v$local）"
        } else {
            loader?.setText("正在拉取源列表…")
            val bundle = withContext(Dispatchers.IO) { client.subscribe(input) }
            loader?.setText("正在合并 ${bundle.sources.size} 个源…")
            val added = withContext(Dispatchers.IO) {
                SourceStore.add(this@OnlineActivity, bundle.sources)
            }
            val track = when (bundle.track) {
                "A" -> "明文"
                else -> bundle.track ?: "?"
            }
            SourceSubs.set(this@OnlineActivity, input, bundle.meta.ruleVersion)
            "$input：${bundle.sources.size} 个源（新增 $added，$track，v${bundle.meta.ruleVersion}）"
        }
    } catch (e: Exception) {
        "✗${e.message?.take(120) ?: e.javaClass.simpleName}"
    }

    private fun updateOne(repo: String) = fetchSub(repo, force = true)

    private fun checkUpdates(repos: List<String>) {
        if (repos.isEmpty()) return
        startTask("检查订阅更新", repos.size)
        val report = java.util.Collections.synchronizedList(mutableListOf<SubscriptionReport.Line>())
        val done = AtomicInteger(0)
        taskJob = lifecycleScope.launch {
            for (repo in repos) {
                // ★ 必须 await：fetchSubQuiet 是 suspend，这里才真的"一个一个等结果"。
                val line = fetchSubQuiet(repo, force = false)
                report.add(SubscriptionReport.parse(repo, line))
                done.incrementAndGet()
                status.text = "检查更新 ${done.get()}/${repos.size}"
            }
            runCatching { showSources() }   // 有实际更新时，源列表要跟着刷新
            finishTask(0, repos.size, emptyList(), "")
            AlertDialog.Builder(this@OnlineActivity)
                .setTitle("订阅更新结果")
                .setMessage(SubscriptionReport.format(report).ifEmpty { "没有可更新的订阅" })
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
        titleView.text = detailTitle(book.name, s.name)
        manageBtn.visibility = View.GONE
        healthBtn.visibility = View.GONE
        subsBtn.visibility = View.GONE
        searchRow.visibility = View.GONE
        cachedOrigins = ComicCache.list(this).map { it.originUri }.toHashSet()
        rows.clear()
        val cachedCount = chapters.count { SourceEngine.originOf(s, it.url) in cachedOrigins }
        // 详情页展示项可配（设置 → 详情页展示）：默认全显，关掉的字段不参与头部元信息展示
        val head = OnlineDetailHeaderSpec.build(
            bookName = book.name,
            author = book.author,
            kind = book.kind,
            lastChapter = book.lastChapter,
            updateTime = book.updateTime,
            sourceName = s.name,
            coverUrl = book.coverUrl,
            introduce = book.introduce,
            showAuthor = Prefs.detailFieldVisible(this, Prefs.DETAIL_AUTHOR),
            showKind = Prefs.detailFieldVisible(this, Prefs.DETAIL_KIND),
            showLast = Prefs.detailFieldVisible(this, Prefs.DETAIL_LAST),
            showUpdate = Prefs.detailFieldVisible(this, Prefs.DETAIL_UPDATE),
            showSource = Prefs.detailFieldVisible(this, Prefs.DETAIL_SOURCE),
        )
        rows.add(Row.BookHead(head))
        rows.add(Row.Tools(s, book, chapters.size, cachedCount))
        if (chapters.isEmpty()) {
            rows.add(Row.Info("这个源没给出章节列表（chapterList 规则可能不适用）"))
        } else {
            chapters.forEach { rows.add(Row.Ch(s, book, it)) }
        }
        adapter.notifyDataSetChanged()
        status.text = detailStatus(chapters.size, cachedCount)
        emptyBox.visibility = View.GONE
    }

    /**
     * 「删除特定章节」：只删这一章的离线副本（每章是一条独立 Entry，用 origin 定位）。
     * 既不是整书删除，也不是删单页。删完重建详情行，「已缓存」标记与计数随之更新。
     */
    private fun confirmDeleteChapter(s: ComicSource, c: Chapter) {
        val origin = SourceEngine.originOf(s, c.url)
        if (origin !in cachedOrigins) return
        val title = c.title.ifEmpty { "第 ? 话" }
        AlertDialog.Builder(this)
            .setTitle("删除这一章的缓存？")
            .setMessage("将删除「$title」的离线副本（只删这一章）。\n\n原漫画/书源不受影响，之后可重新下载。")
            .setPositiveButton("删除") { _, _ ->
                val freed = ComicCache.removeByOrigin(this, origin)
                if (freed > 0) {
                    val b = detailBook
                    val chs = detailChapters
                    if (b != null && chs.isNotEmpty()) renderDetail(s, b, chs)
                    Feedback.ok(this, "已删除「$title」缓存，释放 ${ComicCompress.mb(freed)}", 20)
                } else {
                    Feedback.warn(this, "没找到「$title」的离线副本", 20)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ================= 批量下载 =================

    /** R64：在线书源详情页「选章下载」——多选弹窗，全选/只选未下载一键入队。 */
    private fun showDownloadPicker(s: ComicSource, book: Book) {
        val chapters = detailChapters
        if (chapters.isEmpty()) {
            Feedback.info(this, "这个源没有章节", 20)
            return
        }
        val items = chapters.map { c ->
            val done = SourceEngine.originOf(s, c.url) in cachedOrigins
            val bits = listOfNotNull(
                c.time.takeIf { it.isNotEmpty() },
                c.group.takeIf { it.isNotEmpty() },
                "已缓存".takeIf { done },
            )
            ChapterSelect.Item(
                key = c.url,
                title = c.title.ifEmpty { "第 ? 话" },
                subtitle = bits.joinToString(" · "),
                downloaded = done,
            )
        }
        ChapterSelectDialog.show(this, "${book.name.ifEmpty { "详情" }} · ${chapters.size} 章", items, 300) { chosen ->
            val keys = chosen.map { it.key }.toHashSet()
            val picked = chapters.filter { it.url in keys }
            if (picked.isNotEmpty()) enqueuePickedChapters(s, book, picked)
        }
    }

    /** 把用户明确勾选的章节直接入队（不再套章节跳过规则，尊重用户选择）。 */
    private fun enqueuePickedChapters(s: ComicSource, book: Book, chapters: List<Chapter>) {
        DownloadQueue.attach(this)
        val n = DownloadQueue.enqueue(s, book.name, chapters)
        CommonSourceStore.hit(this, s.id, 1)
        if (n > 0) {
            status.text = "已加入下载队列 $n 章"
            Feedback.ok(this, "已加入下载队列 $n 章，可在「缓存」页查看进度", 24)
        } else {
            status.text = "所选章节均已在下载队列中"
            Feedback.info(this, "所选章节均已在下载队列中", 20)
        }
    }

    /**
     * 批量抓章。
     *
     * **并发策略：同一个源串行、不同源并行**（[KeyedLimiter]，上限 3）。
     * 目标站基本都按 IP 限速/封禁，同源并发抓章是最容易被封的行为；
     * 单源禁止并发、最多 5 个源并行。章内取图本身已是串行（见 `SourceEngine.fetchChapter`）。
     *
     * 每章独立成败，失败不中断整批；期间可点「停止」。
     */
    private fun downloadChapters(
        s: ComicSource,
        book: Book,
        chapters: List<Chapter>,
        onlyMissing: Boolean,
    ) {
        // 先过「章节级跳过」（已读/重复/关键词；规则可在 Tools 行**长按**里调）。
        // 跳过规则只在"下载"路径生效——「阅读」单章不受影响，用户点开就是要看。
        val plan = ChapterSkip.plan(chapters, readChapterUrls(s, chapters), Prefs.chapterSkipRules(this))
        val todo = if (onlyMissing) {
            plan.todo.filter { SourceEngine.originOf(s, it.url) !in cachedOrigins }
        } else {
            plan.todo
        }
        val note = ChapterSkip.summary(plan)
        if (todo.isEmpty()) {
            val why = when {
                note.isNotEmpty() -> note
                onlyMissing -> "所有章节都已缓存"
                else -> "这个源没有章节"
            }
            Feedback.info(this, why, 20)
            return
        }
        // P1-⑪：改为投进**全局下载队列**（跨书排队、可取消/重试、退出页面继续跑）。
        // 队列内部同样是「同源串行、跨源并行」（KeyedLimiter），防封策略不变。
        DownloadQueue.attach(this)
        val n = DownloadQueue.enqueue(s, book.name, todo)
        status.text = "已加入下载队列 $n 章" + if (note.isEmpty()) "" else "；$note"
        Feedback.ok(
            this,
            "已加入下载队列 $n 章" + (if (note.isEmpty()) "，可在「缓存」页查看进度" else "；$note"),
            24
        )
    }

    /**
     * 「已读」章节判据：该章**已缓存**，且本地进度读到了最后一页。
     *
     * 为什么不把"点开过"也算：点开看一眼就退出（进度还在第 1 页）不该让这一章
     * 永远从下载队列里消失——那是"跳过"最容易变成"丢章"的坑。
     */
    private fun readChapterUrls(s: ComicSource, chapters: List<Chapter>): Set<String> {
        val out = HashSet<String>()
        val entries = ComicCache.list(this).associateBy { it.originUri }
        for (c in chapters) {
            val e = entries[SourceEngine.originOf(s, c.url)] ?: continue
            if (e.pageCount <= 0) continue
            val key = ComicCache.toComic(this, e).key
            if (Prefs.lastPage(this, key) >= e.pageCount - 1) out.add(c.url)
        }
        return out
    }

    /**
     * 章节级跳过的设置：Tools 行长按进入。
     *
     * 放进对话框而不是常驻开关：这是"偶尔调一次"的策略项，
     * 但**必须能被发现**——否则用户只会觉得"怎么下载变少了"。
     */
    private fun showChapterSkipSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val cbRead = android.widget.CheckBox(this).apply {
            text = "跳过已读完的章节"
            isChecked = Prefs.chapterSkipRead(this@OnlineActivity)
        }
        val cbDup = android.widget.CheckBox(this).apply {
            text = "跳过重复章节（标题相同保留第一个）"
            isChecked = Prefs.chapterSkipDuplicate(this@OnlineActivity)
        }
        val etKw = android.widget.EditText(this).apply {
            hint = "过滤关键词（空格分隔，如：公告 番外 应援）"
            setText(Prefs.chapterFilterKeywords(this@OnlineActivity).joinToString(" "))
        }
        box.addView(cbRead)
        box.addView(cbDup)
        box.addView(etKw)
        AlertDialog.Builder(this)
            .setTitle("章节下载跳过")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                Prefs.setChapterSkipRead(this, cbRead.isChecked)
                Prefs.setChapterSkipDuplicate(this, cbDup.isChecked)
                Prefs.setChapterFilterKeywords(
                    this,
                    etKw.text.toString().split(' ', '　').filter { it.isNotBlank() }
                )
                Feedback.ok(this, "已保存；下次「下载全部」按新规则跳过", 20)
            }
            .setNegativeButton("取消", null)
            .show()
    }


    private fun openChapter(s: ComicSource, book: Book, c: Chapter) {
        val origin = SourceEngine.originOf(s, c.url)
        if (origin in cachedOrigins) {
            ComicCache.list(this).firstOrNull { it.originUri == origin }?.let { openCached(it, c) }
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
                    Feedback.ok(this@OnlineActivity, "已收进书架：${e.title}", 20)
                    openCached(e, c)
                }
            } catch (ex: Exception) {
                loader.dismiss()
                Feedback.err(this@OnlineActivity, "抓取失败：${ex.message}", 20)
            }
        }
    }

    /**
     * 打开一章（本地文件 → 阅读器）。
     *
     * 带上**整本目录 + 当前章位置 + 源信息**，阅读器才能在读到末尾时给出
     * 「上一章/下一章」过渡卡；不带也能读，只是没有过渡卡（从书架进的书就属于这种）。
     */
    private fun openCached(e: ComicCache.Entry, chapter: Chapter? = null) {
        val comic = ComicCache.toComic(this, e)
        val s = detailSource
        val idx = if (chapter != null) detailChapters.indexOfFirst { it.url == chapter.url } else -1
        startActivity(
            Intent(this, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_URI, comic.uri.toString())
                putExtra(ReaderActivity.EXTRA_TITLE, comic.title)
                putExtra(ReaderActivity.EXTRA_KIND, comic.kind.name)
                if (s != null && idx >= 0) {
                    putExtra(ReaderActivity.EXTRA_CH_JSON, ChapterNav.toJson(ChapterNav.fromChapters(detailChapters)))
                    putExtra(ReaderActivity.EXTRA_CH_INDEX, idx)
                    putExtra(ReaderActivity.EXTRA_SOURCE_ID, s.id)
                    putExtra(ReaderActivity.EXTRA_BOOK_NAME, detailBook?.name ?: "")
                }
            }
        )
    }

    // ================= 列表 =================

    private fun rowCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(ContextCompat.getColor(this@OnlineActivity, R.color.bg_row))
        setPadding(dp(14), dp(OnlineVisualSpec.ROW_V_PAD_DP), dp(10), dp(OnlineVisualSpec.ROW_V_PAD_DP))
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
            is Row.BookHead -> 7
            is Row.Info -> 3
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
                setLineSpacing(dp(OnlineVisualSpec.LINE_SPACING_EXTRA_DP).toFloat(), OnlineVisualSpec.LINE_SPACING_MULT)
            }
            val sub = TextView(this@OnlineActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(UiKit.cValue(this@OnlineActivity))
                setPadding(0, dp(OnlineVisualSpec.SUB_TOP_PAD_DP), 0, 0)
                setLineSpacing(dp(OnlineVisualSpec.LINE_SPACING_EXTRA_DP).toFloat(), OnlineVisualSpec.LINE_SPACING_MULT)
            }
            col.addView(title)
            col.addView(sub)

            return when (viewType) {
                0 -> {
                    // 书源行原来用的是 coverView（44×58 的封面位），但 bind 里
                    // **从来没有给它设过图** —— 483 个书源，每行左边挂着一个空色块，
                    // 看着像图挂了，还白占 54dp 宽。书源没有封面可显示，改成首字头像。
                    val avatar = sourceAvatar()
                    card.addView(avatar)
                    card.addView(col)
                    val browse = textButton("浏览") {}
                    browse.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    card.addView(browse)
                    val sw = UiKit.tintSwitch(this@OnlineActivity, SwitchCompat(this@OnlineActivity))
                    card.addView(sw)
                    val del = iconButton(R.drawable.ic_delete, R.color.icon_tint, "删除") {}
                    card.addView(del)
                    SrcVH(card, title, sub, sw, del, browse, avatar)
                }
                1 -> {
                    val cover = coverView()
                    card.addView(cover)
                    card.addView(col)
                    card.addView(iconButton(R.drawable.ic_chevron, R.color.icon_tint, "展开详情") {})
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
                        setPadding(0, dp(2), 0, dp(2))
                    }
                    val all = textButton("下载全部") {}
                    val missing = textButton("下载未读") {}
                    val pick = textButton("选章下载") {}
                    val stop = textButton("停止") {}
                    // 追更（P1-⑩）：详情页直接开关，比让用户去设置页找合理
                    val follow = textButton("追更") {}
                    // 继续阅读（2.6）：跨章连续滚动后一本书的停靠点是
                    // (章, 页)，不再是"第几页"。有书级进度才显示 —— 没有记录时
                    // 这个按钮不该出现，用户点章节列表就是明确的"我要从这章开始"。
                    val resume = textButton("继续读") {}
                    val toolBtns = listOf(resume, all, pick, missing, stop, follow)
                    toolBtns.forEachIndexed { i, b ->
                        bar.addView(b, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(OnlineVisualSpec.toolSpacingEndDp(i, toolBtns.size)) })
                    }
                    // R64：按钮变多后窄屏会挤掉，包一层横向滚动保持每个按钮可点
                    val hscroll = HorizontalScrollView(this@OnlineActivity).apply {
                        isHorizontalScrollBarEnabled = false
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        addView(bar)
                    }
                    card.addView(hscroll)
                    ToolsVH(card, all, missing, pick, stop, follow, resume)
                }
                5 -> {
                    // 发现页的分类入口：名称 + url + 箭头
                    card.addView(col)
                    card.addView(iconButton(R.drawable.ic_chevron, R.color.icon_tint, "进入") {})
                    EntryVH(card, title, sub)
                }
                6 -> {
                    val more = TextView(this@OnlineActivity).apply {
                        text = "加载下一页"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTextColor(ContextCompat.getColor(this@OnlineActivity, R.color.accent_deep))
                        gravity = Gravity.CENTER
                        minimumWidth = dp(OnlineVisualSpec.MORE_MIN_W_DP)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(OnlineVisualSpec.MORE_CORNER_DP).toFloat()
                            setColor(ContextCompat.getColor(this@OnlineActivity, R.color.bg_row))
                            setStroke(
                                dp(OnlineVisualSpec.MORE_STROKE_W_DP),
                                ContextCompat.getColor(this@OnlineActivity, R.color.hairline),
                            )
                        }
                        setPadding(
                            dp(OnlineVisualSpec.MORE_H_PAD_DP), dp(OnlineVisualSpec.MORE_V_PAD_DP),
                            dp(OnlineVisualSpec.MORE_H_PAD_DP), dp(OnlineVisualSpec.MORE_V_PAD_DP),
                        )
                        layoutParams = android.widget.FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER,
                        )
                        isClickable = true
                    }
                    val wrap = android.widget.FrameLayout(this@OnlineActivity).apply {
                        setPadding(0, dp(10), 0, dp(12))
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        addView(more)
                    }
                    MoreVH(more, wrap)
                }
                7 -> createBookHeadVH(card)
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
                    // 头像取名字前两个字（不带 🔒，那是标题的事）；名字为空时退到 id。
                    // 取两个而不是一个，理由见 sourceAvatar 的注释。
                    h.avatar.text = (r.s.name.trim().ifEmpty { r.s.id.trim() }).take(2)
                        .ifEmpty { "?" }
                    val bad = if (r.s.isUnhealthy) " · ⚠ 可能失效" else ""
                    val score = if (r.s.healthCheckedAt > 0) " · 可用 ${r.s.healthScore}/${r.s.healthTotal}" else ""
                    h.sub.text = (if (r.s.group.isNotEmpty()) "${r.s.group} · " else "") +
                        (r.s.url.ifEmpty { r.s.id }) + score + bad
                    // 只有配了 findUrl/exploreUrl 的源才有「发现页」可浏览
                    h.browse.visibility = if (SourceEngine.hasExplore(r.s)) View.VISIBLE else View.GONE
                    h.browse.setOnClickListener { openExplore(r.s) }
                    // 长按：导出 / 分享 / 锁定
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
                    h.itemView.setOnClickListener {
                        // R67：从在线漫画搜索结果点开详情同样计入常用书源（与发现页搜索同权重）
                        CommonSourceStore.hit(this@OnlineActivity, r.s.id, 2)
                        openBook(r.s, r.b)
                    }
                }
                is Row.Ch -> {
                    val h = holder as ChVH
                    h.title.text = r.c.title.ifEmpty { "第 ? 话" }
                    val done = SourceEngine.originOf(r.s, r.c.url) in cachedOrigins
                    val bits = listOfNotNull(
                        r.c.time.takeIf { it.isNotEmpty() },
                        r.c.group.takeIf { it.isNotEmpty() },
                        "已缓存（长按删）".takeIf { done },
                    )
                    h.sub.text = if (bits.isEmpty()) "点击抓取这一章" else bits.joinToString(" · ")
                    h.itemView.setOnClickListener { openChapter(r.s, r.b, r.c) }
                    // 已缓存章节：长按删除该章的离线副本（只删这一章，不影响其它章/整本）
                    h.itemView.setOnLongClickListener {
                        if (done) { confirmDeleteChapter(r.s, r.c); true } else false
                    }
                }
                is Row.Tools -> {
                    val h = holder as ToolsVH
                    val missing = (r.total - r.cached).coerceAtLeast(0)
                    h.all.text = "下载全部（${r.total}）"
                    h.missing.text = "下载未读（$missing）"
                    h.all.isEnabled = r.total > 0
                    h.missing.isEnabled = missing > 0
                    // 继续阅读（2.6）：书级进度 Prefs.lastPos(源id|书名)
                    // 指向哪一章就开哪一章；没记录 / 章号越界就藏起这个按钮。
                    //
                    // 复用会带着上一个 book 的可见性，所以**两个分支都要赋值**，
                    // 不能只在"有记录"时 setOnClickListener。
                    val pos = Prefs.lastPos(this@OnlineActivity, "${r.s.id}|${r.b.name}")
                    val ch = pos?.chIndex ?: -1
                    if (pos != null && ch in detailChapters.indices) {
                        h.resume.visibility = View.VISIBLE
                        h.resume.text = "继续读·${ch + 1}章"
                        h.resume.setOnClickListener { openChapter(r.s, r.b, detailChapters[ch]) }
                    } else {
                        h.resume.visibility = View.GONE
                        h.resume.setOnClickListener(null)
                    }
                    // 原来判的是 `downloadJob?.isActive`，而 downloadJob 的
                    // 唯一赋值点在 downloadChaptersInline（全项目无调用点，是死代码）
                    // ⇒ 这个按钮**永久灰着**，用户根本点不了。现在的下载都走全局队列，
                    // 所以要看"这个源在队列里还有没有活"。
                    h.stop.isEnabled = DownloadQueue.pendingCountOfSource(r.s.id) > 0
                    h.all.alpha = OnlineVisualSpec.enabledAlpha(h.all.isEnabled)
                    h.missing.alpha = OnlineVisualSpec.enabledAlpha(h.missing.isEnabled)
                    h.stop.alpha = OnlineVisualSpec.enabledAlpha(h.stop.isEnabled)
                    h.all.setOnClickListener {
                        downloadChapters(r.s, r.b, detailChapters, onlyMissing = false)
                        adapter.notifyDataSetChanged()
                    }
                    h.missing.setOnClickListener {
                        downloadChapters(r.s, r.b, detailChapters, onlyMissing = true)
                        adapter.notifyDataSetChanged()
                    }
                    h.pick.setOnClickListener { showDownloadPicker(r.s, r.b) }
                    h.stop.setOnClickListener {
                        // 只停**当前这个源**的排队任务。原来调 cancelAll 会把别的书一起停掉。
                        DownloadQueue.attach(this@OnlineActivity)
                        val n = DownloadQueue.cancelBySource(r.s.id)
                        status.text = if (n > 0) "已取消本源的 $n 个下载任务" else "本源没有在排队的下载"
                        adapter.notifyDataSetChanged()
                    }
                    // 长按这一行设置「章节级跳过」规则（已读/重复/关键词）
                    h.itemView.setOnLongClickListener {
                        showChapterSkipSettings()
                        true
                    }
                    val followed = Follow.isFollowed(this@OnlineActivity, r.s.id, r.b.bookUrl)
                    h.follow.text = if (followed) "✓ 已追更" else "追更"
                    h.follow.setOnClickListener {
                        Follow.toggle(
                            this@OnlineActivity, r.s.id, r.b.bookUrl, r.b.name,
                            r.b.coverUrl, r.total
                        )
                        // 这里原来调 `notifyDataSetChanged`。
                        // 追更只改**这一行**的按钮文字，却把整个章节列表（动辄上千行）
                        // 全部重新 onBind 一遍 —— 点一下"追更"卡半秒就是这个原因。
                        // 用 bindingAdapterPosition（点击时刻的位置）而不是 bind 时的
                        // `position`：中间列表可能已经变过，旧 position 会刷错行。
                        val p = holder.bindingAdapterPosition
                        if (p != RecyclerView.NO_POSITION) adapter.notifyItemChanged(p)
                        else adapter.notifyDataSetChanged()
                    }
                }
                is Row.BookHead -> {
                    val h = holder as BookHeadVH
                    val m = r.model
                    h.title.text = m.title
                    for (i in h.metaViews.indices) {
                        val tv = h.metaViews[i]
                        if (i < m.meta.size) {
                            val item = m.meta[i]
                            tv.text = item.displayText
                            tv.maxLines = if (item.singleLine) 1 else 2
                            tv.visibility = View.VISIBLE
                        } else {
                            tv.text = ""
                            tv.visibility = View.GONE
                        }
                    }
                    // 封面防复用串图：照搬 BkVH 的 tag 校验 + 先清图重置占位底口径
                    h.cover.tag = m.coverUrl
                    h.cover.setImageDrawable(null)
                    h.cover.setBackgroundColor(
                        ContextCompat.getColor(this@OnlineActivity, R.color.bg_cover_ph)
                    )
                    if (m.coverUrl.isNotEmpty()) {
                        lifecycleScope.launch {
                            val bmp = OnlineCover.load(m.coverUrl)
                            if (bmp != null && h.cover.tag == m.coverUrl) {
                                h.cover.setBackgroundColor(Color.TRANSPARENT)
                                h.cover.setImageBitmap(bmp)
                            }
                        }
                    }
                    h.introBox.visibility = if (m.showIntroduce) View.VISIBLE else View.GONE
                    if (m.showIntroduce) {
                        h.intro.text = m.introduce
                        applyIntroState(h, m.introduce, expanded = false)
                        h.introBox.setOnClickListener {
                            applyIntroState(h, m.introduce, expanded = !h.introExpanded)
                        }
                    } else {
                        h.intro.text = ""
                        h.introBox.setOnClickListener(null)
                    }
                    // 卡片其余区域不绑定整行点击；读屏摘要走标题与各行元信息
                    h.itemView.setOnClickListener(null)
                    h.itemView.setOnLongClickListener(null)
                }
                is Row.Info -> (holder as InfoVH).view.text = r.text
                is Row.Entry -> {
                    val h = holder as EntryVH
                    h.title.text = r.label
                    h.sub.text = "点开浏览"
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

    /** 构建详情页头部圆角卡：普通 LinearLayout / ImageView / TextView，不做 View 匿名子类化。 */
    private fun createBookHeadVH(card: LinearLayout): BookHeadVH {
        card.orientation = LinearLayout.VERTICAL
        card.gravity = Gravity.TOP
        card.background = ContextCompat.getDrawable(this@OnlineActivity, R.drawable.bg_card_round)
        card.setPadding(dp(12), dp(12), dp(12), dp(12))
        card.clipToOutline = true
        card.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            topMargin = dp(8)
            bottomMargin = dp(4)
        }

        val topRow = LinearLayout(this@OnlineActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val cover = ImageView(this@OnlineActivity).apply {
            layoutParams = LinearLayout.LayoutParams(
                dp(OnlineDetailHeaderSpec.COVER_WIDTH_DP),
                dp(OnlineDetailHeaderSpec.COVER_HEIGHT_DP),
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(ContextCompat.getColor(this@OnlineActivity, R.color.bg_cover_ph))
            UiKit.roundedOutline(this, dp(OnlineDetailHeaderSpec.COVER_RADIUS_DP).toFloat())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        topRow.addView(cover)

        val infoCol = LinearLayout(this@OnlineActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        val title = TextView(this@OnlineActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.cTitle(this@OnlineActivity))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(dp(OnlineVisualSpec.LINE_SPACING_EXTRA_DP).toFloat(), OnlineVisualSpec.LINE_SPACING_MULT)
        }
        val metaCol = LinearLayout(this@OnlineActivity).apply { orientation = LinearLayout.VERTICAL }
        val metaViews = List(5) {
            TextView(this@OnlineActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(UiKit.cValue(this@OnlineActivity))
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(dp(OnlineVisualSpec.LINE_SPACING_EXTRA_DP).toFloat(), OnlineVisualSpec.LINE_SPACING_MULT)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            }.also { metaCol.addView(it) }
        }
        infoCol.addView(title)
        infoCol.addView(metaCol)
        topRow.addView(infoCol)
        card.addView(topRow)

        val introBox = LinearLayout(this@OnlineActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val divider = View(this@OnlineActivity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(ContextCompat.getColor(this@OnlineActivity, R.color.divider))
        }
        val introLabel = TextView(this@OnlineActivity).apply {
            text = "简介"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(UiKit.cValue(this@OnlineActivity))
        }
        val intro = TextView(this@OnlineActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(UiKit.cTitle(this@OnlineActivity))
            setLineSpacing(dp(2).toFloat(), 1.12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        introBox.addView(divider)
        introBox.addView(
            introLabel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        introBox.addView(intro)
        card.addView(introBox)
        return BookHeadVH(card, cover, title, metaViews, introBox, intro)
    }

    private fun applyIntroState(h: BookHeadVH, introText: String, expanded: Boolean) {
        h.introExpanded = expanded
        h.intro.maxLines = if (expanded) Int.MAX_VALUE else OnlineDetailHeaderSpec.INTRO_COLLAPSED_LINES
        h.intro.ellipsize = if (expanded) null else android.text.TextUtils.TruncateAt.END
        val desc = OnlineDetailHeaderSpec.introContentDescription(introText, expanded)
        h.intro.contentDescription = desc
        h.introBox.contentDescription = desc
    }

    private fun coverView(): ImageView = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(58)).apply { marginEnd = dp(10) }
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(ContextCompat.getColor(this@OnlineActivity, R.color.bg_cover_ph))
        UiKit.roundedOutline(this, dp(OnlineVisualSpec.COVER_RADIUS_DP).toFloat())
    }

    /**
     * 书源头像：名字前两个字 + 主题色圆角块。
     *
     * 书源没有封面可显示，但列表又需要一个视觉锚点让 483 行扫起来能分段。
     * **必须取两个字**：这批源几乎全叫「118漫画 / 1316漫画 / 1359漫画…」，
     * 只取首字的话整屏都是「1」，比原来的空方块更糟（看着像行号）。
     * 取两个字正好落在站点编号上，11/13/14/16 一眼能分段。
     * 底色统一用 accent_soft / 字用 accent_deep（跟设置页标签同一套），日夜都成立。
     */
    private fun sourceAvatar(): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(ContextCompat.getColor(this@OnlineActivity, R.color.accent_deep))
        gravity = Gravity.CENTER
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(ContextCompat.getColor(this@OnlineActivity, R.color.accent_soft))
        }
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) }
    }

    private class SrcVH(
        v: View, val title: TextView, val sub: TextView,
        val sw: SwitchCompat, val del: ImageButton, val browse: TextView,
        val avatar: TextView,
    ) : RecyclerView.ViewHolder(v)

    private class EntryVH(v: View, val title: TextView, val sub: TextView) : RecyclerView.ViewHolder(v)

    private class MoreVH(val view: TextView, item: View) : RecyclerView.ViewHolder(item)

    private class BkVH(
        v: View, val cover: ImageView, val title: TextView, val sub: TextView,
    ) : RecyclerView.ViewHolder(v)

    private class BookHeadVH(
        v: View,
        val cover: ImageView,
        val title: TextView,
        val metaViews: List<TextView>,
        val introBox: LinearLayout,
        val intro: TextView,
    ) : RecyclerView.ViewHolder(v) {
        var introExpanded: Boolean = false
    }

    private class ChVH(v: View, val title: TextView, val sub: TextView) : RecyclerView.ViewHolder(v)

    private class ToolsVH(
        v: View, val all: TextView, val missing: TextView, val pick: TextView, val stop: TextView,
        val follow: TextView, val resume: TextView,
    ) : RecyclerView.ViewHolder(v)

    private class InfoVH(val view: TextView) : RecyclerView.ViewHolder(view)
}

/**
 * 「发现 → 搜漫画」跳到 [OnlineActivity] 打开详情时的 intent 契约。
 * 写入方见 `Pages.buildComicSearch`，读取方见 [OnlineActivity.onCreate]。
 */
object OnlineIntent {
    const val EXTRA_SOURCE_ID = "discover_source_id"
    const val EXTRA_BOOK_JSON = "discover_book_json"
}

/**
 * 在线封面（内存 LRU）。
 *
 * **非 private**：发现页的搜索结果卡片也要用它（同一个文件级对象，避免两套缓存）。
 *
 * 两个真问题一起修（原来都是「全尺寸解码」的后果）
 * 1. **解码在主线程**：`load` 里只有 `getBytes` 自己切了 IO 线程，
 * `BitmapFactory.decodeByteArray` 跑在调用方的 `lifecycleScope`（Main）上。
 * 一张 800×1200 的封面主线程解码 20~60 ms，搜索结果一屏 20 张 = 明显掉帧。
 * 2. **按条数计缓存**：`LruCache<String, Bitmap>(60)` 是 60 **张全尺寸图**，
 * 800×1200 ARGB = 3.8 MB/张 ⇒ 理论上限 228 MB，弱机上直接 OOM。
 * 而实际显示位置只有 44×58 dp（3x 屏 ≈ 132×174 px），多解出来的像素全浪费。
 *
 * 现在：解码挪到 [Dispatchers.Default]、按 [TARGET_W] 采样、缓存按**字节**计。
 */
internal object OnlineCover {

    /** 缩略图目标宽度（px）。封面控件最大 44 dp，4x 屏也只有 176 px，360 留足余量。 */
    private const val TARGET_W = 360

    /** 单张缩略图的解码内存上限（采样率的内存守卫）。360×540 只要 0.75 MB。 */
    private const val BYTE_CAP = 2 * 1024 * 1024

    /** 缓存总量（按字节）。16 MB 能放 20+ 张缩略图，也远小于任何机型的堆上限。 */
    private const val CACHE_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    suspend fun load(url: String): Bitmap? {
        cache.get(url)?.takeIf { !it.isRecycled }?.let { return it }
        // R24：同一封面的并发请求合并成一次网络+解码（书架/搜索列表快速滚动时同一 URL 会被多路同时要）
        return coverFlights.run(url) {
            cache.get(url)?.takeIf { !it.isRecycled } ?: run {
                val bytes = HttpFetcher(HttpFetcher.defaultClient()).getBytes(url)
                // 解码是纯 CPU：放 Default，别占主线程
                val bmp = withContext(Dispatchers.Default) { decodeThumb(bytes) }
                if (bmp != null && !bmp.isRecycled) cache.put(url, bmp)
                bmp
            }
        }.getOrNull()
    }

    private val coverFlights = SingleFlight<String, Bitmap?>()

    /**
     * 内存吃紧时放掉已解码的缩略图（磁盘/网络都不动，下次用到再解）。
     *
     * 调用点：[App.onTrimMemory]。原来只有 `CoverLoader.clear`，这里漏了 ——
     * 而它自己也有 16 MB 上限。
     */
    fun clear() {
        runCatching { cache.evictAll() }
    }

    /**
     * 采样解码成缩略图。
     *
     * 先 `inJustDecodeBounds` 读尺寸，再按 [TARGET_W] 求 2 的幂采样率
     * （复用 [DecodeSizing.sampleSize]，与阅读器同一套策略，含字节上限守卫）。
     */
    private fun decodeThumb(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = DecodeSizing.sampleSize(
            bounds.outWidth, bounds.outHeight, TARGET_W, 1, BYTE_CAP
        )
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}

/**
 * R24：同 key 的并发请求合并（single-flight）。
 * 首个调用者执行 [block]，同 key 后来者 await 同一结果；结束（成功/失败/取消）即从表移除，下次重新执行。
 */
internal class SingleFlight<K : Any, V> {
    private val inFlight = java.util.concurrent.ConcurrentHashMap<K, kotlinx.coroutines.CompletableDeferred<Result<V>>>()

    suspend fun run(key: K, block: suspend () -> V): Result<V> {
        val mine = kotlinx.coroutines.CompletableDeferred<Result<V>>()
        val existing = inFlight.putIfAbsent(key, mine)
        if (existing != null) return existing.await()
        var result: Result<V>? = null
        try {
            val r = try {
                Result.success(block())
            } catch (t: Throwable) {
                Result.failure(t)
            }
            result = r
            return r
        } finally {
            mine.complete(result ?: Result.failure(java.util.concurrent.CancellationException("single-flight cancelled")))
            inFlight.remove(key, mine)
        }
    }
}

/** 让 `FrameLayout` 在需要时也能当占位容器用（避免未使用导入告警）。 */
