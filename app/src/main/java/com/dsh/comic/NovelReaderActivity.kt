package com.dsh.comic

import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.InputType
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dsh.comic.llm.ChapterSummary
import com.dsh.comic.novel.ChapterToc
import com.dsh.comic.novel.Novel
import com.dsh.comic.novel.NovelAnnotations
import com.dsh.comic.novel.NovelCatalog
import com.dsh.comic.novel.NovelDialogue
import com.dsh.comic.novel.NovelFocusMask
import com.dsh.comic.novel.NovelFocusMaskView
import com.dsh.comic.novel.NovelImages
import com.dsh.comic.novel.NovelStore.NovelAnnotation
import com.dsh.comic.novel.NovelStore.NovelBookmark
import com.dsh.comic.novel.NovelTts
import com.dsh.comic.novel.NovelTtsController
import com.dsh.comic.novel.NovelPaging
import com.dsh.comic.novel.NovelReaderPrefs
import com.dsh.comic.novel.NovelReadingStat
import com.dsh.comic.novel.NovelReaderStyle
import com.dsh.comic.novel.NovelSearch
import com.dsh.comic.novel.NovelStore
import com.dsh.comic.novel.NovelText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * 小说阅读页（N2 / v0.13.461）：独立于漫画 `ReaderActivity`，不使用 WebView。
 *
 * - 上下滚动：RecyclerView，一章一个 item（章节标题 + 正文 TextView）；
 * - 左右翻页：[NovelPageView] + `StaticLayout` 分页；
 * - 进度/书签统一存「章节索引 + 章内字符偏移」（`novel_progress_*` / `novel_bookmarks_*`），
 *   改字号/行距/屏幕方向后按字符偏移重新定位，不存页码；
 * - 顶/底栏为半透明遮罩，点中间显隐并自动隐藏；音量键可翻页（`novel_reader_volkey` 开关）。
 */
class NovelReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NOVEL_ID = "novel_id"
        private const val AUTO_HIDE_MS = 3500L
        private const val SAVE_DEBOUNCE_MS = 450L

        /** 章节正文尚未读回时的占位文案（N3 / v0.13.463 异步加载）。 */
        internal const val TEXT_LOADING = "正在载入…"

        /** 章节读取失败（IO / 缓存回填失败）的占位文案；点按重试。 */
        internal const val TEXT_FAILED = "（本章读取失败，点按重试）"

        /** 翻页模式的失败占位（点屏幕中间重试）。 */
        internal const val TEXT_FAILED_PAGE = "（本章读取失败，点按屏幕中间重试）"

        /** 章节确实没有文本（解析成功但内容为空）。 */
        internal const val TEXT_EMPTY = "（本章没有可读文本）"

        /** 等布局的最大重试次数（防止视图永远拿不到尺寸时无限 post）。 */
        private const val LAYOUT_RETRY_MAX = 30

        /** 文本选择菜单里「标注」项 id（R57 / D-04）。 */
        internal const val MENU_ID_ANNOTATE = 1001

        /**
         * 段距可选项（dp）。默认值 [NovelReaderPrefs.DEFAULT_PARA_GAP] = 10 必须在列表里：
         * 旧列表是 0/4/8/12/16/20/24，默认 10 不在其中，打开「段距」弹窗会把第 0 项（0 dp）
         * 高亮成当前值，用户以为当前是 0 或误点成 0。
         */
        internal val PARA_GAP_OPTIONS = listOf(0, 4, 8, 10, 12, 16, 20, 24)

        /**
         * 书签摘录（R14 / v0.13.479）：从章正文里截当前位置起 40 字，换行压成空格。
         * 占位文本（加载中/失败/空章）或 null 不能当摘录，退回章节标题 —— 旧实现会把
         * 「（正在载入…）」写进书签，还会在主线程同步读整章。
         */
        internal fun bookmarkExcerpt(text: String?, off: Int, title: String): String {
            if (text.isNullOrEmpty() || text == TEXT_LOADING || text == TEXT_FAILED ||
                text == TEXT_FAILED_PAGE || text == TEXT_EMPTY
            ) return title
            val from = off.coerceIn(0, text.length)
            return text.substring(from, (from + 40).coerceAtMost(text.length))
                .replace('\n', ' ').trim().ifEmpty { title }
        }

        /**
         * 当前位置命中的书签（纯函数，R20 / v0.13.485）。
         *
         * 翻页模式：落在当前页字符区间 [pageStart, pageEnd) 内就算命中（空页区间至少 1 字）；
         * 滚动模式：章内偏移相差 ≤ 80 字算同一位置（一屏内点两次不会叠两条）。
         * 抽出来单独测，也让 updateBookmarkIcon 不再为了查书签反复 syncPosition（滚动每帧白算两次位置）。
         */
        internal fun findBookmark(
            bookmarks: List<NovelBookmark>,
            chapter: Int,
            pageMode: Boolean,
            pageStart: Int,
            pageEnd: Int,
            offset: Int,
        ): NovelBookmark? {
            return if (pageMode) {
                val end = pageEnd.coerceAtLeast(pageStart + 1)
                bookmarks.firstOrNull { it.ch == chapter && it.off >= pageStart && it.off < end }
            } else {
                bookmarks.firstOrNull { it.ch == chapter && kotlin.math.abs(it.off - offset) <= 80 }
            }
        }
    }

    private lateinit var root: View
    private lateinit var scrollRv: RecyclerView
    private lateinit var pageView: NovelPageView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var titleTv: TextView
    private lateinit var progressTv: TextView
    private lateinit var pageInfoTv: TextView
    private lateinit var seek: SeekBar
    private lateinit var bookmarkBtn: ImageButton

    private lateinit var novel: Novel
    private var toc: List<ChapterToc> = emptyList()
    private var cumChars: IntArray = IntArray(0)
    private var totalChars: Int = 0
    private lateinit var scrollAdapter: ScrollAdapter

    private var curChapter = 0
    private var curOffset = 0
    private var pageMode = false
    private var bookmarks: List<NovelBookmark> = emptyList()

    // 样式（由设置读取，applySettings 刷新）
    private var fontPx = 48f
    private var lineMult = 1.3f
    private var paraGapPx = 0
    private var marginPx = 0
    private var marginDpNow = 20
    private var colors = NovelReaderStyle.Colors(0xFFFAF7F3.toInt(), 0xFF2B2B2B.toInt())

    // R55 / D-02 排版增强
    private var widthDpNow = 0
    private var collapseBlank = false
    /** R62 / D-06：对白样式（引号配对高亮）开关与引号集。 */
    private var dialogueOn = true
    private var dialogueQuotes = NovelDialogue.DEFAULT_QUOTES
    private var twoColumnNow = false
    private var keepScreenNow = false
    private var bodyTypeface: Typeface = Typeface.SERIF

    private var barsVisible = true
    private var suppressSeek = false
    /** R111：阅读页窗口是否持有焦点（弹窗 / 菜单弹出时为 false，按键一律让给弹窗）。 */
    private var windowHasFocus = true

    /** R113：自动翻页已因「本章末页」停止（用户翻页 / 换章 / 改档位后清除）。 */
    private var autoTurnStopped = false

    /** R73 / D-11：专注模式上下遮罩（代码插入在内容之上、顶/底栏之下；关时 GONE 不拦截任何触摸）。 */
    private var focusMask: NovelFocusMaskView? = null

    /** 当前阅读设置弹窗：每次选完一项会重开以刷新数值，旧窗必须先关，否则层层叠加。 */
    private var settingsDialog: AlertDialog? = null

    /** 目录 / 书签 / 二选一弹窗（R8 / v0.13.473）：统一持有并在 onDestroy 关闭，避免旋转/返回时 WindowLeaked。 */
    private var tocDialog: AlertDialog? = null
    private var bookmarksDialog: AlertDialog? = null
    private var choiceDialog: AlertDialog? = null

    // R68 / D-09：目录弹窗会话内缓存（标题项 / 刻度 / 主刻度）。buildCumChars 时失效
    // （TOC 自愈重建或重进阅读页即清），二次打开目录不再重算整本目录字符串与刻度。
    private var tocItemsCache: Array<String>? = null
    private var tocTicksCache: List<Int>? = null
    private var tocMajorsCache: Set<Int>? = null

    /** 插图画廊（R54 / D-01）：全屏 Dialog，独立于进度 / 导航 */
    private var imagesDialog: Dialog? = null

    /** 书内搜索（R56 / D-03）：弹窗 + 后台搜索任务 + 取消令牌 */
    private var searchDialog: AlertDialog? = null
    private var searchJob: Job? = null
    private var searchToken = 0

    /** 书内标注（R57 / D-04）：当前书的标注列表 + 列表弹窗 */
    private var annotations: List<NovelAnnotation> = emptyList()
    private var annotationsDialog: AlertDialog? = null

    /** R80 / D-10：AI 章节总结弹窗 + 生成任务 + 当前预设 / 自定义要求（会话内保留） */
    private var summaryDialog: AlertDialog? = null
    private var summaryJob: Job? = null
    private var summaryPreset: ChapterSummary.Preset = ChapterSummary.Preset.PLOT
    private var summaryCustom: String = ""

    /** 朗读（R58 / D-05）：控制器 / 当前章片段 / 片段游标 / 播放状态 / 弹窗与睡眠定时 */
    private var tts: NovelTtsController? = null
    private var ttsInitFailed = false
    private var ttsSegments: List<NovelTts.Segment> = emptyList()
    private var ttsChapter = -1
    private var ttsIndex = -1
    private var ttsPlaying = false
    private var ttsDialog: AlertDialog? = null
    private var ttsPlayBtn: Button? = null
    private var ttsStatusTv: TextView? = null
    private var ttsSleepUntil = 0L
    private var ttsSleepChapterEnd = false
    private val ttsSleepRunnable = Runnable { checkTtsSleep() }

    /** 插图位图 LRU（键 = 路径@最大宽x高），与章节文本缓存分开计 */
    private val illustrationCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    /** 进度条跳转令牌：未缓存章先异步取正文再换算原始下标，只认最新一次拖动。 */
    private var seekToken = 0
    private var lastUiPercent = -1
    private var lastUiChapter = -1

    /** 上一次书签图标状态（true=当前位置有书签）；滚动时命中态不变就不再 setImageResource。 */
    private var lastBookmarkIcon: Boolean? = null

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    /** R21：滚动进度字数增量计数器（避免每帧从头扫整章原文）。 */
    private val doneCharsCounter = NovelText.CharsCounter()
    private val hideBarsRunnable = Runnable { setBarsVisible(false) }
    private val saveRunnable = Runnable { saveProgressNow() }

    /** R113：左右翻页模式定时自动翻页（判定见 [NovelAutoTurn]；档位 `novel_reader_auto_turn_level`，默认关）。 */
    private val autoTurnTick: Runnable = object : Runnable {
        override fun run() {
            if (!::novel.isInitialized || isFinishing || isDestroyed) return
            when (NovelAutoTurn.decide(
                level = NovelReaderPrefs.autoTurnLevel(this@NovelReaderActivity),
                pageMode = pageMode,
                modalOpen = !windowHasFocus,
                placeholder = pageLoading || failedChapters.contains(curChapter),
                page = pageView.currentPage(),
                totalPages = pageView.pageCount(),
            )) {
                NovelAutoTurn.Act.TURN -> {
                    if (pageView.nextPage()) scheduleAutoTurn() else stopAutoTurn("已到本章末页")
                }
                NovelAutoTurn.Act.WAIT -> scheduleAutoTurn()
                NovelAutoTurn.Act.STOP -> stopAutoTurn("已到本章末页")
                NovelAutoTurn.Act.IDLE -> handler.removeCallbacks(this)
            }
        }
    }

    private val chapterCache = object : LruCache<String, String>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: String): Int = value.length * 2
    }

    // ---- 异步章节加载状态（N3 / v0.13.463，全部只在主线程读写）----

    /** 正在加载的章节 → 等待回调（同一章可能被滚动绑定与翻页同时请求）。 */
    private val chapterWaiters = HashMap<Int, MutableList<(String?) -> Unit>>()

    /** 读取失败过的章节（不写进 LRU；用户点按重试时清除）。 */
    private val failedChapters = HashSet<Int>()

    /** R112：已发起过预读的邻章（失败也不进 [failedChapters]，本页会话内不再重复预读同一章）。 */
    private val prefetchTried = HashSet<Int>()

    /** R112：正在加载的章里是否已有「真正要显示」的请求（预读先发、用户随后翻到该章时补记）。 */
    private val strictLoads = HashSet<Int>()

    /** 滚动模式待恢复的章内偏移：章节还在异步加载时先记下，加载完成后再定位。 */
    private var pendingScroll: Pair<Int, Int>? = null

    /** R14：等正文 layout 的重试计数（防视图被回收后无限 post）。 */
    private var pendingScrollRetries = 0

    /** R14：正在异步补摘录的待加书签（章, 偏移），防连点在同一点重复加两个。 */
    private var pendingBookmark: Pair<Int, Int>? = null

    /** 翻页模式装载令牌：每次 loadPageChapter 自增，异步回调只认最新一次（防串章）。 */
    private var pageLoadToken = 0

    /** 翻页模式正在显示占位文本（加载中 / 失败）：此时不把占位页当成阅读位置保存。 */
    private var pageLoading = false

    /** 占位装载期间屏蔽 onPageChanged 回调（避免把 offset=0 写进进度）。 */
    private var suppressPageCb = false

    /** 等 pageView 首次布局的重试计数（防无限 post）。 */
    private var layoutRetries = 0

    // ---- R63 / D-07 阅读统计（小说时长 + 当日去重字数）----
    private var statsTick: Job? = null
    private var readSinceAt = 0L
    private var readPendingMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_novel_reader)

        val id = intent.getStringExtra(EXTRA_NOVEL_ID).orEmpty()
        val found = if (id.isNotEmpty()) NovelStore.list(this).firstOrNull { it.id == id } else null
        if (found == null) {
            Feedback.err(this, getString(R.string.novel_reader_not_found))
            finish()
            return
        }
        novel = found

        root = findViewById(R.id.novel_reader_root)
        scrollRv = findViewById(R.id.novel_scroll)
        pageView = findViewById(R.id.novel_page_view)
        topBar = findViewById(R.id.novel_top_bar)
        bottomBar = findViewById(R.id.novel_bottom_bar)
        titleTv = findViewById(R.id.novel_top_title)
        progressTv = findViewById(R.id.novel_progress_text)
        pageInfoTv = findViewById(R.id.novel_page_info)
        seek = findViewById(R.id.novel_seek)
        bookmarkBtn = findViewById(R.id.novel_btn_bookmark)

        titleTv.text = novel.title

        if (!NovelStore.localFile(this, novel).exists()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.novel_reader_file_missing_title)
                .setMessage(R.string.novel_reader_file_missing_msg)
                .setCancelable(false)
                .setPositiveButton(R.string.novel_reader_got_it) { _, _ -> finish() }
                .show()
            return
        }
        toc = NovelStore.loadToc(this, novel.id)
        if (toc.isEmpty()) {
            // R7（v0.13.472）：目录丢失/损坏不再直接退出 —— 私有副本还在就后台整本重解析自愈重建 TOC，
            // 重建失败（副本缺失/解析不出章节）才提示重新导入。重解析放 IO，避免大书阻塞主线程。
            lifecycleScope.launch {
                val rebuilt = withContext(Dispatchers.IO) {
                    NovelStore.rebuildToc(this@NovelReaderActivity, novel)
                }
                if (rebuilt.isEmpty()) {
                    Feedback.err(this@NovelReaderActivity, getString(R.string.novel_reader_toc_rebuild_failed))
                    finish()
                    return@launch
                }
                toc = rebuilt
                initWithToc()
            }
            return
        }
        initWithToc()
    }

    /** 目录就绪后的阅读页初始化（同步路径与 TOC 自愈重建后的异步路径共用）。 */
    private fun initWithToc() {
        buildCumChars()
        bookmarks = NovelStore.bookmarks(this, novel.id)
        annotations = NovelStore.annotations(this, novel.id)

        val p = NovelStore.progress(this, novel.id)
        curChapter = (p?.ch ?: 0).coerceIn(0, toc.lastIndex)
        curOffset = (p?.off ?: 0).coerceAtLeast(0)
        pageMode = NovelReaderPrefs.pageMode(this) == NovelReaderPrefs.MODE_PAGE

        setupViews()
        applySettings()
        setBarsVisible(true)
    }

    private fun buildCumChars() {
        // R68 / D-09：目录变化（首进 / TOC 自愈重建）时清掉目录弹窗缓存
        tocItemsCache = null
        tocTicksCache = null
        tocMajorsCache = null
        cumChars = IntArray(toc.size + 1)
        var acc = 0
        for (i in toc.indices) {
            cumChars[i] = acc
            acc += toc[i].charCount
        }
        cumChars[toc.size] = acc
        totalChars = acc.coerceAtLeast(1)
    }

    private fun setupViews() {
        setupFocusMask()
        scrollRv.layoutManager = LinearLayoutManager(this)
        scrollAdapter = ScrollAdapter()
        scrollAdapter.setHasStableIds(true)
        scrollRv.adapter = scrollAdapter
        scrollRv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (pageMode || dy == 0) return
                trackScrollPosition()
                updateProgressUi()
                // R21：拖动中不再每帧重置保存防抖计时器；抬手（IDLE）和翻页回调里已有 scheduleSave
            }

            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && !pageMode) {
                    trackScrollPosition()
                    updateProgressUi()
                    scheduleSave()
                    recordVisibleScrollRange()
                }
            }
        })

        pageView.onPageChanged = pageCb@{ _, _ ->
            // 占位装载（加载中 / 失败）期间不把占位页的 offset=0 写进进度
            if (suppressPageCb) return@pageCb
            if (pageMode) {
                curOffset = pageView.currentOffset()
                updatePageInfo()
                updateProgressUi(force = true)
                scheduleSave()
                // R63 / D-07：翻页模式按当前页的章内可见区间记字数（当日去重）
                val (s, e) = pageView.currentPageRange()
                if (e > s) recordNovelChars(curChapter, s, e)
                // R112：接近章首 / 章末时后台预读相邻章，翻过去时尽量直接命中缓存
                maybePrefetchAdjacent()
                // R113：翻页 / 换章 / 重排后清除末页停止态并按档位重新计时
                kickAutoTurn()
            }
        }
        pageView.onCenterTap = {
            // 翻页模式加载失败时，点中间 = 重试本章；否则显隐工具栏
            if (pageMode && failedChapters.contains(curChapter)) {
                failedChapters.remove(curChapter)
                loadPageChapter(curChapter, curOffset)
            } else {
                toggleBars()
            }
        }
        // 占位页 / 失败页只有 1 页：边界回调在此时不能让用户「滑过」这一章
        pageView.onBeyondLast = {
            if (!pageLoading && !failedChapters.contains(curChapter)) gotoChapter(curChapter + 1, 0)
        }
        pageView.onBeforeFirst = {
            if (!pageLoading && !failedChapters.contains(curChapter)) gotoChapter(curChapter - 1, Int.MAX_VALUE)
        }

        findViewById<ImageButton>(R.id.novel_btn_back).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.novel_btn_toc).setOnClickListener { showToc() }
        bookmarkBtn.setOnClickListener { showBookmarksDialog() }
        findViewById<ImageButton>(R.id.novel_btn_settings).setOnClickListener { showSettingsDialog() }
        findViewById<ImageButton>(R.id.novel_btn_images).setOnClickListener { showIllustrations() }
        findViewById<ImageButton>(R.id.novel_btn_search).setOnClickListener { showSearchDialog() }
        findViewById<ImageButton>(R.id.novel_btn_annotations).setOnClickListener { showAnnotationsDialog() }
        findViewById<ImageButton>(R.id.novel_btn_tts).setOnClickListener { showTtsDialog() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                handler.removeCallbacks(hideBarsRunnable)
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (!suppressSeek) seekToPercent(seekBar?.progress ?: 0)
                scheduleHideBars()
            }
        })
    }

    // ------------------------------------------------------------------
    // 样式 / 版式
    // ------------------------------------------------------------------

    private fun readStyle() {
        val dm = resources.displayMetrics
        val sp = NovelReaderPrefs.fontSp(this)
        fontPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), dm)
        lineMult = NovelReaderPrefs.lineGapPercent(this) / 100f
        paraGapPx = (NovelReaderPrefs.paraGapDp(this) * dm.density).toInt()
        marginDpNow = NovelReaderPrefs.marginDp(this)
        marginPx = (marginDpNow * dm.density).toInt()
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        // R55 / D-02：自定义配色只在 bgMode == BG_CUSTOM 时生效，坏值/空值由 colors() 回退跟随日夜
        colors = NovelReaderStyle.colors(NovelReaderPrefs.bgMode(this), night, NovelReaderPrefs.themeCustom(this))
        widthDpNow = NovelReaderPrefs.contentWidthDp(this)
        collapseBlank = NovelReaderPrefs.hideBlank(this)
        dialogueOn = NovelReaderPrefs.dialogueStyle(this)
        dialogueQuotes = NovelReaderPrefs.dialogueQuotes(this)
        bodyTypeface = NovelReaderStyle.typeface(
            NovelReaderPrefs.fontFamily(this),
            NovelReaderPrefs.fontWeight(this) == NovelReaderPrefs.WEIGHT_BOLD,
        )
        // 双栏：仅左右翻页模式生效；自动档按屏宽 ≥ 600dp 判定（旋转 / 分屏后随 applySettings 重算）
        val widthDp = (dm.widthPixels / dm.density).toInt()
        twoColumnNow = NovelReaderStyle.twoColumn(NovelReaderPrefs.columns(this), isPageModePref(), widthDp)
        keepScreenNow = NovelReaderPrefs.keepScreenOn(this)
        if (keepScreenNow) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun isPageModePref(): Boolean = NovelReaderPrefs.pageMode(this) == NovelReaderPrefs.MODE_PAGE

    /** R73 / D-11：把专注模式遮罩插进内容（滚动 / 翻页视图）之上、顶/底栏之下 —— 顶底栏永远压在遮罩上面。 */
    private fun setupFocusMask() {
        if (focusMask != null) return
        val parent = root as? ViewGroup ?: return
        val fm = NovelFocusMaskView(this)
        val idx = parent.indexOfChild(topBar).let { if (it < 0) parent.childCount else it }
        parent.addView(fm, idx, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        fm.onChanged = { t, b -> NovelReaderPrefs.setFocusBands(this, t, b) }
        focusMask = fm
    }

    /** R73 / D-11：按偏好刷新遮罩（关 → GONE 不画不拦截触摸；开 → 应用钳位后的上下比例）。 */
    private fun applyFocusMask() {
        val fm = focusMask ?: return
        val on = NovelReaderPrefs.focusEnabled(this)
        fm.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            val (t, b) = NovelReaderPrefs.focusBands(this)
            fm.setBands(t, b)
        }
    }

    /** 按设置刷新样式并从当前章节/字符偏移重新定位（改字号、切翻页方式都走这里）。 */
    private fun applySettings() {
        val oldPage = pageMode
        // R8：失败占位页（TEXT_FAILED_PAGE）不是正文，不能拿它的 offset=0 覆盖阅读位置
        if (oldPage && !pageLoading && !failedChapters.contains(curChapter) && pageView.chapterLength() > 0) {
            curOffset = pageView.currentOffset()
        } else if (!oldPage) trackScrollPosition()
        readStyle()
        pageMode = isPageModePref()
        applyFocusMask()

        root.setBackgroundColor(colors.bg)
        scrollRv.visibility = if (pageMode) View.GONE else View.VISIBLE
        pageView.visibility = if (pageMode) View.VISIBLE else View.GONE

        if (pageMode) {
            pageView.setColors(colors)
            // R14：页面销毁后挂起的 post 不再触碰视图 / 启动协程
            pageView.post { if (!isFinishing && !isDestroyed && pageMode) loadPageChapter(curChapter, curOffset) }
        } else {
            scrollAdapter.notifyDataSetChanged()
            scrollRv.post { if (!isFinishing && !isDestroyed && !pageMode) scrollToChapterOffset(curChapter, curOffset) }
        }
        // R113：翻页模式切换 / 重排后按当前档位重新排计时；滚动模式停表
        if (pageMode) kickAutoTurn() else { handler.removeCallbacks(autoTurnTick); autoTurnStopped = false }
        updatePageInfo()
        updateProgressUi(force = true)
    }

    // ------------------------------------------------------------------
    // 左右翻页模式
    // ------------------------------------------------------------------

    /**
     * 翻页模式横向留白（R55 / D-02 内容宽度）：
     * 未设内容宽度（[widthDpNow] == 0）→ 跟随边距；否则按目标宽度居中，且不小于边距。
     */
    private fun pagePaddingH(): Int {
        if (widthDpNow <= 0 || pageView.width <= 0) return marginPx
        val target = (widthDpNow * resources.displayMetrics.density).toInt()
        return maxOf(marginPx, (pageView.width - target) / 2)
    }

    /** 滚动模式每章左右内边距（与翻页模式同一内容宽度口径）。 */
    private fun scrollPaddingH(): Int {
        val m = (marginDpNow * resources.displayMetrics.density).toInt()
        if (widthDpNow <= 0) return m
        val target = (widthDpNow * resources.displayMetrics.density).toInt()
        val w = scrollRv.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        return maxOf(m, (w - target) / 2)
    }

    private fun pageConfig(marks: List<NovelPaging.AnnotationMark> = emptyList()): NovelPaging.Config = NovelPaging.Config(
        widthPx = pageView.width,
        heightPx = pageView.height,
        paddingPx = marginPx,
        textSizePx = fontPx,
        lineSpacingMultiplier = lineMult,
        paraGapPx = paraGapPx,
        paddingHPx = pagePaddingH(),
        typeface = bodyTypeface,
        bold = NovelReaderPrefs.fontWeight(this) == NovelReaderPrefs.WEIGHT_BOLD,
        collapseBlank = collapseBlank,
        twoColumn = twoColumnNow,
        gutterPx = if (twoColumnNow) dp(20) else 0,
        marks = marks,
        dialogue = dialogueOn,
        dialogueQuotes = dialogueQuotes,
    )

    /** R57 / D-04：把本章标注锚定到正文，产出翻页模式可用的绘制区间（位置待校正的不画）。 */
    private fun annotationMarks(chapter: Int, raw: String): List<NovelPaging.AnnotationMark> {
        if (annotations.isEmpty()) return emptyList()
        val len = raw.length
        return NovelAnnotations.anchorAll(annotations, chapter, raw)
            .filter { !it.orphan && it.start < it.end && it.start < len && it.end > 0 }
            .map { NovelPaging.AnnotationMark(it.start.coerceIn(0, len), it.end.coerceIn(0, len), it.ann.style) }
    }

    /**
     * 装载翻页模式的一章（N3 / v0.13.463 改异步）：
     * - 缓存命中 → 同步装载（快路径，切页 / 改设置时无感）；
     * - 未命中 → 先显示占位「正在载入…」，IO 读回后再真正分页（不再在主线程读文件 /
     *   重解析整本）；用 [pageLoadToken] 丢弃过期回调，防止快速跳章时串章；
     * - 失败 → 占位「点按屏幕中间重试」，失败不写缓存。
     */
    private fun loadPageChapter(ch: Int, offset: Int) {
        if (ch !in toc.indices) return
        if (pageView.width <= 0 || pageView.height <= 0) {
            // 等首次布局：给重试上限，避免视图永远拿不到尺寸时无限 post
            if (layoutRetries < LAYOUT_RETRY_MAX) {
                layoutRetries++
                pageView.post { if (!isFinishing && !isDestroyed && pageMode) loadPageChapter(ch, offset) }
            }
            return
        }
        layoutRetries = 0
        curChapter = ch
        curOffset = offset.coerceAtLeast(0)
        val token = ++pageLoadToken
        val cached = chapterCache.get(cacheKey(ch))
        if (cached != null) {
            pageLoading = false
            applyPageChapter(cached, offset)
            return
        }
        if (failedChapters.contains(ch)) {
            // 失败占位不是「加载中」：pageLoading 置 false，与异步读取失败后的状态保持一致
            pageLoading = false
            showPagePlaceholder(TEXT_FAILED_PAGE)
            updateProgressUi(force = true)
            return
        }
        pageLoading = true
        showPagePlaceholder(TEXT_LOADING)
        // R8：跳章/点重试后章号与进度条立刻指向目标章，不等异步读完（否则大书读章期间仍显示上一章）
        updateProgressUi(force = true)
        requestChapter(ch) { text ->
            if (token != pageLoadToken || !pageMode || curChapter != ch) return@requestChapter
            pageLoading = false
            if (text == null) showPagePlaceholder(TEXT_FAILED_PAGE) else applyPageChapter(text, offset)
        }
    }

    private fun applyPageChapter(text: String, offset: Int) {
        // R85 / D-12：显示层繁转简（等长替换，字符偏移 / 标注区间不变；原文缓存不动）
        val shown = if (NovelReaderPrefs.zhConvert(this)) ZhTw2s.convert(text) else text
        val ok = pageView.loadChapter(shown, pageConfig(annotationMarks(curChapter, text)), offset, colors)
        if (!ok) return
        curOffset = pageView.currentOffset()
        updatePageInfo()
        updateProgressUi(force = true)
        scheduleSave()
    }

    /** 用占位文本装载（加载中 / 失败）：屏蔽回调，不写进度。 */
    private fun showPagePlaceholder(text: String) {
        suppressPageCb = true
        pageView.loadChapter(text, pageConfig(), 0, colors)
        suppressPageCb = false
        updatePageInfo()
    }

    private fun updatePageInfo() {
        if (pageMode) {
            pageInfoTv.visibility = View.VISIBLE
            pageInfoTv.text = getString(R.string.novel_reader_page_info, pageView.currentPage() + 1, pageView.pageCount())
        } else {
            pageInfoTv.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------
    // 上下滚动模式
    // ------------------------------------------------------------------

    private inner class ScrollVH(val box: LinearLayout, val title: TextView, val body: TextView) :
        RecyclerView.ViewHolder(box)

    private inner class ScrollAdapter : RecyclerView.Adapter<ScrollVH>() {

        override fun getItemCount(): Int = toc.size

        override fun getItemId(position: Int): Long = position.toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ScrollVH {
            val ctx = parent.context
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                )
            }
            val title = TextView(ctx).apply {
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                includeFontPadding = false
            }
            val body = TextView(ctx).apply {
                setLineSpacing(0f, lineMult)
                includeFontPadding = false
                // R57 / D-04：允许长按选字（自定义选择菜单多出「标注」项）。
                // 不拿焦点：可选文本默认 focusableInTouchMode，光标会被 bringPointIntoView
                // 拉回顶部，把滚动模式的章内偏移恢复冲成 0（R8 回归）；长按选字不依赖焦点。
                setTextIsSelectable(true)
                isFocusable = false
                isFocusableInTouchMode = false
            }
            box.addView(title)
            box.addView(body)
            return ScrollVH(box, title, body)
        }

        override fun onBindViewHolder(holder: ScrollVH, position: Int) {
            val d = resources.displayMetrics
            // R55 / D-02：内容宽度上限生效时左右留白取居中值（不小于边距）
            val hp = scrollPaddingH()
            holder.box.setPadding(hp, (14 * d.density).toInt(), hp, (20 * d.density).toInt())
            holder.title.text = toc.getOrNull(position)?.title.orEmpty()
            holder.title.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontPx * 0.82f)
            holder.title.setTextColor(colors.text)
            holder.title.alpha = 0.72f
            holder.title.typeface = bodyTypeface
            holder.box.setBackgroundColor(colors.bg)
            holder.body.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontPx)
            holder.body.setLineSpacing(0f, lineMult)
            holder.body.setTextColor(colors.text)
            holder.body.typeface = bodyTypeface
            holder.title.setOnClickListener { toggleBars() }
            // R57 / D-04：选中文字后系统选择菜单里追加「标注」
            holder.body.customSelectionActionModeCallback = annotationSelectionCallback(holder.body, position)
            bindBody(holder, position)
        }

        /**
         * 绑定正文（N3 / v0.13.463）：**不在主线程读章**。
         * 缓存命中直接排版；未命中先占位「正在载入…」并异步读回，完成后
         * `notifyItemChanged` 重绑；失败显示「点按重试」，点按清掉失败标记再请求。
         */
        private fun bindBody(holder: ScrollVH, position: Int) {
            val cached = chapterCache.get(cacheKey(position))
            if (cached != null) {
                holder.body.text = buildBodyText(cached, position)
                holder.body.setOnClickListener { toggleBars() }
                // R8：正文刚绑上 → 等这一帧布局出 layout 后再补待恢复的章内偏移
                if (pendingScroll?.first == position) {
                    pendingScrollRetries = 0
                    holder.body.post { applyPendingScrollIfReady(position) }
                }
                // R63 / D-07：正文绑上布局后补记当前可见区间（阅读统计字数去重）
                holder.body.post { recordVisibleScrollRange(position, holder) }
                return
            }
            val failed = failedChapters.contains(position)
            holder.body.text = if (failed) TEXT_FAILED else TEXT_LOADING
            holder.body.setOnClickListener {
                if (failedChapters.contains(position)) {
                    failedChapters.remove(position)
                    requestChapter(position) {
                        scrollAdapter.notifyItemChanged(position)
                        maybeApplyPendingScroll(position)
                    }
                } else {
                    toggleBars()
                }
            }
            if (!failed) {
                requestChapter(position) {
                    scrollAdapter.notifyItemChanged(position)
                    maybeApplyPendingScroll(position)
                }
            }
        }
    }

    // ---- R63 / D-07：阅读统计（小说时长 + 当日去重字数）----

    /** 进入前台开始计时；10 秒 tick 结算一次，onPause 再结算尾段。 */
    private fun startNovelStats() {
        if (readSinceAt <= 0L) readSinceAt = SystemClock.uptimeMillis()
        statsTick?.cancel()
        statsTick = lifecycleScope.launch {
            while (true) {
                delay(10_000L)
                flushNovelReading()
            }
        }
    }

    private fun stopNovelStats() {
        statsTick?.cancel()
        statsTick = null
        flushNovelReading()
    }

    private fun flushNovelReading(now: Long = SystemClock.uptimeMillis()) {
        val r = ReadingClock.flush(readPendingMs, readSinceAt, now)
        readPendingMs = r.pendingMs
        if (readSinceAt > 0L) readSinceAt = now
        if (r.seconds > 0) {
            Prefs.addNovelStats(this, Fmt.dayKey(), r.seconds.toLong(), 0, null)
        }
    }

    /**
     * 记一段本章可见区间：[start, end) 为原始正文字符下标。
     * 同一自然日内同段反复看不重复计数；解码/合并/编码后单次 apply 落盘。
     */
    private fun recordNovelChars(chapter: Int, start: Int, end: Int) {
        if (chapter !in toc.indices || end <= start) return
        val day = Fmt.dayKey()
        val cur = NovelReadingStat.decode(Prefs.novelRanges(this, day))
        val m = NovelReadingStat.add(cur, NovelReadingStat.Segment(chapter, start, end))
        if (m.added <= 0) return
        Prefs.addNovelStats(this, day, 0, m.added, NovelReadingStat.encode(m.ranges))
    }

    /** 滚动模式：取首个可见章 holder 的当前屏幕行区间换算原始字符区间。 */
    private fun recordVisibleScrollRange(position: Int = -1, holderArg: ScrollVH? = null) {
        if (pageMode || scrollRv.height <= 0) return
        val pos: Int
        val holder: ScrollVH
        if (holderArg != null && position in toc.indices) {
            pos = position
            holder = holderArg
        } else {
            val lm = scrollRv.layoutManager as? LinearLayoutManager ?: return
            val p = lm.findFirstVisibleItemPosition()
            if (p !in toc.indices) return
            pos = p
            holder = scrollRv.findViewHolderForAdapterPosition(p) as? ScrollVH ?: return
        }
        val layout = holder.body.layout ?: return
        if (layout.height <= 0) return
        val raw = chapterCache.get(cacheKey(pos)) ?: return
        val topInRv = holder.itemView.top + holder.body.top
        val yTop = (scrollRv.paddingTop - topInRv).coerceIn(0, layout.height - 1)
        val yBottom = (scrollRv.paddingTop + scrollRv.height - scrollRv.paddingBottom - topInRv)
            .coerceIn(0, layout.height - 1)
        if (yBottom < yTop) return
        val l1 = layout.getLineForVertical(yTop)
        val l2 = layout.getLineForVertical(yBottom)
        val s = layout.getLineStart(l1).coerceIn(0, raw.length)
        val e = layout.getLineEnd(l2).coerceIn(s, raw.length)
        if (e > s) recordNovelChars(pos, s, e)
    }

    private fun trackScrollPosition() {
        if (pageMode || toc.isEmpty()) return
        val lm = scrollRv.layoutManager as? LinearLayoutManager ?: return
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION || pos !in toc.indices) return
        val holder = scrollRv.findViewHolderForAdapterPosition(pos) as? ScrollVH ?: return
        curChapter = pos
        // 占位文本的 layout 不是正文：一般偏移记 0，等异步加载完成后再算；
        // R8：但若刚通过目录/书签/恢复跳到本章，保留目标偏移，别在加载完成前退出时覆盖成 0
        if (chapterCache.get(cacheKey(pos)) == null) {
            curOffset = pendingScroll?.takeIf { it.first == pos }?.second ?: 0
            return
        }
        val layout = holder.body.layout
        val yInBody = scrollRv.paddingTop - (holder.itemView.top + holder.body.top)
        // 偏移是原始文本下标（含换行/空白），上限是正文长度而不是去空白字数 charCount：
        // 旧代码 clamp 到 charCount 会把章末一大段位置的偏移截短，进度到不了 100%、恢复也偏前
        val rawLen = (layout?.text?.length ?: 0).coerceAtLeast(toc[pos].charCount)
        curOffset = if (layout != null && yInBody > 0) {
            val line = layout.getLineForVertical(yInBody.coerceIn(0, (layout.height - 1).coerceAtLeast(0)))
            layout.getLineStart(line).coerceIn(0, rawLen)
        } else 0
    }

    private fun scrollToChapterOffset(ch: Int, offset: Int) {
        if (ch !in toc.indices) return
        val lm = scrollRv.layoutManager as? LinearLayoutManager ?: return
        lm.scrollToPositionWithOffset(ch, 0)
        if (offset <= 0) {
            pendingScroll = null
            return
        }
        // R8：先记下目标再等布局/加载 —— 之前先判 holder，首次进入（RecyclerView 还没绑出 holder）
        // 直接 return，恢复的章内偏移/书签落点就丢了；加载完成前 onPause 也会把偏移存成 0
        pendingScroll = ch to offset
        pendingScrollRetries = 0
        scrollRv.post { applyPendingScrollIfReady(ch) }
    }

    /**
     * 待恢复的章内偏移就绪时补滚（R8）：
     * - 章节还没读进缓存 → 保留 [pendingScroll]，等异步加载完成/重绑回调再来；
     * - holder 还没绑出（或正文 TextView 还没布局/还是占位文本）→ 等正文绑上后的 post 再来；
     * - 成功补滚后才清掉 [pendingScroll]。
     */
    private fun applyPendingScrollIfReady(position: Int) {
        if (isFinishing || isDestroyed) return
        if (pageMode) return
        val ps = pendingScroll ?: return
        if (ps.first != position) return
        val cached = chapterCache.get(cacheKey(position)) ?: return
        val holder = scrollRv.findViewHolderForAdapterPosition(position) as? ScrollVH ?: return
        val text = holder.body.text?.toString()
        if (text == TEXT_LOADING || text == TEXT_FAILED) return // 还是占位：等正文绑定/加载完成
        if (text == null || text.length != cached.length) return  // holder 还是旧章内容：等重绑
        val layout = holder.body.layout
        if (layout == null) {
            // 正文刚 setText，layout 要等这一帧测量：借 body.post 下一轮再试（若被重绑会再触发）
            // R14：加上重试上限，视图被回收/始终测不出 layout 时不再无限 post 占用主线程
            if (pendingScrollRetries < LAYOUT_RETRY_MAX) {
                pendingScrollRetries++
                holder.body.post { applyPendingScrollIfReady(position) }
            }
            return
        }
        applyScrollOffset(holder, ps.second)
        pendingScroll = null
        pendingScrollRetries = 0
    }

    private fun applyScrollOffset(holder: ScrollVH, offset: Int) {
        val layout = holder.body.layout ?: return
        val line = layout.getLineForOffset(offset.coerceIn(0, layout.text?.length ?: 0))
        val y = layout.getLineTop(line)
        val delta = holder.itemView.top + holder.body.top + y - scrollRv.paddingTop
        scrollRv.scrollBy(0, delta)
    }

    /** 章节异步加载完成 / 重绑后，若正是待恢复定位的那一章，把章内偏移补上（R8：就绪才清）。 */
    private fun maybeApplyPendingScroll(position: Int) {
        val ps = pendingScroll ?: return
        if (ps.first != position) return
        scrollRv.post { applyPendingScrollIfReady(ps.first) }
    }

    // ------------------------------------------------------------------
    // 章节 / 进度
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 内嵌插图（R54 / D-01）
    // ------------------------------------------------------------------

    private fun bookCacheDir(): File = File(NovelStore.cacheDir(this), novel.id)

    /**
     * 滚动模式正文：[NovelPaging.formatText] 的段落间距文本上，叠加本章标注 Span
     * （R57 / D-04：高亮 / 下划线 / 柔光，失配的不画），再把第 k 个 `[图片]` 占位替换成本章第 k 张插图。
     *
     * 只加 Span、不改字符长度，所以阅读进度 / 书签 / 章内偏移口径完全不受影响；
     * 没有插图（TXT / MOBI / 旧导入缓存 / 图片缺失）时退化为原样文本，占位文字照旧显示。
     */
    private fun buildBodyText(text: String, chapter: Int): CharSequence {
        // R85 / D-12：显示层繁转简（等长替换，不改变字符下标 / 标注 / 插图占位位置）
        val shown = if (NovelReaderPrefs.zhConvert(this)) ZhTw2s.convert(text) else text
        // R55 / D-02：隐藏空行只压行高不改字符下标（buildBodyText 里插图定位仍用原文偏移）
        // R57 / D-04：叠加本章标注（高亮 / 下划线 / 柔光），失配的不画
        val base = NovelPaging.formatText(
            shown, paraGapPx, collapseBlank, annotationMarks(chapter, text),
            dialogue = dialogueOn, dialogueQuotes = dialogueQuotes,
            textColor = colors.text,
        )
        val images = NovelImages.mapFor(bookCacheDir(), chapter)
        if (images.isEmpty()) return base
        val offsets = NovelText.placeholderOffsets(base)
        if (offsets.isEmpty()) return base
        val ssb = SpannableStringBuilder(base)
        val dm = resources.displayMetrics
        val availW = ((scrollRv.width.takeIf { it > 0 } ?: dm.widthPixels) - marginPx * 2).coerceAtLeast(dp(120))
        val maxH = (dm.heightPixels * 0.8f).toInt().coerceAtLeast(dp(160))
        for ((ordinal, start) in offsets.withIndex()) {
            val file = images[ordinal] ?: continue
            val bmp = loadIllustration(file, availW, maxH) ?: continue
            val drawable = BitmapDrawable(resources, bmp)
            val end = start + NovelText.IMAGE_PLACEHOLDER.length
            // 占位单独成行时整行居中；段内 inline 图只替换占位本身，不动正文
            val lineStart = text.lastIndexOf('\n', start - 1).let { if (it < 0) 0 else it + 1 }
            val nl = text.indexOf('\n', end)
            val lineEnd = if (nl < 0) text.length else nl
            if (lineStart <= start && end <= lineEnd &&
                text.substring(lineStart, start).isBlank() && text.substring(end, lineEnd).isBlank()
            ) {
                ssb.setSpan(
                    AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER),
                    lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            ssb.setSpan(ImageSpan(drawable), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ssb
    }

    /** 读插图位图（按目标尺寸降采样，LRU 缓存；失败返回 null，调用方退化为占位文字）。 */
    private fun loadIllustration(file: File, maxW: Int, maxH: Int): Bitmap? {
        val key = "${file.absolutePath}@${maxW}x$maxH"
        illustrationCache.get(key)?.let { return it }
        val bmp = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@runCatching null
            var sample = 1
            while (w / sample > maxW || h / sample > maxH) sample *= 2
            val opt = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, opt)
        }.getOrNull() ?: return null
        illustrationCache.put(key, bmp)
        return bmp
    }

    /**
     * 本章插图画廊（翻页 / 滚动两种模式通用）：全屏 Dialog + 复用漫画 [ZoomImageView]
     * （双指缩放 / 平移 / 双击缩放），上一张 / 下一张切换，不写进度、不动书签。
     */
    private fun showIllustrations() {
        val chapter = curChapter.coerceAtLeast(0)
        val files = NovelImages.list(bookCacheDir(), chapter)
        if (files.isEmpty()) {
            Feedback.info(this, getString(R.string.novel_reader_images_none))
            return
        }
        imagesDialog?.dismiss()
        val dm = resources.displayMetrics
        val maxW = (dm.widthPixels * 2).coerceAtLeast(720)
        val maxH = (dm.heightPixels * 2).coerceAtLeast(1280)
        val dlg = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
        }
        val title = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        val closeBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            contentDescription = getString(R.string.novel_reader_close)
            setOnClickListener { dlg.dismiss() }
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        val zoom = ZoomImageView(this).apply {
            fitMode = ZoomImageView.FitMode.FIT_SCREEN
            setBackgroundColor(0xFF000000.toInt())
        }
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val prevBtn = Button(this).apply { text = getString(R.string.novel_reader_images_prev) }
        val nextBtn = Button(this).apply { text = getString(R.string.novel_reader_images_next) }
        footer.addView(prevBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        footer.addView(nextBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)))
        root.addView(zoom, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        fun show(pos: Int) {
            val p = pos.coerceIn(0, files.size - 1)
            zoom.bitmap = loadIllustration(files[p], maxW, maxH)
            title.text = getString(R.string.novel_reader_images_title, p + 1, files.size)
            prevBtn.isEnabled = p > 0
            nextBtn.isEnabled = p < files.size - 1
            prevBtn.setOnClickListener { show(p - 1) }
            nextBtn.setOnClickListener { show(p + 1) }
        }
        dlg.setContentView(root)
        dlg.setOnDismissListener { imagesDialog = null }
        imagesDialog = dlg
        dlg.show()
        show(0)
    }

    private fun cacheKey(index: Int): String = "${novel.id}:$index"

    /**
     * 异步读章（N3 / v0.13.463）：缓存命中同步回调；未命中走 IO 线程读
     * `NovelStore.readChapterOrNull`，回主线程回调（`null` = 失败）。
     *
     * - 同一章被多处同时请求（滚动绑定 + 翻页）只读一次，回调挂在 [chapterWaiters] 上一起通知；
     * - 失败不写 LRU，真实请求记进 [failedChapters]，由 UI 显示「点按重试」；
     * - 空章缓存成 [TEXT_EMPTY]，下次直接命中；
     * - R112 预读请求（`prefetch = true`）失败只留在 [prefetchTried]，不把该章标成失败。
     */
    private fun requestChapter(index: Int, prefetch: Boolean = false, onLoaded: (String?) -> Unit) {
        if (index !in toc.indices) {
            onLoaded(null)
            return
        }
        chapterCache.get(cacheKey(index))?.let {
            onLoaded(it)
            return
        }
        if (failedChapters.contains(index)) {
            onLoaded(null)
            return
        }
        if (prefetch) prefetchTried.add(index) else strictLoads.add(index)
        val waiters = chapterWaiters.getOrPut(index) { ArrayList() }
        waiters.add(onLoaded)
        if (waiters.size > 1) return // 已在加载中：挂上等待者即可
        lifecycleScope.launch {
            val text = loadChapterText(index)
            val list = chapterWaiters.remove(index) ?: emptyList()
            val strict = strictLoads.remove(index)
            // R112：只有「预读」发起（无真实请求）时读取失败不标 failedChapters ——
            // 用户真正翻到那一章会再正常读一次，不会因为一次预读抖动就停在失败占位
            if (text == null) {
                if (strict) failedChapters.add(index)
            } else {
                failedChapters.remove(index)
            }
            if (isFinishing || isDestroyed) return@launch
            for (w in list) w(text)
        }
    }

    /**
     * R112：翻页模式邻章预读（参考 Tachiyomi 系「预加载窗口」思路）。
     *
     * 由 `pageView.onPageChanged` 触发（翻页 / 换章装载完成后都会回调）；判定在
     * [NovelChapterPrefetch.decide]。已缓存 / 正在加载 / 失败过 / 本会话试过的目标不再发起；
     * 预读只负责把正文预热进 [chapterCache]，不做任何 UI 与进度写入。
     */
    private fun maybePrefetchAdjacent() {
        if (!pageMode || !::novel.isInitialized) return
        val cur = curChapter
        fun ready(i: Int): Boolean =
            i !in toc.indices || chapterCache.get(cacheKey(i)) != null ||
                chapterWaiters.containsKey(i) || failedChapters.contains(i) ||
                prefetchTried.contains(i)
        val idx = when (NovelChapterPrefetch.decide(
            pageIndex = pageView.currentPage(),
            pageCount = pageView.pageCount(),
            hasNext = cur + 1 in toc.indices,
            hasPrev = cur - 1 in toc.indices,
            nextReady = ready(cur + 1),
            prevReady = ready(cur - 1),
        )) {
            NovelChapterPrefetch.Target.NEXT -> cur + 1
            NovelChapterPrefetch.Target.PREV -> cur - 1
            else -> return
        }
        requestChapter(idx, prefetch = true) { /* 只预热缓存；翻到该章时由缓存 / 等待者命中 */ }
    }

    private suspend fun loadChapterText(index: Int): String? {
        val key = cacheKey(index)
        chapterCache.get(key)?.let { return it }
        val raw = withContext(Dispatchers.IO) {
            // R85 / D-12：首次读章时后台加载可选外部词典（损坏自动回退内置表）
            if (!ZhTw2s.dictLoaded()) {
                ZhTw2s.loadDictionaryFrom(java.io.File(filesDir, ZhDictStore.DIR_NAME))
            }
            runCatching { NovelStore.readChapterOrNull(this@NovelReaderActivity, novel, index) }.getOrNull()
        }
        if (raw == null) return null
        val shown = if (raw.isBlank()) TEXT_EMPTY else raw
        chapterCache.put(key, shown)
        return shown
    }

    private fun gotoChapter(ch: Int, offset: Int) {
        if (ch !in toc.indices) {
            if (ch < 0) Feedback.info(this, getString(R.string.novel_reader_first_chapter))
            else Feedback.info(this, getString(R.string.novel_reader_last_chapter))
            return
        }
        // R58 / D-05 让位规则：朗读中用户手动跳到别的章（目录 / 书签 / 搜索 / 标注）→ 停止朗读
        if (ttsPlaying && ch != ttsChapter) stopTts()
        if (pageMode) {
            loadPageChapter(ch, offset.coerceAtLeast(0))
        } else {
            curChapter = ch
            curOffset = offset.coerceAtLeast(0)
            scrollToChapterOffset(ch, curOffset)
            updateProgressUi(force = true)
            scheduleSave()
        }
    }

    private fun syncPosition() {
        if (pageMode) {
            // 占位页（加载中 / 失败）不是阅读位置，别把它的 offset=0 当当前位置
            // R8：失败占位已不标 pageLoading，这里必须再按 failedChapters 排除，否则退出/改设置会把偏移冲成 0
            if (!pageLoading && !failedChapters.contains(curChapter) && pageView.chapterLength() > 0) {
                curOffset = pageView.currentOffset()
            }
        } else trackScrollPosition()
    }

    /**
     * 当前章已读字数（目录字数口径 = 去空白，见 [NovelText.countChars]）。
     * curOffset 是原始文本下标（含换行/空白），必须折算后再累加：旧实现直接拿 curOffset 与
     * charCount 比，换行/空白越多进度越虚高（章节 80% 就顶到 100%）。
     */
    private fun doneCharsInChapter(): Int {
        val len = toc.getOrNull(curChapter)?.charCount ?: 0
        if (len <= 0) return 0
        val raw = chapterCache.get(cacheKey(curChapter))
        if (raw == null || raw == TEXT_EMPTY) return curOffset.coerceIn(0, len)
        return doneCharsCounter.charsBefore(raw, curOffset).coerceIn(0, len)
    }

    private fun percentNow(): Int {
        val base = cumChars.getOrElse(curChapter) { 0 }
        return NovelText.percentOf(base + doneCharsInChapter(), totalChars)
    }

    private fun updateProgressUi(force: Boolean = false) {
        if (toc.isEmpty()) return
        val percent = percentNow()
        if (!force && percent == lastUiPercent && curChapter == lastUiChapter) {
            updateBookmarkIcon()
            return
        }
        lastUiPercent = percent
        lastUiChapter = curChapter
        progressTv.text = getString(R.string.novel_reader_progress, novel.title, curChapter + 1, toc.size, percent)
        suppressSeek = true
        seek.progress = percent
        suppressSeek = false
        updateBookmarkIcon()
    }

    private fun seekToPercent(p: Int) {
        if (toc.isEmpty()) return
        // R68 / D-09：定位公式与目录进度条共用 NovelCatalog.locate（p% → 千分比）
        val loc = NovelCatalog.locate(cumChars, totalChars, p.coerceIn(0, 100) * (NovelCatalog.PERMILLE / 100)) ?: return
        jumpToChapterChars(loc.first, loc.second)
    }

    /**
     * 跳到「第 ch 章、章内已读字数口径 offChars」的位置（seek 进度条 / 目录弹窗进度条共用）。
     * offChars 是字数口径（与目录 charCount 一致），gotoChapter 要的是原始文本下标：
     * 直接传会把落点整体前移（空白/换行越多偏得越多）。缓存命中当场换算；未命中
     * 先异步取章正文再换算跳转（后一次拖动用 seekToken 作废旧请求）。
     */
    private fun jumpToChapterChars(ch: Int, offChars: Int) {
        if (ch !in toc.indices) return
        val off = offChars.coerceAtLeast(0)
        val token = ++seekToken
        val cached = chapterCache.get(cacheKey(ch))
        if (cached != null) {
            gotoChapter(ch, if (cached == TEXT_EMPTY) off else NovelText.rawOffsetForChars(cached, off))
            return
        }
        if (failedChapters.contains(ch)) {
            gotoChapter(ch, off)
            return
        }
        requestChapter(ch) { text ->
            if (token != seekToken || isFinishing || isDestroyed) return@requestChapter
            gotoChapter(ch, if (text == null || text == TEXT_EMPTY) off else NovelText.rawOffsetForChars(text, off))
        }
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, SAVE_DEBOUNCE_MS)
    }

    private fun saveProgressNow() {
        handler.removeCallbacks(saveRunnable)
        if (!::novel.isInitialized || toc.isEmpty()) return
        syncPosition()
        NovelStore.saveProgress(this, novel.id, curChapter, curOffset, percentNow())
        NovelStore.markOpened(this, novel.id)
    }

    // ------------------------------------------------------------------
    // 目录 / 书签
    // ------------------------------------------------------------------

    /** 目录弹窗标题项（会话内缓存；TOC 变化时由 [buildCumChars] 清空）。 */
    private fun tocItems(): Array<String> =
        tocItemsCache ?: toc.map { it.title }.toTypedArray().also { tocItemsCache = it }

    private fun tocTicks(): List<Int> =
        tocTicksCache ?: NovelCatalog.tickPositions(cumChars, totalChars).also { tocTicksCache = it }

    private fun tocMajors(): Set<Int> =
        tocMajorsCache ?: NovelCatalog.majorMarks(tocTicks()).toSet().also { tocMajorsCache = it }

    /**
     * 目录弹窗（R68 / D-09 改版）：
     * - 标题区自带进度条：按各章字数占比打点（主刻度长、次刻度短），游标是当前阅读位置；
     *   点按 / 拖动进度条实时预览目标章，松手跳到该章；
     * - 列表改为单选样式（当前章高亮、自动滚到当前章附近），点某章照旧跳章；
     * - 目录项 / 刻度在本次阅读会话内缓存，反复开关不重复构造。
     */
    private fun showToc() {
        if (toc.isEmpty()) return
        val items = tocItems()
        tocDialog?.dismiss()
        val titleTv = UiKit.text(
            this,
            getString(R.string.novel_reader_toc_title, curChapter + 1, toc.size),
            17f, UiKit.cTitle(this), true
        )
        val strip = CatalogStripView(this).apply {
            positions = tocTicks()
            majors = tocMajors()
            marker = NovelCatalog.progressPermille(cumChars, totalChars, curChapter, doneCharsInChapter())
            contentDescription = getString(R.string.novel_reader_toc_strip_desc)
            onPreview = { pm ->
                val loc = NovelCatalog.locate(cumChars, totalChars, pm)
                titleTv.text = if (loc != null) {
                    getString(R.string.novel_reader_toc_preview, loc.first + 1, toc.size, toc[loc.first].title)
                } else {
                    getString(R.string.novel_reader_toc_title, curChapter + 1, toc.size)
                }
            }
            onSeek = { pm ->
                val loc = NovelCatalog.locate(cumChars, totalChars, pm)
                if (loc != null) {
                    jumpToChapterChars(loc.first, loc.second)
                    updateProgressUi(force = true)
                }
                tocDialog?.dismiss()
            }
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(4))
            addView(titleTv)
            addView(strip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { topMargin = dp(2) })
        }
        val dlg = AlertDialog.Builder(this)
            .setCustomTitle(titleBox)
            .setSingleChoiceItems(items, curChapter) { d, which ->
                gotoChapter(which, 0)
                updateProgressUi(force = true)
                d.dismiss()
            }
            .setNegativeButton(R.string.novel_reader_close, null)
            .show()
        // 目录很长时把列表滚到当前章附近（上面留 2 行上下文）
        dlg.listView?.setSelection((curChapter - 2).coerceAtLeast(0))
        tocDialog = dlg
    }

    /**
     * 只查当前位置是否命中书签，**不做位置同步**（R20 / v0.13.485）。
     * 调用方必须保证 curChapter/curOffset/页面区间已是最新（滚动回调 / 翻页回调已刷新）。
     */
    private fun bookmarkAtPosition(): NovelBookmark? {
        val ch = curChapter
        val (start, end) = if (pageMode) pageView.currentPageRange() else 0 to 0
        return findBookmark(bookmarks, ch, pageMode, start, end, curOffset)
    }

    private fun findCurrentBookmark(): NovelBookmark? {
        syncPosition()
        return bookmarkAtPosition()
    }

    private fun updateBookmarkIcon() {
        // 滚动时每帧都会走到这里：此前经 findCurrentBookmark 再做一次 syncPosition
        //（trackScrollPosition 又一次 findViewHolder + layout 计算），等于每帧白算两遍位置；
        // 且命中态没变时反复 setImageResource。现在只做一次纯查找 + 状态相同直接跳过。
        val on = bookmarkAtPosition() != null
        if (lastBookmarkIcon == on) return
        lastBookmarkIcon = on
        bookmarkBtn.setImageResource(if (on) R.drawable.ic_bookmark_on else R.drawable.ic_bookmark)
    }

    /**
     * 切换当前位置书签（R14 / v0.13.479）：
     * - 移除：同步完成；
     * - 添加：正文已在 LRU → 同步截摘录；未命中/仍是占位页 → 走 [requestChapter] 异步读回再落书签，
     *   不再在主线程同步读整章，也不会把「正在载入…」写进摘录；读失败用章节标题兜底，操作不丢。
     *   [pendingBookmark] 防止连点在同一位置重复添加。
     */
    private fun toggleCurrentBookmark() {
        syncPosition()
        // R20：位置刚同步过，直接用无同步版查找（此前 findCurrentBookmark 又 sync 了一次）
        val th = bookmarkAtPosition()
        if (th != null) {
            bookmarks = bookmarks.filterNot { it == th }
            NovelStore.saveBookmarks(this, novel.id, bookmarks)
            updateBookmarkIcon()
            Feedback.ok(this, getString(R.string.novel_reader_bookmark_removed))
            return
        }
        val ch = curChapter
        val off = curOffset.coerceAtLeast(0)
        val target = ch to off
        if (pendingBookmark == target) return
        val title = toc.getOrNull(ch)?.title.orEmpty()
        val cached = chapterCache.get(cacheKey(ch))
        if (cached != null) {
            addBookmark(ch, off, title, bookmarkExcerpt(cached, off, title))
            return
        }
        pendingBookmark = target
        requestChapter(ch) { text ->
            if (pendingBookmark != target) return@requestChapter
            pendingBookmark = null
            if (isFinishing || isDestroyed) return@requestChapter
            if (bookmarks.any { it.ch == ch && abs(it.off - off) <= 80 }) return@requestChapter
            addBookmark(ch, off, title, bookmarkExcerpt(text, off, title))
        }
    }

    private fun addBookmark(ch: Int, off: Int, title: String, excerpt: String) {
        val b = NovelBookmark(
            ch = ch,
            off = off,
            chapterTitle = title,
            excerpt = excerpt,
            createdAt = System.currentTimeMillis(),
        )
        bookmarks = (bookmarks + b).sortedWith(compareBy({ it.ch }, { it.off }))
        NovelStore.saveBookmarks(this, novel.id, bookmarks)
        updateBookmarkIcon()
        Feedback.ok(this, getString(R.string.novel_reader_bookmark_added))
    }

    private fun showBookmarksDialog() {
        val current = findCurrentBookmark()
        val sorted = bookmarks.sortedWith(compareBy({ it.ch }, { it.off }))
        val labels = ArrayList<String>()
        labels.add(getString(if (current != null) R.string.novel_reader_bookmark_remove_action else R.string.novel_reader_bookmark_add_action))
        for (b in sorted) {
            val time = android.text.format.DateFormat.format("MM-dd HH:mm", b.createdAt).toString()
            labels.add(getString(R.string.novel_reader_bookmark_item, b.chapterTitle, b.excerpt, time))
        }
        bookmarksDialog?.dismiss()
        bookmarksDialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.novel_reader_bookmark_dialog_title, sorted.size))
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) {
                    toggleCurrentBookmark()
                    updateProgressUi(force = true)
                } else {
                    val b = sorted[which - 1]
                    gotoChapter(b.ch, b.off)
                    updateProgressUi(force = true)
                }
            }
            .setNegativeButton(R.string.novel_reader_close, null)
            .show()
    }

    // ------------------------------------------------------------------
    // 阅读设置
    // ------------------------------------------------------------------

    private fun showSettingsDialog() {
        // 选完一项会回调 showSettingsDialog() 重建列表刷新数值；旧弹窗不关就会一层压一层，
        // 返回时要连关好几层，下层行里的数值还是旧的
        settingsDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val scroll = ScrollView(this).apply { addView(box) }

        // R80 / D-10：AI 章节总结入口（复用 设置 → 翻译 → 云端 LLM 通道；结果按书+章+模型+预设缓存）
        addSettingRow(box, "AI 章节总结", "剧情梗概 / 人物关系 / 一句话") {
            settingsDialog?.dismiss()
            showSummaryDialog()
        }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_font),
            getString(R.string.novel_reader_unit_sp, NovelReaderPrefs.fontSp(this)),
        ) {
            val values = (NovelReaderPrefs.FONT_MIN..NovelReaderPrefs.FONT_MAX step 2).toList()
            chooseDialog(
                getString(R.string.novel_reader_setting_font),
                values.map { getString(R.string.novel_reader_unit_sp, it) }.toTypedArray(),
                values.indexOf(NovelReaderPrefs.fontSp(this)).coerceAtLeast(0),
            ) { idx ->
                NovelReaderPrefs.setFontSp(this, values[idx])
                applySettings()
                showSettingsDialog()
            }
        }
        // R55 / D-02：字体族
        val familyLabels = arrayOf(
            getString(R.string.novel_reader_font_system), getString(R.string.novel_reader_font_serif),
            getString(R.string.novel_reader_font_sans),
        )
        addSettingRow(
            box, getString(R.string.novel_reader_setting_font_family),
            familyLabels[NovelReaderPrefs.fontFamily(this)],
        ) {
            chooseDialog(
                getString(R.string.novel_reader_setting_font_family), familyLabels,
                NovelReaderPrefs.fontFamily(this),
            ) { idx ->
                NovelReaderPrefs.setFontFamily(this, idx)
                applySettings()
                showSettingsDialog()
            }
        }
        // R55 / D-02：字重
        val weightLabels = arrayOf(
            getString(R.string.novel_reader_weight_normal), getString(R.string.novel_reader_weight_bold),
        )
        addSettingRow(
            box, getString(R.string.novel_reader_setting_font_weight),
            weightLabels[NovelReaderPrefs.fontWeight(this)],
        ) {
            chooseDialog(
                getString(R.string.novel_reader_setting_font_weight), weightLabels,
                NovelReaderPrefs.fontWeight(this),
            ) { idx ->
                NovelReaderPrefs.setFontWeight(this, idx)
                applySettings()
                showSettingsDialog()
            }
        }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_line_gap),
            getString(R.string.novel_reader_line_gap_value, NovelReaderPrefs.lineGapPercent(this) / 100f),
        ) {
            val values = (100..200 step 10).toList()
            chooseDialog(
                getString(R.string.novel_reader_setting_line_gap),
                values.map { getString(R.string.novel_reader_line_gap_value, it / 100f) }.toTypedArray(),
                values.indexOf(NovelReaderPrefs.lineGapPercent(this)).coerceAtLeast(0),
            ) { idx ->
                NovelReaderPrefs.setLineGapPercent(this, values[idx])
                applySettings()
                showSettingsDialog()
            }
        }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_para_gap),
            getString(R.string.novel_reader_unit_dp, NovelReaderPrefs.paraGapDp(this)),
        ) {
            val values = PARA_GAP_OPTIONS
            chooseDialog(
                getString(R.string.novel_reader_setting_para_gap),
                values.map { getString(R.string.novel_reader_unit_dp, it) }.toTypedArray(),
                values.indexOf(NovelReaderPrefs.paraGapDp(this)).coerceAtLeast(0),
            ) { idx ->
                NovelReaderPrefs.setParaGapDp(this, values[idx])
                applySettings()
                showSettingsDialog()
            }
        }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_margin),
            getString(R.string.novel_reader_unit_dp, NovelReaderPrefs.marginDp(this)),
        ) {
            val values = listOf(12, 16, 20, 24, 28, 32, 40)
            chooseDialog(
                getString(R.string.novel_reader_setting_margin),
                values.map { getString(R.string.novel_reader_unit_dp, it) }.toTypedArray(),
                values.indexOf(NovelReaderPrefs.marginDp(this)).coerceAtLeast(0),
            ) { idx ->
                NovelReaderPrefs.setMarginDp(this, values[idx])
                applySettings()
                showSettingsDialog()
            }
        }
        // R55 / D-02：内容宽度（0 自动跟随边距；否则 320..720dp 居中）
        addSettingRow(
            box, getString(R.string.novel_reader_setting_content_width),
            if (NovelReaderPrefs.contentWidthDp(this) == NovelReaderPrefs.WIDTH_AUTO) {
                getString(R.string.novel_reader_width_auto)
            } else {
                getString(R.string.novel_reader_unit_dp, NovelReaderPrefs.contentWidthDp(this))
            },
        ) {
            val values = listOf(NovelReaderPrefs.WIDTH_AUTO, 320, 400, 480, 560, 640, 720)
            chooseDialog(
                getString(R.string.novel_reader_setting_content_width),
                values.map {
                    if (it == NovelReaderPrefs.WIDTH_AUTO) getString(R.string.novel_reader_width_auto)
                    else getString(R.string.novel_reader_unit_dp, it)
                }.toTypedArray(),
                values.indexOf(NovelReaderPrefs.contentWidthDp(this)).coerceAtLeast(0),
            ) { idx ->
                NovelReaderPrefs.setContentWidthDp(this, values[idx])
                applySettings()
                showSettingsDialog()
            }
        }
        // R55 / D-02：隐藏空行（只压行高，不改字符偏移）
        addSettingRow(
            box, getString(R.string.novel_reader_setting_hide_blank),
            getString(if (NovelReaderPrefs.hideBlank(this)) R.string.novel_reader_setting_on else R.string.novel_reader_setting_off),
        ) {
            NovelReaderPrefs.setHideBlank(this, !NovelReaderPrefs.hideBlank(this))
            applySettings()
            showSettingsDialog()
        }
        // R62 / D-06：对白样式（引号配对高亮）——开关 + 引号集
        addSettingRow(
            box, getString(R.string.novel_reader_setting_dialogue),
            getString(if (NovelReaderPrefs.dialogueStyle(this)) R.string.novel_reader_setting_on else R.string.novel_reader_setting_off),
        ) {
            NovelReaderPrefs.setDialogueStyle(this, !NovelReaderPrefs.dialogueStyle(this))
            applySettings()
            showSettingsDialog()
        }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_dialogue_quotes),
            NovelReaderPrefs.dialogueQuotes(this),
        ) {
            val et = EditText(this).apply {
                hint = getString(R.string.novel_reader_dialogue_quotes_hint)
                setText(NovelReaderPrefs.dialogueQuotes(this@NovelReaderActivity))
            }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.novel_reader_setting_dialogue_quotes))
                .setView(et)
                .setPositiveButton("保存") { _, _ ->
                    NovelReaderPrefs.setDialogueQuotes(this, et.text.toString())
                    applySettings()
                    showSettingsDialog()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        // R73 / D-11：专注模式（上下遮罩压暗 + 高度可调；阅读页里也能直接拖边界线）
        addSettingRow(
            box, getString(R.string.novel_reader_setting_focus),
            getString(if (NovelReaderPrefs.focusEnabled(this)) R.string.novel_reader_setting_on else R.string.novel_reader_setting_off),
        ) {
            NovelReaderPrefs.setFocusEnabled(this, !NovelReaderPrefs.focusEnabled(this))
            applySettings()
            showSettingsDialog()
        }
        val focusPctValues = (0..NovelFocusMask.MAX_PERCENT step 5).toList()
        addSettingRow(
            box, getString(R.string.novel_reader_setting_focus_top),
            getString(R.string.novel_reader_focus_percent_value, NovelReaderPrefs.focusBands(this).first),
        ) {
            val curTop = NovelReaderPrefs.focusBands(this).first
            chooseDialog(
                getString(R.string.novel_reader_setting_focus_top),
                focusPctValues.map { getString(R.string.novel_reader_focus_percent_value, it) }.toTypedArray(),
                focusPctValues.indexOf(curTop).coerceAtLeast(0),
            ) { idx ->
                // 两层之和上限 80% 由 setFocusTopPercent 内部钳位（会连带收一点下遮罩）
                NovelReaderPrefs.setFocusTopPercent(this, focusPctValues[idx])
                applySettings()
                showSettingsDialog()
            }
        }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_focus_bottom),
            getString(R.string.novel_reader_focus_percent_value, NovelReaderPrefs.focusBands(this).second),
        ) {
            val curBottom = NovelReaderPrefs.focusBands(this).second
            chooseDialog(
                getString(R.string.novel_reader_setting_focus_bottom),
                focusPctValues.map { getString(R.string.novel_reader_focus_percent_value, it) }.toTypedArray(),
                focusPctValues.indexOf(curBottom).coerceAtLeast(0),
            ) { idx ->
                NovelReaderPrefs.setFocusBottomPercent(this, focusPctValues[idx])
                applySettings()
                showSettingsDialog()
            }
        }
        val bgLabels = arrayOf(
            getString(R.string.novel_reader_bg_follow), getString(R.string.novel_reader_bg_paper1),
            getString(R.string.novel_reader_bg_paper2), getString(R.string.novel_reader_bg_night),
            getString(R.string.novel_reader_bg_custom),
        )
        addSettingRow(
            box, getString(R.string.novel_reader_setting_bg),
            bgLabels[NovelReaderPrefs.bgMode(this)],
        ) {
            chooseDialog(getString(R.string.novel_reader_setting_bg), bgLabels, NovelReaderPrefs.bgMode(this)) { idx ->
                if (idx == NovelReaderPrefs.BG_CUSTOM) {
                    // 选「自定义」先挑一套预设配色，再写 theme_custom + 切到自定义档
                    showCustomThemeDialog()
                } else {
                    NovelReaderPrefs.setBgMode(this, idx)
                    applySettings()
                    showSettingsDialog()
                }
            }
        }
        val modeLabels = arrayOf(
            getString(R.string.novel_reader_mode_scroll), getString(R.string.novel_reader_mode_page),
        )
        addSettingRow(
            box, getString(R.string.novel_reader_setting_page_mode),
            modeLabels[NovelReaderPrefs.pageMode(this)],
        ) {
            chooseDialog(getString(R.string.novel_reader_setting_page_mode), modeLabels, NovelReaderPrefs.pageMode(this)) { idx ->
                NovelReaderPrefs.setPageMode(this, idx)
                applySettings()
                showSettingsDialog()
            }
        }
        // R113：左右翻页模式定时自动翻页间隔（与漫画 [AutoPageTurn] 同档位；独立键，默认关）
        addSettingRow(
            box, "自动翻页间隔（左右翻页）",
            AutoPageTurn.labelOf(NovelReaderPrefs.autoTurnLevel(this)),
        ) {
            val labels = AutoPageTurn.LABELS
            chooseDialog(
                "自动翻页间隔（左右翻页）", labels,
                NovelReaderPrefs.autoTurnLevel(this).coerceIn(0, labels.size - 1),
            ) { idx ->
                NovelReaderPrefs.setAutoTurnLevel(this, idx)
                kickAutoTurn()
                showSettingsDialog()
            }
        }
        // R55 / D-02：分栏（仅左右翻页模式生效；自动档宽屏 ≥600dp 才双栏）
        val colLabels = arrayOf(
            getString(R.string.novel_reader_columns_auto), getString(R.string.novel_reader_columns_single),
            getString(R.string.novel_reader_columns_double),
        )
        addSettingRow(
            box, getString(R.string.novel_reader_setting_columns),
            colLabels[NovelReaderPrefs.columns(this)],
        ) {
            chooseDialog(
                getString(R.string.novel_reader_setting_columns), colLabels, NovelReaderPrefs.columns(this),
            ) { idx ->
                NovelReaderPrefs.setColumns(this, idx)
                applySettings()
                showSettingsDialog()
            }
        }
        // R55 / D-02：屏幕常亮（与漫画 reader_keep_screen_on 口径一致但独立键，互不影响）
        addSettingRow(
            box, getString(R.string.novel_reader_setting_keep_on),
            getString(if (NovelReaderPrefs.keepScreenOn(this)) R.string.novel_reader_setting_on else R.string.novel_reader_setting_off),
        ) {
            NovelReaderPrefs.setKeepScreenOn(this, !NovelReaderPrefs.keepScreenOn(this))
            readStyle()
            showSettingsDialog()
        }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_images),
            getString(
                R.string.novel_reader_images_count,
                NovelImages.list(bookCacheDir(), curChapter.coerceAtLeast(0)).size,
            ),
        ) { showIllustrations() }
        addSettingRow(
            box, getString(R.string.novel_reader_setting_vol_key),
            getString(if (NovelReaderPrefs.volKey(this)) R.string.novel_reader_setting_on else R.string.novel_reader_setting_off),
        ) {
            NovelReaderPrefs.setVolKey(this, !NovelReaderPrefs.volKey(this))
            showSettingsDialog()
        }

        // R85 / D-12：繁体正文转简体显示（默认关；显示层等长转换）
        addSettingRow(
            box, getString(R.string.novel_reader_setting_zh_convert),
            getString(if (NovelReaderPrefs.zhConvert(this)) R.string.novel_reader_setting_on else R.string.novel_reader_setting_off),
        ) {
            NovelReaderPrefs.setZhConvert(this, !NovelReaderPrefs.zhConvert(this))
            applySettings()
            showSettingsDialog()
        }
        settingsDialog = AlertDialog.Builder(this)
            .setTitle(R.string.novel_reader_settings)
            .setView(scroll)
            .setNegativeButton(R.string.novel_reader_close, null)
            .show()
    }

    /** 自定义配色（R55 / D-02）：挑一套预设写入 `novel_reader_theme_custom` 并把背景切到「自定义」。 */
    private fun showCustomThemeDialog() {
        val labels = resources.getStringArray(R.array.novel_reader_custom_palette_names)
        val palettes = NovelReaderStyle.CUSTOM_PALETTES
        val cur = NovelReaderStyle.parseTheme(NovelReaderPrefs.themeCustom(this))
        val checked = palettes.indexOfFirst { it == cur }.coerceAtLeast(0)
        chooseDialog(getString(R.string.novel_reader_setting_theme_custom), labels, checked) { idx ->
            val p = palettes.getOrNull(idx) ?: return@chooseDialog
            NovelReaderPrefs.setThemeCustom(this, NovelReaderStyle.encodeTheme(p))
            NovelReaderPrefs.setBgMode(this, NovelReaderPrefs.BG_CUSTOM)
            applySettings()
            showSettingsDialog()
        }
    }

    // ------------------------------------------------------------------
    // 书内搜索（R56 / D-03）
    // ------------------------------------------------------------------

    /**
     * 书内搜索弹窗：输入关键词 + 范围（本卷 / 全书）；后台分章搜索，结果按章聚合，
     * 片段命中高亮；点结果用现有 `gotoChapter(章, 偏移)` 定位。关闭弹窗即取消未完成的搜索。
     */
    private fun showSearchDialog() {
        searchDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val input = EditText(this).apply {
            hint = getString(R.string.novel_reader_search_hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(UiKit.cTitle(this@NovelReaderActivity))
            setHintTextColor(UiKit.cValue(this@NovelReaderActivity))
        }
        box.addView(input)
        val scopeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbChapter = RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.novel_reader_search_scope_chapter)
        }
        val rbBook = RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.novel_reader_search_scope_book)
        }
        scopeGroup.addView(rbChapter)
        scopeGroup.addView(rbBook)
        rbBook.isChecked = true
        box.addView(scopeGroup)
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiKit.cValue(this@NovelReaderActivity))
        }
        statusRow.addView(statusTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val searchBtn = Button(this).apply { text = getString(R.string.novel_reader_search_action) }
        statusRow.addView(searchBtn)
        box.addView(statusRow)
        val resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(resultBox) }
        box.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300)))

        searchBtn.setOnClickListener {
            val q = NovelSearch.normalizeQuery(input.text?.toString())
            if (q.isEmpty()) {
                statusTv.text = getString(R.string.novel_reader_search_empty)
                return@setOnClickListener
            }
            val wholeBook = scopeGroup.checkedRadioButtonId == rbBook.id
            val start = if (wholeBook) 0 else curChapter.coerceIn(0, maxOf(0, toc.size - 1))
            val count = if (wholeBook) toc.size else 1
            searchJob?.cancel()
            val token = ++searchToken
            searchBtn.isEnabled = false
            statusTv.text = getString(R.string.novel_reader_search_running)
            resultBox.removeAllViews()
            searchJob = lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    val raw = NovelSearch.searchBook(
                        chapterCount = count,
                        loader = { rel -> chapterTextForSearch(start + rel) },
                        query = q,
                        isCancelled = { token != searchToken },
                    )
                    NovelSearch.shiftChapters(raw, start)
                }
                if (token != searchToken || isFinishing || isDestroyed) return@launch
                searchBtn.isEnabled = true
                statusTv.text = when {
                    res.shown == 0 -> getString(R.string.novel_reader_search_none)
                    res.truncated -> getString(R.string.novel_reader_search_truncated, res.shown)
                    else -> getString(R.string.novel_reader_search_count, res.shown)
                }
                renderSearchResults(resultBox, res)
            }
        }

        searchDialog = AlertDialog.Builder(this)
            .setTitle(R.string.novel_reader_search)
            .setView(box)
            .setNegativeButton(R.string.novel_reader_close, null)
            .setOnDismissListener {
                // 关闭弹窗 = 取消未完成搜索，丢弃过期回调
                searchToken++
                searchJob?.cancel()
                searchJob = null
                searchDialog = null
            }
            .show()
    }

    /** 搜索用读章：先命中内存 LRU，否则磁盘读；占位文案不是正文，返回 null 跳过。 */
    private fun chapterTextForSearch(ch: Int): String? {
        if (ch !in toc.indices) return null
        val cached = chapterCache.get(cacheKey(ch)) ?: runCatching {
            NovelStore.readChapterOrNull(this, novel, ch)
        }.getOrNull() ?: return null
        if (cached.isBlank() || cached == TEXT_EMPTY || cached == TEXT_LOADING ||
            cached == TEXT_FAILED || cached == TEXT_FAILED_PAGE
        ) return null
        return cached
    }

    /** 渲染搜索结果：按章标题分组，片段命中用强调色底 + 白字 + 加粗高亮（跨行片段已在纯函数里压成单空格）。 */
    private fun renderSearchResults(box: LinearLayout, res: NovelSearch.Result) {
        val accent = androidx.core.content.ContextCompat.getColor(this, R.color.accent)
        box.removeAllViews()
        for (g in res.groups) {
            val title = toc.getOrNull(g.chapter)?.title.orEmpty().ifBlank { "#${g.chapter + 1}" }
            box.addView(TextView(this).apply {
                text = getString(R.string.novel_reader_search_group, title, g.hits.size)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(accent)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(10), 0, dp(4))
            })
            for (h in g.hits) {
                val sn = h.snippet
                val ssb = SpannableStringBuilder()
                if (sn.prefixEllipsis) ssb.append("…")
                val base = ssb.length
                ssb.append(sn.text)
                if (sn.suffixEllipsis) ssb.append("…")
                val hs = (base + sn.hlStart).coerceIn(base, ssb.length)
                val he = (base + sn.hlEnd).coerceIn(hs, ssb.length)
                if (he > hs) {
                    ssb.setSpan(BackgroundColorSpan(accent), hs, he, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(ForegroundColorSpan(0xFFFFFFFF.toInt()), hs, he, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(StyleSpan(Typeface.BOLD), hs, he, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                box.addView(TextView(this).apply {
                    text = ssb
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(colors.text)
                    setLineSpacing(0f, 1.25f)
                    setPadding(0, dp(8), 0, dp(8))
                    isClickable = true
                    setOnClickListener {
                        gotoChapter(h.chapter, h.offset)
                        searchDialog?.dismiss()
                    }
                })
            }
        }
    }

    // ------------------------------------------------------------------
    // 书内标注 / 高亮 + 批注（R57 / D-04）
    // ------------------------------------------------------------------

    /**
     * 上下滚动模式正文的选择菜单回调：长按选字后系统菜单里追加「标注」。
     * 滚动模式正文与章原文逐字符同长（段落间距 / 隐藏空行 / 高亮都只挂 Span 不改字符），
     * 所以 `selectionStart/End` 可直接当章内偏移存。
     */
    private fun annotationSelectionCallback(tv: TextView, chapter: Int): ActionMode.Callback =
        object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_ID_ANNOTATE, Menu.NONE, R.string.novel_reader_annotation_menu)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (item.itemId != MENU_ID_ANNOTATE) return false
                val a = tv.selectionStart
                val b = tv.selectionEnd
                val s = minOf(a, b)
                val e = maxOf(a, b)
                mode.finish()
                val raw = chapterCache.get(cacheKey(chapter))
                if (s >= 0 && e > s && raw != null && e <= raw.length) askAnnotationNote(chapter, s, e)
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) = Unit
        }

    /**
     * 新建 / 编辑标注弹窗：摘录预览 + 批注输入框（可留空）。
     * 新建走 [NovelAnnotations.mergeAdd]（同章重叠标注替换为新的），编辑走 [NovelAnnotations.edit]。
     */
    private fun askAnnotationNote(chapter: Int, start: Int, end: Int, existing: NovelAnnotation? = null) {
        val quote: String
        val s: Int
        val e: Int
        if (existing != null) {
            quote = existing.quote
            s = existing.start
            e = existing.end
        } else {
            val raw = chapterCache.get(cacheKey(chapter)) ?: return
            val len = raw.length
            s = start.coerceIn(0, len)
            e = end.coerceIn(s, len)
            if (e <= s) return
            quote = raw.substring(s, e)
        }
        val preview = TextView(this).apply {
            text = quote
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiKit.cValue(this@NovelReaderActivity))
        }
        val input = EditText(this).apply {
            hint = getString(R.string.novel_reader_annotation_note_hint)
            setText(existing?.note.orEmpty())
            setTextColor(UiKit.cTitle(this@NovelReaderActivity))
            setHintTextColor(UiKit.cValue(this@NovelReaderActivity))
            minLines = 2
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        box.addView(preview)
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(
                if (existing == null) R.string.novel_reader_annotation_add_title
                else R.string.novel_reader_annotation_edit_title,
            )
            .setView(box)
            .setPositiveButton(R.string.novel_reader_annotation_save) { _, _ ->
                val note = input.text?.toString().orEmpty().trim()
                if (existing != null) {
                    annotations = NovelAnnotations.edit(annotations, existing.id, note)
                } else {
                    val now = System.currentTimeMillis()
                    annotations = NovelAnnotations.mergeAdd(
                        annotations,
                        NovelAnnotation(
                            id = "an_${now}_$s",
                            ch = chapter,
                            start = s,
                            end = e,
                            quote = quote,
                            style = NovelAnnotations.STYLE_HIGHLIGHT,
                            note = note,
                            createdAt = now,
                        ),
                    )
                }
                NovelStore.saveAnnotations(this, novel.id, annotations)
                refreshAfterAnnotationChange()
            }
            .setNegativeButton(R.string.novel_reader_cancel, null)
            .show()
    }

    /** 标注增删改后的界面刷新：翻页模式重排当前章（保持章内偏移），滚动模式重绑可见章，列表开着则重建。 */
    private fun refreshAfterAnnotationChange() {
        if (pageMode) {
            val raw = chapterCache.get(cacheKey(curChapter))
            if (raw != null) applyPageChapter(raw, curOffset)
        } else {
            scrollAdapter.notifyDataSetChanged()
        }
        if (annotationsDialog?.isShowing == true) showAnnotationsDialog()
    }

    /** 标注列表（与书签并列的独立入口）：按章序排列，每条显示章名（失配加「位置待校正」）、摘录、批注。 */
    private fun showAnnotationsDialog() {
        annotationsDialog?.dismiss()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sorted = annotations.sortedWith(compareBy({ it.ch }, { it.start }, { it.end }))
        if (sorted.isEmpty()) {
            box.addView(TextView(this).apply {
                text = getString(R.string.novel_reader_annotation_none)
                setPadding(dp(20), dp(20), dp(20), dp(20))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(UiKit.cValue(this@NovelReaderActivity))
            })
        }
        for (a in sorted) {
            val chTitle = toc.getOrNull(a.ch)?.title.orEmpty().ifBlank { "#${a.ch + 1}" }
            val raw = chapterCache.get(cacheKey(a.ch))
            val orphan = raw != null && NovelAnnotations.anchor(a, raw).orphan
            val ssb = SpannableStringBuilder()
            val head = if (orphan) {
                getString(R.string.novel_reader_annotation_orphan) + " · " + chTitle
            } else chTitle
            ssb.append(head)
            val quoteStart = ssb.length
            ssb.append("\n").append(a.quote.take(80))
            ssb.setSpan(ForegroundColorSpan(UiKit.cValue(this@NovelReaderActivity)), quoteStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (a.note.isNotBlank()) {
                val noteStart = ssb.length
                ssb.append("\n").append("✎ ").append(a.note)
                ssb.setSpan(ForegroundColorSpan(colors.text), noteStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            box.addView(TextView(this).apply {
                text = ssb
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(androidx.core.content.ContextCompat.getColor(this@NovelReaderActivity, R.color.accent))
                setLineSpacing(0f, 1.25f)
                setPadding(dp(20), dp(10), dp(20), dp(10))
                isClickable = true
                setOnClickListener { showAnnotationActions(a) }
            })
        }
        val scroll = ScrollView(this).apply { addView(box) }
        annotationsDialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.novel_reader_annotation_dialog_title, sorted.size))
            .setView(scroll)
            .setNegativeButton(R.string.novel_reader_close, null)
            .setOnDismissListener { annotationsDialog = null }
            .show()
    }

    /** 单条标注的操作：跳转到此 / 编辑批注 / 删除标注。 */
    private fun showAnnotationActions(a: NovelAnnotation) {
        val options = arrayOf(
            getString(R.string.novel_reader_annotation_goto),
            getString(R.string.novel_reader_annotation_edit),
            getString(R.string.novel_reader_annotation_delete),
        )
        AlertDialog.Builder(this)
            .setTitle(a.quote.take(40))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        annotationsDialog?.dismiss()
                        val raw = chapterCache.get(cacheKey(a.ch)) ?: runCatching {
                            NovelStore.readChapterOrNull(this, novel, a.ch)
                        }.getOrNull()
                        val off = raw?.let { NovelAnnotations.anchor(a, it).start } ?: a.start
                        gotoChapter(a.ch, off.coerceAtLeast(0))
                    }
                    1 -> askAnnotationNote(a.ch, a.start, a.end, a)
                    2 -> {
                        annotations = NovelAnnotations.remove(annotations, a.id)
                        NovelStore.saveAnnotations(this, novel.id, annotations)
                        refreshAfterAnnotationChange()
                    }
                }
            }
            .setNegativeButton(R.string.novel_reader_cancel, null)
            .show()
    }

    // ------------------------------------------------------------------
    // 朗读（R58 / D-05）：系统 TextToSpeech，游标 = 章 + 段（片段带原文偏移）
    // ------------------------------------------------------------------

    private val ttsListener = object : NovelTtsController.Listener {
        override fun onTtsReady() {
            updateTtsUi()
        }

        override fun onTtsUnavailable() {
            ttsInitFailed = true
            ttsPlaying = false
            updateTtsUi()
            Feedback.info(this@NovelReaderActivity, getString(R.string.novel_tts_unavailable))
        }

        override fun onSegmentStart(index: Int) {
            if (index !in ttsSegments.indices) return
            ttsIndex = index
            val seg = ttsSegments[index]
            // 游标跟随画面：直接跳到该片段起点（同时更新阅读进度，退出可续）
            gotoChapter(ttsChapter, seg.start)
            updateTtsUi()
        }

        override fun onSegmentDone(index: Int) {
            if (!ttsPlaying || index != ttsIndex) return
            // 睡眠定时「本章结束」：读完本章最后一段就停
            if (ttsSleepChapterEnd && index >= ttsSegments.lastIndex) {
                ttsSleepChapterEnd = false
                ttsSleepUntil = 0L
                stopTts()
                Feedback.info(this@NovelReaderActivity, getString(R.string.novel_tts_sleep_done))
                return
            }
            if (index + 1 < ttsSegments.size) {
                ttsIndex = index + 1
                speakTtsSegment()
                return
            }
            // 本章读完：自动续读下一章（空章不续）
            if (!checkAutoContinue()) return
        }

        override fun onTtsError(index: Int, message: String?) {
            ttsPlaying = false
            updateTtsUi()
            Feedback.info(this@NovelReaderActivity, getString(R.string.novel_tts_error))
        }

        override fun onAudioFocusLost() {
            if (ttsPlaying) {
                pauseTts()
                Feedback.info(this@NovelReaderActivity, getString(R.string.novel_tts_focus_lost))
            }
        }
    }

    private fun ensureTts(): NovelTtsController? {
        if (ttsInitFailed) return null
        tts?.let { return it }
        val c = try {
            NovelTtsController(this, ttsListener)
        } catch (t: Throwable) {
            ttsInitFailed = true
            return null
        }
        tts = c
        return c
    }

    private fun ttsChapterText(ch: Int): String? {
        val cached = chapterCache.get(cacheKey(ch))
        if (!cached.isNullOrBlank()) return cached
        return runCatching { NovelStore.readChapterOrNull(this, novel, ch) }.getOrNull()
    }

    /** 打开朗读控制条：播放/暂停、上一段/下一段、语速、自动续读、睡眠定时。 */
    /**
     * R80 / D-10：AI 章节总结。
     *
     * 入口在阅读设置列表第一行；复用「设置 → 翻译 → 云端 LLM」的同一套通道与模型（不建第二套 Provider 配置），
     * 多端点保底与熔断沿用翻译通道的 CloudFailover 口径（见 [ChapterSummary]）。
     * 预设：剧情梗概 / 人物关系 / 一句话 / 自定义；结果按书 + 章 + 模型 + 预设缓存（命中不请求）。
     * 弹窗内统一标注「AI 生成」，支持切换预设后自动重生、强制重新生成、复制；生成中的任务随弹窗关闭 / 页面销毁取消。
     */
    private fun showSummaryDialog() {
        summaryDialog?.dismiss()
        val ch = curChapter
        if (ch !in toc.indices) {
            Feedback.info(this, "当前没有可总结的章节", 18)
            return
        }
        val chTitle = toc.getOrNull(ch)?.title ?: "第 ${ch + 1} 章"
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val presetBtn = Button(this).apply { isAllCaps = false }
        val statusTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(colors.link)
            setPadding(0, dp(6), 0, dp(4))
        }
        val resultTv = TextView(this).apply {
            textSize = 15f
            setTextColor(colors.text)
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(8))
        }
        val scroll = ScrollView(this).apply {
            addView(resultTv)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(280)
            )
        }
        box.addView(presetBtn)
        box.addView(statusTv)
        box.addView(scroll)

        fun refreshPresetLabel() {
            val suffix = if (summaryPreset == ChapterSummary.Preset.CUSTOM && summaryCustom.isNotBlank()) {
                "（${summaryCustom.take(12)}）"
            } else {
                ""
            }
            presetBtn.text = "预设：${summaryPreset.title}$suffix"
        }

        fun start(force: Boolean) {
            summaryJob?.cancel()
            val preset = summaryPreset
            val custom = summaryCustom
            statusTv.text = "正在生成（${preset.title}）…"
            resultTv.text = ""
            summaryJob = lifecycleScope.launch {
                val text = loadChapterText(ch)
                if (isFinishing || isDestroyed) return@launch
                if (text.isNullOrBlank() || text == TEXT_EMPTY) {
                    statusTv.text = "本章正文还没加载出来，稍后再试"
                    return@launch
                }
                val outcome = ChapterSummary.summarize(
                    this@NovelReaderActivity, novel.id, ch, chTitle, text,
                    preset = preset, custom = custom, force = force,
                )
                if (isFinishing || isDestroyed) return@launch
                when (outcome) {
                    is ChapterSummary.Outcome.Ok -> {
                        statusTv.text = if (outcome.fromCache) {
                            "AI 生成 · ${preset.title} · 缓存命中（不重复请求）"
                        } else {
                            "AI 生成 · ${preset.title} · ${outcome.model}"
                        }
                        resultTv.text = outcome.summary
                    }
                    is ChapterSummary.Outcome.NeedsConfig -> statusTv.text = outcome.message
                    is ChapterSummary.Outcome.Failed -> statusTv.text = outcome.message
                }
            }
        }

        presetBtn.setOnClickListener {
            val labels = ChapterSummary.PRESETS.map { it.title }.toTypedArray()
            val cur = ChapterSummary.PRESETS.indexOf(summaryPreset).coerceAtLeast(0)
            chooseDialog("总结预设", labels, cur) { idx ->
                val p = ChapterSummary.PRESETS.getOrNull(idx) ?: ChapterSummary.Preset.PLOT
                if (p == ChapterSummary.Preset.CUSTOM) {
                    val input = EditText(this).apply {
                        hint = "例如：只列出本章的伏笔与回收"
                        setText(summaryCustom)
                        minLines = 2
                    }
                    AlertDialog.Builder(this)
                        .setTitle("自定义总结要求")
                        .setView(input)
                        .setPositiveButton("确定") { _, _ ->
                            summaryCustom = input.text.toString().trim()
                            if (summaryCustom.isEmpty()) {
                                Feedback.info(this, "自定义要求不能为空", 18)
                            } else {
                                summaryPreset = ChapterSummary.Preset.CUSTOM
                                refreshPresetLabel()
                                start(force = false)
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                } else {
                    summaryPreset = p
                    refreshPresetLabel()
                    start(force = false)
                }
            }
        }

        refreshPresetLabel()
        summaryDialog = AlertDialog.Builder(this)
            .setTitle("AI 章节总结 · 第 ${ch + 1} 章 ${chTitle.take(16)}")
            .setView(box)
            .setPositiveButton("复制", null)
            .setNeutralButton("重新生成") { _, _ -> start(force = true) }
            .setNegativeButton("关闭", null)
            .create()
        summaryDialog?.setOnShowListener {
            summaryDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val s = resultTv.text?.toString().orEmpty()
                if (s.isBlank()) {
                    Feedback.info(this, "还没有生成内容", 16)
                } else {
                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("章节总结", "【AI 生成】$s"))
                    Feedback.ok(this, "已复制总结", 16)
                }
            }
        }
        summaryDialog?.setOnDismissListener {
            summaryJob?.cancel()
            summaryJob = null
            summaryDialog = null
        }
        summaryDialog?.show()
        start(force = false)
    }

    private fun showTtsDialog() {
        ttsDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val status = TextView(this).apply {
            text = ttsStatusText()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiKit.cValue(this@NovelReaderActivity))
            setPadding(dp(20), 0, dp(20), dp(8))
        }
        ttsStatusTv = status
        box.addView(status)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        fun actionBtn(textRes: Int, onClick: () -> Unit): Button = Button(this@NovelReaderActivity).apply {
            text = getString(textRes)
            setOnClickListener { onClick() }
        }
        val play = actionBtn(if (ttsPlaying) R.string.novel_tts_pause else R.string.novel_tts_play) { toggleTts() }
        ttsPlayBtn = play
        row.addView(play)
        row.addView(actionBtn(R.string.novel_tts_prev) { ttsStep(-1) })
        row.addView(actionBtn(R.string.novel_tts_next) { ttsStep(1) })
        box.addView(row)
        addSettingRow(box, getString(R.string.novel_tts_speed), NovelTts.speedLabel(NovelReaderPrefs.ttsSpeed(this))) {
            val speeds = intArrayOf(75, 100, 125, 150, 200)
            val labels = Array(speeds.size) { NovelTts.speedLabel(speeds[it]) }
            val cur = speeds.indexOfFirst { it == NovelReaderPrefs.ttsSpeed(this) }.let { if (it < 0) 1 else it }
            chooseDialog(getString(R.string.novel_tts_speed), labels, cur) { which ->
                NovelReaderPrefs.setTtsSpeed(this, speeds[which])
                if (ttsPlaying) speakTtsSegment()
                showTtsDialog()
            }
        }
        addSettingRow(
            box,
            getString(R.string.novel_tts_auto_continue),
            getString(if (NovelReaderPrefs.ttsAutoContinue(this)) R.string.novel_reader_setting_on else R.string.novel_reader_setting_off),
        ) {
            NovelReaderPrefs.setTtsAutoContinue(this, !NovelReaderPrefs.ttsAutoContinue(this))
            showTtsDialog()
        }
        addSettingRow(box, getString(R.string.novel_tts_sleep), ttsSleepLabel(NovelReaderPrefs.ttsSleep(this))) {
            val vals = intArrayOf(
                NovelTts.SLEEP_OFF, NovelTts.SLEEP_15, NovelTts.SLEEP_30, NovelTts.SLEEP_60, NovelTts.SLEEP_CHAPTER_END,
            )
            val labels = Array(vals.size) { ttsSleepLabel(vals[it]) }
            val cur = vals.indexOfFirst { it == NovelReaderPrefs.ttsSleep(this) }.let { if (it < 0) 0 else it }
            chooseDialog(getString(R.string.novel_tts_sleep), labels, cur) { which ->
                NovelReaderPrefs.setTtsSleep(this, vals[which])
                applyTtsSleep(vals[which])
                showTtsDialog()
            }
        }
        val scroll = ScrollView(this).apply { addView(box) }
        ttsDialog = AlertDialog.Builder(this)
            .setTitle(R.string.novel_tts_title)
            .setView(scroll)
            .setNegativeButton(R.string.novel_reader_close, null)
            .setOnDismissListener {
                ttsDialog = null
                ttsPlayBtn = null
                ttsStatusTv = null
            }
            .show()
    }

    private fun ttsSleepLabel(v: Int): String = when (v) {
        NovelTts.SLEEP_15 -> getString(R.string.novel_tts_sleep_15)
        NovelTts.SLEEP_30 -> getString(R.string.novel_tts_sleep_30)
        NovelTts.SLEEP_60 -> getString(R.string.novel_tts_sleep_60)
        NovelTts.SLEEP_CHAPTER_END -> getString(R.string.novel_tts_sleep_chapter)
        else -> getString(R.string.novel_tts_sleep_off)
    }

    private fun ttsStatusText(): String = when {
        ttsPlaying && ttsIndex in ttsSegments.indices -> {
            val chTitle = toc.getOrNull(ttsChapter)?.title.orEmpty().ifBlank { "#${ttsChapter + 1}" }
            getString(R.string.novel_tts_now, chTitle, ttsIndex + 1, ttsSegments.size)
        }
        ttsInitFailed -> getString(R.string.novel_tts_unavailable)
        else -> getString(R.string.novel_tts_idle)
    }

    private fun updateTtsUi() {
        ttsPlayBtn?.text = getString(if (ttsPlaying) R.string.novel_tts_pause else R.string.novel_tts_play)
        ttsStatusTv?.text = ttsStatusText()
    }

    private fun toggleTts() {
        if (ttsPlaying) {
            pauseTts()
            return
        }
        ensureTts() ?: run {
            Feedback.info(this, getString(R.string.novel_tts_unavailable))
            updateTtsUi()
            return
        }
        if (!::novel.isInitialized || toc.isEmpty()) return
        val raw = ttsChapterText(curChapter)
        if (raw.isNullOrBlank()) {
            Feedback.info(this, getString(R.string.novel_tts_no_text))
            return
        }
        if (ttsChapter != curChapter || ttsSegments.isEmpty()) {
            ttsSegments = NovelTts.segments(raw)
            ttsChapter = curChapter
            ttsIndex = NovelTts.indexAtOffset(ttsSegments, curOffset)
        }
        if (ttsSegments.isEmpty()) {
            Feedback.info(this, getString(R.string.novel_tts_no_text))
            return
        }
        if (ttsIndex !in ttsSegments.indices) ttsIndex = 0
        ttsPlaying = true
        speakTtsSegment()
        applyTtsSleep(NovelReaderPrefs.ttsSleep(this))
        updateTtsUi()
    }

    private fun speakTtsSegment() {
        val seg = ttsSegments.getOrNull(ttsIndex) ?: run {
            pauseTts()
            return
        }
        val c = tts ?: return
        c.speak(seg.text, ttsIndex, NovelReaderPrefs.ttsSpeed(this))
        updateTtsUi()
    }

    private fun pauseTts() {
        if (!ttsPlaying) return
        ttsPlaying = false
        tts?.stop()
        clearTtsSleep()
        updateTtsUi()
    }

    private fun stopTts() {
        ttsPlaying = false
        tts?.stop()
        clearTtsSleep()
        updateTtsUi()
    }

    /** 上一段 / 下一段（越界给提示，不绕圈）。 */
    private fun ttsStep(step: Int) {
        if (ttsSegments.isEmpty()) {
            if (!ttsPlaying) {
                toggleTts()
                return
            }
            return
        }
        val target = ttsIndex + step
        if (target !in ttsSegments.indices) {
            Feedback.info(this, getString(if (step < 0) R.string.novel_tts_no_prev else R.string.novel_tts_no_next))
            return
        }
        ttsIndex = target
        if (ttsPlaying) {
            speakTtsSegment()
        } else {
            gotoChapter(ttsChapter, ttsSegments[target].start)
            updateTtsUi()
        }
    }

    /** 本章读完后的去向：自动续读开 → 找下一章非空文本从第 1 段继续；否则停。 */
    private fun checkAutoContinue(): Boolean {
        if (!NovelReaderPrefs.ttsAutoContinue(this)) {
            stopTts()
            return false
        }
        val nextCh = ttsChapter + 1
        if (nextCh !in toc.indices) {
            stopTts()
            Feedback.info(this, getString(R.string.novel_reader_last_chapter))
            return false
        }
        val raw = ttsChapterText(nextCh)
        val segs = if (raw != null) NovelTts.segments(raw) else emptyList()
        if (segs.isEmpty()) {
            stopTts()
            Feedback.info(this, getString(R.string.novel_tts_no_text))
            return false
        }
        if (raw != null) chapterCache.put(cacheKey(nextCh), raw)
        ttsChapter = nextCh
        ttsSegments = segs
        ttsIndex = 0
        gotoChapter(nextCh, segs[0].start)
        speakTtsSegment()
        return true
    }

    // ---- 睡眠定时 ----

    private fun applyTtsSleep(v: Int) {
        handler.removeCallbacks(ttsSleepRunnable)
        ttsSleepChapterEnd = v == NovelTts.SLEEP_CHAPTER_END
        ttsSleepUntil = if (v > 0) System.currentTimeMillis() + v * 60_000L else 0L
        if (v > 0) handler.postDelayed(ttsSleepRunnable, 1_000L)
    }

    private fun clearTtsSleep() {
        handler.removeCallbacks(ttsSleepRunnable)
        ttsSleepUntil = 0L
        ttsSleepChapterEnd = false
    }

    private fun checkTtsSleep() {
        if (ttsSleepUntil <= 0L) return
        if (System.currentTimeMillis() >= ttsSleepUntil) {
            ttsSleepUntil = 0L
            ttsSleepChapterEnd = false
            if (ttsPlaying) {
                stopTts()
                Feedback.info(this, getString(R.string.novel_tts_sleep_done))
            }
            return
        }
        handler.postDelayed(ttsSleepRunnable, 1_000L)
    }

    private fun chooseDialog(title: String, labels: Array<String>, checked: Int, onPick: (Int) -> Unit) {
        choiceDialog?.dismiss()
        choiceDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { d, which ->
                d.dismiss()
                onPick(which)
            }
            .setNegativeButton(R.string.novel_reader_cancel, null)
            .show()
    }

    private fun addSettingRow(parent: LinearLayout, label: String, value: String, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52),
            )
            isClickable = true
        }
        row.addView(TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(UiKit.cTitle(this@NovelReaderActivity))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiKit.cValue(this@NovelReaderActivity))
        })
        row.setOnClickListener { onClick() }
        // R14：整行合并成一个读屏焦点，一次读出「项名，当前值」，而不是拆成两段控件
        row.contentDescription = getString(R.string.novel_reader_setting_a11y, label, value)
        parent.addView(row)
        parent.addView(View(this).apply {
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(this@NovelReaderActivity, R.color.divider))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(20)
                marginEnd = dp(20)
            }
        })
    }

    // ------------------------------------------------------------------
    // 工具栏显隐 / 按键 / 生命周期
    // ------------------------------------------------------------------

    private fun setBarsVisible(visible: Boolean) {
        barsVisible = visible
        topBar.visibility = if (visible) View.VISIBLE else View.GONE
        bottomBar.visibility = if (visible) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideBarsRunnable)
        if (visible) scheduleHideBars()
    }

    private fun scheduleHideBars() {
        handler.removeCallbacks(hideBarsRunnable)
        if (barsVisible) handler.postDelayed(hideBarsRunnable, AUTO_HIDE_MS)
    }

    private fun toggleBars() {
        setBarsVisible(!barsVisible)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // R111：按键判定全在 NovelKeyNav（纯逻辑、有单测）——
        // 音量键沿用旧口径（下翻上回，正文就绪 + 开关开启 + 非朗读中），
        // 外接键盘 / DPad / 翻页器与漫画阅读器（R69）共用 VolumeKeyAction 映射。
        val act = NovelKeyNav.resolve(
            keyCode = keyCode,
            repeat = (event?.repeatCount ?: 0) > 0,
            modalOpen = !windowHasFocus,
            novelReady = ::novel.isInitialized && toc.isNotEmpty(),
            volKeyEnabled = NovelReaderPrefs.volKey(this),
            ttsPlaying = ttsPlaying,
        )
        when (act) {
            NovelKeyNav.Act.PREV_PAGE, NovelKeyNav.Act.NEXT_PAGE -> {
                turnPage(forward = act == NovelKeyNav.Act.NEXT_PAGE)
                scheduleHideBars()
                return true
            }
            NovelKeyNav.Act.CONSUME -> return true
            NovelKeyNav.Act.PASS -> Unit
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        // 与 onKeyDown 对称：被接管为翻页的音量键抬起也要吞掉，避免系统再调一次音量
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (windowHasFocus && ::novel.isInitialized && toc.isNotEmpty() &&
                NovelReaderPrefs.volKey(this) && !ttsPlaying
            ) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowHasFocus = hasFocus
        // R113：弹窗关闭 / 重新获得焦点后重新排自动翻页计时
        if (hasFocus && pageMode) scheduleAutoTurn()
    }

    private fun turnPage(forward: Boolean) {
        if (pageMode) {
            if (forward) pageView.nextPage() else pageView.prevPage()
        } else {
            val dy = (scrollRv.height * 0.8f).toInt().coerceAtLeast(dp(200))
            scrollRv.smoothScrollBy(0, if (forward) dy else -dy)
        }
    }

    // ------------------------------------------------------------------
    // R113：自动翻页计时
    // ------------------------------------------------------------------

    /** 清除末页停止态并按当前档位重新排计时。 */
    private fun kickAutoTurn() {
        autoTurnStopped = false
        scheduleAutoTurn()
    }

    /** 排下一次自动翻页；关闭 / 非法档位 / 非翻页模式 / 已停止时不排。 */
    private fun scheduleAutoTurn() {
        handler.removeCallbacks(autoTurnTick)
        if (!pageMode || autoTurnStopped) return
        val ms = NovelAutoTurn.delayMs(NovelReaderPrefs.autoTurnLevel(this))
        if (ms <= 0L) return
        handler.postDelayed(autoTurnTick, ms)
    }

    /** 停止自动翻页计时；[reason] 非空时给一条底部提示。 */
    private fun stopAutoTurn(reason: String?) {
        handler.removeCallbacks(autoTurnTick)
        autoTurnStopped = true
        if (reason != null) Feedback.info(this, "自动翻页已停止：$reason", 50)
    }

    override fun onResume() {
        super.onResume()
        if (::novel.isInitialized) startNovelStats()
        // R113：回到前台按当前状态恢复自动翻页计时（不重新打开已因末页停止的计时）
        if (::novel.isInitialized && pageMode) scheduleAutoTurn()
    }

    override fun onPause() {
        super.onPause()
        // R113：后台不自动翻页
        handler.removeCallbacks(autoTurnTick)
        stopNovelStats()
        saveProgressNow()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // R8：所有阅读页弹窗随页面销毁关闭（旋转/返回时目录、书签等弹窗此前不关会 WindowLeaked）
        settingsDialog?.dismiss()
        settingsDialog = null
        tocDialog?.dismiss()
        tocDialog = null
        bookmarksDialog?.dismiss()
        bookmarksDialog = null
        choiceDialog?.dismiss()
        choiceDialog = null
        imagesDialog?.dismiss()
        imagesDialog = null
        // R56：搜索弹窗与后台搜索任务随页面销毁一起停
        searchToken++
        searchJob?.cancel()
        searchJob = null
        searchDialog?.dismiss()
        searchDialog = null
        // R57：标注列表弹窗随页面销毁关闭
        annotationsDialog?.dismiss()
        annotationsDialog = null
        // R80 / D-10：章节总结弹窗与生成任务随页面销毁
        summaryJob?.cancel()
        summaryJob = null
        summaryDialog?.dismiss()
        summaryDialog = null
        // R58：朗读随页面销毁停止并释放 TTS 引擎
        ttsPlaying = false
        ttsSleepUntil = 0L
        ttsSleepChapterEnd = false
        ttsDialog?.dismiss()
        ttsDialog = null
        ttsPlayBtn = null
        ttsStatusTv = null
        runCatching { tts?.shutdown() }
        tts = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/**
 * R68 / D-09：目录弹窗顶部的进度条打点视图。
 *
 * - 轨道 + 已读进度（accent）+ 各章起点刻度（次刻度短、主刻度长）；
 * - 游标：当前阅读位置 / 拖动中的预览位置；
 * - 点按或左右拖动：实时回调 [onPreview]（标题区预览目标章），抬手回调 [onSeek] 跳章。
 */
private class CatalogStripView(context: android.content.Context) : View(context) {
    var positions: List<Int> = emptyList()
    var majors: Set<Int> = emptySet()
    var marker: Int = 0
    var onPreview: ((Int) -> Unit)? = null
    var onSeek: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val padH = 10f * density
    private val trackH = 4f * density
    private val tickMinor = 7f * density
    private val tickMajor = 13f * density
    private val markerR = 7f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cTrack = ContextCompat.getColor(context, R.color.hairline)
    private val cTick = UiKit.cValue(context)
    private val cMajor = UiKit.cTitle(context)
    private val cAccent = ContextCompat.getColor(context, R.color.accent)
    private val cMarker = ContextCompat.getColor(context, R.color.accent_deep)

    init {
        isClickable = true
        isFocusable = true
    }

    /** 屏幕 x → 千分比（0..1000，含左右内边距的夹取）。 */
    private fun permilleAt(x: Float): Int {
        val left = padH
        val w = (width - padH * 2).coerceAtLeast(1f)
        return (((x - left) / w) * NovelCatalog.PERMILLE).toInt().coerceIn(0, NovelCatalog.PERMILLE)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cy = height / 2f
        val left = padH
        val right = width - padH
        if (right <= left) return
        val w = right - left
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = cTrack
        paint.strokeWidth = trackH
        canvas.drawLine(left, cy, right, cy, paint)
        for (p in positions) {
            if (p !in 1 until NovelCatalog.PERMILLE) continue
            val x = left + w * p / NovelCatalog.PERMILLE
            val major = p in majors
            paint.color = if (major) cMajor else cTick
            paint.strokeWidth = (if (major) 1.6f else 1f) * density
            canvas.drawLine(x, cy - (if (major) tickMajor else tickMinor), x, cy + (if (major) 3f * density else 0f), paint)
        }
        val mx = left + w * marker.coerceIn(0, NovelCatalog.PERMILLE) / NovelCatalog.PERMILLE
        paint.color = cAccent
        paint.strokeWidth = trackH
        canvas.drawLine(left, cy, mx, cy, paint)
        paint.style = Paint.Style.FILL
        paint.color = cMarker
        canvas.drawCircle(mx, cy, markerR, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                marker = permilleAt(event.x)
                onPreview?.invoke(marker)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                marker = permilleAt(event.x)
                onPreview?.invoke(marker)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                marker = permilleAt(event.x)
                invalidate()
                performClick()
                onSeek?.invoke(marker)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
