package com.dsh.comic

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.util.Calendar
import android.view.ViewTreeObserver
import android.widget.Toast
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.dsh.comic.translate.Bubble
import com.dsh.comic.translate.BubbleRenderer
import com.dsh.comic.translate.ProofreadReview
import com.dsh.comic.translate.GlossaryStore
import com.dsh.comic.translate.ManifestIo
import com.dsh.comic.translate.TermExtractor
import com.dsh.comic.translate.TermMasker
import com.dsh.comic.translate.TranslateStore
import com.google.android.material.button.MaterialButton
import com.dsh.comic.tasks.TaskStatus
import com.dsh.comic.tasks.TranslateQueueRunner
import com.dsh.comic.tasks.TranslateRunner
import com.dsh.comic.tasks.TranslateTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_TITLE = "title"
        const val EXTRA_KIND = "kind"

        // ---- ：章节过渡卡上下文 ----
        // 只有从在线详情页点进来的章节才带；从书架打开的书不带（没有"上一章"这回事）。
        const val EXTRA_CH_JSON = "ch_json"
        const val EXTRA_CH_INDEX = "ch_index"
        const val EXTRA_SOURCE_ID = "ch_source_id"
        const val EXTRA_BOOK_NAME = "ch_book_name"

    // R93：自动滚动到章末续章后，新章载入完成自动恢复滚动
    const val EXTRA_AUTO_SCROLL_RESUME = "auto_scroll_resume"

        /** Bundle 键：进程重建时临时保存的阅读器现场（不落盘）。 */
        private const val KEY_SCENE = "reader_scene"

        /** 统计打点间隔：只有 RESUMED 时计时（切后台不计）。 */
        private const val STATS_TICK_MS = 10_000L

        /**
         * 章节缓存条目体积文案（纯函数，便于单测）。
         * 体积未知（<= 0）时只标「已缓存」；正数分级委托 [Fmt.bytes]，与全站体积口径一致。
         */
        internal fun cachedSizeLabel(v: Long): String = if (v > 0) Fmt.bytes(v) else "已缓存"

        /**
         * 进度落盘的最小间隔。
         *
         * [onPositionChanged] 挂在 `RecyclerView.onScrolled` 上，**每帧都会调**。
         * 原来那里每次都写两条 SharedPreferences，而 `apply` 每次都要把
         * **整份 prefs XML** 重写一遍 —— 连续滚动 10 秒 ≈ 600 帧 ≈ 1200 次整文件写。
         * 后果不只是耗电：离开页面时系统会 `QueuedWork.waitToFinish` 等这些写落盘，
         * 积压多时主线程直接卡住（表现为"退出阅读器时顿一下"）。
         *
         * 500ms 的依据：人手滚动时一屏停留远大于 0.5 秒，进度精度足够；
         * 而且真正"确定离开"的时刻由 [onPause] 直接写当前页兜底，不会丢。
         */
        private const val PROGRESS_SAVE_MS = 500L

        /** 夜间调光档位 → 遮罩不透明度（与 ReaderSettings.DIMS 一一对应）。 */
        private val DIM_ALPHAS = floatArrayOf(0f, 0.20f, 0.35f, 0.50f, 0.65f, 0.80f)

        /**
         * 正在跑整章翻译的书 key（storeKey，与 chapterKeyOf() 同源）；无在途章节翻译为 null。
         * 进程级信号：章节翻译跑在 AppScope 上、退出阅读器也不取消，由章节任务的 finally
         * 清掉，不留脏值。供队列 Runner 查重 —— 同书跳过，避免两个执行器并发写同一
         * task.json / 译文记录。
         */
        @Volatile var chapterTranslatingKey: String? = null
            internal set
    }

    // ---- 进度写入节流（规则与不变量见 ProgressThrottle 的 KDoc） ----
    private val progressThrottle = ProgressThrottle(PROGRESS_SAVE_MS)
    // 用独立 Handler 而不是 `view.postDelayed`：后者在 View 未 attach 时会走
    // `HandlerActionQueue` 排队等 attach，时序不直观；这里只关心"到点执行一次"。
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val flushPendingRunnable = Runnable { flushPendingProgress() }

    private lateinit var pager: ViewPager2

    /**
     * 通知权限：整章翻译想用前台保活就得有。结果**不阻塞任务** ——
     * 未授权时 [TranslateKeepAliveService.start] 会自行降级为进程内运行。
     * 这里只是顺手申请一次，让用户第二次整章起就能享受保活。
     */
    private val notifPermLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    // 本章译文导出/导入。用 SAF，不需要存储权限。
    // 导出记住目标章 key（用户挑文件时可能已经翻页），导入同理。
    private var manifestIoKey: String? = null

    /** 导出：把本章 manifest 原文抄到用户选的位置（manifest 本身就是交换格式）。 */
    private val exportManifestLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val key = manifestIoKey ?: return@registerForActivityResult
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { TranslateStore.manifest(this@ReaderActivity, key).readText() }.getOrNull()
            }
            if (text == null) {
                Feedback.err(this@ReaderActivity, "本章还没有译文可导出", 24)
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(text) }
                    true
                }.getOrDefault(false)
            }
            Feedback.ok(this@ReaderActivity, if (ok) "已导出本章译文" else "导出失败：写入文件出错", 24)
        }
    }

    /** 导入：PC 精修后的 manifest → 校验 → 合并 → 删旧图重渲。 */
    private val importManifestLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val key = manifestIoKey ?: return@registerForActivityResult
        lifecycleScope.launch {
            val (result, reason) = withContext(Dispatchers.IO) {
                val text = runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
                if (text == null) return@withContext null to "读不到这个文件"
                val parsed = ManifestIo.parse(text, expectedKey = key)
                    ?: return@withContext null to "文件与本书不匹配，或格式不合法（只接受本书导出的 manifest）"
                val merged = ManifestIo.merge(TranslateStore.load(this@ReaderActivity, key), parsed.pages)
                // 整表回写走 saveAll：与 savePage 共用同一套格式与原子写，schemaVersion 只有一个来源
                val ok = runCatching {
                    TranslateStore.saveAll(this@ReaderActivity, key, merged)
                    true
                }.getOrDefault(false)
                if (!ok) return@withContext null to "写入失败"

                // ★ 关键：PC 可能改了气泡位置/字号，必须按新 manifest **重渲 jpg**。
                // 阅读器只读 jpg 是否存在（translatedFileAt），不读 manifest 的 rendered 字段 ——
                // 光写 manifest + 删旧图，用户看到的是原图（译文全没了），比不改还糟。
                // 坐标口径：manifest 的气泡基于 getForOcr（2000 长边），重渲也必须用同一尺寸。
                val loader = chapterLoaders[currentChapter] ?: loader
                var renderedCount = 0
                var failed = 0
                for (idx in parsed.pages.keys) {
                    // 一章几十页、每页解码 12~24MB 位图，是长任务：用户退回书架/旋转屏幕时
                    // 协程会被取消，这里要跟着退出，不能把剩下的页白渲一遍再把 jpg 写回去。
                    ensureActive()
                    val page = merged[idx] ?: continue
                    val src = runCatching { loader?.getForOcr(idx) }.getOrNull()
                    if (src == null) { failed++; continue }
                    try {
                        val bmp = BubbleRenderer.renderPage(src, page.bubbles, page.zh)
                        if (bmp == null) { failed++; continue }
                        // ★ 审核修正：原来 `renderedCount++` 写在 runCatching 外面，
                        // 落盘抛异常也会被算成"重渲成功"，最终那句提示的数字是假的。
                        val saved = runCatching {
                            TranslateStore.savePage(
                                this@ReaderActivity, key, idx,
                                page.bubbles, page.zh, bmp,
                            )
                        }.isSuccess
                        if (saved) renderedCount++ else failed++
                    } finally {
                        src.recycle() // getForOcr 新建的位图，必须回收（每页 12~24MB）
                    }
                }
                parsed.pages.size to (if (failed > 0)
                    "（$renderedCount 页重渲成功，$failed 页失败，失败页重开后会显示原图）" else "")
            }
            if (result == null) {
                Feedback.err(this@ReaderActivity, "导入失败：$reason", 30)
            } else {
                val note = reason ?: ""
                if (note.isEmpty()) Feedback.ok(this@ReaderActivity, "已导入 $result 页，已重渲新译文", 30)
                else Feedback.info(this@ReaderActivity, "已导入 $result 页，$note", 40)
                // 清掉当前页的内存覆盖图，让 adapter 重新 bind 时走 translatedFileAt 读新 jpg
                if (::adapter.isInitialized) {
                    adapter.setOverride(-1, null)
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private lateinit var vscroll: RecyclerView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var pageInfo: TextView
    /** 常驻页码浮层：工具栏收起时也能看见页码（带底衬）。 */
    private lateinit var pageOverlay: TextView
    /** R81 / C-12：阅读信息浮层（时钟 / 电量 / 章节名 / 页码，纯展示不拦截触摸） */
    private var infoOverlay: ReaderInfoOverlayView? = null
    // 底栏三个「状态胶囊」：点开 PopupMenu 改选。原来是循环点击
    // （整页→适宽→适高→原始），回到起点要连点三次，中途还得路过两个不想要的模式，
    // 也看不出总共有几个选项、现在在第几个。所以加了下拉箭头 + 菜单。
    private lateinit var btnFit: TextView
    private lateinit var btnDir: TextView
    private lateinit var btnMode: TextView
    // 底栏「单页/双页」换成了「目录」（双页用得少且设置页可调）。
    // 多章书才显示；点击弹章节目录（showChapterList）。
    private lateinit var btnChapters: LinearLayout
    // 「设置」从底栏文字按钮改为顶栏图标（竖屏窄屏底栏溢出），
    // 控件类型随之从 MaterialButton 换成 ImageButton —— 声明不改就是
    // onCreate 即 ClassCastException、任何漫画都打不开（实测踩到）。
    private lateinit var btnSettings: ImageButton
    // 右侧三个图标动作（17 号板）：容器是 LinearLayout，图标与文字分开持有 ——
    // 「自动」运行中要换成暂停图标，「书签」已加时要变实心并染色。
    private lateinit var btnAuto: LinearLayout
    private lateinit var btnBookmark: LinearLayout
    private lateinit var icAuto: ImageView
    private lateinit var lbAuto: TextView
    private lateinit var icBookmark: ImageView
    private lateinit var lbBookmark: TextView
    /** 顶栏副行：「第 12 话 · 共 40 页」 */
    private lateinit var subtitle: TextView
    /** 副行的缓存键：连续滚动下 onPositionChanged 每帧都跑，文案没变就别重建 */
    private var subChapter = Int.MIN_VALUE
    private var subTotal = -1
    // 「翻译本页」从底栏文字按钮改为顶栏图标（竖屏底栏溢出），
    // 控件类型随之从 MaterialButton 换成 ImageButton —— 声明必须同步
    // （0.13.6 的 ClassCastException 教训）。
    private lateinit var btnTranslate: ImageButton

    /** 顶栏标题（章名/书名）：跨章滚动时换新章名（见 onScrolled） */
    private lateinit var titleView: TextView
    private lateinit var loading: View

    /** 整章翻译的协程；非 null 表示有任务在跑（防重复触发）。 */
    private var chapterJob: Job? = null

    /** 单页翻译的协程；非 null 且 active 表示本页正在翻译（防重复触发）。 */
    private var pageTranslateJob: Job? = null

    /** 上色预览的协程；非 null 且 active 表示上次预览还在跑（防连点并发）。 */
    private var colorizePreviewJob: Job? = null

    private var session: ComicSession? = null
    private var loader: PageLoader? = null

    // ---- 跨章连续滚动 ----
    /**
     * 槽位空间。**只在「连续滚动 + 单列 + 目录有多章」时非 null**，
     * 其余情况为 null → `PageAdapter` 完全走旧行为（槽位 = 页号）。
     */
    private var pageWindow: ChapterWindow? = null

    /** 每章一个 loader（跨章时按章取）。单章模式下只有当前章。 */
    private val chapterLoaders = HashMap<Int, PageLoader>()

    /** 每章的 session（跨章时同时活着；由 [chapterPool] 控制上限）。 */
    private val chapterSessions = HashMap<Int, ComicSession>()

    /** 会话池：容量按设备内存档位（低内存 2，普通 3）。 */
    private var chapterPool: ChapterSessionPool? = null

    /** R84 / C-10：正在按需重载（回翻到已释放会话的旧槽位）的章，防并发重复加载。 */
    private val reloadingChapters = HashSet<Int>()

    /**
     * 视口当前落在**哪一章**（窗口模式下会随滚动变化；非窗口模式恒等于 [chIndex]）。
     * 页码分母与进度写入都按它走 —— 用 [chIndex] 会把别章的页号写进本章进度。
     */
    private var currentChapter = -1

    /**
     * 进程重建时从 Bundle 恢复的现场（书 key/章/页/比例）；普通打开（savedInstanceState == null）为 null。
     * 现场章与入口章不一致时不采用，退回落盘恢复路径。
     */
    private var pendingScene: ReaderScene? = null

    /**
     * 上一次写书级进度的章（2.6）。
     *
     * 只为"要不要写盘"去重：连续滚动下 [onPositionChanged] 每帧都跑，
     * 而同章内翻页时 `changed` 已经能兜住，这里补上"换了章但页号没变"的情况
     * （分隔条会映射成下一章第 0 页，页号可能不变）。
     */
    private var lastPosChapter = -2

    private var rtl = true
    private var continuous = false
    private var barsShown = false

    /**
     * 最近一次分发到的系统栏 insets；null = 首帧还没拿到。
     *
     * 顶/底栏的系统栏避让不再依赖 `decorFitsSystemWindows` 分支：由 [applyReaderBarInsets]
     * 把 statusBars 顶部 / navigationBars 底部 inset 算进两栏自己的 padding。沉浸 ↔
     * 状态栏可见切换、冷启动、配置变更都重走同一条重放路径（幂等，重复调用不叠加）。
     */
    private var lastBarInsets: WindowInsetsCompat? = null

    /**
     * 菜单自动收起（残余「菜单隐藏灵敏度」）。
     *
     * [updateBarVisibility] 是所有"会刷新工具栏"路径的汇合点（显示、翻页、跳页都过它），
     * 在那里统一重置计时。用户翻了一页/调了位置后通常还要继续用工具栏，
     * 计时若从"第一次显示"起算，会用到一半突然消失。
     */
    private val autoHideBars = Runnable {
        if (barsShown) {
            barsShown = false
            updateBarVisibility()
        }
    }
    private var current = 0
    private var pageCount = 0
    private var lastTapAt = 0L
    /** 最近一次连续滚动"落停"的时刻（见 [TapCooldown]）；0 = 本次进入还没滚动过 */
    private var lastScrollStopAt = 0L
    /**
     * F2：用户此刻是否**正在滚动**（拖动/惯性滑行）。
     * 为 true 时页适配器先上低清预览，让快速滑动过程中先看得见页面，而不是整屏黑等全清。
     */
    private var fastScrolling = false

    private lateinit var adapter: PageAdapter

    // ---- 章节过渡卡 ----
    private var chList: List<ChapterNav.Ch> = emptyList()
    private var chIndex = -1
    private var chSourceId: String? = null

    /** 译文 key 取证日志的节流计数（见 [translatedFileAt]）。 */
    private var probeLogged = 0
    private var chBookName = ""
    private var chapterCard: View? = null
    private var chapterCardLine: TextView? = null
    private var btnPrevCh: MaterialButton? = null
    private var btnNextCh: MaterialButton? = null
    /** 用户手动收起过渡卡；离开末尾页后再到末尾会重新出现。 */
    private var chapterCardDismissed = false

    // ---- 增强 ----
    private var volKeyPage = false
    private var dualPage = false
    private var slideBrightness = true

    // R69 / C-09：阅读页窗口是否持有焦点。阅读页所有弹窗（菜单 / 设置 / 目录 / 书签 / 长按菜单…）
    // 都是独立窗口，打开时本窗口失焦 —— 此时不响应音量键与翻页键，把按键让给弹窗 / 系统。
    private var windowHasFocus = true

    /**
     * R53 / C-05：「原图对比」临时旁路增强（纯会话态，不写 Prefs）。
     * 打开时当前屏所有页面改画未增强原图；长按菜单 / 阅读调节面板都可切换，退出阅读器失效。
     */
    private var compareOriginal = false

    // ---- 阅读统计 / 夜间调光 / 墨水屏刷新 ----
    /** 遮光层（夜间调光）。 */
    private var dimView: View? = null

    /** R117：边缘滑动调亮度的顶部实时百分比提示（不拦截触摸，停止滑动后自动隐藏）。 */
    private var brightnessHint: TextView? = null
    private val hideBrightnessHint = Runnable { brightnessHint?.visibility = View.GONE }

    // 单页翻译失败后的页内提示卡（v0.13.459）：失败文案 + 重试 / 关闭，成功或翻页即清除。
    private val translateFailure = TranslateFailureState()
    private var translateFailView: View? = null
    private var translateFailText: TextView? = null

    /** 墨闪层（电纸书残影清除）。 */
    private var flashView: View? = null
    private var pagesSinceFlash = 0
    private var lastCountedPage = -1
    /** R92：上一次触发过触感反馈的页号；< 0 表示尚未记录（首次进入不震）。 */
    private var lastHapticPage = -1
    /** 上一次真正 setText 过的页码文字；用来挡掉每帧重复 setText（见 onPositionChanged） */
    private var lastPageLabel: String? = null
    /** R89：正在拖动进度条（只预览页码，松手才跳页）。 */
    private var seekingBar = false
    private var statsTick: Job? = null
    /** 本段阅读开始时刻（见 [ReadingClock]）；<= 0 = 当前没在计时 */
    private var readSinceAt = 0L
    /** 上一段结算剩下的不足 1 秒零头，留到下一段累加（切章/退出不白丢） */
    private var readPendingMs = 0L
    /** 当前手动亮度覆盖值；-1f = 跟随系统（WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE） */
    private var brightnessOverride = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private val fitModes = arrayOf(
        ZoomImageView.FitMode.FIT_SCREEN,
        ZoomImageView.FitMode.FIT_WIDTH,
        ZoomImageView.FitMode.FIT_HEIGHT,
        ZoomImageView.FitMode.ORIGINAL
    )
    private val fitLabels = arrayOf("整页", "适宽", "适高", "原始")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 进程重建：先把 Bundle 里的现场读出来；会话/章节还没加载，值留到 openComic 就绪后再应用。
        pendingScene = savedInstanceState?.getString(KEY_SCENE)?.let { ReaderScene.decode(it) }
        setContentView(R.layout.activity_reader)
        applyKeepScreenOn()

        pager = findViewById(R.id.pager)
        vscroll = findViewById(R.id.vscroll)
        topBar = findViewById(R.id.top_bar)
        bottomBar = findViewById(R.id.bottom_bar)
        seek = findViewById(R.id.seek)
        pageInfo = findViewById(R.id.page_info)
        pageOverlay = findViewById(R.id.page_overlay)
        btnFit = findViewById(R.id.btn_fit)
        btnDir = findViewById(R.id.btn_dir)
        btnMode = findViewById(R.id.btn_mode)
        // 底栏「单页/双页」换成了「目录」（双页用得少且设置页可调，
        // 目录是高频入口）。控件仍按 MaterialButton 声明 —— 类型没变，只换了 id。
        btnChapters = findViewById(R.id.btn_chapters)
        btnSettings = findViewById(R.id.btn_settings)
        btnAuto = findViewById(R.id.btn_auto)
        btnBookmark = findViewById(R.id.btn_bookmark)
        icAuto = findViewById(R.id.ic_auto)
        lbAuto = findViewById(R.id.lb_auto)
        icBookmark = findViewById(R.id.ic_bookmark)
        lbBookmark = findViewById(R.id.lb_bookmark)
        subtitle = findViewById(R.id.subtitle)
        loading = findViewById(R.id.loading)

        // 显式消费系统栏 inset：顶栏补状态栏顶部、底栏补导航栏底部（见 [attachReaderBarInsets]）
        attachReaderBarInsets()
        setupSeekThumb()

        // 顶栏标题 = 打开时的章名（在线书）或书名（书架书）。跨章滚动时在滚动回调里
        // 跟着换（见 onScrolled），不然滚到第 2 章顶栏还挂着第 1 章的名字。
        titleView = findViewById(R.id.title)
        titleView.text = intent.getStringExtra(EXTRA_TITLE) ?: ""
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }

        // 目录 + 位置（没有就从书架来的，过渡卡不出现）
        chList = ChapterNav.parse(intent.getStringExtra(EXTRA_CH_JSON))
        chIndex = intent.getIntExtra(EXTRA_CH_INDEX, -1)
        chSourceId = intent.getStringExtra(EXTRA_SOURCE_ID)
        chBookName = intent.getStringExtra(EXTRA_BOOK_NAME) ?: ""

        rtl = Prefs.rtl(this)
        continuous = Prefs.continuous(this)
        volKeyPage = Prefs.volKeyPage(this)
        dualPage = resolveDualPage()
        slideBrightness = Prefs.slideBrightness(this)

        adapter = PageAdapter(
            this, { loader }, { renderFitMode() },
            { x, y -> onPageTap(x, y) },
            { onPageLongPress() },
            { side, dy -> onEdgeDrag(side, dy) },
            { slideBrightness },
            { Prefs.sliceCount(this) },
            { rtl },
            { Prefs.wideSplit(this) && !continuous },
            { Prefs.autoZoomWide(this) && !continuous },
            { Prefs.zoomStartEdge(this) },
            { continuous },
            { continuous && Prefs.seamlessScroll(this) },
            { if (continuous && dualPage) 2 else 1 },
            { Prefs.gpuMinGain(this) },
            { status -> onEnhanceStatus(status) },
            { longStripPadPx() },
            { Prefs.dualSwap(this) },
            { Prefs.dualCoverAlone(this) },
            // R8：低内存机预取跨度收到 ±1（每页几十 MB，弱机上多预取一页就可能被 LMK 盯上）
            DecodeSizing.prefetchSpan(UiKit.isLowRam(this)),
            // F2：滚动中先上低清预览（见 fastScrolling）
            { fastScrolling },
            // 跨章槽位空间。只有「连续滚动 + 单列 + 目录里有多章」时才非 null，
            // 其余情况 adapter 完全走旧行为（槽位 = 页号）。
            { pageWindow },
            { ch -> chapterLoaders[ch] },
            { ch -> chList.getOrNull(ch)?.title ?: "" },
            // 这一页有没有已烧录译文的成品图。
            // 跑批把图存好了却没人读，是「整本翻译完还是生肉」的真正根因。
            // 槽位 → (章 key, 章内页号) 的换算必须与 savePage 时一致：
            // 跑批写的是**章级 key + 章内下标**，不是全书页号。
            { slot -> translatedFileAt(slot) },
            // R52 / C-01：按 书 key + 章 key 取当前章的双页配对边界（未配置 → 空表）
            { pairingRestartsNow() },
            // R76 / C-11：翻页保持缩放（默认关；连续滚动没有"翻页"，强制关）
            { Prefs.keepZoomOnPaging(this) && !continuous },
            // R87：双击缩放倍率
            { Prefs.doubleTapZoom(this) },
        )
        pager.adapter = adapter
        vscroll.layoutManager = if (dualPage) GridLayoutManager(this, 2) else LinearLayoutManager(this)
        vscroll.adapter = adapter

        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                current = position
                onPositionChanged()
            }

            override fun onPageScrollStateChanged(state: Int) {
                // F2：横向翻页同样有"拖动/惯性"过程，一并作为"正在滚动"
                fastScrolling = state != ViewPager2.SCROLL_STATE_IDLE
                if (state == ViewPager2.SCROLL_STATE_IDLE) {
                    lastScrollStopAt = SystemClock.uptimeMillis()
                    // R51 / C-02：翻页停稳后重判一次章末完成（惯性中不算读完）
                    updateChapterCard()
                }
            }
        })
        vscroll.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as LinearLayoutManager
                // 窗口模式下槽位 ≠ 页号（每章前面多一个分隔条槽位），必须反解。
                // 同时记下"视口现在落在哪一章"——页码分母与进度写入都要用它，
                // 否则跨章后会把第 2 章的页号写进第 1 章的进度里（进度串章）。
                val slot = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
                val loc = pageWindow?.locate(slot)
                if (loc != null) {
                    // 边界 3：跨章不再重建 Activity，阅读时长少了"换章"这个天然结算点。
                    // 在这里补一次 —— 章切换时上一章那段就落盘，不会与下一章混计。
                    if (loc.chIndex != currentChapter) flushReading()
                    // 顶栏标题跟着换到视口所在章（在线书跨章连续滚动的方向感）
                    chList.getOrNull(loc.chIndex)?.let { titleView.text = it.title }
                    currentChapter = loc.chIndex
                    current = if (loc.pageIndex == ChapterWindow.HEADER) 0 else loc.pageIndex
                    // R84 / C-10：槽位只增不减，远章 session 已按半径释放；回翻到旧槽位就按需重载，
                    // 槽位/滚动位置保持不动，只重新绑定该章的 session 与 loader。
                    if (chapterSessions[currentChapter] == null) {
                        reloadWindowChapter(currentChapter)
                    } else {
                        evictChapters()
                    }
                } else {
                    currentChapter = chIndex
                    current = slot
                }
                onPositionChanged()
                maybePrefetch()
                // 条漫页内进度：一页 800×6000 等于 8 屏，只记页号会让"读到一半退出"回到页首
                savePageOffset(lm)
            }

            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                // F2：拖动/惯性期间 = "正在滚动"，页适配器据此先上低清预览
                fastScrolling = newState != RecyclerView.SCROLL_STATE_IDLE
                // 记录"滚动刚落停"的时刻：尾巴上的轻触常被当成单击而误弹工具栏（venera#680）
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    lastScrollStopAt = SystemClock.uptimeMillis()
                    // R51 / C-02：滚动停稳后重判一次章末完成（条漫末图滚到底才弹「已读完」）
                    updateChapterCard()
                }
            }
        })

        // R89：拖动进度条时先只预览页码，松手才真正跳页（避免每格都 goTo 触发重载/抖动）。
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || pageCount <= 0) return
                if (seekingBar) {
                    val total = chapterPagesOf().let { if (it > 0) it else pageCount }
                    val baseLabel = DualPair.pageLabel(
                        progress, total, coverAlone = Prefs.dualCoverAlone(this@ReaderActivity),
                        dual = continuous && dualPage, restarts = pairingRestartsNow(),
                    )
                    val label = PagePercent.decorate(
                        baseLabel, progress + 1, total, Prefs.readerPagePercent(this@ReaderActivity),
                    )
                    pageInfo.text = label
                    pageOverlay.text = label
                } else {
                    goTo(progress)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) { seekingBar = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                seekingBar = false
                if (pageCount > 0) {
                    goTo(sb.progress)
                    lastPageLabel = null
                    onPositionChanged()
                }
            }
        })

        btnAuto.setOnClickListener { toggleAutoScroll() }
        // 长按「自动」= 打开「阅读调节」浮层（滚动速度 + 夜间调光两个滑杆）：
        // 条漫躺着看时最常调的就是这两项，原来一个要进设置翻两层、一个只有档位循环。
        btnAuto.setOnLongClickListener { showTunePanel(); true }
        // 书签快捷按钮：一键加/取消本页书签（原来只能长按页面，太隐蔽）
        btnBookmark.setOnClickListener { toggleCurrentBookmark() }
        // 生肉翻译：认这一页的日文并给译文对照。
        // OCR 引擎没接上时**整个按钮隐藏**（见 MangaOcr 注释）：留一个点了就报错的
        // 入口，比没有入口更糟。
        btnTranslate = findViewById(R.id.btn_translate)
        btnTranslate.visibility = if (MangaOcr.available()) android.view.View.VISIBLE else android.view.View.GONE
        btnTranslate.setOnClickListener { translateCurrentPage() }
        // 长按「翻译本页」= 翻译整章。工具栏已经排满，不再加第九个按钮；
        // 一页页手点是当前最痛的体验（整章几十页，每页 3~6 秒）。
        btnTranslate.setOnLongClickListener {
            confirmTranslateChapter()
            true
        }
        // 手指一碰就暂停（"手势暂停"）：用户随时接管，重新点「自动」继续
        vscroll.setOnTouchListener { _, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                stopAutoScroll(null); userTouched = true
            }
            false
        }
        pager.setOnTouchListener { _, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                stopAutoScroll(null); userTouched = true
            }
            false
        }
        btnFit.setOnClickListener {
            // 保留 那个教训：取值前必须钳位，
            // Prefs 里存了越界值（旧版本残留 / 恢复的备份）时下标取不出东西。
            val cur = Prefs.fitMode(this).coerceIn(0, fitModes.size - 1)
            pickFromMenu(btnFit, fitLabels, cur) { next ->
                Prefs.setFitMode(this, next)
                btnFit.text = fitLabels[next]
                adapter.notifyDataSetChanged()
            }
        }
        btnDir.setOnClickListener {
            pickFromMenu(btnDir, arrayOf("右→左", "左→右"), if (isRtlNow()) 0 else 1) { pick ->
                // 写 dirMode，不能只翻 rtl：设置页存的是 dirMode（跟随系统/固定左→右/固定右→左），
                // dirMode 非 0 时 applyDirection 会按它强制 layoutDirection，
                // 只改 rtl 的话这里点了画面完全不动 —— 按钮像坏的。
                Prefs.setDirMode(this, if (pick == 0) 2 else 1)
                Prefs.setRtl(this, pick == 0)
                applyDirection()
            }
        }
        btnMode.setOnClickListener {
            pickFromMenu(btnMode, arrayOf("翻页", "滚动"), if (continuous) 1 else 0) { pick ->
                // 切模式必须先停自动滚动：连续滚动停了之后它还在给一个不可见的列表发滚动指令
                stopAutoScroll(null)
                if (pick == 1) stopAutoTurn(null)
                continuous = pick == 1
                Prefs.setContinuous(this, continuous)
                // R77 / C-06：连续网格才可能有双页并排；切回来要按布局重算并重排
                dualPage = resolveDualPage()
                applyMode()
                applyDual()
        applyPageFade()
            }
        }
        // 「目录」：多章书的一级入口（原「单页/双页」的位置）。单章书保持隐藏。
        btnChapters.visibility = if (chList.size > 1) View.VISIBLE else View.GONE
        btnChapters.setOnClickListener { showChapterList() }
        btnSettings.setOnClickListener {
            // 设置项已全部迁到独立页面（原底部抽屉太挤）；改动在 onResume 里统一重新应用
            startActivity(android.content.Intent(this, ReaderPrefsActivity::class.java))
        }

        applyDirection()
        applyMode()
        applyDual()
        // 这里原先没钳位（同文件 124/406/581 都钳了，只有这处漏了）。
        // Prefs 里存了越界值（旧版本残留 / 恢复的备份）时，一进阅读器就 AIOOBE 闪退。
        btnFit.text = fitLabels[Prefs.fitMode(this).coerceIn(0, fitLabels.size - 1)]
        setupOverlays()
        setupChapterCard()
        applyReaderSettings()
        updateBarVisibility()
        startStatsTicker()

        // 首次进阅读器：按习惯选一套预设（只弹一次，跳过/选择都记完成）。
        // 选中即重读设置 + 明确反馈"配好了什么"——静默生效会让用户以为没点中。
        ReaderOnboarding.maybeShow(this) { title ->
            applyReaderSettings()
            Feedback.ok(this, "已按「$title」配好阅读方式", bottomMarginDp = 70)
        }
        // v0.13.458：首次「翻译在哪」非侵入提示（不遮罩、可关闭、只出现一次）。
        // 若上一行刚弹出阅读习惯引导，此时 readerOnboarded 仍为 false，这里自动跳过，
        // 等下一次进阅读器再出现，避免两个引导叠在一起。
        TranslateFirstRunTip.maybeShow(this)

        openComic()
    }

    private fun openComic() {
        val uriStr = intent.getStringExtra(EXTRA_URI) ?: return finish()
        val title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        val kind = runCatching {
            Comic.Kind.valueOf(intent.getStringExtra(EXTRA_KIND) ?: "ZIP")
        }.getOrDefault(Comic.Kind.ZIP)

        loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            val s = withContext(Dispatchers.IO) {
                runCatching {
                    ComicSession.open(this@ReaderActivity, Comic(Uri.parse(uriStr), title, kind, 0, 0))
                }.getOrNull()
            }
            loading.visibility = View.GONE
            if (s == null) {
                finish()
                return@launch
            }
            if (ShelfMeta.isPrivate(this@ReaderActivity, s.comic.key)) {
                if (!PrivateShelfLock.isUnlocked()) {
                    runCatching { s.close() }
                    Feedback.warn(this@ReaderActivity, "私密书需要先解锁私密库", 26)
                    finish()
                    return@launch
                }
                // 最近任务快照/系统截图不应直接露出正在读的私密内容。
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            session = s
            pageCount = s.pageCount
            // 书籍级设置覆盖：先把作用域切到这本书，再读任何阅读设置
            // （必须在构造 loader / applyReaderSettings 之前，否则读到的还是全局值）
            Prefs.setReaderScope(s.comic.key)
            // R82 / C-14：开关开启时首次进书按全局值快照本书基线（默认关 = 旧行为）
            Prefs.maybeSeedBaseline(this@ReaderActivity)
            loader = PageLoader(
                s,
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels,
                Prefs.resolutionScale(this@ReaderActivity),
                Prefs.cropBorders(this@ReaderActivity),
                lowRam = UiKit.isLowRam(this@ReaderActivity),
            )
            // onCreate 的首轮 applyReaderSettings 跑在 setReaderScope 之前（读的是全局值）：
            // 开了「本书单独设置」的书重开时连续滚动/方向/适配等不生效。作用域切到本书后
            // 再应用一次（此时 loader 已就绪，分辨率/裁边也按本书的值对齐）。
            applyReaderSettings()
            adapter.pageCount = pageCount
            syncWindow()
            seek.max = (pageCount - 1).coerceAtLeast(0)
            // 进程重建且现场书 key/章节与入口一致时，优先用 Bundle 现场；否则退回落盘（lastPage + 页内偏移）。
            val restoredScene = pendingScene?.takeIf {
                ReaderScene.matches(it, bookKeyOf().orEmpty()) && (chIndex < 0 || it.chIndex == chIndex)
            }
            // 现场只消费一次：无论是否采用，读完即置空，防重开/重试路径二次套用。
            pendingScene = null
            val resume: Int
            val resumeOffset: Float
            if (restoredScene != null) {
                resume = restoredScene.pageIndex.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                resumeOffset = restoredScene.ratio
            } else {
                resume = Prefs.lastPage(this@ReaderActivity, s.comic.key)
                    .coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                resumeOffset = Prefs.pageOffset(this@ReaderActivity, s.comic.key)
            }
            goTo(resume, resumeOffset)
            onPositionChanged()
            // R93：自动滚动续章 → 新章载入后等尺寸预热再恢复自动滚动
            if (intent.getBooleanExtra(EXTRA_AUTO_SCROLL_RESUME, false)) {
                autoResumeLeft = 20
                vscroll.postDelayed(autoResumeTick, 400)
            }
            // 进入时短暂显示当前阅读模式/方向。
            // Feedback 条 2.2s 自消、且同一时刻只有一条（不会跟后面的"识别为条漫"提示叠成一堆）。
            // 用户已经碰过屏幕就别显摆 —— 他在自己滑，别打扰。
            if (!userTouched) {
                Feedback.info(
                    this@ReaderActivity,
                    "模式：${ReaderSettings.modeLabel(this@ReaderActivity)} · " +
                        "方向：${ReaderSettings.dirLabel(this@ReaderActivity)}",
                    bottomMarginDp = 70,
                )
            }
            // 预热页尺寸（条漫展开与自动识别都要提前知道），必要时自动切到条漫模式。
            // 放协程里：每页只读头部 16KB，但页数多时也不该卡住"打开"这一步。
            lifecycleScope.launch {
                val samples = withContext(Dispatchers.IO) {
                    val want = LinkedHashSet<Int>()
                    want.addAll(WebtoonDetector.sampleIndexes(pageCount))
                    for (d in -2..2) want.add(resume + d)
                    s.warmSizes(want.filter { it in 0 until pageCount })
                    WebtoonDetector.sampleIndexes(pageCount).map { s.pageSizeCached(it) }
                }
                // ⚠ 页内偏移必须在**尺寸预热之后**再定位一次：
                // 打开那一刻页尺寸还没读到，itemHeightOf 只能退回"一屏"，算出的偏移会小一个数量级
                // （实测：0.32 的进度只跳了 230px，而应该是 3072px）。
                // 用户在这之前已经碰过屏幕就不再动他（他在自己滑）。
                if (!userTouched) {
                    goTo(current, resumeOffset)
                    // 定位完把"修正后的位置"写回：否则存储里留着第一次（高度还没预热时）算出的错值
                    vscroll.post { (vscroll.layoutManager as? LinearLayoutManager)?.let { savePageOffset(it) } }
                }
                val strip = WebtoonDetector.isLongStrip(samples)
                if (WebtoonAuto.shouldSwitch(
                        Prefs.autoWebtoon(this@ReaderActivity),
                        Prefs.bookOverrideOn(this@ReaderActivity),
                        Prefs.webtoonAutoApplied(this@ReaderActivity, s.comic.key),
                        strip
                    )
                ) {
                    // 只改**本书**：写全局的话，下一本页漫打开也会变成连续滚动（用户会莫名其妙）。
                    // 开本书覆盖后所有读写都落到 bk_<key>_*，而且"本书单独设置"是用户可见、可关的。
                    Prefs.setBookOverride(this@ReaderActivity, true)
                    Prefs.setContinuous(this@ReaderActivity, true)
                    // R77 / C-06：条漫按单页连续看（清掉可能残留的双页布局，本书范围）
                    Prefs.setDualPage(this@ReaderActivity, false)
                    Prefs.setPageLayout(this@ReaderActivity, PageLayout.SINGLE)
                    Prefs.setFitMode(this@ReaderActivity, ZoomImageView.FitMode.FIT_WIDTH.ordinal)
                    Prefs.setWebtoonAutoApplied(this@ReaderActivity, s.comic.key, true)
                    continuous = true
                    applyReaderSettings()
                    goTo(resume, resumeOffset)
                    Feedback.info(this@ReaderActivity, "识别为条漫：已切到连续滚动 + 适应宽度", 70)
                }
                adapter.notifyDataSetChanged()
                // 黑幕修复①：整章尺寸预热。开书时的采样预热只覆盖前 5 页 + 续读页±2，
                // 其余页在连续滚动下 item 高度只能退回"整屏占位"——图在整屏黑底里居中，
                // 页与页之间露出的就是用户报的"大段黑幕"（页间贴合只对尺寸已知的页生效）。
                // 这里把全章尺寸一次读完：每页只读文件头 64KB（ZIP/文件夹/PDF 都是毫秒级，
                // RAR 退化为整页读，也在 IO 线程不卡 UI）；学到新尺寸才刷新，
                // 而且重排发生在用户滚到之前 —— 位图上屏还有 PageAdapter 的"自愈"兜底。
                if (pageCount > 0) {
                    val learned = withContext(Dispatchers.IO) {
                        runCatching { s.warmSizes(0 until pageCount) }.getOrDefault(0)
                    }
                    if (learned > 0) adapter.notifyDataSetChanged()
                }
            }
        }
    }

    /** 自动滚动的帧间隔（约 60fps）；实际走的距离按真实耗时算，掉帧也不会忽快忽慢 */
    private val TICK_MS = 16L

    /**
     * 页号 → 槽位。
     *
     * 窗口模式下每章前面有一个分隔条槽位，所以 `槽位 = 章起始 + 1 + 页号`。
     * 非窗口模式恒等 —— 所有滚动定位都必须走这里，直接用页号当槽位会整体差一页。
     */
    private fun slotOfPage(page: Int): Int {
        val w = pageWindow ?: return page
        // 按**视口所在章**换算：跨章后用 chIndex（最初打开那一章）找槽位，
        // 会算出第 1 章里的位置，用户明明在第 2 章却跳回第 1 章。
        val ch = if (currentChapter >= 0 && w.contains(currentChapter)) currentChapter else chIndex
        val s = w.slotOf(ch, page)
        return if (s >= 0) s else page
    }

    /**
     * 槽位 → 该页**已烧录译文**的成品图（没有则 null）。
     *
     * 这是「整本翻译完还是生肉」的修复点：跑批把渲染好的中文图存进 TranslateStore，
     * 但显示路径从来不读它，翻回来只显示原图。现在取原图前先问一次。
     *
     * 换算必须与写入侧一致（TranslateRunner → savePage）：**章级 key + 章内下标**。
     * 跨章模式下槽位含分隔条，所以要经 ChapterWindow.locate 反解；
     * 单章模式槽位就是页号。
     */
    private fun translatedFileAt(slot: Int): java.io.File? {
        if (slot < 0) return null
        val w = pageWindow
        val key: String
        val idx: Int
        if (w != null) {
            val loc = w.locate(slot) ?: return null
            if (loc.pageIndex == ChapterWindow.HEADER) return null   // 分隔条不是页
            key = w.keyOf(loc.chIndex) ?: return null
            idx = loc.pageIndex
        } else {
            key = chapterKeyOf() ?: return null
            idx = slot
        }
        val f = TranslateStore.renderedFile(this, key, idx)
        val hit = f.isFile
        // 【「整本翻译完还是不覆盖」取证】
        //
        // 跑批与阅读器取到的 key 到底是不是同一个，靠读代码推不出来（同一本书
        // 有「书架打开 / 带目录打开 / 缓存副本」三条路径，`comic.key` 各不相同），
        // 所以把实际用到的 key、页号、以及 translate 目录里**真实存在**的目录名
        // 一起打到 logcat，由真机数据判定，而不是继续猜。
        //
        // logcat 不需要 debuggable 包 —— 这也是选日志而不是 run-as 的原因
        // （手机装的是 release 签名包，`/data/data` 进不去）。
        //
        // 只在前 24 次探测里打，避免一次翻几百页把 logcat 刷满。
        if (probeLogged < 24) {
            probeLogged++
            runCatching {
                val all = TranslateStore.dir(this, key).parentFile?.list()?.take(8)
                android.util.Log.i(
                    "TranslateKey",
                    "probe slot=$slot key=$key idx=$idx hit=$hit " +
                        "book=${bookKeyOf()} session=${session?.comic?.key} " +
                        "window=${w != null} ch=${pageWindow?.size ?: 0} " +
                        "dirs=${all?.joinToString("|")}",
                )
            }
        }
        return if (hit) f else null
    }
    /** 槽位 → 章内页号；落在分隔条上时返回该章第 0 页（用户看到的就是这章开头）。 */
    private fun pageOfSlot(slot: Int): Int {
        val w = pageWindow ?: return slot
        val loc = w.locate(slot) ?: return slot
        return if (loc.pageIndex == ChapterWindow.HEADER) 0 else loc.pageIndex
    }

    // ================= 「视口落在哪一章」取值的公共入口 =================
    //
    // 跨章之后：进度、页内比例、书签、页码分母全都必须按**视口所在章**取，
    // 不能再图省事用 session（它还指向最初打开的那一章）。
    // 这几处分散着写很容易漏一个，所以统一收在这里，调用方只拿结果。

    /** 视口所在章的 key；非窗口模式退回当前 session 的章 key。 */
    private fun chapterKeyOf(): String? {
        val w = pageWindow
        if (w != null && currentChapter >= 0 && w.contains(currentChapter)) return w.keyOf(currentChapter)
        return session?.comic?.key
    }

    /** 视口所在章的页数；拿不到时退回当前 session 的页数。 */
    private fun chapterPagesOf(): Int {
        val w = pageWindow
        if (w != null && currentChapter >= 0 && w.contains(currentChapter)) return w.pagesOf(currentChapter)
        return session?.pageCount ?: 0
    }

    /**
     * 视口所在章的 session（窗口模式下从 [chapterSessions] 取）。
     *
     * 「保存这一页 / 检查重复页 / 取图」都要用它：跨章后 [session] 还指向最初
     * 打开的那一章，直接拿它会存错页、查错章。
     */
    private fun chapterSessionOf(): ComicSession? {
        val w = pageWindow
        if (w != null && currentChapter >= 0) return chapterSessions[currentChapter]
        return session
    }

    /** 视口所在章页数（拿不到时退回入口章页数）。页码分母 / 章末判定 / 预取都用它。 */
    private fun viewportPages(): Int = ChapterNav.pageTotal(chapterPagesOf(), pageCount)

    /**
     * 跳章 / 预取 / 过渡卡的操作基准目录下标。
     *
     * 窗口模式下跨章滚动后视口已经不在入口章 [chIndex]；继续拿 chIndex 算「下一章」
     * 会从入口章再跳一次 —— 用户在第 2 章末点「下一章」，结果回到第 2 章开头。
     */
    private fun navIdxNow(): Int {
        val w = pageWindow
        return ChapterNav.viewportIndex(currentChapter, chIndex, w != null && w.contains(currentChapter))
    }

    /**
     * **这本书**的键（进度双写的书级那一层）。
     *
     * 在线书用 `源id|书名`（两者 intent 里都带了）；本地单文件用 comic key
     * —— 那种书一个文件就是"一本书"，没有章目录（窗口模式也不启用）。
     * 返回 null 表示连书都没打开，调用方应直接跳过写入。
     */
    private fun bookKeyOf(): String? {
        val src = chSourceId
        if (!src.isNullOrEmpty() && chBookName.isNotEmpty()) return "$src|$chBookName"
        return session?.comic?.key
    }

    // ================= 跨章预取（第 2 步）=================

    /** 当前正在跑的预取任务；非 null 且 active 时不重复触发（并发抓章最耗内存）。 */
    private var prefetchJob: Job? = null

    /**
     * 失败冷却：抓不到时不能每滚一帧就重试一次（会打爆网络/日志）。
     * 30 秒内不再尝试，用户滑到章末会看到过渡卡（仍可手动点「下一章」）。
     */
    private var prefetchCooldownUntil = 0L

    /**
     * R71 / C-08：相邻「下一章」抓取失败 → 暂停自动续章（滚动到章末不再自动空抓），
     * 给提示并保留章末「下一章」手动入口；手动切章成功 / 接上新章后复位（见 [clearPrefetchPause]）。
     */
    private var autoNextPaused = false

    /** R71 / C-08：复位自动续章暂停与失败冷却（手动「下一章」成功 / 已接上新章）。 */
    private fun clearPrefetchPause() {
        autoNextPaused = false
        prefetchCooldownUntil = 0L
    }

    /**
     * 滚动时问一次"该不该预取"。决策全在 [ChapterPrefetch]（纯逻辑、有单测），
     * 这里只负责把结果翻译成动作。
     */
    private fun maybePrefetch() {
        if (pageWindow == null) return
        val nav = ChapterNav.nav(chList, navIdxNow())
        val busy = prefetchJob?.isActive == true || SystemClock.uptimeMillis() < prefetchCooldownUntil
        val d = ChapterPrefetch.decide(
            pageIndex = current,
            pageCount = viewportPages(),
            hasNext = nav.next != null,
            hasPrev = nav.prev != null,
            busy = busy,
            nextPaused = autoNextPaused,
        )
        if (d.needNext) prefetchChapter(true) else if (d.needPrev) prefetchChapter(false)
    }

    /**
     * 预取一章：先找缓存，没有就抓，成功后**追加到槽位空间**。
     *
     * 关键约束：
     * - 只往末尾追加（[ChapterWindow.append]）或开头前插（[ChapterWindow.prepend]）；
     * - 前插必须 `notifyItemRangeInserted(0, n)`，让 RecyclerView 自动补偿滚动位置，
     * 否则用户眼前的画面会跳；
     * - 槽位只增不减 —— 关 session 不删槽位（删了列表长度会缩，位置同样会跳）。
     */
    private fun prefetchChapter(forward: Boolean) {
        val w = pageWindow ?: return
        if (prefetchJob?.isActive == true) return
        if (SystemClock.uptimeMillis() < prefetchCooldownUntil) return

        val nav = ChapterNav.nav(chList, navIdxNow())
        val target = if (forward) nav.next else nav.prev
        val targetIdx = if (forward) nav.index + 1 else nav.index - 1
        if (target == null || targetIdx < 0) return
        if (w.contains(targetIdx)) return

        prefetchJob = lifecycleScope.launch {
            val src = chSourceId?.let { id ->
                withContext(Dispatchers.IO) {
                    SourceStore.list(this@ReaderActivity).firstOrNull { it.id == id }
                }
            }
            if (src == null) {
                // 本地书（单文件）没有书源，也就没有"下一章"可抓 —— 静默退出，
                // 别打扰用户（章末过渡卡仍然在，只是点了也没得跳）。
                //
                // 调试专用：本地书没有多章，跨章链路在设备上就无法验证。
                // DEBUG 包下用书库里**另一本页数不同的书**冒充下一章，
                // 走的是与真实路径完全相同的 attachChapter（追加/前插 + 通知列表）。
                if (BuildConfig.DEBUG) {
                    val fake = withContext(Dispatchers.IO) {
                        runCatching {
                            ComicCache.list(this@ReaderActivity)
                                .firstOrNull { it.pageCount != pageCount && it.pageCount > 0 }
                        }.getOrNull()
                    }
                    if (fake != null) {
                        android.util.Log.i("ChapterWindow", "DEBUG 冒充下一章：${fake.title}")
                        attachChapter(fake, targetIdx, forward)
                        return@launch
                    }
                }
                prefetchCooldownUntil = SystemClock.uptimeMillis() + ChapterPrefetch.FAIL_COOLDOWN_MS
                return@launch
            }
            // 1) 先看缓存：已下载过的章直接开，不联网
            val cached = withContext(Dispatchers.IO) {
                runCatching {
                    ComicCache.list(this@ReaderActivity).firstOrNull {
                        it.originUri == SourceEngine.originOf(src, target.url)
                    }
                }.getOrNull()
            }
            if (cached != null) {
                attachChapter(cached, targetIdx, forward)
                return@launch
            }
            // 2) 没缓存 → 抓。只在**连续滚动且确实快到底**时才会走到这里，
            // 所以这一次网络请求是用户预期内的（他要往下读）。
            val tip = Feedback.loading(
                this@ReaderActivity,
                "正在加载${if (forward) "下一" else "上一"}章：${ChapterNav.ellipsis(target.title, 10)}…"
            )
            val r = runCatching {
                withContext(Dispatchers.IO) {
                    SourceEngine.fetchChapter(
                        this@ReaderActivity, src, chBookName,
                        com.dsh.comic.source.Chapter(title = target.title, url = target.url)
                    ) { msg -> runOnUiThread { tip.setText(msg) } }
                }
            }
            tip.dismiss()
            val entry = r.getOrNull()
            if (entry == null) {
                // R71 / C-08：区分失败影响面 —— 相邻下一章失败 → 暂停自动续章 + 提示 + 留手动「下一章」；
                // 上一章 / 远端预取失败 → 只走冷却，不打扰当前阅读、不影响向后续章。
                val action = ChapterPrefetch.failAction(forward, adjacent = true)
                prefetchCooldownUntil = SystemClock.uptimeMillis() + ChapterPrefetch.FAIL_COOLDOWN_MS
                android.util.Log.w(
                    "ChapterWindow",
                    "预取失败 ch=$targetIdx forward=$forward action=$action: ${r.exceptionOrNull()?.message}"
                )
                if (action == ChapterPrefetch.FailAction.PAUSE_AUTO_NEXT) {
                    autoNextPaused = true
                    Feedback.warn(
                        this@ReaderActivity,
                        "下一章加载失败，已暂停自动续章；可点章末「下一章」手动重试",
                        70,
                    )
                }
                return@launch
            }
            attachChapter(entry, targetIdx, forward)
        }
    }

    /**
     * 把一章接进槽位空间（追加或前插），并登记 session/loader。
     *
     * 改成 `suspend`，把 [ComicSession.open] 挪到 IO。
     * 它原来是同步调用，而三个调用点全在 `lifecycleScope.launch`（= Main）里 ——
     * 而这段代码**正好在"快滚到章节边界"时触发**，也就是用户手指正在滑的那一刻。
     * 开 session 是实打实的 IO：ZIP 要建条目索引、文件夹要 `listFiles` + 自然序排序、
     * PDF 要开 `PdfRenderer`。几百页的章在慢设备上足够掉一帧。
     */
    private suspend fun attachChapter(entry: ComicCache.Entry, idx: Int, forward: Boolean) {
        val w = pageWindow ?: return
        // R71 / C-08：新章接通 → 自动续章暂停与失败冷却一并复位（恢复连续滚动自动预取）
        clearPrefetchPause()
        val c = ComicCache.toComic(this, entry)
        val s = withContext(Dispatchers.IO) {
            runCatching { ComicSession.open(this@ReaderActivity, c) }.getOrNull()
        } ?: return
        val dm = resources.displayMetrics
        val l = PageLoader(
            s, dm.widthPixels, dm.heightPixels,
            Prefs.resolutionScale(this), Prefs.cropBorders(this),
            lowRam = UiKit.isLowRam(this),
        )
        val existing = w.segments().firstOrNull { it.chIndex == idx }
        val seg: ChapterWindow.Seg
        val rangeStart: Int
        if (existing != null) {
            // R84 / C-10：回翻重载 —— 槽位已存在，不增不删，只换绑 session/loader 并刷新该段
            seg = existing
            rangeStart = w.startOf(idx)
            chapterSessions.put(idx, s)?.let { old -> if (old !== s) runCatching { old.close() } }
            chapterLoaders.put(idx, l)?.let { old -> runCatching { old.evictAll() } }
            chapterPool?.markOpen(idx)
            if (rangeStart >= 0) adapter.notifyItemRangeChanged(rangeStart, seg.slots)
            android.util.Log.i(
                "ChapterWindow",
                "reload bind ch=$idx pages=${s.pageCount} slot=$rangeStart total=${w.totalSlots()}"
            )
        } else {
            seg = ChapterWindow.Seg(idx, s.comic.key, s.pageCount)
            if (forward) {
                val old = w.totalSlots()
                w.append(seg)
                adapter.notifyItemRangeInserted(old, seg.slots)
                rangeStart = old
            } else {
                // 前插：所有旧槽位整体后移，必须让列表补偿（否则画面跳走）
                val n = w.prepend(seg)
                adapter.notifyItemRangeInserted(0, n)
                rangeStart = 0
            }
            chapterSessions[idx] = s
            chapterLoaders[idx] = l
            chapterPool?.markOpen(idx)
            android.util.Log.i(
                "ChapterWindow",
                "attach ch=$idx pages=${s.pageCount} forward=$forward total=${w.totalSlots()}"
            )
        }
        evictChapters()
        // 黑幕修复③：新章尺寸整章预热。跨章滚动进来的页若尺寸未知，item 同样退回
        // 整屏黑底占位，而新章没有任何既有预热路径覆盖（开书那轮只管当前章）。
        // 预热完成只刷新**该章的槽位区间**：追加章在视口下方、前插章在视口上方，
        // 都不在当前视口内，重排不会让画面跳。
        lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { s.warmSizes(0 until s.pageCount) } }
            withContext(Dispatchers.Main) {
                if (pageWindow?.contains(idx) == true) {
                    adapter.notifyItemRangeChanged(rangeStart, seg.slots)
                }
            }
        }
    }

    /** 关掉窗口里"用不到"的章（**只关 session，不删槽位**）。 */
    private fun evictChapters() {
        val w = pageWindow ?: return
        val lowRam = UiKit.isLowRam(this)
        val keep = ReaderWindowPolicy.keepSet(currentChapter, w.segments(), lowRam)
        chapterPool?.evict(keep)?.forEach { victim ->
            chapterLoaders.remove(victim)?.evictAll()
            chapterSessions.remove(victim)?.let { runCatching { it.close() } }
            android.util.Log.i("ChapterWindow", "evict ch=$victim（槽位保留）")
        }
    }

    /**
     * R84 / C-10：回翻到已释放 session 的旧槽位时按需重载该章（槽位不动，不触发列表增删）。
     * 先查离线缓存（ComicCache），没有再走书源抓取；失败只记日志，不打断当前阅读。
     */
    private fun reloadWindowChapter(idx: Int) {
        val w = pageWindow ?: return
        if (!w.contains(idx) || chapterSessions.containsKey(idx)) return
        if (!reloadingChapters.add(idx)) return
        lifecycleScope.launch {
            try {
                val target = chList.getOrNull(idx) ?: return@launch
                val src = chSourceId?.let { id ->
                    withContext(Dispatchers.IO) {
                        SourceStore.list(this@ReaderActivity).firstOrNull { it.id == id }
                    }
                } ?: return@launch
                val cached = withContext(Dispatchers.IO) {
                    runCatching {
                        ComicCache.list(this@ReaderActivity).firstOrNull {
                            it.originUri == SourceEngine.originOf(src, target.url)
                        }
                    }.getOrNull()
                }
                if (cached != null) {
                    attachChapter(cached, idx, true)
                    return@launch
                }
                val r = runCatching {
                    withContext(Dispatchers.IO) {
                        SourceEngine.fetchChapter(
                            this@ReaderActivity, src, chBookName,
                            com.dsh.comic.source.Chapter(title = target.title, url = target.url)
                        ) { _ -> }
                    }
                }
                val entry = r.getOrNull()
                if (entry == null) {
                    android.util.Log.w(
                        "ChapterWindow",
                        "reload fail ch=$idx: ${r.exceptionOrNull()?.message}"
                    )
                    return@launch
                }
                attachChapter(entry, idx, true)
            } finally {
                reloadingChapters.remove(idx)
            }
        }
    }

    private fun goTo(pos: Int, ratio: Float = 0f) {
        current = pos.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        // 显式跳页只在当前章内（进度条/跳页对话框都是章内页号）
        currentChapter = chIndex
        if (continuous) {
            // 显式跳页（进度条/目录）传 ratio=0：顺手清掉存储里的旧偏移，
            // 否则下次打开会拿"上一页的比例"去定位新页，落在中间而不是页首
            if (ratio <= 0f) session?.let { Prefs.setPageOffset(this, it.comic.key, 0f) }
            // 恢复页内偏移：item 高度已知（页尺寸已预热）时按比例定位，否则退回页首
            val h = itemHeightOf(current)
            val off = PageProgress.offsetPxFor(ratio, h)
            (vscroll.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(slotOfPage(current), off)
        } else {
            pager.setCurrentItem(current, false)
        }
        onPositionChanged()
    }

    /**
     * 记录"当前页读到哪儿了"。
     *
     * 只对**长条页**有意义（一屏一项的页漫比例恒为 0），也不值得为此每帧写盘：
     * 比例变化小于 1% 就不写。
     */
    private fun savePageOffset(lm: LinearLayoutManager) {
        // 页内比例属于**视口所在那一章**：跨章后仍写进第 1 章的键，
        // 下次打开第 1 章就会莫名落在页中间（边界：进度与比例同源）。
        // chapterKeyOf 内部已兜住"书还没打开"（返回 null），这里不必再判 session。
        val offsetKey = chapterKeyOf() ?: return
        if (!continuous) {
            // 翻页模式下一页就是一屏：清掉旧的页内比例，
            // 否则用户之后切回连续滚动会莫名其妙落在页中间
            if (Prefs.pageOffset(this, offsetKey) != 0f) Prefs.setPageOffset(this, offsetKey, 0f)
            return
        }
        val pos = lm.findFirstVisibleItemPosition()
        if (pos < 0) return
        val v = lm.findViewByPosition(pos) ?: return
        val h = v.height
        if (!PageProgress.isMeaningful(h, resources.displayMetrics.heightPixels)) {
            // 短页：清掉旧比例，避免下次打开时按老比例偏移（那会跳过头）
            if (Prefs.pageOffset(this, offsetKey) != 0f) Prefs.setPageOffset(this, offsetKey, 0f)
            return
        }
        val ratio = PageProgress.ratioFor(v.top - vscroll.paddingTop, h)
        if (kotlin.math.abs(ratio - Prefs.pageOffset(this, offsetKey)) > 0.01f) {
            Prefs.setPageOffset(this, offsetKey, ratio)
        }
    }

    // ================= 自动滚动（条漫"躺着看"）=================

    private var autoScrollOn = false

    /** R93：续章后恢复自动滚动的剩余重试次数（0 = 不恢复）。 */
    private var autoResumeLeft = 0

    /** R93：当前 Activity 是否因自动续章而打开（传给下一章）。 */
    private var intendAutoScrollResume = false

    /** 打开后用户是否已经碰过屏幕（决定"尺寸预热完还能不能替他重新定位"） */
    private var userTouched = false

    private var lastTickMs = 0L

    private val autoScrollTick = object : Runnable {
        override fun run() {
            if (!autoScrollOn) return
            val now = android.os.SystemClock.uptimeMillis()
            val dt = if (lastTickMs == 0L) TICK_MS else now - lastTickMs
            lastTickMs = now
            val px = AutoScroll.pxFor(
                Prefs.autoScrollLevel(this@ReaderActivity), resources.displayMetrics.density, dt
            )
            if (px > 0) vscroll.scrollBy(0, px)
            if (!vscroll.canScrollVertically(1)) {
                // R93：开关开启且确有下一章 → 自动进入下一章，并在新章恢复滚动
                val hasNext = ChapterNav.nav(chList, navIdxNow()).next != null
                if (AutoScroll.shouldAdvanceOnBottom(true, Prefs.autoScrollNextChapter(this@ReaderActivity), hasNext)) {
                    intendAutoScrollResume = true
                    stopAutoScroll(null)
                    Feedback.info(this@ReaderActivity, "自动滚动：进入下一章", 50)
                    goChapter(true)
                } else {
                    stopAutoScroll("已到底部")
                }
                return
            }
            vscroll.postDelayed(this, TICK_MS)
        }
    }

    private fun toggleAutoScroll() {
        if (autoScrollOn) { stopAutoScroll(null); return }
        startAutoScroll()
    }

    /** R93：续章后等页面尺寸预热完再恢复自动滚动（最多 20 次 × 250ms）。 */
    private val autoResumeTick = object : Runnable {
        override fun run() {
            if (autoScrollOn || autoResumeLeft <= 0) return
            autoResumeLeft--
            if (continuous && vscroll.canScrollVertically(1) && startAutoScroll()) {
                autoResumeLeft = 0
                return
            }
            vscroll.postDelayed(this, 250)
        }
    }

    /** R93：真正启动自动滚动；前置条件不满足时给提示并返回 false。 */
    private fun startAutoScroll(): Boolean {
        if (!continuous) {
            Feedback.info(this, "自动滚动只在「连续滚动」模式下可用（点下面的「翻页/连续」切换）", 60)
            return false
        }
        if (AutoScroll.dpPerSec(Prefs.autoScrollLevel(this@ReaderActivity)) <= 0) {
            Feedback.info(this, "先在「设置 → 自动滚动速度」里选一个速度", 60)
            return false
        }
        autoScrollOn = true
        lastTickMs = 0L          // 必须重置：否则第一帧会把"暂停的这段时间"也算进去，画面猛跳一段
        lbAuto.text = "暂停"
        icAuto.setImageResource(R.drawable.ic_pause)
        icAuto.imageTintList = ContextCompat.getColorStateList(this, R.color.accent)
        vscroll.postDelayed(autoScrollTick, TICK_MS)
        val secs = AutoScroll.secondsPerScreen(
            Prefs.autoScrollLevel(this), resources.displayMetrics.heightPixels, resources.displayMetrics.density
        )
        Feedback.info(this, "自动滚动：${AutoScroll.labelOf(Prefs.autoScrollLevel(this))}（约 $secs 秒一屏，点屏幕暂停）", 62)
        return true
    }

    private fun stopAutoScroll(reason: String?) {
        if (!autoScrollOn) return
        autoScrollOn = false
        vscroll.removeCallbacks(autoScrollTick)
        lbAuto.text = "自动"
        icAuto.setImageResource(R.drawable.ic_play)
        icAuto.imageTintList = ContextCompat.getColorStateList(this, R.color.reader_icon)
        if (reason != null) Feedback.info(this, "自动滚动已停止：$reason", 50)
    }

    // ================= 自动翻页（左右翻页定时翻页）=================

    private var autoTurnOn = false

    private val autoTurnTick = object : Runnable {
        override fun run() {
            if (!autoTurnOn) return
            val step = AutoPageTurn.nextStep(
                enabled = autoTurnOn,
                level = Prefs.autoPageTurnLevel(this@ReaderActivity),
                continuous = continuous,
                windowFocused = windowHasFocus,
                current = current,
                total = viewportPages(),
            )
            when (step.act) {
                // R119：弹窗/菜单持焦时不翻页也不再续排，等窗口焦点回归时统一按完整间隔重排
                AutoPageTurn.TickAct.PAUSE_UNFOCUSED -> return
                AutoPageTurn.TickAct.STOP -> {
                    stopAutoTurn(step.stopReason)
                    return
                }
                AutoPageTurn.TickAct.ADVANCE -> {
                    goTo(step.target)
                    // goTo 会回调 onPositionChanged 重新计时；这里兜底一次，避免页号没变时停摆
                    if (autoTurnOn) scheduleAutoTurn()
                }
            }
        }
    }

    private fun scheduleAutoTurn() {
        pager.removeCallbacks(autoTurnTick)
        if (!autoTurnOn) return
        val ms = AutoPageTurn.intervalMs(Prefs.autoPageTurnLevel(this))
        if (ms <= 0L) {
            stopAutoTurn(null)
            return
        }
        pager.postDelayed(autoTurnTick, ms)
    }

    private fun toggleAutoPageTurn() {
        if (autoTurnOn) {
            stopAutoTurn(null)
            Feedback.info(this, "自动翻页已关闭", 40)
            return
        }
        val level = Prefs.autoPageTurnLevel(this)
        val reason = AutoPageTurn.blockReason(level, continuous, viewportPages(), current)
        if (reason != null) {
            Feedback.info(this, reason, 60)
            return
        }
        autoTurnOn = true
        scheduleAutoTurn()
        Feedback.info(this, "自动翻页：${AutoPageTurn.labelOf(level)}（按返回键或长按页面菜单可停止）", 55)
    }

    private fun stopAutoTurn(reason: String?) {
        if (!autoTurnOn) return
        autoTurnOn = false
        pager.removeCallbacks(autoTurnTick)
        if (reason != null) Feedback.info(this, "自动翻页已停止：$reason", 50)
    }

    /**
     * 「阅读调节」浮层（长按底栏「自动」）：3 张圆角分组卡（滚动与调光 / 屏幕亮度 / 画质与原图对比）。
     * 拖动即时生效（不用点确定）；亮度支持一键恢复跟随系统并同步复位滑块位置。
     */
    private fun showTunePanel() {
        val ctx = this
        val accentDeep = androidx.core.content.ContextCompat.getColor(ctx, R.color.accent_deep)
        val brightPcts = ReaderBrightness.SLIDER_PCTS.toList()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.cPage(ctx))
            setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 14), UiKit.dp(ctx, 20), UiKit.dp(ctx, 14))
        }

        fun hairline(): android.view.View = android.view.View(ctx).apply {
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.hairline))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 1)
            ).apply {
                marginStart = UiKit.dp(ctx, 14)
                marginEnd = UiKit.dp(ctx, 14)
            }
        }

        fun valuePill(initial: String): TextView = TextView(ctx).apply {
            text = initial
            textSize = 12f
            setTextColor(accentDeep)
            setTypeface(null, android.graphics.Typeface.BOLD)
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 3), UiKit.dp(ctx, 10), UiKit.dp(ctx, 3))
            val radius = UiKit.dp(ctx, ReaderTuneVisualSpec.PILL_RADIUS_DP).toFloat()
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = radius
                setColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.accent_soft))
            }
            UiKit.roundedOutline(this, radius)
        }

        fun sliderBlock(
            title: String,
            labels: List<String>,
            level: Int,
            pillText: (Int) -> String = { v -> ReaderTuneVisualSpec.labelAt(labels, v) },
            ends: Pair<String, String> = ReaderTuneVisualSpec.endLabels(labels),
            onPick: (Int) -> Unit,
        ): Triple<LinearLayout, android.widget.SeekBar, TextView> {
            val wrap = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 12))
            }
            val maxLevel = (labels.size - 1).coerceAtLeast(0)
            val startLevel = level.coerceIn(0, maxLevel)
            val pill = valuePill(pillText(startLevel))
            wrap.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(ctx).apply {
                    text = title
                    setTextColor(UiKit.cTitle(ctx))
                    textSize = 15f
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = UiKit.dp(ctx, 8)
                })
                addView(pill)
            })
            val sb = android.widget.SeekBar(ctx).apply {
                max = maxLevel
                progress = startLevel
            }
            sb.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: android.widget.SeekBar?, v: Int, fromUser: Boolean) {
                    pill.text = pillText(v)
                    if (fromUser) onPick(v)
                }
                override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(s: android.widget.SeekBar?) {}
            })
            wrap.addView(sb)
            wrap.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(ctx).apply {
                    text = ends.first
                    textSize = 11f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(UiKit.cValue(ctx))
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = UiKit.dp(ctx, 8)
                })
                addView(TextView(ctx).apply {
                    text = ends.second
                    textSize = 11f
                    maxLines = 1
                    gravity = Gravity.END
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(UiKit.cValue(ctx))
                })
            })
            return Triple(wrap, sb, pill)
        }

        // 卡 1：滚动与调光（两个滑杆块 + hairline）
        val card1 = UiKit.cardGroupContainer(ctx, marginHDp = 0, bottomMarginDp = ReaderTuneVisualSpec.CARD_GAP_DP)
        card1.addView(sliderBlock(
            "自动滚动速度", AutoScroll.LABELS.toList(), Prefs.autoScrollLevel(ctx),
        ) { v ->
            Prefs.setAutoScrollLevel(ctx, v)
            // 正在滚：不用停起，下一拍 tick 直接用新速度
            if (autoScrollOn) lastTickMs = 0L
        }.first)
        card1.addView(hairline())
        card1.addView(sliderBlock(
            "夜间调光（只压本 App 画面）", ReaderSettings.DIMS.toList(), Prefs.dimLevel(ctx),
        ) { v ->
            Prefs.setDimLevel(ctx, v)
            applyDim()   // 即时生效：拖到哪压到哪
        }.first)
        root.addView(card1)

        // 卡 2：屏幕亮度（滑杆 + 胶囊读数 + 跟随系统控制条）
        val card2 = UiKit.cardGroupContainer(ctx, marginHDp = 0, bottomMarginDp = ReaderTuneVisualSpec.CARD_GAP_DP)
        val brightLabels = brightPcts.map { "$it%" }
        val brightStart = if (brightnessOverride >= 0f) brightnessOverride else ReaderBrightness.FALLBACK_BRIGHTNESS
        val brightBlock = sliderBlock(
            "屏幕亮度（只调本 App）", brightLabels,
            ReaderBrightness.sliderLevelFor(brightStart),
            pillText = { v -> ReaderTuneVisualSpec.brightnessPillText(v, brightPcts) },
            ends = ReaderTuneVisualSpec.endLabels(brightLabels),
        ) { idx ->
            applyManualBrightness(ReaderBrightness.sliderPctForLevel(idx))
        }
        card2.addView(brightBlock.first)

        val brightBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(ctx, 14), 0, UiKit.dp(ctx, 14), UiKit.dp(ctx, 12))
        }
        val brightStatusTv = UiKit.text(ctx, "", 12f, UiKit.cValue(ctx)).apply {
            setLineSpacing(0f, 1.15f)
        }
        brightBar.addView(brightStatusTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(ctx, 10)
        })
        val resetBtn = TextView(ctx).apply {
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 7), UiKit.dp(ctx, 12), UiKit.dp(ctx, 7))
            UiKit.roundedOutline(this, UiKit.dp(ctx, ReaderTuneVisualSpec.PILL_RADIUS_DP).toFloat())
        }
        brightBar.addView(resetBtn)

        fun renderBrightControls() {
            brightStatusTv.text = ReaderTuneVisualSpec.brightnessStatusText(
                brightnessOverride, ReaderBrightness.percentOf(brightnessOverride)
            )
            val model = ReaderTuneVisualSpec.resetButtonModel(brightnessOverride)
            resetBtn.text = model.text
            resetBtn.isEnabled = model.enabled
            resetBtn.alpha = model.alpha
            resetBtn.setTextColor(if (model.enabled) accentDeep else UiKit.cValue(ctx))
            resetBtn.background = if (model.enabled) {
                android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = UiKit.dp(ctx, ReaderTuneVisualSpec.PILL_RADIUS_DP).toFloat()
                    setColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.accent_soft))
                }
            } else {
                androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.bg_chip)
            }
        }
        resetBtn.setOnClickListener {
            if (brightnessOverride < 0f) return@setOnClickListener
            val systemValue = runCatching {
                val raw = android.provider.Settings.System.getInt(
                    contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, -1
                )
                if (raw >= 0) ReaderBrightness.pctFromSystemBrightness(raw) / 100f
                else ReaderBrightness.FALLBACK_BRIGHTNESS
            }.getOrDefault(ReaderBrightness.FALLBACK_BRIGHTNESS)
            applyFollowSystemBrightness()
            // 编程式 progress 赋值 fromUser=false：只刷新值胶囊，不触发 applyManualBrightness
            brightBlock.second.progress = ReaderTuneVisualSpec.resetSliderLevel(
                systemValue, brightPcts, ReaderBrightness.FALLBACK_BRIGHTNESS
            )
            renderBrightControls()
        }
        renderBrightControls()
        card2.addView(brightBar)
        root.addView(card2)

        // 卡 3：画质与原图对比（锐化 21 档滑杆 + hairline + 原图对比开关行）
        val card3 = UiKit.cardGroupContainer(ctx, marginHDp = 0, bottomMarginDp = 0)
        val pctLabels = ReaderTuneVisualSpec.sharpenLabels(
            SuperRes.SHARPEN_PCT_MAX, SuperRes.SHARPEN_PCT_STEP, SuperRes.SHARPEN_PCT_DEFAULT
        )
        card3.addView(sliderBlock(
            "锐化强度（画质增强）", pctLabels,
            ReaderTuneVisualSpec.sharpenIndexForPct(
                Prefs.sharpenPct(ctx), SuperRes.SHARPEN_PCT_MAX, SuperRes.SHARPEN_PCT_STEP
            ),
        ) { v ->
            val pct = SuperRes.normalizeSharpenPct(v * SuperRes.SHARPEN_PCT_STEP)
            Prefs.setSharpenPct(ctx, pct)
            applySharpenPctLive(pct)
        }.first)
        card3.addView(hairline())
        val cmpRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 12))
        }
        val cmpTexts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        cmpTexts.addView(TextView(ctx).apply {
            text = getString(R.string.tune_compare_label)
            setTextColor(UiKit.cTitle(ctx))
            textSize = 15f
        })
        cmpTexts.addView(TextView(ctx).apply {
            text = "临时关闭画质增强对比效果"
            setTextColor(UiKit.cValue(ctx))
            textSize = 12f
            setPadding(0, UiKit.dp(ctx, 3), 0, 0)
        })
        cmpRow.addView(cmpTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(ctx, 10)
        })
        cmpRow.addView(UiKit.tintSwitch(ctx, androidx.appcompat.widget.SwitchCompat(ctx).apply {
            isChecked = compareOriginal
            setOnCheckedChangeListener { _, v -> if (compareOriginal != v) toggleCompareOriginal() }
        }))
        card3.addView(cmpRow)
        root.addView(card3)

        val scroll = android.widget.ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        val dlg = androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("阅读调节")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .create()
        dlg.show()
        UiKit.padBottom(root, ctx)
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(accentDeep)
    }

    /**
     * 实际用于**渲染**的适配模式。
     *
     * 「连续滚动 + 页间贴合」时强制**适宽**：只有宽度贴合才能让页首尾相接、不留黑边；
     * 用户选的「整页/适高」在连续模式下本来就做不到"无黑边"，此时以贴合优先。
     * 其余情况照旧用用户选的适配（翻页模式完全不受影响）。
     */
    /** R90：左右翻页可选淡入+轻微位移过渡；连续滚动或关闭时恢复默认滑动。 */
    private fun applyPageFade() {
        if (!::pager.isInitialized) return
        if (continuous || !Prefs.readerPageFade(this)) {
            pager.setPageTransformer(null)
            return
        }
        pager.setPageTransformer { page, position ->
            val p = kotlin.math.abs(position).coerceIn(0f, 1f)
            page.alpha = 1f - p
            page.translationX = page.width * -position * 0.10f
        }
    }

    private fun renderFitMode(): ZoomImageView.FitMode {
        if (continuous && Prefs.seamlessScroll(this)) return ZoomImageView.FitMode.FIT_WIDTH
        return fitModes[Prefs.fitMode(this).coerceIn(0, fitModes.size - 1)]
    }

    /**
     * 该页当前的 item 高度（连续+适宽+长条页才撑开；开了页间贴合则所有页都撑开）。
     *
     * ⚠ 可用宽度要按"这一项实际占多宽"算：双页连续模式每项只有半屏宽，
     * 用整屏宽算出的高度会翻倍（与 [PageAdapter.onBindViewHolder] 的算法保持一致）。
     */
    private fun itemHeightOf(pos: Int): Int {
        val sz = session?.pageSizeCached(pos)
        val seamless = continuous && Prefs.seamlessScroll(this)
        val cols = if (continuous && dualPage) 2 else 1
        // 与 PageAdapter 保持同一个口径：可用宽 = 列宽 − 长条留白（两边合计 ×2）
        val pad = if (continuous) longStripPadPx() else 0
        val avail = PageSizing.availWidth(resources.displayMetrics.widthPixels, cols, pad * 2)
        val h = PageSizing.itemHeight(
            sz, avail, continuous,
            renderFitMode() == ZoomImageView.FitMode.FIT_WIDTH,
            seamless
        )
        return if (PageSizing.isSeamless(h)) h else resources.displayMetrics.heightPixels
    }

    /** 长条两侧留白的像素值。 */
    private fun longStripPadPx(): Int {
        val dp = Prefs.longStripPadDp(this)
        return (dp * resources.displayMetrics.density).toInt()
    }

    /**
     * 节流写"读到哪里"。
     *
     * 判据本身在 [ProgressThrottle]（纯逻辑，有单测）；这里只负责
     * 「现在写」还是「安排一次延迟写」。
     *
     * "同一页就不写"是安全的：`openedAt` 的语义是"最后阅读时间"，同一页上多写几次
     * 只是把时间戳往前推几十毫秒，对跨设备同步的先后判断没有任何影响。
     */
    private fun saveProgressThrottled(key: String, page: Int) {
        if (progressThrottle.isRedundant(key, page)) return
        val now = SystemClock.elapsedRealtime()
        if (progressThrottle.offer(key, page, now)) {
            writeProgress(key, page)
        } else {
            // 到点补写：保证"滚到第 50 页就停下不动"时那一次也不会被节流吃掉
            uiHandler.removeCallbacks(flushPendingRunnable)
            uiHandler.postDelayed(flushPendingRunnable, progressThrottle.pendingDelay(now))
        }
    }

    private fun writeProgress(key: String, page: Int) {
        // 一次 edit 写两个键：原来两连 `apply` 会让整份 prefs 被序列化两遍
        // （见 Prefs.setProgress 的 KDoc）。节流后这条路径每 500ms 最多一次，
        // 合并后就是每 500ms 一次序列化而不是两次。
        Prefs.setProgress(this, key, page, System.currentTimeMillis())
    }

    /** 把被节流挡下的那次写掉；没有就什么都不做。 */
    private fun flushPendingProgress() {
        val p = progressThrottle.takePending(SystemClock.elapsedRealtime()) ?: return
        writeProgress(p.first, p.second)
    }

    private fun onPositionChanged() {
        if (pageCount <= 0) return
        // 翻到别的页时，上一页的「翻译失败 + 重试」提示不该继续挂着。
        syncTranslateFailure()
        val changed = current != lastCountedPage
        lastCountedPage = current
        // R104：翻页后重置自动翻页倒计时（手动翻页也从头计时，不会刚翻完立刻又被自动翻走）
        if (autoTurnOn && changed && !continuous) scheduleAutoTurn()
        // R92：翻页触感反馈（开关开启且页号真的变化时轻震一次，首帧不震）
        if (PageHaptic.shouldFire(lastHapticPage, current, Prefs.readerPageHaptic(this))) {
            findViewById<android.view.View>(android.R.id.content).performHapticFeedback(
                android.view.HapticFeedbackConstants.CLOCK_TICK
            )
        }
        lastHapticPage = current
        // 页码分母：窗口模式下要用**视口所在章**的页数，否则跨章后显示 "6/12"（其实是 6/6）
        val displayTotal = chapterPagesOf().let { if (it > 0) it else pageCount }
        // 只在页码文字**真的变了**才 setText。
        // 本函数每帧都跑，而 `TextView.setText` 即使内容一模一样也会重建 Spannable、
        // 走一遍文本测量并 `invalidate` —— `pageOverlay` 还是盖在整页上的浮层，
        // 每帧让它全屏重绘纯属浪费。下面 `subtitle` 早就是这个写法，这里补齐。
        // R49 / C-07：双页并排时显示「3–4 / 51」区间；单页 / 封面独占 / 落单页仍「当前页 / 总页数」
        // R52 / C-01：按本章自定义配对边界分组（落单页 / 封面仍单页显示）
        val basePageLabel = DualPair.pageLabel(
            current, displayTotal, coverAlone = Prefs.dualCoverAlone(this),
            dual = continuous && dualPage, restarts = pairingRestartsNow(),
        )
        val pageLabel = PagePercent.decorate(
            basePageLabel, current + 1, displayTotal, Prefs.readerPagePercent(this),
        )
        if (pageLabel != lastPageLabel) {
            lastPageLabel = pageLabel
            // 进度条上限跟着视口章页数走：跨章后还留着入口章的 max，进度条位置/拖动都会错
            seek.max = (displayTotal - 1).coerceAtLeast(0)
            seek.progress = current
            pageInfo.text = pageLabel
            pageOverlay.text = pageLabel
            updateReaderInfoContent()
        }
        // 顶栏副行：跨章滚动时顶栏标题会换成章名，光看标题已经不知道"这是第几话"了。
        // 连续滚动下本函数每帧都会跑，所以只在「章」或「页数」真变了才重排文字。
        if (subChapter != currentChapter || subTotal != displayTotal) {
            subChapter = currentChapter
            subTotal = displayTotal
            subtitle.text = buildString {
                if (chList.size > 1 && currentChapter in chList.indices) {
                    append("第 ").append(currentChapter + 1).append(" 话 · ")
                }
                append("共 ").append(displayTotal).append(" 页")
            }
            subtitle.visibility = View.VISIBLE
            updateReaderInfoContent()
        }
        updateBookmarkLabel()
        // 翻页即"最后阅读时间"：跨设备同步按这个时间戳比谁新，
        // 只在打开书时写的话，"在 A 机读到 50 页"会被"在 B 机刚打开"比下去（P2-⑯）
        //
        // **按视口所在章**的 key 写，不能用 session.comic.key ——
        // 跨章滚到第 2 章时 session 仍指向第 1 章，写下去就是"第 1 章的进度变成第 2 章的页号"。
        val progressKey = chapterKeyOf()
        // 这里原来是直接 `Prefs.setLastPage/setOpenedAt` 两连写。
        // 本函数每帧都会跑（见 PROGRESS_SAVE_MS 的说明），改成节流写。
        progressKey?.let { saveProgressThrottled(it, current) }
        // 书级双写（S3 2.6）：章级记的是"某一章读到哪里"，这一条记"这本书读到哪里"。
        // 跨章后退出再进，「继续阅读」靠它直接落到对的章；没有它就只能记住页码，
        // 用户会回到第一章的第 5 页而不是第二章的第 5 页。
        //
        // 只在换章/换页时写：连续滚动下这个函数每帧都会被调用，没必要每帧落盘。
        if (pageWindow != null && currentChapter >= 0 && (changed || currentChapter != lastPosChapter)) {
            lastPosChapter = currentChapter
            bookKeyOf()?.let { bk ->
                // 页内比例取该章上一次存的值（savePageOffset 已按 1% 变化节流，这里只是转发）
                val ratio = progressKey?.let { Prefs.pageOffset(this, it) } ?: 0f
                Prefs.setLastPos(this, bk, ReadingPos(currentChapter, current, ratio))
            }
        }
        if (changed) {
            countPageRead()
            maybeEinkFlash()
        }
        updateChapterCard()
    }

    /**
     * 阅读时长统计。
     *
     * 口径：**只有 Activity 处于前台（onResume~onPause）才计时**（切后台/锁屏不计）。
     * 结算走 [flushReading]：**按真实经过时间**记整秒，不足 1 秒的零头留到下段——
     * 于是"读 9 秒就退出"也能记上、切章/暂停都不再丢那半段。
     * 数据全在本地 SharedPreferences，不向任何人上传。
     */
    private fun startStatsTicker() {
        statsTick?.cancel()
        statsTick = lifecycleScope.launch {
            while (isActive) {
                delay(STATS_TICK_MS)
                flushReading()
            }
        }
    }

    /** 进入前台开始计时（onResume 调用；已在计时则不重复开段）。 */
    private fun markReadingStart() {
        if (readSinceAt <= 0L) readSinceAt = SystemClock.uptimeMillis()
    }

    /**
     * 按真实经过时间结算阅读时长并落盘（tick 与 onPause 都走这里）。
     * 不足 1 秒的零头留在 [readPendingMs]，切章/退出时不丢。
     */
    private fun flushReading(now: Long = SystemClock.uptimeMillis()) {
        val r = ReadingClock.flush(readPendingMs, readSinceAt, now)
        readPendingMs = r.pendingMs
        if (readSinceAt > 0L) readSinceAt = now
        if (r.seconds > 0) {
            // 一次 apply 写「当日秒数 + 累计秒数」（原来是两次，见 Prefs.addStats 的 KDoc）
            Prefs.addStats(this, dayKey(), r.seconds.toLong(), 0)
        }
    }

    private fun countPageRead() {
        // 每翻一页都走这里：一次 apply 写「当日页数 + 累计页数」。
        // 原来 addPagesRead + addTotals 是两次 apply = 每翻一页序列化两遍整份 prefs。
        Prefs.addStats(this, dayKey(), 0, 1)
    }

    /** 工具栏「书签」按钮：一键加/取消**当前页**书签（与长按菜单里的那条同口径）。 */
    private fun toggleCurrentBookmark() {
        val s = session ?: return
        if (s.pageCount <= 0) return
        // 按视口所在章取键（边界 2）：跨章后用 session 的章 key，
        // 会把第 2 章的书签加到第 1 章上去（PageBookmarks 的键就是章 key，天然分章）
        val key = chapterKeyOf() ?: return
        // R48 / C-03：加书签时记录当前页内偏移比例（条漫某屏中间加书签，点回仍落该屏）
        val nowBookmarked = PageBookmarks.toggleAt(this, key, current, currentPageFraction())
        // 页号没变 → updateBookmarkLabel 会被"同页直接返回"挡掉，这里直接刷状态
        applyBookmarkState(nowBookmarked)
        Feedback.ok(
            this,
            if (nowBookmarked) "已收藏第 ${current + 1} 页" else "已取消第 ${current + 1} 页书签",
            26
        )
    }

    /**
     * 「翻译本页」：OCR 这一页的日文 → 逐句译中文 → 覆盖渲染回气泡 → 全屏预览。
     *
     * 重活全在 IO 线程（OCR 一页几秒、翻译要联网），主线程只负责弹窗；
     * 渲染图与文本经 [TranslateStore] 落盘，跨章 key 用章级、术语表 key 用书级。
     */
    private fun translateCurrentPage() {
        val s = session ?: return
        if (s.pageCount <= 0) return
        // 当前页正显示译文覆盖时，再点一次就是「切回原文」——
        // 覆盖模式下没有别的关闭入口，这个点击必须复用。
        if (::adapter.isInitialized && adapter.hasOverride(current)) {
            adapter.setOverride(current, null)
            Feedback.ok(this, "已切回原文", 20)
            return
        }
        // 单页翻译在途守卫：连点两次会并发两路 OCR/LLM/落盘，弹窗与计费都可能交错。
        // 放在「切回原文」分支之后：切回原文是纯本地状态切换，不能被守卫挡掉。
        if (pageTranslateJob?.isActive == true) {
            Feedback.ok(this, "本页正在翻译中", 24)
            return
        }
        // 失败提示只属于发起翻译的这一页；重试或再次点翻译时先收起旧卡片。
        val failPage = current
        clearTranslateFailureFor(failPage)
        pageTranslateJob = lifecycleScope.launch {
            val dlg = Feedback.loading(this@ReaderActivity, "正在识别这一页的文字…")
            // getForOcr 返回新建位图（不进缓存），必须自己回收；get 返回缓存位图，绝不能回收。
            // hiRes 只记"我们自己拥有的那张"，finally 里按需释放。
            var hiRes: Bitmap? = null
            try {
                // 跨章滚动后 loader 仍指向开书那一章，必须按「视口所在章」取图，取不到再退回旧入口
                // OCR 走高清取图（getForOcr）：屏幕预算解码会把假名压到 40px 以下，
                // ML Kit 误读率飙升，本地 LLM 再准也救不回来（实测错 1/3）
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        (chapterLoaders[currentChapter]?.getForOcr(current)
                            ?: loader?.getForOcr(current))
                            ?.also { hiRes = it }
                            ?: loader?.get(current)
                    }.getOrNull()
                }
                if (bmp == null) {
                    dlg.dismiss()
                    val msg = "这一页没能读出来"
                    Feedback.err(this@ReaderActivity, msg, 26)
                    showTranslateFailure(failPage, msg)
                    return@launch
                }
                // 两个 key 分开用：术语表查书级（全书译法统一），落盘用章级
                // （TranslateStore 的 index 是章内页号，书级 key 会让不同章的同页号互相覆盖）
                val bookKey = bookKeyOf()
                val chapterKey = chapterKeyOf()
                if (bookKey == null || chapterKey == null) {
                    // 连 key 都取不到说明状态异常，按项目风格静默跳过，不打扰用户
                    dlg.dismiss()
                    return@launch
                }
                val res = withContext(Dispatchers.IO) {
                    PageTranslator.translateBubbles(this@ReaderActivity, bmp, bookKey)
                }
                if (res == null) {
                    dlg.dismiss()
                    val msg = "识别失败（${MangaOcr.lastError() ?: "未知原因"}）"
                    Feedback.err(this@ReaderActivity, msg, 30)
                    showTranslateFailure(failPage, msg)
                    return@launch
                }
                val (bubbles, zh) = res
                // 术语命中/缓存状态在这一刻抓走：整章任务可能在后台同时翻别的页，
                // 延到 showTranslatedOnPage 再读就会读到别人那一页的统计。
                val hits = PageTranslator.lastTermHits()
                val allCached = PageTranslator.lastAllCached()
                if (bubbles.isEmpty()) {
                    dlg.dismiss()
                    val msg = "这一页没认到文字"
                    Feedback.ok(this@ReaderActivity, msg, 26)
                    showTranslateFailure(failPage, msg)
                    return@launch
                }
                // 渲染失败不放弃落盘：bitmap 传 null 只存文本，页面上仍显示原文
                val rendered = withContext(Dispatchers.IO) {
                    runCatching { BubbleRenderer.renderPage(bmp, bubbles, zh) }.getOrNull()
                }
                if (rendered == null) {
                    // 手动「翻译本页」时用户正盯着这一页，静默降级最容易被忽略 ——
                    // 留痕让设置页「翻译失败记录」能对上号（render 分组）
                    FailureLog.record(
                        this@ReaderActivity, "render",
                        "重绘失败，本页只落文本（${bubbles.size} 个气泡）", current,
                    )
                }
                withContext(Dispatchers.IO) {
                    TranslateStore.savePage(this@ReaderActivity, chapterKey, current, bubbles, zh, rendered)
                }
                dlg.dismiss()
                // 成功路径：清掉这一页可能残留的失败提示，再展示译文。
                clearTranslateFailureFor(failPage)
                showTranslatedOnPage(bmp, rendered, bubbles, zh, hits, allCached)
            } catch (e: CancellationException) {
                // Activity 销毁 / 协程取消：取消不是失败，关掉遮罩后按惯例向上抛，
                // 不弹「翻译失败」。必须排在 Exception 之前（CE 是 Exception 子类）。
                runCatching { dlg.dismiss() }
                throw e
            } catch (e: Exception) {
                // 兜底：任何一步抛异常都不能让 loading 遮罩卡死在屏幕上
                runCatching { dlg.dismiss() }
                val msg = "翻译失败（${e.message ?: "未知原因"}）"
                Feedback.err(this@ReaderActivity, msg, 30)
                showTranslateFailure(failPage, msg)
            } finally {
                // 只回收 getForOcr 自己新建的那张（renderPage 已产出独立副本，original 不再被持有）
                hiRes?.recycle()
                // 结束即清引用：不在 Activity 上长期挂着已完成的 Job
                pageTranslateJob = null
            }
        }
    }

    // ================= 单页翻译失败：页内提示 + 重试（v0.13.459） =================

    /** 记录失败并画页内提示卡；[message] 与 Feedback 的现有错误文案逐字一致。 */
    private fun showTranslateFailure(page: Int, message: String) {
        translateFailure.onFailure(page, message)
        renderTranslateFailure()
    }

    /** 该页翻译成功 / 重新发起翻译时清掉失败提示。 */
    private fun clearTranslateFailureFor(page: Int) {
        translateFailure.onSuccess(page)
        renderTranslateFailure()
    }

    /** 翻页回调里调用：翻到别的页清掉旧提示，同页则保持。 */
    private fun syncTranslateFailure() {
        translateFailure.onPageChanged(current)
        renderTranslateFailure()
    }

    /**
     * 把状态画成一张不遮罩的底部卡片：失败文案 + 「重试 / 关闭」。
     * 卡片挂在 content 根上（与一次性翻译提示同层），不拦卡片外的阅读手势。
     */
    private fun renderTranslateFailure() {
        val existing = translateFailView
        if (!translateFailure.showing) {
            if (existing != null) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                translateFailView = null
                translateFailText = null
            }
            return
        }
        if (existing != null) {
            translateFailText?.text = translateFailure.message
            return
        }
        val ctx = this
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(ContextCompat.getColor(ctx, R.color.bg_card))
                cornerRadius = UiKit.dp(ctx, 14).toFloat()
            }
            elevation = UiKit.dp(ctx, 6).toFloat()
            setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 8))
        }
        val msg = UiKit.text(ctx, translateFailure.message, 13f, UiKit.cTitle(ctx)).apply {
            setLineSpacing(UiKit.dp(ctx, 2).toFloat(), 1f)
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(ctx, 4), 0, 0)
        }
        val retry = UiKit.text(ctx, "重试", 13f, ContextCompat.getColor(ctx, R.color.accent_deep), true).apply {
            setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 6), UiKit.dp(ctx, 6), UiKit.dp(ctx, 6))
            isClickable = true
            setOnClickListener {
                // 双重守卫：状态要求「还是这一页且没有任务在跑」，translateCurrentPage 自己也会再挡一次
                if (!translateFailure.onRetryRequested(current, pageTranslateJob?.isActive == true)) {
                    return@setOnClickListener
                }
                translateFailure.clear()
                renderTranslateFailure()
                translateCurrentPage()
            }
        }
        val close = UiKit.text(ctx, "关闭", 13f, UiKit.cValue(ctx)).apply {
            setPadding(UiKit.dp(ctx, 6), UiKit.dp(ctx, 6), UiKit.dp(ctx, 6), UiKit.dp(ctx, 6))
            isClickable = true
            setOnClickListener {
                translateFailure.clear()
                renderTranslateFailure()
            }
        }
        row.addView(retry)
        row.addView(close)
        card.addView(msg, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        card.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val root = android.widget.FrameLayout(ctx).apply {
            addView(card, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        val lp = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ).apply {
            leftMargin = UiKit.dp(ctx, 12)
            rightMargin = UiKit.dp(ctx, 12)
            bottomMargin = UiKit.dp(ctx, 88)
        }
        addContentView(root, lp)
        translateFailView = root
        translateFailText = msg
    }

    /**
     * 「翻译整章」：从当前页开始往后翻完本章。
     *
     * 入口是长按「翻译本页」—— 工具栏已经排满 8 个按钮，加不下第九个。
     * 断点由 [TranslateRunner] 自己落盘（每页原子写 task.json），中途退出再进来能续。
     */
    private fun confirmTranslateChapter(fromPage: Int = current) {
        if (chapterJob != null) {
            Feedback.ok(this, "已有翻译任务在跑", 24)
            return
        }
        val pages = chapterPagesOf()
        if (pages <= 0) return
        val l = chapterLoaders[currentChapter] ?: loader
        if (l == null) return
        val storeKey = chapterKeyOf() ?: return
        val bookKey = bookKeyOf()
        // 长按「翻译本页」传 current（接着往下翻）；长按页面菜单里的
        // 「翻译整本」传 0（从头开始）。两者共用同一套断点续传逻辑。
        val start = fromPage.coerceIn(0, pages - 1)
        val rest = pages - start
        if (rest <= 0) return
        android.app.AlertDialog.Builder(this)
            .setTitle("翻译整章")
            .setMessage(
                "从第 ${start + 1} 页翻到第 $pages 页，共 $rest 页。\n" +
                    // 耗时文案必须跟着后端走：本地 LLM 实测约 20 秒/页（骁龙680 这一档），
                    // 在线彩云 3~6 秒。写死一个数字会在换后端后直接骗人。
                    "${if (com.dsh.comic.llm.LlmBackends.active() != null) "每页约 20 秒（本地模型，完全离线）" else "每页约 3~6 秒（在线翻译）"}，" +
                    "可随时取消；中途退出后再长按会从断点继续。"
            )
            .setPositiveButton("开始") { _, _ ->
                startChapterTranslate(l, storeKey, bookKey, start, pages - 1)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 跑整章翻译。
     *
     * 进度框自己建而不用 [Feedback.loading]：后者是全屏遮罩且吃掉点击，
     * 而整章可能跑几分钟，用户必须能取消。
     */
    private fun startChapterTranslate(
        l: PageLoader,
        storeKey: String,
        bookKey: String?,
        start: Int,
        end: Int,
    ) {
        // 队列 Runner 在跑同一本书：不再重复起第二个执行器，避免并发写同一 task.json /
        // 译文记录。队列在跑别的书可以放行，两条链路不互相饿死。
        if (TranslateQueueRunner.isRunningBook(storeKey)) {
            Feedback.ok(this, "这本书已在批量翻译队列里，无需重复开始", 24)
            return
        }
        val task = TranslateTask(
            id = "ch_${System.currentTimeMillis()}",
            bookKey = storeKey,
            start = start,
            end = end,
        )
        val runner = TranslateRunner(applicationContext, l, storeKey, bookKey)
        val tv = TextView(this).apply {
            setPadding(
                UiKit.dp(this@ReaderActivity, 20), UiKit.dp(this@ReaderActivity, 12),
                UiKit.dp(this@ReaderActivity, 20), UiKit.dp(this@ReaderActivity, 4)
            )
            text = "准备中…"
        }
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("翻译整章")
            .setView(tv)
            // 点击行为在 onShow 里接管：默认的 negative 会直接把对话框关掉，
            // 但任务还在跑，关掉框就没地方看进度、也没地方再点取消
            .setNegativeButton("取消", null)
            .setCancelable(false)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                runner.cancel()
                tv.text = "正在停止…（当前页处理完就停）"
            }
        }
        dlg.show()

        // 前台保活：任务跑在 AppScope（进程级），切走/锁屏也不中断。
        // Android 13+ 没授过通知权限就顺手申请一次（异步，不阻塞任务启动；
        // 未授权时服务会自行降级，避免 ROM 在权限对话框期间推迟服务创建导致的闪退）。
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
        }
        TranslateKeepAliveService.start(this)
        chapterTranslatingKey = storeKey
        chapterJob = AppScope.io.launch {
            // 失败页要能定位：状态机只留"最近一条 message"，页号得在回调里自己记。
            // listener 在 IO 线程串行回调，所以这里的 list 不用额外同步；
            // 失败时 cursor 已前进，页号 = cursor - 1。
            val failures = ArrayList<Pair<Int, String>>()
            var lastFailed = 0
            try {
                // listener 在 IO 线程回调，UI 更新必须切主线程
                val done = runner.run(task) { t ->
                    if (t.failed > lastFailed) {
                        lastFailed = t.failed
                        failures += (t.cursor - 1) to (t.message ?: "未知原因")
                    }
                    val now = if (t.status == TaskStatus.RUNNING && t.cursor <= t.end) {
                        "正在翻译第 ${t.cursor + 1} 页…\n"
                    } else ""
                    // R100：分步均耗（取图/识别翻译/重绘/落盘），随进度回调实时刷新
                    val stepLine = runner.timing.summary()
                    val line = now +
                        "已完成 ${TranslateQueueRunner.queueDoneFor(t)}/${t.total}\n" +
                        "成功 ${t.done} · 跳过 ${t.skipped} · 失败 ${t.failed}" +
                        if (stepLine.isEmpty()) "" else "\n$stepLine"
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) tv.text = line
                    }
                    TranslateKeepAliveService.update(
                        applicationContext,
                        "已完成 ${TranslateQueueRunner.queueDoneFor(t)}/${t.total} · 成功 ${t.done} · 失败 ${t.failed}"
                    )
                }
                if (isFinishing || isDestroyed) {
                    TranslateKeepAliveService.update(
                        applicationContext,
                        "整章翻译完成：成功 ${done.done} · 失败 ${done.failed}"
                    )
                    return@launch
                }
                dlg.dismiss()
                val timingLine = runner.timing.summary()
                if (done.status == TaskStatus.CANCELLED) {
                    Feedback.ok(
                        this@ReaderActivity,
                        "已停止：完成 ${done.done} 页，下次长按可从断点继续", 30
                    )
                } else if (failures.isEmpty()) {
                    Feedback.ok(
                        this@ReaderActivity,
                        "整章翻译完成：成功 ${done.done} · 跳过 ${done.skipped} · 失败 ${done.failed}" +
                            if (timingLine.isEmpty()) "" else "\n$timingLine", 30
                    )
                } else {
                    // 有失败页时不能只弹 toast：用户需要知道**哪几页**没成、为什么，
                    // 否则只会看到"失败 2"却不知道该回去重翻哪儿。
                    val detail = failures.take(12).joinToString("\n") { (p, msg) ->
                        "第 ${p + 1} 页：$msg"
                    } + if (failures.size > 12) "\n…另有 ${failures.size - 12} 页" else ""
                    android.app.AlertDialog.Builder(this@ReaderActivity)
                        .setTitle("整章翻译完成（${failures.size} 页失败）")
                        .setMessage(
                            "成功 ${done.done} · 跳过 ${done.skipped} · 失败 ${done.failed}\n" +
                                (if (timingLine.isEmpty()) "" else "$timingLine\n") +
                                "\n$detail\n\n" +
                                "失败页可以单独重试（点「翻译本页」）；整章再跑一次会跳过已完成的页。"
                        )
                        .setPositiveButton("跳到第一页失败处") { _, _ ->
                            failures.firstOrNull()?.let { gotoPage(it.first) }
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            } catch (e: CancellationException) {
                if (!isFinishing && !isDestroyed) dlg.dismiss()
                throw e
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    dlg.dismiss()
                    Feedback.err(this@ReaderActivity, "整章翻译中断：${e.message ?: "未知原因"}", 30)
                }
            } finally {
                chapterJob = null
                chapterTranslatingKey = null
                TranslateKeepAliveService.stop(applicationContext)
            }
        }
    }

    /** 译文对照面板：上半日文、下半中文，逐条列出；顺带显示术语命中与疑似专名。 */
    private fun showTranslation(
        pairs: List<Pair<String, String>>,
        texts: List<String>,
        bookKey: String?,
        storeKey: String? = null,
        pageIndex: Int = -1,
        bubbles: List<com.dsh.comic.translate.Bubble> = emptyList(),
    ) {
        // 术语统计要读内置 asset + 书级文件（IO），不能在主线程做
        lifecycleScope.launch {
            val (hits, suspects) = withContext(Dispatchers.IO) {
                runCatching {
                    val glossary = bookKey?.let { GlossaryStore.effective(this@ReaderActivity, it) }
                        .orEmpty()
                    TermMasker.entriesUsed(texts, glossary) to
                        TermExtractor.unmatched(texts, glossary.map { it.ja }.toSet())
                }.getOrDefault(emptyList<com.dsh.comic.translate.GlossaryEntry>() to emptyList())
            }
            buildTranslationDialog(pairs, hits, suspects, bookKey, storeKey, pageIndex, bubbles)
        }
    }

    /**
     * 改完一句译文后重渲并当场生效。
     *
     * 写回走 `TranslateStore.updateTranslation`（章级 key + 章内页号），它会把渲染图
     * 文件删掉；这里重新按 bubbles+新 zh 画一张，通过 `setOverride` 覆盖当前页 ——
     * 用户不用退出对话框、也不用重翻一遍就能看到新字。
     */
    private fun applyManualTranslation(
        storeKey: String,
        pageIndex: Int,
        pairs: MutableList<Pair<String, String>>,
        position: Int,
        newZh: String,
        bubbles: List<com.dsh.comic.translate.Bubble>,
        onDone: (String) -> Unit,
    ) {
        val (ja, _) = pairs[position]
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    TranslateStore.updateTranslation(
                        this@ReaderActivity, storeKey, pageIndex, ja, newZh
                    )
                }.getOrDefault(false)
            }
            if (!ok) {
                Feedback.err(this@ReaderActivity, "保存失败（这一页可能还没翻译）", 24)
                return@launch
            }
            pairs[position] = ja to newZh.trim()
            onDone(newZh.trim())

            // 重渲：取当前页原图 → 按新译文画。取图可能失败，失败不影响文本已落盘。
            val rendered = withContext(Dispatchers.IO) {
                runCatching {
                    // 与"翻译本页"同口径：getForOcr 返回**新建**位图（自己拥有、要回收），
                    // get 返回缓存位图（绝不能回收）。用布尔标记而不是比较对象引用 ——
                    // 后者要再调一次 get，既浪费又可能拿到不同对象。
                    var ownsBmp = false
                    val bmp = (chapterLoaders[currentChapter]?.getForOcr(current)
                        ?: loader?.getForOcr(current))?.also { ownsBmp = true }
                        ?: loader?.get(current) ?: return@runCatching null
                    val updated = TranslateStore.load(this@ReaderActivity, storeKey)[pageIndex]
                        ?: return@runCatching null
                    try {
                        BubbleRenderer.renderPage(bmp, updated.bubbles, updated.zh)
                    } finally {
                        if (ownsBmp) bmp.recycle()
                    }
                }.getOrNull()
            }
            if (rendered != null) adapter.setOverride(current, rendered)
            Feedback.ok(this@ReaderActivity, "已保存并重绘本页", 20)
        }
    }

    /**
     * 4 参数重载：只读模式（不可编辑）。
     *
     * 保留它是因为 `ReaderDialogsSmokeTest` 用 `getDeclaredMethods` + 参数个数精确匹配反射调用，
     * 而 Kotlin 的默认参数**不会**生成 Java 重载 —— 直接用 7 参数版本会让那个 smoke test
     * 报「找不到方法 buildTranslationDialog/4」。显式重载同时满足反射和测试隔离（只读路径）。
     */
    private fun buildTranslationDialog(
        pairs: List<Pair<String, String>>,
        hits: List<com.dsh.comic.translate.GlossaryEntry>,
        suspects: List<String>,
        bookKey: String?,
    ) = buildTranslationDialog(pairs, hits, suspects, bookKey, null, -1, emptyList())

    private fun buildTranslationDialog(
        pairs: List<Pair<String, String>>,
        hits: List<com.dsh.comic.translate.GlossaryEntry>,
        suspects: List<String>,
        bookKey: String?,
        storeKey: String?,
        pageIndex: Int,
        bubbles: List<com.dsh.comic.translate.Bubble>,
    ) {
        val scroll = android.widget.ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@ReaderActivity, 18), UiKit.dp(this@ReaderActivity, 14), UiKit.dp(this@ReaderActivity, 18), UiKit.dp(this@ReaderActivity, 10))
        }
        // 这一整块的文字颜色原来**全是写死的浅色**
        // （`0xFF80CBC4` / `0xFFFFCC80` / `0xFF9E9E9E` / `0xFFFFFFFF`），
        // 而它挂在一个普通 `AlertDialog` 上 —— 日间模式下对话框底是 `bg_row`（浅色），
        // 于是「译文」那一行是**白字压浅底，等于看不见**。
        // 这个面板只能从长按菜单进（「本页译文对照 / 术语」），所以一直没人撞见。
        // 全部换成主题色，日夜两套各自成立。
        fun color(id: Int) = androidx.core.content.ContextCompat.getColor(this@ReaderActivity, id)
        // 术语命中清单：用户据此判断该往书级术语表补哪些词（内置表看不到就算了，
        // 能看到「这一页实际用上了哪几条」才知道是缺词还是模型没译好）。
        if (hits.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "术语命中 ${hits.size} 条：" + hits.joinToString("、") { "${it.ja}→${it.zh}" }
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(R.color.accent))
                setPadding(0, 0, 0, UiKit.dp(this@ReaderActivity, 8))
            })
        }
        // 疑似专名：这一页里有、但术语表里没有的名字/招式名。专名译法不稳是
        // 「同一角色不同页不同名」的主因，直接指出来比让用户自己猜有用。
        if (suspects.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "疑似专名（未入表）：" + suspects.joinToString("、")
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(R.color.warn))
            })
            box.addView(MaterialButton(this).apply {
                text = "去术语表补这些词"
                textSize = 13f
                minWidth = 0
                minimumWidth = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(this@ReaderActivity, 38)
                ).apply { topMargin = UiKit.dp(this@ReaderActivity, 6) }
                setOnClickListener {
                    if (bookKey == null) return@setOnClickListener
                    startActivity(
                        android.content.Intent(this@ReaderActivity, GlossaryActivity::class.java)
                            .putExtra(GlossaryActivity.EXTRA_BOOK_KEY, bookKey)
                            .putExtra(
                                GlossaryActivity.EXTRA_BOOK_TITLE,
                                intent.getStringExtra(EXTRA_TITLE).orEmpty(),
                            )
                    )
                }
            })
        }
        // R97：参考 BallonsTranslator 校对流程（只借交互思路）——
        // 未译出 / 待复核（疑似残留假名、与原文相同、异常偏长）分开提示；
        // 编辑保存后实时刷新标题计数与行状态，支持「存并跳下一条」连续校对不来回开关弹窗。
        val editable = pairs.toMutableList()
        val canEdit = storeKey != null && pageIndex >= 0
        val hintView = TextView(this).apply {
            text = ProofreadReview.hintText(editable)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(color(R.color.accent))
            setPadding(0, 0, 0, UiKit.dp(this@ReaderActivity, 10))
        }
        box.addView(hintView)

        var dlg: android.app.AlertDialog? = null
        val rowViews = ArrayList<Triple<TextView, TextView, Int>>() // Triple(zhView, reasonView, pos)
        lateinit var showEdit: (Int) -> Unit

        fun refreshRows() {
            hintView.text = ProofreadReview.hintText(editable)
            dlg?.setTitle(ProofreadReview.titleText(editable))
            for ((zhView, reasonView, pos) in rowViews) {
                val (ja, zh) = editable[pos]
                val st = ProofreadReview.statusOf(ja, zh)
                zhView.text = zh.ifEmpty { "（没译出来）" }
                zhView.setTextColor(color(if (st != ProofreadReview.STATUS_OK) R.color.warn else R.color.text_title))
                val rs = ProofreadReview.reasons(ja, zh)
                if (st == ProofreadReview.STATUS_OK) {
                    reasonView.visibility = android.view.View.GONE
                } else {
                    reasonView.text = rs.joinToString("、") + if (canEdit) " · 点击修改" else ""
                    reasonView.visibility = android.view.View.VISIBLE
                }
            }
        }

        showEdit = editLoop@{ pos ->
            if (pos !in editable.indices) return@editLoop
            val ja = editable[pos].first
            val zhNow = editable[pos].second
            val input = android.widget.EditText(this@ReaderActivity).apply {
                setText(zhNow)
                setSelection(text.length)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            }
            val builder = android.app.AlertDialog.Builder(this@ReaderActivity)
                .setTitle("改译文（${pos + 1}/${editable.size}）")
                .setMessage(ja)
                .setView(input)
                .setPositiveButton("保存", null) // 用按钮的 OnClick 拦下自动关闭
                .setNegativeButton("取消", null)
            if (canEdit && editable.size > 1) builder.setNeutralButton("存并跳下一条", null)
            val editDlg = builder.show()
            fun submitAndMaybeNext(goNext: Boolean) {
                val raw = input.text.toString()
                if (raw.isBlank()) {
                    input.error = "译文不能为空"
                    return
                }
                val target = if (goNext) {
                    ProofreadReview.nextReviewIndex(editable, pos).takeIf { it >= 0 }
                        ?: ProofreadReview.nextIndex(editable.size, pos)
                } else -1
                editDlg.dismiss()
                if (ProofreadReview.isUnchanged(zhNow, raw)) {
                    // 未改动不落盘、不删渲染图、不重渲，直接跳下一条（若有）
                    if (goNext) showEdit(target) else Feedback.ok(this@ReaderActivity, "译文未修改", 18)
                    return
                }
                applyManualTranslation(
                    storeKey!!, pageIndex, editable, pos, raw, bubbles
                ) { saved ->
                    refreshRows()
                    if (goNext) showEdit(target)
                }
            }
            editDlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                submitAndMaybeNext(false)
            }
            editDlg.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                submitAndMaybeNext(true)
            }
        }

        if (canEdit && editable.isNotEmpty()) {
            box.addView(MaterialButton(this).apply {
                text = "从首个待校对条开始连续校对"
                textSize = 13f
                minWidth = 0
                minimumWidth = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(this@ReaderActivity, 38)
                ).apply { bottomMargin = UiKit.dp(this@ReaderActivity, 10) }
                setOnClickListener {
                    val first = ProofreadReview.firstReviewIndex(editable)
                    if (first >= 0) showEdit(first)
                }
            })
        }

        for (pos in editable.indices) {
            val ja = editable[pos].first
            box.addView(TextView(this).apply {
                text = ja
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(R.color.text_value))
            })
            val zhView = TextView(this)
            val reasonView = TextView(this).apply {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(R.color.warn))
                visibility = android.view.View.GONE
            }
            zhView.apply {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, 0, 0, UiKit.dp(this@ReaderActivity, 2))
                if (canEdit) setOnClickListener { showEdit(pos) }
                // 长按复制是既有功能，保留
                setOnLongClickListener {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("译文", editable[pos].second))
                    Feedback.ok(this@ReaderActivity, "已复制译文", 24); true
                }
            }
            box.addView(zhView)
            reasonView.setPadding(0, 0, 0, UiKit.dp(this@ReaderActivity, 10))
            box.addView(reasonView)
            rowViews.add(Triple(zhView, reasonView, pos))
        }
        scroll.addView(box)
        dlg = android.app.AlertDialog.Builder(this)
            .setTitle(ProofreadReview.titleText(editable))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        refreshRows()
    }

    /**
     * 翻译完成后**整页覆盖显示译文**。
     *
     * 为什么用全屏 Dialog 而不是往布局里叠一层 View：页面用的是 [ZoomImageView]
     * （整页/适宽/适高/原始四种 fit + 缩放平移 + 宽页分片），叠一层普通 ImageView
     * 复刻不了它的显示逻辑 —— 实测会出现「左半是译文、右半还是原文」的错位。
     * Dialog 独占窗口，FIT_CENTER 与原页同尺寸等比，视觉上就是「这一页变成了译文」。
     *
     * 点一下在译文/原文间切换，长按看逐条对照；渲染失败时不弹（盖上去也只是原图）。
     */
    private fun showTranslatedOnPage(
        original: Bitmap,
        rendered: Bitmap?,
        bubbles: List<Bubble>,
        zh: Map<String, String>,
        hits: List<com.dsh.comic.translate.GlossaryEntry> = emptyList(),
        allCached: Boolean = false,
    ) {
        // 术语提示：命中数让用户知道「内置表这一页帮上忙没有」，整页缓存时说明是缓存，
        // 免得用户以为术语没生效又去重翻一遍。
        val termNote = when {
            allCached -> " · 缓存"
            hits.isNotEmpty() -> " · 术语 ${hits.size} 条"
            else -> ""
        }
        if (rendered == null) {
            Feedback.ok(this@ReaderActivity, "这一页没能渲染，只存了译文文本$termNote", 26)
            return
        }
        // 把渲染图交给 Adapter，视觉上就是「这一页变成了译文」，
        // 而且还能继续翻页、缩放 —— 比弹窗更接近「覆盖原文」的直觉。
        // 连续滚动模式同样适用：override 判断放在 Adapter 的尺寸计算之后，item 高度照常撑开。
        if (::adapter.isInitialized) {
            adapter.setOverride(current, rendered)
            Feedback.ok(
                this@ReaderActivity,
                "译文已覆盖$termNote · 再点「翻译本页」切回原文",
                26
            )
            return
        }
        var showingZh = true
        val iv = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.BLACK)
            setImageBitmap(rendered)
            // 预览位图是装饰：内容随缩放/翻页变化，TalkBack 念不出有意义的信息
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val hint = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = android.view.Gravity.CENTER
            setPadding(0, UiKit.dp(this@ReaderActivity, 8), 0, UiKit.dp(this@ReaderActivity, 10))
        }
        fun syncHint() {
            hint.text = if (showingZh) "译文 · 点一下看原文" else "原文 · 点一下看译文"
        }
        syncHint()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(
                iv,
                LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
            addView(
                hint,
                LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dlg = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dlg.setContentView(box)
        box.setOnClickListener {
            showingZh = !showingZh
            iv.setImageBitmap(if (showingZh) rendered else original)
            syncHint()
        }
        iv.setOnLongClickListener {
            showTranslation(
                bubbles.map { it.text to (zh[it.text] ?: "") },
                bubbles.map { it.text },
                bookKeyOf(),
                storeKey = chapterKeyOf(),
                pageIndex = current,
                bubbles = bubbles,
            )
            true
        }
        // 点底部提示文字关闭，回到阅读器继续翻页
        hint.setOnClickListener { dlg.dismiss() }
        // 渲染图是本页新分配的整页位图，关掉要还给系统 —— 不回收的话每翻译一页漏一张
        dlg.setOnDismissListener {
            iv.setImageDrawable(null)
            if (!rendered.isRecycled) rendered.recycle()
        }
        dlg.show()
    }

    /** 按钮文案跟随当前页是否已加书签（翻页时刷新），让状态一眼可见。 */
    // ---- 书签按钮状态缓存 ----
    private var bmKey: String? = null
    private var bmPage = -1
    /** null = 还没设过（第一次必须真的刷一遍 View） */
    private var bmOn: Boolean? = null

    /**
     * 刷新工具栏「书签」按钮。
     *
     * 本函数挂在 [onPositionChanged] 上 —— **每帧都会跑**。原来每帧都调
     * `PageBookmarks.contains`：它要 `getString` + 把整串页号 `split` + 逐个
     * `toIntOrNull` + `distinct` + `sorted`（12 个书签 ≈ 12 次解析 + 4 个集合分配），
     * 之后还要 `setText` + `setImageResource` + `setImageTintList`（三者都会 invalidate）。
     * 页号没变时这些全是白烧的：**同一页的书签状态不可能自己变**。
     */
    private fun updateBookmarkLabel() {
        if (!::btnBookmark.isInitialized) return
        val key = chapterKeyOf()
        // 只有 (章, 页) 变了才值得重新查；切页/换章时会自然走到下面
        if (key == bmKey && current == bmPage) return
        bmKey = key
        bmPage = current
        applyBookmarkState(key != null && PageBookmarks.contains(this, key, current))
    }

    /**
     * 真正动 View 的那一步；状态没变就一个像素都不碰。
     *
     * 加/取消书签后直接调这个（而不是 [updateBookmarkLabel]）：
     * 页号没变，走 [updateBookmarkLabel] 会被上面那道判断挡掉。
     */
    private fun applyBookmarkState(on: Boolean) {
        if (bmOn == on) return
        bmOn = on
        lbBookmark.text = if (on) "已书签" else "书签"
        icBookmark.setImageResource(if (on) R.drawable.ic_bookmark_on else R.drawable.ic_bookmark)
        icBookmark.imageTintList = ContextCompat.getColorStateList(
            this, if (on) R.color.accent else R.color.reader_icon
        )
    }

    /**
     * 今天（`yyyyMMdd`，本地时区）。
     *
     * 原来是 `SimpleDateFormat(...).format(Date)` **每次新建**一个
     * formatter —— 光解析 pattern 再建 `Calendar` 就要几十微秒，而本方法
     * **每翻一页**都会被 [countPageRead] 调一次。现在复用同一个 formatter，
     * 并把结果缓存 1 秒（翻页最快也就一秒十几次）。
     *
     * 跨零点时最多晚 1 秒换日 —— 对「今天读了几页」这个统计没有意义。
     * 只在主线程调用（[countPageRead] / [flushReading] 都从主线程来），
     * 所以复用非线程安全的 `SimpleDateFormat` 是安全的。
     */
    private val dayFmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
    private var dayKeyCache = ""
    private var dayKeyAtMs = 0L

    private fun dayKey(): String {
        val now = System.currentTimeMillis()
        if (dayKeyCache.isNotEmpty() && now - dayKeyAtMs < 1_000L) return dayKeyCache
        dayKeyAtMs = now
        dayKeyCache = dayFmt.format(java.util.Date(now))
        return dayKeyCache
    }

    /** 夜间调光：一层黑色遮罩压暗 App 画面（**不动系统亮度**，退出即恢复）。 */
    private fun applyDim() {
        val alpha = DIM_ALPHAS.getOrElse(Prefs.dimLevel(this)) { 0f }
        dimView?.animate()?.cancel()
        dimView?.animate()?.alpha(alpha)?.setDuration(120)?.start()
    }

    /**
     * 墨水屏刷新：每 N 页做一次全屏反色闪（黑→白），清掉电纸书上的残影。
     * 只在用户显式开启时生效；LCD/OLED 上没必要。
     */
    private fun maybeEinkFlash() {
        val every = Prefs.einkRefresh(this)
        if (every <= 0) return
        pagesSinceFlash++
        if (pagesSinceFlash < every) return
        pagesSinceFlash = 0
        val v = flashView ?: return
        v.animate().cancel()
        v.setBackgroundColor(android.graphics.Color.BLACK)
        v.alpha = 1f
        v.animate().alpha(0f).setDuration(140).withEndAction {
            v.setBackgroundColor(android.graphics.Color.WHITE)
            v.alpha = 1f
            v.animate().alpha(0f).setDuration(120).start()
        }.start()
    }

    private fun setupOverlays() {
        val root = findViewById<android.view.ViewGroup>(android.R.id.content)
        dimView = View(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
        root.addView(
            dimView,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        flashView = View(this).apply {
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
        root.addView(
            flashView,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        // R117：左缘调亮度实时百分比胶囊（加在 dimView 之后，夜间调光压暗时依然清晰可读）
        brightnessHint = TextView(this).apply {
            setBackgroundResource(R.drawable.page_badge_bg)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@ReaderActivity, R.color.reader_page_num))
            textSize = 14f
            val px = UiKit.dp(this@ReaderActivity, 14)
            val py = UiKit.dp(this@ReaderActivity, 9)
            setPadding(px, py, px, py)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(
            brightnessHint,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = UiKit.dp(this@ReaderActivity, 72)
            }
        )
        setupReaderInfoOverlay()
    }

    /** R81 / C-12：创建阅读信息浮层并挂到内容根上（默认隐藏，由 applyReaderInfo 控制）。 */
    private fun setupReaderInfoOverlay() {
        if (infoOverlay != null) return
        val root = findViewById<android.view.ViewGroup>(android.R.id.content) ?: return
        val ov = ReaderInfoOverlayView(this)
        ov.visibility = View.GONE
        root.addView(
            ov,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        infoOverlay = ov
    }

    /**
     * R81 / C-12：按当前偏好应用阅读信息浮层（位置 / 边距 / 字号 / 描边 / 颜色 / 行内容）。
     * 总开关关、四项全关或工具栏展开时隐藏；工具栏收起时浮层常驻。
     */
    private fun applyReaderInfo() {
        val ov = infoOverlay ?: return
        val cfg = Prefs.readerInfoConfig(this)
        val m = (cfg.marginDp * resources.displayMetrics.density).toInt()
        val lp = (ov.layoutParams as? android.widget.FrameLayout.LayoutParams)
            ?: android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        lp.gravity = when (cfg.corner) {
            0 -> Gravity.TOP or Gravity.START
            1 -> Gravity.TOP or Gravity.END
            2 -> Gravity.BOTTOM or Gravity.START
            else -> Gravity.BOTTOM or Gravity.END
        }
        lp.setMargins(m, m, m, m)
        ov.layoutParams = lp
        updateReaderInfoContent()
    }

    /** R81 / C-12：刷新浮层文案与显隐（页码 / 章名变化与定时刷新共用）。 */
    private fun updateReaderInfoContent() {
        val ov = infoOverlay ?: return
        val cfg = Prefs.readerInfoConfig(this)
        if (!cfg.active() || barsShown) {
            ov.visibility = View.GONE
            return
        }
        val now = System.currentTimeMillis()
        val clock = if (cfg.clock) ReaderInfoSettings.clockText(now) else ""
        val battery = if (cfg.battery) ReaderInfoSettings.batteryText(batteryPercentNow()) else ""
        val chTitle = if (currentChapter in chList.indices) chList[currentChapter].title else titleView.text?.toString().orEmpty()
        val chapter = if (cfg.chapter) {
            ReaderInfoSettings.chapterLine(currentChapter, chList.size, chTitle)
        } else ""
        val page = if (cfg.page) {
            ReaderInfoSettings.pageLine(lastPageLabel ?: pageOverlay?.text?.toString())
        } else ""
        val lines = ReaderInfoSettings.lines(cfg, clock, battery, chapter, page)
        if (lines.isEmpty()) {
            ov.visibility = View.GONE
            return
        }
        ov.bind(cfg, lines, resources.displayMetrics.density)
        ov.visibility = View.VISIBLE
    }

    /** 当前电量百分比；读不到返回 -1（浮层跳过电量行）。 */
    private fun batteryPercentNow(): Int {
        val i = runCatching { registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
            ?: return -1
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return -1
        return (level * 100 + scale / 2) / scale
    }

    /** R81 / C-12：定时刷新时钟 / 电量（20 秒一次；无时钟项也刷新以便电量变化）。 */
    private val infoTicker = object : Runnable {
        override fun run() {
            updateReaderInfoContent()
            scheduleInfoTick()
        }
    }

    private fun scheduleInfoTick() {
        uiHandler.removeCallbacks(infoTicker)
        if (Prefs.readerInfoConfig(this).active()) uiHandler.postDelayed(infoTicker, INFO_TICK_MS)
    }

    // ================= 章节过渡卡=================

    /**
     * 末尾过渡卡：读到本章最后一页时浮出一张卡，「上一章/下一章」一键切换。
     *
     * 只在调用方带了目录（[EXTRA_CH_JSON] + 索引）时建这张卡；从书架直接打开的书没有"章节"概念。
     * 卡片挂在 content 根上、不占布局位置——两种阅读模式（翻页/连续）共用同一张卡，
     * 不用去动 ViewPager2 的 item 数（那是进度/书签/页码统计共用的口径，不能塞合成页）。
     */
    private fun setupChapterCard() {
        if (chIndex < 0 || chList.isEmpty()) return
        val root = findViewById<android.view.ViewGroup>(android.R.id.content)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            visibility = View.GONE
            setBackgroundResource(R.drawable.bg_search_box)
            setPadding(UiKit.dp(this@ReaderActivity, 14), UiKit.dp(this@ReaderActivity, 10),
                UiKit.dp(this@ReaderActivity, 14), UiKit.dp(this@ReaderActivity, 10))
        }
        val line = TextView(this).apply {
            textSize = 13f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@ReaderActivity, R.color.text_title))
            gravity = android.view.Gravity.CENTER
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        val prev = com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { goChapter(forward = false) }
        }
        val next = com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { goChapter(forward = true) }
        }
        val close = ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            contentDescription = "收起"
            setColorFilter(androidx.core.content.ContextCompat.getColor(this@ReaderActivity, R.color.icon_tint))
            setOnClickListener {
                chapterCardDismissed = true
                updateChapterCard()
            }
        }
        val closeWrap = android.widget.FrameLayout(this).apply {
            addView(close, android.widget.FrameLayout.LayoutParams(UiKit.dp(this@ReaderActivity, 28), UiKit.dp(this@ReaderActivity, 28)))
        }
        row.addView(prev, LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, UiKit.dp(this@ReaderActivity, 34)
        ).apply { marginEnd = UiKit.dp(this@ReaderActivity, 8) })
        row.addView(next, LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, UiKit.dp(this@ReaderActivity, 34)
        ))
        row.addView(closeWrap, LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, UiKit.dp(this@ReaderActivity, 34)
        ).apply { marginStart = UiKit.dp(this@ReaderActivity, 8) })
        card.addView(line)
        card.addView(row)

        root.addView(
            card,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(this@ReaderActivity, 96)
            }
        )
        chapterCard = card
        chapterCardLine = line
        btnPrevCh = prev
        btnNextCh = next
    }

    /**
     * R51 / C-02：连续模式下当前章末页（槽位）的 item 底边是否已进入视口。
     * 找不到对应视图（还没滚到 / 已滑出）一律视为不可见。
     */
    private fun isLastPageBottomVisible(pages: Int): Boolean {
        if (!continuous || pages <= 0) return true
        val w = pageWindow
        val lastSlot = if (w != null && currentChapter >= 0 && w.contains(currentChapter)) {
            w.slotOf(currentChapter, pages - 1)
        } else {
            pages - 1
        }
        val v = vscroll.layoutManager?.findViewByPosition(lastSlot) ?: return false
        return ChapterCompletionPolicy.lastBottomVisible(v.bottom, vscroll.height)
    }

    /** 只在"读到末尾页"时出现；离开末尾页就把手动收起状态复位。 */
    private fun updateChapterCard() {
        val card = chapterCard ?: return
        // 窗口模式下按**视口所在章**判断"是否到底"：跨到第 2 章后还拿第 1 章的
        // 页数比，current 永远够不到 pageCount-1，最后一章读完反而没有提示。
        // nav 也要跟着换成视口所在章，否则卡上写的"第 1/2 章"和用户所在章节不符。
        val pages = if (pageWindow != null) chapterPagesOf() else pageCount
        val navIdx = navIdxNow()
        // R51 / C-02：停稳 +（连续模式）末图底部已进入视口才算读完；拖动 / 惯性中不弹卡、不写完成
        val atEnd = ChapterCompletionPolicy.completed(
            page = current,
            pageCount = pages,
            settled = !fastScrolling,
            lastBottomVisible = if (continuous) isLastPageBottomVisible(pages) else true,
            continuous = continuous,
        )
        if (!atEnd) chapterCardDismissed = false
        if (!atEnd || chapterCardDismissed) {
            card.visibility = View.GONE
            return
        }
        val nav = ChapterNav.nav(chList, navIdx)
        // 单章本（或目录只有一章）：前后都没有，卡片没有任何可点的东西，别弹
        if (nav.prev == null && nav.next == null) {
            card.visibility = View.GONE
            return
        }
        chapterCardLine?.text = ChapterNav.cardLine(nav)
        btnPrevCh?.text = ChapterNav.buttonLabel("上一章", nav.prev)
        btnNextCh?.text = ChapterNav.buttonLabel("下一章", nav.next)
        btnPrevCh?.isEnabled = nav.prev != null
        btnNextCh?.isEnabled = nav.next != null
        card.visibility = View.VISIBLE
    }

    /**
     * 切到上一章/下一章（章末过渡卡 / 音量键跳章用）。
     */
    private fun goChapter(forward: Boolean) {
        val nav = ChapterNav.nav(chList, navIdxNow())
        if (forward && nav.next == null) {
            Feedback.info(this, "已经是最后一章了", 70); return
        }
        if (!forward && nav.prev == null) {
            Feedback.info(this, "已经是第一章了", 70); return
        }
        goChapterAt(if (forward) nav.index + 1 else nav.index - 1)
    }

    /**
     * 跳到目录里的**任意一章**（章节目录弹层用；[goChapter] 的前后跳也是走这里）。
     *
     * 已缓存 → 直接进；没缓存 → 先抓（同一个 [SourceEngine]，同源串行不变），抓完再进。
     * 失败不把用户晾在原地：给一句明确原因（源被删/规则失效/网络）。
     */
    private fun goChapterAt(targetIndex: Int) {
        val target = chList.getOrNull(targetIndex) ?: return
        val src = chSourceId?.let { id -> SourceStore.list(this).firstOrNull { it.id == id } }
        if (src == null) {
            Feedback.err(this, "找不到这个书源了（可能在设置里被删了）", 70)
            return
        }
        val cached = ComicCache.list(this).firstOrNull { it.originUri == SourceEngine.originOf(src, target.url) }
        if (cached != null) {
            // R71 / C-08：手动切章成功（哪怕是被暂停的下一章）→ 复位自动续章暂停与冷却
            clearPrefetchPause()
            reopenChapter(cached, targetIndex)
            return
        }
        // R7：带上目标章名——"正在抓取"看不出抓的是哪一章，几十秒等待时格外重要
        val loader = Feedback.loading(
            this,
            "正在抓取：${ChapterNav.ellipsis(target.title, 12)}…"
        )
        lifecycleScope.launch {
            val r = runCatching {
                withContext(Dispatchers.IO) {
                    SourceEngine.fetchChapter(
                        this@ReaderActivity, src, chBookName,
                        com.dsh.comic.source.Chapter(title = target.title, url = target.url)
                    ) { msg -> runOnUiThread { loader.setText(msg) } }
                }
            }
            loader.dismiss()
            val entry = r.getOrNull()
            if (entry == null) {
                Feedback.err(this@ReaderActivity, "抓取失败：${r.exceptionOrNull()?.message ?: "未知原因"}", 70)
                return@launch
            }
            // R71 / C-08：手动切章成功 → 复位自动续章暂停与冷却
            clearPrefetchPause()
            reopenChapter(entry, targetIndex)
        }
    }

    /**
     * 章节目录面板（底栏「目录」按钮）。
     *
     * 为什么从弹窗列表改成底部面板：一部连载动辄一两百话，原来那个
     * `AlertDialog + ListView(单选圈)` 只有「一长条纯文字」，滚到第 87 话要盲滑十几屏，
     * 且除了点之外**什么都不能做** —— 不能搜、不能跳、看不到哪几话已离线。
     *
     * 这一版补上三件原来缺失的能力：
     * 1. **搜 / 跳**：输入数字直接滚到第几话，输入文字按标题过滤；
     * 2. **每一话的状态都能看出来**：已缓存标出体积（离线能看哪几话、补章还差多少流量），
     * 当前话标页码而不是只画一个圆点；
     * 3. **方向可切**：追更看最新、补看从第一话，两个方向都是高频需求。
     *
     * 数据口径（宁可少显示，也不给错数字）：
     * - 「已缓存」与 [goChapterAt] 用同一套 `originOf` 匹配，避免"列表说缓存了、点进去还要联网"；
     * - 页码只在**单章会话**时显示。连续滚动下 `pageCount` 是整本的页数和，
     * 拿它当本章总页数会给出一个错得很难看的数字；
     * - 本地书（无书源）没有缓存概念：缓存列与筛选 chip 整块不出现，而不是显示一排「未缓存」。
     */
    private fun showChapterList() {
        if (chList.isEmpty()) return
        val ctx = this
        // 跨章连续滚动时以**视口所在章**为"当前"；还没滚起来时退回打开章
        val cur = if (currentChapter in chList.indices) currentChapter else chIndex
        val dp = { v: Int -> UiKit.dp(ctx, v) }
        fun c(id: Int) = androidx.core.content.ContextCompat.getColor(ctx, id)

        // 缓存判定（与 goChapterAt 同一套口径：originOf 匹配），顺带拿到体积
        val src = chSourceId?.let { id -> SourceStore.list(this).firstOrNull { it.id == id } }
        val cacheMap: Map<String, ComicCache.Entry>? = if (src == null) null else runCatching {
            ComicCache.list(this).associateBy { it.originUri }
        }.getOrNull()

        fun cached(i: Int): ComicCache.Entry? {
            val s = src ?: return null
            return cacheMap?.get(SourceEngine.originOf(s, chList[i].url))
        }

        // 一次算好：标题副行和筛选用同一个数（每章一次 originOf，别在渲染路径里重复算）
        val cachedCount = if (src == null) 0 else chList.indices.count { cached(it) != null }

        val cTitle = UiKit.cTitle(ctx)
        val cValue = UiKit.cValue(ctx)
        val cAccent = c(R.color.accent)
        val cSoft = c(R.color.accent_soft)
        val cSel = c(R.color.sheet_sel)
        val cDiv = c(R.color.divider)

        // - ----- ---- 面板骨架 - ----- ----
        val shell = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.bg_sheet)
        }

        // 顶部抓手：告诉用户"这是一块可以关掉的面板"，不再是模态弹窗
        shell.addView(android.widget.FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(10)
            )
            addView(View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(2).toFloat(); setColor(c(R.color.hairline))
                }
                layoutParams = android.widget.FrameLayout.LayoutParams(dp(36), dp(4)).apply {
                    gravity = Gravity.CENTER
                }
            })
        })

        var dlgRef: Dialog? = null

        // - ----- ---- 标题行 - ----- ----
        shell.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(8), dp(14), 0)
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(ctx).apply {
                    text = "章节目录"
                    textSize = 18f
                    setTextColor(cTitle)
                    paint.isFakeBoldText = true
                })
                addView(TextView(ctx).apply {
                    text = if (src != null) "共 ${chList.size} 话 · 已缓存 $cachedCount" else "共 ${chList.size} 话"
                    textSize = 12f
                    setTextColor(cValue)
                    setPadding(0, dp(3), 0, 0)
                })
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(android.widget.ImageView(ctx).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(cValue)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(cSel)
                }
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                contentDescription = "关闭"
                setOnClickListener { dlgRef?.dismiss() }
            })
        })

        // - ----- ---- 搜索 / 跳转行 - ----- ----
        val input = android.widget.EditText(ctx).apply {
            hint = "跳到第几话，或搜标题"
            textSize = 14f
            isSingleLine = true
            setTextColor(cTitle)
            setHintTextColor(cValue)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.bg_search_box)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            val mag = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_search)?.mutate()
            mag?.setBounds(0, 0, dp(15), dp(15))
            mag?.setTint(cValue)
            setCompoundDrawables(mag, null, null, null)
            compoundDrawablePadding = dp(8)
        }

        val curBtn = TextView(ctx).apply {
            text = "当前"
            textSize = 13f
            setTextColor(cAccent)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(dp(1), cAccent)
            }
        }

        shell.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(20), 0)
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(curBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
        })

        // - ----- ---- 筛选 chip + 方向 - ----- ----
        var filter = 0    // 0=全部 1=已缓存 2=未缓存
        var desc = true   // true=最新在上（追更默认）

        val chipRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val chips = ArrayList<TextView>()
        fun styleChip(tv: TextView) {
            val on = (tv.tag as Int) == filter
            tv.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(100).toFloat()
                setColor(if (on) cSoft else cSel)
            }
            tv.setTextColor(if (on) cAccent else cValue)
            tv.paint.isFakeBoldText = on
        }

        // - ----- ---- 列表 - ----- ----
        // 高度跟着章数走：3 话的短目录就该是一块矮面板，不该空出半屏。
        // 超过 55% 屏高再封顶滚动（再高手指够不到顶部搜索框）。
        val listH = minOf(chList.size * dp(56) + dp(12), (resources.displayMetrics.heightPixels * 0.55f).toInt())
        val listRv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            setPadding(0, dp(6), 0, dp(6))
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            // 行高固定 56dp：告诉 RecyclerView 不用每次重新测量整块列表
            setHasFixedSize(true)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, listH
            )
        }

        var vis: List<Int> = emptyList()

        class RowHolder(v: View) : RecyclerView.ViewHolder(v) {
            val bar: View = v.findViewWithTag<View>("bar")!!
            val t: TextView = v.findViewWithTag<TextView>("t")!!
            val s: TextView = v.findViewWithTag<TextView>("s")!!
            val r: TextView = v.findViewWithTag<TextView>("r")!!
        }

        val ad = object : RecyclerView.Adapter<RowHolder>() {
            override fun getItemCount() = vis.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
                val row = android.widget.FrameLayout(ctx)
                row.addView(View(ctx).apply {
                    tag = "bar"
                    setBackgroundColor(cAccent)
                    visibility = View.INVISIBLE
                    layoutParams = android.widget.FrameLayout.LayoutParams(dp(3), dp(22)).apply {
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    }
                })
                val line = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(18), 0, dp(18), 0)
                }
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(ctx).apply {
                    tag = "t"; textSize = 15f; setTextColor(cTitle)
                })
                col.addView(TextView(ctx).apply {
                    tag = "s"; textSize = 12f; setTextColor(cAccent)
                    visibility = View.GONE
                    setPadding(0, dp(2), 0, 0)
                })
                line.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                line.addView(TextView(ctx).apply {
                    tag = "r"; textSize = 12.5f; setTextColor(cValue)
                    gravity = Gravity.END
                })
                row.addView(line, android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ))
                row.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(56)
                )
                return RowHolder(row)
            }

            override fun onBindViewHolder(h: RowHolder, position: Int) {
                val i = vis.getOrNull(position) ?: return
                val isCur = i == cur
                h.itemView.setBackgroundColor(if (isCur) cSel else android.graphics.Color.TRANSPARENT)
                h.bar.visibility = if (isCur) View.VISIBLE else View.INVISIBLE
                h.t.text = chList[i].title
                h.t.setTextColor(if (isCur) cAccent else cTitle)
                h.t.paint.isFakeBoldText = isCur
                if (isCur) {
                    h.s.visibility = View.VISIBLE
                    h.s.text = "正在读"
                } else {
                    h.s.visibility = View.GONE
                }
                val ce = cached(i)
                h.r.text = when {
                    isCur && !continuous && pageCount > 0 ->
                        "${current.coerceIn(0, pageCount - 1) + 1} / $pageCount 页"
                    isCur -> ""
                    ce != null -> "✓ " + cachedSizeLabel(ce.bytes)
                    src != null -> "未缓存"
                    else -> ""
                }
                h.r.setTextColor(if (isCur && h.r.text.isNotEmpty()) cAccent else cValue)
                h.itemView.setOnClickListener {
                    dlgRef?.dismiss()
                    if (i != cur) goChapterAt(i)
                }
            }
        }

        listRv.adapter = ad

        fun render(scrollToCur: Boolean = false) {
            // 筛选/排序/搜索的判定全部在 ChapterListModel 里（纯逻辑、可单测）。
            // 这里只负责把它算出来的索引列表交给适配器。
            vis = ChapterListModel.visible(
                total = chList.size,
                desc = desc,
                query = input.text.toString(),
                filter = filter,
                cacheAware = src != null,
                titleOf = { chList[it].title },
                cached = { cached(it) != null },
            )
            ad.notifyDataSetChanged()
            chips.forEach { styleChip(it) }
            if (scrollToCur) {
                val pos = vis.indexOf(cur)
                if (pos >= 0) {
                    (listRv.layoutManager as LinearLayoutManager)
                        .scrollToPositionWithOffset(pos, dp(8))
                }
            }
        }

        // 方向切换放在 render 之后：它要回调 render（局部函数不能前向引用）
        val dirBtn = TextView(ctx).apply {
            textSize = 12f
            setTextColor(cValue)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setOnClickListener {
                desc = !desc
                // 标签口径统一走 ChapterListModel：本地书第一次点完原来是
                // 「默认顺序 ↓」→「最新在上 ↓」，两个词不是一套，像是换了个功能。
                text = ChapterListModel.directionLabel(desc, src != null)
                render(true)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        // chip（仅在线书有"缓存"概念）
        if (src != null) {
            val labels = arrayOf(
                "全部 ${chList.size}",
                "已缓存 $cachedCount",
                "未缓存 ${chList.size - cachedCount}",
            )
            labels.forEachIndexed { idx, label ->
                chipRow.addView(TextView(ctx).apply {
                    text = label
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    tag = idx
                    setOnClickListener {
                        filter = idx
                        render(true)
                    }
                    styleChip(this)
                    chips.add(this)
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) })
            }
            dirBtn.text = ChapterListModel.directionLabel(desc, true)
        } else {
            dirBtn.text = ChapterListModel.directionLabel(desc, false)
        }
        chipRow.addView(dirBtn)

        shell.addView(chipRow)
        shell.addView(listRv)

        // - ----- ---- 底栏 - ----- ----
        shell.addView(View(ctx).apply {
            setBackgroundColor(cDiv)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })
        shell.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(ctx).apply {
                    text = chList.getOrNull(cur)?.title ?: ""
                    textSize = 13f
                    setTextColor(cTitle)
                    paint.isFakeBoldText = true
                })
                addView(TextView(ctx).apply {
                    text = "点任一话从头看，序号即话数"
                    textSize = 11.5f
                    setTextColor(cValue)
                    setPadding(0, dp(2), 0, 0)
                })
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(ctx).apply {
                text = "最新"
                textSize = 13f
                setTextColor(cAccent)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(cSoft)
                }
                setOnClickListener {
                    dlgRef?.dismiss()
                    if (chList.lastIndex != cur) goChapterAt(chList.lastIndex)
                }
            })
        })

        // - ----- ---- 交互 - ----- ----
        val lm = listRv.layoutManager as LinearLayoutManager
        curBtn.setOnClickListener {
            val pos = vis.indexOf(cur)
            if (pos >= 0) lm.scrollToPositionWithOffset(pos, dp(8))
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c2: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c2: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                render()
                // 纯数字 = "我要第 N 话"：滚到那一行，让用户自己确认再点
                val n = s?.toString()?.trim()?.toIntOrNull() ?: return
                val pos = ChapterListModel.jumpTarget(vis, { chList[it].title }, n)
                if (pos >= 0) lm.scrollToPositionWithOffset(pos, dp(8))
            }
        })

        val dlg = Dialog(ctx)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(shell)
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.62f)
            // 键盘弹出时**不去推面板**：搜索框在面板顶部，键盘从底部盖住列表下半截就行。
            // 用 RESIZE 的话窗口被压短，面板内容会被裁掉一截，比遮住难看得多。
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }
        dlgRef = dlg
        dlg.show()
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        // 贴底：导航栏区域要留出来，否则底栏按钮被手势条盖住点不到
        shell.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(0, 0, 0, if (b > dp(24)) b - dp(24) else 0)
            insets
        }
        shell.requestApplyInsets()

        // 打开就落在"我正在看的这一话"附近，而不是列表顶端。
        // 必须等一帧再滚：show 时列表还没量过高度，scrollToPositionWithOffset 会被丢掉。
        render()
        listRv.post {
            val pos = vis.indexOf(cur)
            if (pos >= 0) lm.scrollToPositionWithOffset(pos, dp(8))
        }
    }

    /**
     * 换章 = **重启一个阅读器实例**（带上同一份目录上下文，索引换成目标章），而不是在活着的会话里换文件。
     *
     * 活会话里换文件要同时重置：session/loader/adapter/进度/书签作用域/条漫判定/双页对齐……
     * 任何一处漏掉都是"翻页串了/进度写到别人头上"这类难查的错；重启实例这些天然全新建。
     * 代价只是过渡时闪一下（有 loading 遮罩），换来的状态干净得多。
     */
    private fun reopenChapter(e: ComicCache.Entry, index: Int) {
        val c = ComicCache.toComic(this, e)
        startActivity(android.content.Intent(this, ReaderActivity::class.java).apply {
            putExtra(EXTRA_URI, c.uri.toString())
            putExtra(EXTRA_TITLE, c.title)
            putExtra(EXTRA_KIND, c.kind.name)
            putExtra(EXTRA_CH_JSON, ChapterNav.toJson(chList))
            putExtra(EXTRA_CH_INDEX, index)
            putExtra(EXTRA_SOURCE_ID, chSourceId)
            putExtra(EXTRA_BOOK_NAME, chBookName)
            putExtra(EXTRA_AUTO_SCROLL_RESUME, intendAutoScrollResume)
        })
        finish()
    }

    private fun applyDirection() {
        val mode = Prefs.dirMode(this)
        // 系统默认：按 LayoutDirection 让 ViewPager2 自行决定（LTR 通常即右→左体验）
        val layout = when (mode) {
            1 -> View.LAYOUT_DIRECTION_LTR
            2 -> View.LAYOUT_DIRECTION_RTL
            else -> View.LAYOUT_DIRECTION_LOCALE
        }
        pager.layoutDirection = layout
        // rtl 是给 PageAdapter 用的实参（是否右起），必须和 dirMode 派生的结论一致
        val nowRtl = isRtlNow()
        val dirChanged = nowRtl != rtl
        rtl = nowRtl
        btnDir.text = if (rtl) "右→左" else "左→右"
        // R108：连续双页的行内左右由 rtl 参与配对映射（DualPair.effectiveSwap），方向变了要重绑当前可见页；
        // 翻页模式由 pager.layoutDirection 自行重排，无需重绑。
        if (dirChanged && continuous && dualPage && ::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
    }

    /** 现在实际是不是「右→左」：dirMode 定死时以它为准，跟随系统才看 rtl。 */
    private fun isRtlNow(): Boolean = when (Prefs.dirMode(this)) {
        1 -> false
        2 -> true
        else -> rtl
    }

    /**
     * 底栏胶囊的弹出选择器。当前项打勾 —— 循环点击最大的问题是
     * 用户不知道有几个选项、也不知道自己停在第几个。
     */
    private fun pickFromMenu(
        anchor: View,
        items: Array<String>,
        current: Int,
        onPick: (Int) -> Unit,
    ) {
        val p = android.widget.PopupMenu(this, anchor)
        p.menu.setGroupCheckable(0, true, true)
        items.forEachIndexed { i, label ->
            p.menu.add(0, i, i, label).isChecked = i == current
        }
        p.setOnMenuItemClickListener { item ->
            if (item.itemId != current) onPick(item.itemId)
            true
        }
        p.show()
    }

    private fun applyMode() {
        pager.visibility = if (continuous) View.GONE else View.VISIBLE
        vscroll.visibility = if (continuous) View.VISIBLE else View.GONE
        // F2：切模式时把"正在滚动"复位。切换会让原来那个容器被隐藏，
        // 它的滚动状态回调可能不再补发 IDLE —— 若不复位，fastScrolling 会一直挂着 true，
        // 于是低清预览永远生效、B2 邻页预热永不执行。
        fastScrolling = false
        btnMode.text = if (continuous) "滚动" else "翻页"
        // 预载：横向翻页用 offscreenPageLimit 预取相邻页；纵向连续由列表自带预取
        pager.offscreenPageLimit = 1
        // 两种模式各自维护「当前位置」，切模式时必须**双向**回写。
        // 原来只写了连续那一侧，于是「连续滚到第 50 页 → 切翻页」会显示第 1 页，
        // 而页码标签仍是 51 —— 再滑一下 onPageSelected(1) 就把 current 拉回 1，进度被覆盖。
        if (continuous) vscroll.scrollToPosition(slotOfPage(current))
        else pager.setCurrentItem(current, false)
    }

    /**
     * R53 / C-05：当前屏所有页面视图（连续滚动 / 翻页容器里的 [ZoomImageView] 递归收集）。
     * 只用于把会话态（原图对比）与实时强度推给**已挂载**的页面；新绑定页面在 bind 时读同样的值。
     */
    private fun eachPageImage(block: (ZoomImageView) -> Unit) {
        fun walk(v: View) {
            if (v is ZoomImageView) {
                block(v)
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(vscroll)
        walk(pager)
    }

    /**
     * R53 / C-05：把「原图对比」推到适配器与当前屏所有页面（临时旁路增强，不丢已有增强图/缓存）。
     */
    private fun applyCompareOriginal() {
        adapter.compareOriginal = compareOriginal
        eachPageImage { it.compareOriginal = compareOriginal }
    }

    /** R53 / C-05：切换「原图对比」并给一句明确反馈（一眼可见差异）。 */
    private fun toggleCompareOriginal() {
        compareOriginal = !compareOriginal
        applyCompareOriginal()
        Feedback.info(
            this,
            getString(if (compareOriginal) R.string.compare_original_on else R.string.compare_original_off),
            48,
        )
    }

    /** R53 / C-05：锐化强度滑杆实时预览 —— 直接推给当前屏页面（自身 150ms 去抖后重算一次）。 */
    private fun applySharpenPctLive(pct: Int) {
        val n = SuperRes.normalizeSharpenPct(pct)
        eachPageImage { it.sharpenPct = n }
    }

    /**
     * R52 / C-01：当前视口章的「双页配对重新起点」（0-based 有序去重）。
     *
     * 按 书 key + 章 key 从 Prefs 读（与长按菜单「调整本章配页」写入同一口径）；
     * 还没拿到书/章 key 或没配置时返回空表 → 默认配对（封面独占 / 逐对相邻）。
     * 只影响双页摆位，不改槽位语义 —— 进度、书签、跳页、预载仍按槽位（= 页号）记账。
     */
    private fun pairingRestartsNow(): List<Int> {
        val bk = bookKeyOf() ?: return emptyList()
        val ck = chapterKeyOf() ?: return emptyList()
        return runCatching { Prefs.pairingRestartsForChapter(this, bk, ck) }.getOrDefault(emptyList())
    }

    /**
     * R52 / C-01：「调整本章配页」对话框（双页并排时长按菜单进入）。
     *
     * 除「封面独占一页」外，可对当前章指定若干「重新配对起点」（1-based 页号）：
     * 从该页起重新按两页一组配对；前一段落凑不成对时，落单页独占一行（见 [DualPair.spanFor]）。
     * 已存边界逐条可移除、「恢复本章默认」一键清空；改完立即重排网格并刷新页码区间。
     * 边界按 书 key + 章 key 持久化（[Prefs.addPairingRestart] 等），重启/重进本章仍保留。
     */
    private fun showPairingDialog() {
        val ctx = this@ReaderActivity
        val total = chapterPagesOf()
        val bk = bookKeyOf()
        val ck = chapterKeyOf()
        if (total <= 0 || bk == null || ck == null) return
        val coverAlone = Prefs.dualCoverAlone(ctx)
        val range = DualPair.restartInputRange(total, coverAlone)
        if (range.isEmpty()) {
            Feedback.info(ctx, getString(R.string.pairing_too_short, total), 30)
            return
        }
        val defaultStart = PairingVisualSpec.defaultStart(current, range.first, range.last)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_page))
            setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 6), UiKit.dp(ctx, 20), UiKit.dp(ctx, 12))
        }

        val hintCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_card_round)
            UiKit.roundedOutline(this, ctx.resources.getDimension(R.dimen.radius_card))
            setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 12))
        }
        hintCard.addView(UiKit.text(ctx, getString(R.string.pairing_dialog_hint, range.first, range.last), 13f, UiKit.cValue(ctx)).apply {
            setLineSpacing(0f, 1.25f)
        })
        root.addView(hintCard)

        val input = android.widget.EditText(ctx).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = null
            textSize = PairingVisualSpec.INPUT_SP
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.cTitle(ctx))
            gravity = Gravity.CENTER or Gravity.CENTER_VERTICAL
            maxLines = 1
            setText(defaultStart.toString())
            setSelectAllOnFocus(true)
            setOnClickListener { error = null }
        }

        fun stepInput(delta: Int) {
            val next = PairingVisualSpec.step(input.text.toString(), delta, range.first, range.last, defaultStart)
            input.error = null
            input.setText(next.toString())
            runCatching { input.setSelection(0, input.text.length) }
        }

        fun stepButton(symbol: String, delta: Int): TextView = UiKit.text(
            ctx, symbol, 20f, ContextCompat.getColor(ctx, R.color.accent_deep), bold = true
        ).apply {
            gravity = Gravity.CENTER
            minimumWidth = UiKit.dp(ctx, PairingVisualSpec.STEP_BUTTON_MIN_DP)
            minimumHeight = UiKit.dp(ctx, PairingVisualSpec.STEP_BUTTON_MIN_DP)
            val radiusPx = UiKit.dp(ctx, PairingVisualSpec.STEP_BUTTON_RADIUS_DP).toFloat()
            val fill = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(ContextCompat.getColor(ctx, R.color.accent_soft))
            }
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent)),
                fill,
                null
            )
            UiKit.roundedOutline(this, radiusPx)
            isClickable = true
            isFocusable = true
            setOnClickListener { stepInput(delta) }
            layoutParams = LinearLayout.LayoutParams(
                UiKit.dp(ctx, PairingVisualSpec.STEP_BUTTON_MIN_DP),
                UiKit.dp(ctx, PairingVisualSpec.STEP_BUTTON_MIN_DP)
            )
        }

        val fieldCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_field_card)
            UiKit.roundedOutline(this, UiKit.dp(ctx, PairingVisualSpec.FIELD_CARD_RADIUS_DP).toFloat())
            setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 10), UiKit.dp(ctx, 14), UiKit.dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(ctx, PairingVisualSpec.CARD_GAP_DP) }
        }
        fieldCard.addView(stepButton("−", -1))
        fieldCard.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = UiKit.dp(ctx, 8)
            marginEnd = UiKit.dp(ctx, 8)
        })
        fieldCard.addView(UiKit.text(ctx, "页", 13f, UiKit.cValue(ctx)), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = UiKit.dp(ctx, 10) })
        fieldCard.addView(stepButton("+", 1))
        root.addView(fieldCard)

        val savedTitle = UiKit.text(ctx, "", 14f, UiKit.cTitle(ctx), bold = true).apply {
            setPadding(0, UiKit.dp(ctx, 16), 0, UiKit.dp(ctx, 8))
        }
        root.addView(savedTitle)
        val savedBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(savedBox)

        var dlg: android.app.AlertDialog? = null
        fun reapplyPairing() {
            applyDual()
            onPositionChanged()
        }

        fun refreshSavedList() {
            val latest = runCatching { Prefs.pairingRestartsForChapter(ctx, bk, ck) }.getOrDefault(emptyList())
            val rows = PairingVisualSpec.toRows(latest, range)
            savedTitle.text = getString(R.string.pairing_saved_title, rows.size)
            savedBox.removeAllViews()
            dlg?.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.let { btn ->
                val canRestore = PairingVisualSpec.canRestore(rows.size)
                btn.isEnabled = canRestore
                btn.alpha = if (canRestore) 1f else 0.4f
            }
            if (rows.isEmpty()) {
                savedBox.addView(UiKit.text(ctx, getString(R.string.pairing_empty), 13f, UiKit.cValue(ctx)).apply {
                    setLineSpacing(0f, 1.2f)
                    background = ContextCompat.getDrawable(ctx, R.drawable.bg_field_card)
                    UiKit.roundedOutline(this, UiKit.dp(ctx, PairingVisualSpec.FIELD_CARD_RADIUS_DP).toFloat())
                    setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 12))
                })
            } else {
                val group = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ContextCompat.getDrawable(ctx, R.drawable.bg_card_round)
                    UiKit.roundedOutline(this, ctx.resources.getDimension(R.dimen.radius_card))
                }
                rows.forEachIndexed { index, row ->
                    val itemRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = UiKit.dp(ctx, 48)
                        setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 8), UiKit.dp(ctx, 12), UiKit.dp(ctx, 8))
                    }
                    itemRow.addView(
                        UiKit.text(ctx, getString(R.string.pairing_item_prefix, row.displayPage), 14f, UiKit.cTitle(ctx)),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    itemRow.addView(UiKit.text(
                        ctx, getString(R.string.pairing_btn_remove), 12.5f,
                        ContextCompat.getColor(ctx, R.color.danger), bold = true
                    ).apply {
                        gravity = Gravity.CENTER
                        background = ContextCompat.getDrawable(ctx, R.drawable.bg_chip)
                        UiKit.roundedOutline(this, UiKit.dp(ctx, PairingVisualSpec.PILL_RADIUS_DP).toFloat())
                        setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 5), UiKit.dp(ctx, 10), UiKit.dp(ctx, 5))
                        minimumHeight = UiKit.dp(ctx, 32)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            runCatching { Prefs.removePairingRestart(ctx, bk, ck, row.page0) }
                            reapplyPairing()
                            Feedback.ok(ctx, getString(R.string.pairing_removed, row.displayPage))
                            refreshSavedList()
                        }
                    })
                    group.addView(itemRow)
                    if (index < rows.size - 1) {
                        group.addView(
                            View(ctx).apply { setBackgroundColor(ContextCompat.getColor(ctx, R.color.hairline)) },
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 1))
                        )
                    }
                }
                savedBox.addView(group)
            }
        }

        val scroll = android.widget.ScrollView(ctx).apply { isFillViewport = true }
        scroll.addView(root)
        val dialog = android.app.AlertDialog.Builder(ctx)
            .setTitle(R.string.pairing_dialog_title)
            .setView(scroll)
            .setPositiveButton(R.string.pairing_btn_apply, null)
            .setNeutralButton(R.string.pairing_btn_restore, null)
            .setNegativeButton(R.string.pairing_btn_close, null)
            .create()
        dlg = dialog
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = PairingVisualSpec.parseInRange(input.text.toString(), range.first, range.last)
                if (n == null) {
                    val msg = getString(R.string.pairing_err_range, range.first, range.last)
                    input.error = msg
                    Feedback.err(ctx, msg)
                } else {
                    input.error = null
                    runCatching { Prefs.addPairingRestart(ctx, bk, ck, n - 1, total, coverAlone) }
                    reapplyPairing()
                    Feedback.ok(ctx, getString(R.string.pairing_added, n))
                    refreshSavedList()
                    input.setText(PairingVisualSpec.defaultStart(current, range.first, range.last).toString())
                    runCatching { input.setSelection(0, input.text.length) }
                }
            }
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                runCatching { Prefs.clearPairingRestarts(ctx, bk, ck) }
                reapplyPairing()
                Feedback.ok(ctx, getString(R.string.pairing_restored))
                refreshSavedList()
            }
        }
        dialog.show()
        UiKit.padBottom(root, ctx)
        refreshSavedList()
        input.requestFocus()
        runCatching { input.setSelection(0, input.text.length) }
    }

    /**
     * R77 / C-06：当前是否双页并排 —— 由页面布局（单页 / 双页 / 自动）在当前阅读模式与屏宽下判定。
     * 翻页模式恒单页；AUTO 用当前屏宽（旋转 / 折叠屏展开时由 [onConfigurationChanged] 重新判定）。
     */
    private fun resolveDualPage(): Boolean =
        PageLayout.dualInMode(Prefs.pageLayout(this), continuous, resources.configuration.screenWidthDp)

    /**
     * 双页模式：横向翻页时一屏并排两页（GridLayoutManager span=2）。
     * 用 ViewPager2 的 offscreenPageLimit 兼顾预加载；页数为奇数时最后一页单独显示。
     */
    private fun applyDual() {
        val lm = if (dualPage) {
            GridLayoutManager(this, 2).apply {
                // 「封面单页」：第 0 页独占一行，后面的页才两两成对。
                // 不做这个对齐，双页模式下整本书的跨页都会错位（用户调研里反馈的
                // venera#647 都在报「双页错位/跨页对不上」）。
                // R52 / C-01：除封面外，各段落（按章配对边界重分段）长度为奇数时，
                // 落单的末页也独占一行（span=2），下一段的新配对才能从新行开始。
                // 边界是动态的（可随时改），所以 lookup 一律动态读宿主当前章的边界。
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int {
                        val total = adapter.pageCount
                        if (position < 0 || position >= total) return 1
                        return DualPair.spanFor(
                            position, total,
                            Prefs.dualCoverAlone(this@ReaderActivity),
                            pairingRestartsNow(),
                        )
                    }
                }
            }
        } else {
            LinearLayoutManager(this)
        }
        vscroll.layoutManager = lm
        adapter.notifyDataSetChanged()
        if (continuous) vscroll.scrollToPosition(slotOfPage(current))
    }

    /**
     * 从 Prefs 重新读取全部阅读设置并即时应用（设置抽屉里改完调这里）。
     * 处理：模式/方向/适配/纵切/分辨率/状态栏/指示栏/音量键/滑亮度。
     * （「预载 N 页」档位已下线：邻页预取由 PageAdapter 内部跨度控制，不消费
     * reader_preload_pages 键，兼容旧值见 Prefs.preloadPages 的注释。）
     */
    private fun applyReaderSettings() {
        continuous = Prefs.continuous(this)
        // R77 / C-06：并排由「页面布局（单页 / 双页 / 自动）」在当前模式下判定
        dualPage = resolveDualPage()
        rtl = if (Prefs.dirMode(this) == 0) Prefs.rtl(this) else Prefs.dirMode(this) == 2
        volKeyPage = Prefs.volKeyPage(this)
        slideBrightness = Prefs.slideBrightness(this)

        // 手动亮度覆盖：上次阅读调过就恢复；跟随系统（-1）不写有效亮度
        val brightPct = Prefs.readerBrightnessOverride(this)
        if (brightPct >= 0) {
            brightnessOverride = ReaderBrightness.floatFromPct(brightPct)
            val lp = window.attributes
            lp.screenBrightness = brightnessOverride
            window.attributes = lp
        } else if (brightnessOverride >= 0f) {
            // R117：已切回跟随系统时同步清掉窗口手动覆盖（原来只处理 >=0 分支，复位后旧覆盖仍挂在窗口上）
            applyFollowSystemBrightnessWindowOnly()
        }

        btnMode.text = if (continuous) "滚动" else "翻页"
        btnFit.text = fitLabels[Prefs.fitMode(this).coerceIn(0, fitLabels.size - 1)]

        applyDirection()
        applyMode()
        applyDual()

        // 裁边：改开关后要清掉已解码页缓存并重绘，否则「拨了开关画面不变」（实测踩到）
        loader?.let { l ->
            val want = Prefs.cropBorders(this)
            if (want != l.cropBorders) l.setCropBorders(want)
            // 分辨率档位：解码预算原先在 PageLoader 构造时冻结，设置里换档后这里没有任何分支，
            // 已缓存页与后续解码都还是旧档（「拨了分辨率没变化」）。换档重算目标尺寸并清空
            // 两级缓存；末尾统一 notifyDataSetChanged() 会触发重绑。
            l.setResolutionScale(Prefs.resolutionScale(this))
        }
        applyDim()

        // 屏幕方向锁定（用户体验轮）：只作用本阅读页的活动窗口，
        // 不动系统旋转锁定（否则会影响别的 App）。用 SENSOR_* 变体：
        // 锁"竖/横"但仍允许在该方向内翻转 180°（躺另一侧也能看）。
        requestedOrientation = when (Prefs.readerOrientation(this)) {
            OrientationLock.PORTRAIT ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            OrientationLock.LANDSCAPE ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        // 指示栏（底部页码/进度条）显隐
        val indicator = if (Prefs.showIndicator(this)) View.VISIBLE else View.GONE
        seek.visibility = indicator
        pageInfo.visibility = indicator
        applyReaderInfo()

        // 屏幕常亮：设置里刚改的话立刻生效
        applyKeepScreenOn()

        // 状态栏：需要沉浸时由 updateBarVisibility 统一处理
        updateBarVisibility()
        // 自动识别条漫会把 continuous 从 false 改成 true —— 窗口要跟着建起来
        syncWindow()
        // R53 / C-05：设置页里改了锐化强度 / 原图对比等，整表重绑时按最新值刷新
        adapter.compareOriginal = compareOriginal
        adapter.notifyDataSetChanged()
        // R104：设置页把间隔改回关闭 / 自动识别条漫切进连续滚动时，停掉正在跑的自动翻页
        if (autoTurnOn && !AutoPageTurn.shouldKeepRunning(true, Prefs.autoPageTurnLevel(this), continuous)) {
            stopAutoTurn(null)
        }
    }

    /**
     * 建立/撤销跨章槽位空间。
     *
     * 启用条件：**连续滚动 + 单列 + 目录里有多章**。
     * 任一不满足就把 `pageWindow` 置 null，`PageAdapter` 退回"槽位 = 页号"的旧行为 ——
     * 这是保证翻页模式与单章书零影响的关键。
     *
     * 本阶段只装**当前章**：跨章追加/前插是下一步（实测）。
     */
    private fun syncWindow() {
        val s = session ?: return
        val enable = continuous && !dualPage && chList.size > 1 && chIndex >= 0
        android.util.Log.i(
            "ChapterWindow",
            "syncWindow continuous=$continuous dual=$dualPage chList=${chList.size} " +
                "chIndex=$chIndex pageCount=$pageCount enable=$enable hasLoader=${loader != null}"
        )
        if (!enable) {
            if (pageWindow != null) {
                pageWindow = null
                chapterLoaders.values.forEach { runCatching { it.evictAll() } }
                chapterLoaders.clear()
                // ⚠ 当前章的 session 正被阅读器用着，关掉就是黑屏；只关"多出来的"那些
                chapterSessions.forEach { (k, cs) ->
                    if (k != chIndex) runCatching { cs.close() }
                }
                chapterSessions.clear()
                chapterPool?.clear()
                chapterPool = null
            }
            return
        }
        // 已经为当前章建好就不再重建（避免每次 applyReaderSettings 都 notifyDataSetChanged 闪一下）
        if (pageWindow?.contains(chIndex) == true) return
        val l = loader ?: return
        val w = ChapterWindow()
        w.append(ChapterWindow.Seg(chIndex, s.comic.key, pageCount))
        pageWindow = w
        chapterLoaders.clear()
        chapterSessions.clear()
        chapterLoaders[chIndex] = l
        chapterSessions[chIndex] = s
        chapterPool = ChapterSessionPool.forDevice(UiKit.isLowRam(this)).also { it.markOpen(chIndex) }
        currentChapter = chIndex
    }

    /**
     * 单击翻页区的分派。
     *
     * 预设点击区（用户调研里被反复提到的「点击区」）：
     * - 默认：左右各 1/3 翻页，中间 1/3 出工具栏；
     * - L 形：底部一整条翻页（左下=下一话方向、右下=上一话方向），上半屏出工具栏——单手拇指够得着；
     * - Kindle 式：只有最外侧 15% 是翻页区，其余全部出工具栏（防误触）；
     * - 仅边缘：同上但窄一些（12%），中间区连工具栏都不弹（纯阅读，防误触）；
     * - 左右各半：屏幕对半分，没有中间区（工具栏走长按/返回键）；
     * - 上下半区：竖切且**与阅读方向无关**（上=上一页、下=下一页），中间窄带唤工具栏——
     * 给「左手勾不到右半区」的用户一个不用反转的单手方案；
     * - 关闭：点击不做任何事。
     *
     * [invertH] 水平反转（左右互换），[invertV] 垂直反转（上下互换）——给左撇子/特殊握持。
     */
    private fun onPageTap(fx: Float, fy: Float) {
        // MuMu 偶尔会把一次点击投递两次，加 220ms 去抖
        val now = SystemClock.uptimeMillis()
        if (now - lastTapAt < 220L) return
        lastTapAt = now

        val x = if (Prefs.tapInvertH(this)) 1f - fx else fx
        val y = if (Prefs.tapInvertV(this)) 1f - fy else fy

        // 左右两侧各自代表什么，只由阅读方向决定（映射在 TapZones，有单测锁着）：
        // 右→左（日漫，rtl=true）：左侧 = 下一页，右侧 = 上一页
        // 左→右（国漫/美漫）： 右侧 = 下一页，左侧 = 上一页
        when (TapZones.resolve(Prefs.tapZone(this), rtl, x, y)) {
            TapZones.Action.NEXT -> tapNext()
            TapZones.Action.PREV -> tapPrev()
            TapZones.Action.MENU -> {
                // 滑动刚落停的 250ms 内不弹工具栏：手指离开时尾巴上那一下会被当成单击（venera#680）。
                // 只拦「唤菜单」——有意的翻页点击照常生效，别误伤。
                if (TapCooldown.shouldIgnoreMenu(lastScrollStopAt, SystemClock.uptimeMillis())) return
                barsShown = !barsShown
                updateBarVisibility()
            }
            TapZones.Action.NONE -> Unit
        }
    }

    /**
     * 长按页面：弹"这一页能做什么"。
     *
     * 以前长按没有任何反应；想存一张图只能截图（还带着工具栏），想翻到第 200 页只能一页页划。
     */
    // ================= 画质增强状态反馈（A1） =================

    /**
     * 把「这一页有没有超分、为什么」 toast 给用户。
     *
     * 只在该有意义的变化时来（ZoomImageView 里按状态去重）：增强生效、GPU 回落、
     * 改档重判。刻意不为"每次翻页都没触发"发 toast —— 那会每翻一页响一次。
     */
    private fun onEnhanceStatus(s: SuperRes.EnhanceStatus) {
        if (s.level == SuperRes.LEVEL_OFF && !s.applied) return   // 关档：没什么要说的
        Feedback.info(this, "画质增强：${SuperRes.describe(s)}", 48)
    }

    // ================= 屏幕常亮开关 =================

    /**
     * 阅读时保持屏幕常亮。
     *
     * 原来是进阅读器就**写死** addFlags，没有开关。默认开（保持既有行为），
     * 但用户在设置里可以关 —— 常亮是耗电项，且看扫描书时经常想让它自己熄。
     */
    private fun applyKeepScreenOn() {
        if (Prefs.keepScreenOn(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun onPageLongPress() {
        // 跨章后"第几页"和"这本书的页数"都得按视口所在章算（边界 2）：
        // 用 session 的章会把别章的页数显示出来、书签也会加到别章去。
        val total = chapterPagesOf()
        if (total <= 0) return
        val key = chapterKeyOf() ?: return
        // 本页是否已有译文要读 manifest（文件 IO），不能在主线程做；
        // 有译文才加「本页译文对照」——没翻过的页点进去只会看到空面板。
        lifecycleScope.launch {
            // ★ 审核修正：这里原来用 `bookKeyOf`（书级，`源id|书名`）读，
            // 而译文一律按**章级** key 落盘（见 TranslateRunner.storeKey）。在线多章书上
            // 两者指向不同的目录 → 永远读到 null → 「本页译文对照」入口根本不出现。
            val translated = withContext(Dispatchers.IO) {
                runCatching { TranslateStore.load(this@ReaderActivity, key)[current] }
                    .getOrNull()
            }
            val isBookmarked = PageBookmarks.contains(this@ReaderActivity, key, current)
            val bookmarks = PageBookmarks.list(this@ReaderActivity, key)
            val items = ArrayList<Pair<String, () -> Unit>>()
            items += (if (isBookmarked) "取消本页书签" else "加入页级书签") to {
                val nowBookmarked = PageBookmarks.toggleAt(
                    this@ReaderActivity, key, current, currentPageFraction()
                )
                // 这里原来**没有**刷新工具栏按钮 —— 从长按菜单加书签后，
                // 顶栏图标要等翻页才变（看着像"没加上"）。补上。
                applyBookmarkState(nowBookmarked)
                Feedback.ok(
                    this@ReaderActivity,
                    if (nowBookmarked) "已收藏第 ${current + 1} 页" else "已取消第 ${current + 1} 页书签",
                    26,
                )
            }
            items += "书签列表（${bookmarks.size}）" to { showPageBookmarks(key, total) }
            items += "保存这一页" to { saveCurrentPage() }
            // AI 上色预览：AI 上色挂在「离线预增强」上、约束是充电，
            // 切完选项不插电什么都不会发生 —— 用户无从判断它能不能用。这里给个
            // 几十秒就能看到答案的入口，顺带把"为什么跳过"说清楚。
            // （原话是"4~5 秒"，那是桌面 CPU 的数字；真机 20~30 秒。）
            items += "AI 上色预览（这一页）" to { previewColorize() }
            items += "跳到第 N 页（共 $total 页）" to { askJumpToPage(total) }
            // R104：自动翻页（左右翻页定时翻页；间隔在「阅读设置 → 自动翻页间隔」里选）
            items += (if (autoTurnOn) "关闭自动翻页" else
                "自动翻页（${AutoPageTurn.labelOf(Prefs.autoPageTurnLevel(this@ReaderActivity))}）") to { toggleAutoPageTurn() }
            // R53 / C-05：原图对比（临时旁路画质增强，纯会话态；再点一次恢复）
            items += getString(
                if (compareOriginal) R.string.reader_menu_compare_off else R.string.reader_menu_compare_on
            ) to { toggleCompareOriginal() }
            // R52 / C-01：双页并排时可按章调整配对起点（某页起重新两页一组，落单末页独占一行）
            if (continuous && dualPage) {
                items += getString(R.string.reader_menu_pairing) to { showPairingDialog() }
            }
            // 章节目录已是底栏一级按钮（多章书），长按菜单不再重复挂入口
            items += "检查重复页" to { checkDuplicatePages() }
            // 整章翻译原来只藏在「长按翻译本页」里，而且是从**当前页**
            // 往后翻 —— 想翻整本得先手动回第 1 页，用户根本找不到（真机实测：
            // 问「整本翻译在哪点」）。这里补一个从第 1 页起的入口，
            // 放长按菜单里是因为工具栏已经排满 8 个按钮、加不下第九个。
            items += "翻译整本（第 1 页起）" to { confirmTranslateChapter(fromPage = 0) }
            // 本章译文导出/导入（PC 精修回传）。
            // 粒度是**章**——TranslateStore 本来就按章级 key 存，导整本书要拼多个 manifest，
            // 多一套拼装逻辑就多一处漂移。先做单章闭环，够 PC 精修一章回传一章。
            run {
                val ck = chapterKeyOf()
                if (ck != null) {
                    items += "导出本章译文（给 PC 精修）" to {
                        manifestIoKey = ck
                        exportManifestLauncher.launch("manifest-$ck.json")
                    }
                    items += "导入本章译文（PC 回传）" to {
                        manifestIoKey = ck
                        importManifestLauncher.launch("application/json")
                    }
                }
            }
            // **清除本书译文**。
            //
            // 加它的直接原因：同一页被反复重翻（实测第 17 页翻了 22 次），
            // OCR 每次的框有偏移，旧版合并只按位置判重 → 气泡从 13 涨到 30，
            // 页面上同一句中文叠了两三遍。光修合并逻辑清不掉**已经存进去**的脏数据，
            // 必须有个「重来一次」的入口。
            //
            // 同时删掉 task.json 断点，否则「清除后重翻」会被断点直接跳过。
            //
            // ★ 审核修正：原来只按**书级** key（`bookKeyOf` = `源id|书名`）清，
            // 而译文一律落在**章级** key 下（`TranslateRunner.storeKey`）。在线多章书上
            // 删的是个根本不存在的目录 → 提示「已清除 0 页」，脏数据一点没清、断点也没删。
            // 现在先把书级 key 反解成「这本书已落盘的各章 key」，再逐章清。
            run {
                val bk = bookKeyOf()
                if (bk != null) {
                    items += "清除本书译文（可重翻）" to {
                        androidx.appcompat.app.AlertDialog.Builder(this@ReaderActivity)
                            .setTitle("清除本书译文")
                            .setMessage(
                                // 实测坑：原来用 `session?.comic?.title`，
                                // 窗口模式下 session 指向**当前章**的缓存条目，标题是
                                // 「书名 · 第6话 终章」—— 用户在"清除本书译文"的确认框里
                                // 看到的是一个章名，会怀疑自己清错了范围。
                                // 书级 key 旁边的 `chBookName` 才是书名，取它。
                                "会删除《${chBookName.ifEmpty { session?.comic?.title ?: "" }}》全书已存的译文与渲染图，" +
                                    "并重置整本翻译的断点。\n\n原始漫画文件不受影响。"
                            )
                            .setPositiveButton("清除") { _, _ ->
                                // 窗口/当前章在主线程先取快照，进 IO 后不再触碰 Activity 状态
                                val windowKeys = pageWindow?.segments()?.map { it.key }.orEmpty()
                                val curKey = chapterKeyOf()
                                lifecycleScope.launch {
                                    val (pages, chapters) = withContext(Dispatchers.IO) {
                                        val keys = LinkedHashSet<String>()
                                        keys += TranslateStore.chapterKeysOfBook(this@ReaderActivity, bk)
                                        keys += windowKeys
                                        curKey?.let { keys += it }
                                        var clearedPages = 0
                                        for (k in keys) {
                                            clearedPages += runCatching {
                                                TranslateStore.load(this@ReaderActivity, k).size
                                            }.getOrDefault(0)
                                            runCatching { TranslateStore.clear(this@ReaderActivity, k) }
                                            runCatching {
                                                TranslateRunner.taskFile(this@ReaderActivity, k).delete()
                                            }
                                        }
                                        clearedPages to keys.size
                                    }
                                    recreate()
                                    Feedback.ok(
                                        this@ReaderActivity,
                                        if (chapters <= 1) "已清除 $pages 页译文与断点"
                                        else "已清除 $chapters 章 $pages 页译文与断点",
                                        40,
                                    )
                                }
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
            }
            // 切换云端配置。
            //
            // 典型用法是「在家用 Sakura，出门用 DeepSeek」—— 原来必须退出阅读器、
            // 进设置、改配置再回来，翻页中途根本不想这么折腾。挂到长按菜单后
            // 就地切，不动阅读位置。
            run {
                val list = Prefs.cloudProfiles(this@ReaderActivity)
                val curName = Prefs.activeCloudProfile(this@ReaderActivity)?.name
                items += "切换云端配置（${curName ?: "未配置"}）" to {
                    if (list.isEmpty()) {
                        Toast.makeText(this@ReaderActivity, "还没有云端配置，请去设置里添加", Toast.LENGTH_SHORT).show()
                    } else {
                        val activeIdx = Prefs.cloudProfileIndex(this@ReaderActivity)
                        val profileOptions = list.mapIndexed { i, p ->
                            UiKit.OptionRowData(
                                label = OptionDialogVisualSpec.cloudProfileLabel(p.name, p.model),
                                iconRes = R.drawable.ic_source,
                                selected = OptionDialogVisualSpec.cloudProfileSelected(i, activeIdx),
                            )
                        }
                        lateinit var cloudDlg: androidx.appcompat.app.AlertDialog
                        val cloudView = UiKit.optionCardView(this@ReaderActivity, profileOptions) { which ->
                            cloudDlg.dismiss()
                            Prefs.setCloudProfileIndex(this@ReaderActivity, which)
                            Prefs.setCloudLlmOn(this@ReaderActivity, true)
                            Toast.makeText(
                                this@ReaderActivity,
                                "已切换到「${list[which].name}」",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        cloudDlg = androidx.appcompat.app.AlertDialog.Builder(this@ReaderActivity)
                            .setTitle("切换云端配置")
                            .setView(cloudView)
                            .setNegativeButton("取消", null)
                            .create()
                        cloudDlg.show()
                        UiKit.padBottom(cloudView, this@ReaderActivity)
                    }
                }
            }
            if (translated != null) {
                // 逐条对照 + 术语命中 + 疑似专名。原来这套面板只在"没有 Adapter 的兜底
                // 路径"里弹得出来，正常阅读永远看不到；把它挂到长按菜单才真正可达。
                items += "本页译文对照 / 术语" to {
                    showTranslation(
                        translated.bubbles.map { it.text to (translated.zh[it.text] ?: "") },
                        translated.bubbles.map { it.text },
                        // 这里的第 3 个参数是**书级** key，给术语表用（术语表本来就是全书共用）；
                        // 译文读写用的是 storeKey = 章级。两者别混。
                        bookKeyOf(),
                        storeKey = chapterKeyOf(),
                        pageIndex = current,
                        bubbles = translated.bubbles,
                    )
                }
            }
            val menuOptions = items.map { (label, _) ->
                UiKit.OptionRowData(label = label, iconRes = readerLongPressIconRes(label))
            }
            lateinit var menu: androidx.appcompat.app.AlertDialog
            val optionView = UiKit.optionCardView(this@ReaderActivity, menuOptions) { which ->
                menu.dismiss()
                items[which].second()
            }
            menu = androidx.appcompat.app.AlertDialog.Builder(this@ReaderActivity)
                .setTitle("第 ${current + 1} / $total 页")
                .setView(optionView)
                .setNegativeButton("取消", null)
                .create()
            menu.show()
            UiKit.padBottom(optionView, this@ReaderActivity)
        }
    }

    private fun readerLongPressIconRes(label: String): Int =
        when (OptionDialogVisualSpec.longPressIconKey(label)) {
            OptionDialogVisualSpec.ICON_BOOKMARK_OFF -> R.drawable.ic_bookmark
            OptionDialogVisualSpec.ICON_BOOKMARK_ON -> R.drawable.ic_bookmark_on
            OptionDialogVisualSpec.ICON_SAVE -> R.drawable.ic_download
            OptionDialogVisualSpec.ICON_PALETTE -> R.drawable.ic_palette
            OptionDialogVisualSpec.ICON_JUMP -> R.drawable.ic_cross_page
            OptionDialogVisualSpec.ICON_PAUSE -> R.drawable.ic_pause
            OptionDialogVisualSpec.ICON_PLAY -> R.drawable.ic_play
            OptionDialogVisualSpec.ICON_EYE -> R.drawable.ic_eye
            OptionDialogVisualSpec.ICON_PAIRING -> R.drawable.ic_list
            OptionDialogVisualSpec.ICON_DUPLICATE -> R.drawable.ic_duplicate
            OptionDialogVisualSpec.ICON_TRANSLATE -> R.drawable.ic_translate
            OptionDialogVisualSpec.ICON_EXPORT -> R.drawable.ic_archive
            OptionDialogVisualSpec.ICON_IMPORT -> R.drawable.ic_folder
            OptionDialogVisualSpec.ICON_DELETE -> R.drawable.ic_delete
            OptionDialogVisualSpec.ICON_CLOUD -> R.drawable.ic_source
            OptionDialogVisualSpec.ICON_PROOFREAD -> R.drawable.ic_list
            else -> R.drawable.ic_more
        }

    // ================= AI 上色预览 =================

    /**
     * 长按菜单「AI 上色预览（这一页）」：当场跑一页，把结果贴给用户看。
     *
     * ## 为什么需要这个入口
     * AI 上色挂在「离线预增强」管线上，而那条管线的约束是**充电**
     * （`OfflineEnhanceWorker` 里 `setRequiresCharging(true)`）。切完
     * 「预增强方式 → AI 上色」如果不插电，**什么都不会发生，也没有任何进度提示** ——
     * 用户只能理解成"这个功能是坏的"。这个入口几十秒给答案（真机 20~30 s/页）。
     *
     * ## 行为
     * - 取**当前页的高清图**（[PageLoader.getForOcr]，与 OCR 同口径；比阅读缓存那版清楚）
     * - 后台跑 [ColorizeBackend.enhance]，期间显示**可取消**的进度框
     * - 成功弹结果 + 耗时；失败说清楚原因（彩页 / 空白 / 模型加载失败 / 推理失败）
     * - **不落盘**：纯预览。满意了再去设置里开离线预增强
     * - 传 `bookKey`：与正式上色走同一套跨页调色板，否则预览颜色和最终结果对不上
     *
     * ## 为什么用 `getForOcr` 而不是 `get`
     * `get` 返回的是 `LruCache` 里的图，**回收它会让翻页崩**；`getForOcr` 每次新建、
     * 所有权归调用方，用完自己 recycle。上色是"整页处理"，用高清版才看得出效果。
     */
    private fun previewColorize() {
        // 预览在途守卫：连点会并发两路 enhance（端侧重复解码、服务端排队），
        // 两路结果弹窗也会先后盖在一起。与整章翻译（chapterJob）/单页翻译同口径。
        if (colorizePreviewJob?.isActive == true) {
            Feedback.info(this, "正在上色预览中，请稍候", 24)
            return
        }
        // 跨章时 loader 要取当前章的那一个（与整章翻译同一口径，见 :1172）
        val l = chapterLoaders[currentChapter] ?: loader
        if (l == null) {
            Feedback.info(this, "还没打开页面", 26)
            return
        }
        val page = current
        val bk = bookKeyOf()
        val ctx = applicationContext
        // 上色后端不看档位，但 EnhanceRequest 要一个合法值：关档时按「增强」给
        val level = Prefs.superResLevel(this).let {
            if (it == SuperRes.LEVEL_OFF) SuperRes.LEVEL_ENHANCE else it
        }

        // 用哪个上色后端：默认端侧 `color`；用户在设置里选了 `server` 就走 PC。
        // ★ 不直接用 EnhanceBackends.current：那个在"没选过"时会兜底成 `cpu`（放大后端），
        // 而这个按钮的语义明确是"上色"，兜底成放大就完全不是一回事了。
        val cBackend: EnhanceBackend =
            if (Prefs.enhanceBackend(this) == ServerColorizeBackend.id) ServerColorizeBackend
            else ColorizeBackend
        val skipReason: () -> String? =
            if (cBackend === ServerColorizeBackend) ({ ServerColorizeBackend.lastSkipReason })
            else ({ ColorizeBackend.lastSkipReason })

        val progress = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("AI 上色预览")
            .setMessage(
                "正在上色第 ${page + 1} 页…\n\n" +
                    // 原来写「之后每页约 4~5 秒」—— 那是**桌面 CPU**
                    // 的数字，被当成手机上的承诺了。真机（Kirin 960）实测 20~30 秒，
                    // 而且这页如果是彩图，模型会重画一遍颜色（见 ColorizeBackend 的彩度闸）。
                    if (cBackend === ServerColorizeBackend)
                        "走 PC 服务端上色（1.7 GB 扩散模型 + 书内彩页参考条件）。\n" +
                            "PC 首次请求要加载模型，可能要 1~2 分钟；之后每页约 5 秒（看局域网）。"
                    else
                        "首次使用要先部署 61 MB 模型，可能要十几秒；之后每页约 20~30 秒（视机型而定）。"
            )
            .setNegativeButton("取消") { _, _ -> colorizePreviewJob?.cancel() }
            .setOnCancelListener { colorizePreviewJob?.cancel() }
            .create()
        progress.show()

        colorizePreviewJob = lifecycleScope.launch {
            val t0 = System.currentTimeMillis()
            var out: EnhanceOutput? = null
            // 在 IO 线程里**紧接着**读，避免别的线程（并发的离线任务）把它改掉
            var unsure = false
            try {
                out = withContext(Dispatchers.IO) {
                    val src = runCatching { l.getForOcr(page) }.getOrNull()
                        ?: return@withContext null
                    try {
                        cBackend.enhance(
                            ctx, src,
                            EnhanceRequest(
                                level = level,
                                gain = 1f,
                                maxPixels = SuperResRenderer.maxPixels(),
                                visible = null,
                                bookKey = bk,
                                // ★ 用户在阅读器里**专门为这一页**点的预览：彩度落在
                                // 模糊区（见 ColorizeBackend.GATE_MONO）时照样上色，
                                // 而不是像批量预增强那样保守跳过。
                                userAsked = true,
                                // 彩页基准色：漫画的封面（第 0 页）通常就是彩页。
                                // 只在本书第一次上色时被调用一次，之后走缓存。
                                // ★ 用 preview（低清抽样）而不是 getForOcr：
                                // 取基准色只做统计，低清够用；且与离线批量路径**同一口径**，
                                // 否则"谁先跑"会决定这本书用哪个基准色。
                                // ★ skip = 重试窗口递进（0 → 8 → 16…）：load 回调拿到的是
                                // **绝对页号**，直接传给 preview 即可。
                                refProvider = { skip ->
                                    com.dsh.comic.color.PaletteStore.refStatsFromPages(
                                        com.dsh.comic.color.PaletteStore.REF_PAGES,
                                        skip,
                                    ) { i -> l.preview(i) }
                                },
                                // 服务端上色要参考页**原图**（PC 侧编码进扩散条件，准则一）。
                                // 判据与上面同一个 refStatsFrom，不会出现"基准色取自这页、
                                // 参考图取自那页"的错位。位图归 previewCache，后端只读不回收。
                                refPageProvider = { skip ->
                                    com.dsh.comic.color.PaletteStore.refPageFromPages(
                                        com.dsh.comic.color.PaletteStore.REF_PAGES,
                                        skip,
                                    ) { i -> l.preview(i) }
                                },
                            )
                        ).also {
                            unsure = (cBackend === ColorizeBackend) && ColorizeBackend.lastChromaUnsure
                        }
                    } finally {
                        // getForOcr 的所有权归调用方：不回收就是每次预览漏一张 2000 长边的图
                        if (!src.isRecycled) src.recycle()
                    }
                }
            } catch (c: CancellationException) {
                // 用户点了取消：finally 里收掉进度框，这里不再弹任何东西
                throw c
            } finally {
                runCatching { if (progress.isShowing) progress.dismiss() }
                // 结束即清引用：不在 Activity 上长期挂着已完成的 Job
                colorizePreviewJob = null
            }
            val ms = System.currentTimeMillis() - t0
            if (isFinishing || isDestroyed) {
                out?.bitmap?.recycle()
                return@launch
            }
            if (out == null) {
                showColorizeSkip(
                    skipReason() ?: "上色没有产出（原因未知，看日志 Colorize）"
                )
            } else {
                showColorizeResult(out.bitmap, ms, unsure)
            }
        }
    }

    /**
     * 预览成功：把上色后的整页贴出来，标题带耗时。
     *
     * @param unsure 这页的彩度落在模糊区（可能是淡彩页，也可能是黑白页夹着彩色小字）。
     * 此时照样上色了，但必须**说一句** —— 否则用户会以为原页本来就是黑的，
     * 而实际可能是模型把一页淡彩重画了一遍。
     */
    private fun showColorizeResult(bmp: Bitmap, ms: Long, unsure: Boolean) {
        val dm = resources.displayMetrics
        // 图片高度 = 屏幕高 − 标题/最长说明/按钮/边距预留，再压到 70% 上限。
        // 预留拆分（最差情况 = unsure 长说明）：标题栏 ≈40dp，说明最多 5 行 ×20dp
        // ≈100dp，按钮行 ≈48dp，对话框上下边距 ≈24dp，合计 ≈212dp，取 220dp 留余量。
        // 旧实现固定给图片 70% 屏高，加上标题/文案/按钮后横屏 720p 会把「知道了」
        // 挤出屏幕；按剩余空间算才能横竖屏都保住按钮。
        val reserved = UiKit.dp(this, 220)
        val maxH = minOf(
            (dm.heightPixels - reserved).coerceAtLeast(0),
            (dm.heightPixels * 0.70f).toInt(),
        )
        val iv = android.widget.ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF000000.toInt())   // 黑底，才看得出页的边界
            // 装饰缩略图：页码信息由面板里紧挨着它的文字承担
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val wrap = android.widget.FrameLayout(this).apply {
            setPadding(
                UiKit.dp(this@ReaderActivity, 6), UiKit.dp(this@ReaderActivity, 6),
                UiKit.dp(this@ReaderActivity, 6), 0,
            )
            addView(
                iv,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT, maxH
                )
            )
        }
        val d = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("AI 上色 · %.1f 秒".format(ms / 1000f))
            .setMessage(
                (if (unsure) {
                    "⚠ 这页可能本来就有少量颜色（彩度落在模糊区间）。你是主动点的预览，" +
                        "所以照做了 —— 如果它原本是淡彩页，这里的颜色是被模型重画的。\n\n"
                } else "") +
                    "满意的话：设置 → 离线预增强 → 预增强方式 → AI 上色，插电后会整本处理。\n" +
                    "预览不落盘；正式上色会做全书色彩统一，颜色可能略有差异。"
            )
            .setView(wrap)
            .setPositiveButton("知道了", null)
            .create()
        // 全尺寸 ARGB ≈ 8 MB，关掉就还，别等 GC
        d.setOnDismissListener { runCatching { if (!bmp.isRecycled) bmp.recycle() } }
        d.show()
    }

    /** 预览没出结果：说清楚是"正常跳过"还是"真坏了" —— 这两种必须能分开。 */
    private fun showColorizeSkip(reason: String) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("这一页没有上色")
            .setMessage(
                "$reason\n\n" +
                    "AI 上色只处理黑白页：已经是彩色的页、几乎空白的页会被跳过 —— " +
                    "模型会在彩色页上二次上色（实测会把条漫显著改色），所以彩页必须跳过。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    /**
     * R48 / C-03：当前页的页内偏移比例（条漫有效；短页 / 翻页模式恒为 0）。
     * 口径与 [savePageOffset] 一致：首可见项顶边相对列表顶部的位移 ÷ 该页高度。
     */
    private fun currentPageFraction(): Float {
        if (!continuous || !::vscroll.isInitialized) return 0f
        val lm = vscroll.layoutManager as? LinearLayoutManager ?: return 0f
        val pos = lm.findFirstVisibleItemPosition()
        if (pos < 0) return 0f
        val v = lm.findViewByPosition(pos) ?: return 0f
        val h = v.height
        if (!PageProgress.isMeaningful(h, resources.displayMetrics.heightPixels)) return 0f
        return PageProgress.ratioFor(v.top - vscroll.paddingTop, h)
    }

    /** 当前书的页级书签列表：点条目跳转（携带页内比例），清空操作有二次确认。 */
    private fun showPageBookmarks(comicKey: String, total: Int) {
        val entries = PageBookmarks.entries(this, comicKey).filter { it.page in 0 until total }
        if (entries.isEmpty()) {
            Feedback.info(this, "这本书还没有书签：长按页面即可添加", 26)
            return
        }
        val currentPage = current
        val bmOptions = entries.map { e ->
            val isCur = OptionDialogVisualSpec.isCurrentBookmark(e.page, currentPage)
            UiKit.OptionRowData(
                label = OptionDialogVisualSpec.bookmarkLabel(e.page, e.fraction, currentPage),
                iconRes = if (isCur) R.drawable.ic_bookmark_on else R.drawable.ic_bookmark,
                selected = isCur,
            )
        }
        lateinit var bmDlg: androidx.appcompat.app.AlertDialog
        val bmView = UiKit.optionCardView(this, bmOptions) { which ->
            bmDlg.dismiss()
            val e = entries[which]
            // goTo 的 ratio 直接驱动 scrollToPositionWithOffset；条漫回到页内该屏位置
            goTo(e.page, e.fraction)
        }
        bmDlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("页级书签 · ${entries.size} 个")
            .setView(bmView)
            .setNeutralButton("清空书签") { _, _ ->
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("清空本书书签？")
                    .setMessage("将删除 ${entries.size} 个页级书签；阅读进度和漫画文件不受影响。")
                    .setPositiveButton("清空") { _, _ ->
                        PageBookmarks.clear(this, comicKey)
                        Feedback.ok(this, "本书书签已清空", 26)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .create()
        bmDlg.show()
        UiKit.padBottom(bmView, this)
    }

    /**
     * 检查本书的重复页（页级去重，P1-⑬ 的补完）。
     *
     * 为什么**手动触发**而不是打开书就自动跑：这要逐页解码算指纹，
     * 一本 40 页的漫画约 1~3 秒、上百页的书更久；而绝大多数书并没有重复页，
     * 不该让每次翻书都付这个代价。
     *
     * 也**刻意不做"自动跳过重复页"**：页号被进度/书签/预加载/双页配对依赖
     * 在阅读链路上偷跳页
     * 会让页码与用户认知错位。这里只报告，处理与否交给用户。
     */
    private fun checkDuplicatePages() {
        // 按视口所在章检查：跨章后拿最初那一章的 session，会把另一章查一遍
        // （页数对不上时还会漏查），用户看到的结果和他正在读的章无关。
        val s = chapterSessionOf() ?: return
        val n = s.pageCount
        if (n < 2) {
            Feedback.info(this, "只有 1 页，不用检查", 26)
            return
        }
        val loader = Feedback.loading(this, "正在检查重复页… 0/$n")
        lifecycleScope.launch {
            val groups = withContext(Dispatchers.IO) {
                runCatching {
                    val hashes = PageHasher.hashes(s) { done, total ->
                        // 回调在 IO 线程；节流到每 4 页刷一次，别把主线程消息队列塞满
                        if (done % 4 == 0 || done == total) {
                            runOnUiThread { loader.setText("正在检查重复页… $done/$total") }
                        }
                    }
                    PageDedup.findDuplicates(hashes)
                }.getOrNull()
            }
            loader.dismiss()
            if (groups == null) {
                Feedback.err(this@ReaderActivity, "检查失败（可能有页面读不出来）", 26)
                return@launch
            }
            if (groups.isEmpty()) {
                Feedback.ok(this@ReaderActivity, "没有发现重复页", 26)
                return@launch
            }
            showDuplicateReport(groups)
        }
    }

    /** 重复页报告：点任意一行跳到该组的"保留页"，方便用户自己核对。 */
    private fun showDuplicateReport(groups: List<PageDedup.Group>) {
        val items = groups.map { PageDedup.describe(it) }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(PageDedup.title(groups))
            .setItems(items) { _, which -> gotoPage(groups[which].keep) }
            .setNegativeButton("关闭", null)
            .show()
        Feedback.info(this, PageDedup.summary(groups), 26)
    }

    /** 保存当前页到相册（或应用目录） */
    private fun saveCurrentPage() {
        // 跨章后必须存**视口所在章**的那一页：用 [session]（最初打开那一章）
        // 会把第 1 章的图存下来，而用户看到的是第 2 章 —— 存错文件，最坑的一种。
        val s = chapterSessionOf() ?: return
        val idx = current.coerceIn(0, (s.pageCount - 1).coerceAtLeast(0))
        val title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        val loader = Feedback.loading(this, "正在保存…")
        lifecycleScope.launch {
            val where = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes: ByteArray? = if (s.isPdf) {
                        // PDF 没有原始字节：按屏宽渲染后压成 JPEG
                        val w = resources.displayMetrics.widthPixels.coerceAtLeast(1)
                        s.renderPdf(idx, w)?.let { bmp ->
                            val b = PageSave.bitmapToJpeg(bmp)
                            bmp.recycle()
                            b
                        }
                    } else {
                        s.imageBytes(idx)
                    }
                    val raw = bytes ?: return@runCatching null
                    // 扩展名/MIME 按真实字节判：原始页可能是 PNG / WebP / GIF，固定写 .jpg 会让
                    // 相册按 JPEG 解码失败；PDF 渲染出来的是 JPEG，保持 jpg。
                    val ext = if (s.isPdf) "jpg" else PageSave.sniffExt(raw)
                    val name = PageSave.fileName(title, idx + 1, s.pageCount, ext)
                    PageSave.save(this@ReaderActivity, raw, name, PageSave.mimeOf(ext))
                }.getOrNull()
            }
            loader.dismiss()
            if (where == null) Feedback.err(this@ReaderActivity, "保存失败（可能没有可写空间）", 26)
            else Feedback.ok(this@ReaderActivity, "已保存到 $where", 26)
        }
    }

    /** 跳到第 N 页 */
    private fun askJumpToPage(total: Int) {
        val ctx = this@ReaderActivity
        val initialPage = if (total >= 1) (current.toLong() + 1L).coerceIn(1L, total.toLong()).toInt() else 1

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_page))
            setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 6), UiKit.dp(ctx, 20), UiKit.dp(ctx, 12))
        }

        root.addView(UiKit.text(ctx, PageJumpVisualSpec.currentPageLabel(current, total), 13f, UiKit.cValue(ctx)).apply {
            setPadding(UiKit.dp(ctx, 2), 0, UiKit.dp(ctx, 2), 0)
        })

        val input = android.widget.EditText(ctx).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = null
            textSize = PageJumpVisualSpec.INPUT_SP
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.cTitle(ctx))
            gravity = Gravity.CENTER
            maxLines = 1
            setText(initialPage.toString())
            setSelectAllOnFocus(true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(ctx, 8)
                marginEnd = UiKit.dp(ctx, 8)
            }
        }
        input.setOnClickListener { input.error = null }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (input.error != null) input.error = null
            }
        })

        val fieldCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_field_card)
            UiKit.roundedOutline(this, UiKit.dp(ctx, PageJumpVisualSpec.FIELD_CARD_RADIUS_DP).toFloat())
            setPadding(UiKit.dp(ctx, 16), UiKit.dp(ctx, 12), UiKit.dp(ctx, 16), UiKit.dp(ctx, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(ctx, PageJumpVisualSpec.CARD_GAP_DP) }
        }
        fieldCard.addView(UiKit.text(ctx, "第", 15f, UiKit.cValue(ctx)))
        fieldCard.addView(input)
        fieldCard.addView(UiKit.text(ctx, "页", 15f, UiKit.cValue(ctx)))
        fieldCard.addView(UiKit.text(ctx, PageJumpVisualSpec.totalSuffix(total), 13f, UiKit.cValue(ctx)).apply {
            alpha = 0.85f
            setPadding(UiKit.dp(ctx, 6), 0, 0, 0)
        })
        root.addView(fieldCard)

        fun fillAndSelect(page: Int) {
            input.error = null
            input.setText(page.toString())
            input.requestFocus()
            input.selectAll()
        }

        fun capsuleRow(items: List<Pair<String, () -> Unit>>, topMarginDp: Int): LinearLayout {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiKit.dp(ctx, topMarginDp) }
            }
            items.forEachIndexed { index, pair ->
                row.addView(UiKit.text(ctx, pair.first, 12.5f, UiKit.cTitle(ctx)).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    background = ContextCompat.getDrawable(ctx, R.drawable.bg_chip)
                    UiKit.roundedOutline(this, UiKit.dp(ctx, PageJumpVisualSpec.PILL_RADIUS_DP).toFloat())
                    setPadding(UiKit.dp(ctx, 4), UiKit.dp(ctx, 8), UiKit.dp(ctx, 4), UiKit.dp(ctx, 8))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { pair.second() }
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        if (index > 0) marginStart = UiKit.dp(ctx, 3)
                        if (index < items.size - 1) marginEnd = UiKit.dp(ctx, 3)
                    }
                })
            }
            return row
        }

        val quickTargets = PageJumpVisualSpec.quickTargets(total)
        if (quickTargets.isNotEmpty()) {
            val items = quickTargets.map { t: PageJumpVisualSpec.QuickTarget ->
                Pair<String, () -> Unit>(t.label, { fillAndSelect(t.page) })
            }
            root.addView(capsuleRow(items, PageJumpVisualSpec.CARD_GAP_DP))
        }

        val steps = PageJumpVisualSpec.stepSteps(total)
        if (steps.isNotEmpty()) {
            val items = steps.map { s ->
                val label = if (s > 0) "+$s" else s.toString()
                Pair<String, () -> Unit>(label, {
                    val next = PageJumpVisualSpec.stepPage(input.text.toString(), current, s, total)
                    fillAndSelect(next)
                })
            }
            root.addView(capsuleRow(items, 8))
        }

        val dlg = androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("跳到第几页")
            .setView(root)
            .setPositiveButton("跳转", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = PageJumpVisualSpec.parsePage(input.text.toString(), total)
                if (n == null) {
                    input.error = "请输入 1 - $total 之间的页码"
                    Feedback.err(this@ReaderActivity, "请输入 1 - $total 之间的页码", 24)
                } else {
                    dlg.dismiss()
                    gotoPage(n - 1)
                }
            }
        }
        dlg.show()
        UiKit.padBottom(root, ctx)
        input.requestFocus()
        input.selectAll()
    }

    /** 跳到指定页（自动适配连续滚动 / 左右翻页两种模式） */
    private fun gotoPage(index: Int) {
        val i = index.coerceIn(0, (chapterPagesOf() - 1).coerceAtLeast(0))
        current = i
        if (continuous) {
            // 窗口模式下槽位 ≠ 页号：直接拿页号当位置会整体差一页
            vscroll.scrollToPosition(slotOfPage(i))
        } else {
            pager.setCurrentItem(i, false)
        }
        onPositionChanged()
        if (barsShown) updateBarVisibility()
    }

    /** 翻页前先消耗纵切段位 */
    private fun tapNext() { if (!advanceSlice(true)) nextPage() }
    private fun tapPrev() { if (!advanceSlice(false)) prevPage() }

    /** 到头/到尾时给一句提示：静默无反应最容易被当成"坏了" */
    private fun edgeHint(first: Boolean) {
        if (!barsShown) {
            // R7：末页且过渡卡已弹出时不再补一句"已经是最后一页了"——卡本身就写着"已读完"，
            // 两句话叠着出现像出了两次错。
            if (!first && chapterCard?.visibility == View.VISIBLE) return
            // 只在工具栏隐藏（沉浸阅读）时提示，避免跟工具栏文字打架
            Feedback.info(this, if (first) "已经是第一页了" else "已经是最后一页了", bottomMarginDp = 70)
        }
    }

    /**
     * 左/右缘上下滑动：左边调**屏幕亮度**，右边给一句提示。
     * 覆盖值只作用于本 Activity 的窗口，不改系统亮度；调节结果退出阅读后保留，
     * 下次进入继续生效（跟随系统的 -1 不落有效亮度，见 [Prefs.readerBrightnessOverride]）。
     */
    private fun onEdgeDrag(side: Int, dy: Float) {
        if (side != -1) return       // 只做左缘调亮度；右缘保留（将来放音量）
        if (!slideBrightness) return
        // 系统当前亮度（0..255）；读失败/越权返回 null，由纯函数兜底半亮
        val systemPct = runCatching {
            val raw = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            if (raw >= 0) ReaderBrightness.pctFromSystemBrightness(raw) else null
        }.getOrNull()
        val cur = if (brightnessOverride < 0f) {
            // 还没覆盖过：优先窗口当前亮度，其次系统当前亮度，都拿不到再回退半亮
            ReaderBrightness.initialBrightness(window.attributes.screenBrightness, systemPct)
        } else brightnessOverride
        val next = ReaderBrightness.step(cur, dy)
        brightnessOverride = next
        val lp = window.attributes
        lp.screenBrightness = next
        window.attributes = lp
        showBrightnessHint(next)
    }

    /** R117：显示亮度浮层并重置 900ms 自动隐藏计时（连续拖动期间常亮，停手后收起）。 */
    private fun showBrightnessHint(value: Float) {
        val hint = brightnessHint ?: return
        uiHandler.removeCallbacks(hideBrightnessHint)
        hint.text = ReaderBrightness.indicatorText(value)
        hint.visibility = View.VISIBLE
        uiHandler.postDelayed(hideBrightnessHint, ReaderBrightness.INDICATOR_AUTO_HIDE_MS)
    }

    /** R117：滑杆手动设定亮度，立即作用于窗口并落盘（不逐帧写盘的路径只用于边缘拖动）。 */
    private fun applyManualBrightness(pct: Int) {
        brightnessOverride = ReaderBrightness.floatFromPct(pct)
        val lp = window.attributes
        lp.screenBrightness = brightnessOverride
        window.attributes = lp
        Prefs.setReaderBrightnessOverride(this, ReaderBrightness.percentOf(brightnessOverride))
    }

    /** R117：清窗口覆盖 + 清持久化覆盖，恢复跟随系统。 */
    private fun applyFollowSystemBrightness() {
        applyFollowSystemBrightnessWindowOnly()
        Prefs.setReaderBrightnessOverride(this, ReaderBrightness.FOLLOW_SYSTEM)
        Feedback.info(this, "已恢复跟随系统亮度", bottomMarginDp = 70)
    }

    private fun applyFollowSystemBrightnessWindowOnly() {
        brightnessOverride = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val lp = window.attributes
        lp.screenBrightness = brightnessOverride
        window.attributes = lp
    }

    /**
     * 音量键翻页。开启后音量键不再调音量，改成上一页/下一页。
     * 关闭时返回 false，走系统默认音量行为。
     *
     * R69 / C-09：
     * - 弹窗（菜单 / 设置 / 目录 / 书签 / 长按菜单…）打开时阅读页窗口失焦，此时不翻页、也不拦截音量键；
     * - 外接键盘 / DPad 映射：左·上·PageUp = 上一页，右·下·PageDown·空格 = 下一页（纯判定在 [VolumeKeyAction]）。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val modalOpen = !windowHasFocus
        if (volKeyPage && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (modalOpen) return false
            if (event?.repeatCount ?: 0 == 0) {
                // 章内翻页；到本章头/尾且用户开了「到章末跳章」时，顺势跳到上/下一章
                // （判定在 [VolumeKeyAction]，纯逻辑有单测）
                val nav = ChapterNav.nav(chList, navIdxNow())
                when (
                    VolumeKeyAction.resolve(
                        volumeUp = keyCode == KeyEvent.KEYCODE_VOLUME_UP,
                        atFirstPage = current <= 0,
                        atLastPage = current >= viewportPages() - 1,
                        hasPrevChapter = nav.prev != null,
                        hasNextChapter = nav.next != null,
                        chapterJump = Prefs.volKeyChapter(this),
                    )
                ) {
                    VolumeKeyAction.Act.PREV_PAGE -> prevPage()
                    VolumeKeyAction.Act.NEXT_PAGE -> nextPage()
                    VolumeKeyAction.Act.PREV_CHAPTER -> goChapter(false)
                    VolumeKeyAction.Act.NEXT_CHAPTER -> goChapter(true)
                    VolumeKeyAction.Act.IGNORE -> Unit
                }
            }
            return true
        }
        if (VolumeKeyAction.isNavKey(keyCode)) {
            when (VolumeKeyAction.resolveNavKey(keyCode, modalOpen, repeat = (event?.repeatCount ?: 0) > 0)) {
                VolumeKeyAction.NavAct.PREV_PAGE -> prevPage()
                VolumeKeyAction.NavAct.NEXT_PAGE -> nextPage()
                VolumeKeyAction.NavAct.NONE -> if (modalOpen) return false
            }
            // 弹窗打开时不消费（让给弹窗），其余（已翻页 / 连发忽略）都消费掉，免得 DPad 把焦点移走
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // R69 / C-09：弹窗窗口抢走焦点 → false；关闭回到阅读页 → true
        windowHasFocus = hasFocus
        // R119：弹窗/菜单抢焦点时挂起自动翻页计时；焦点回归后重新按完整间隔计时（不在对话框背后偷翻页）
        if (::pager.isInitialized) {
            if (AutoPageTurn.shouldResumeOnFocus(autoTurnOn, Prefs.autoPageTurnLevel(this), continuous, hasFocus)) {
                scheduleAutoTurn()
            } else if (!hasFocus && autoTurnOn) {
                pager.removeCallbacks(autoTurnTick)
            }
        }
    }

    /**
     * R119：返回键分层退出（参考 Mihon / Komikku「先收面板再退出」交互口径，独立实现）：
     * 工具栏展开先收工具栏 → 自动翻页中先停自动翻页 → 画面放大先还原缩放 → 都清空才退出阅读器。
     * 不引 androidx.activity（同 `OnlineActivity` 说明），继续覆写 `onBackPressed`。
     */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (!windowHasFocus) {
            super.onBackPressed()
            return
        }
        var zoomed = false
        eachPageImage { if (it.isZoomed) zoomed = true }
        when (ReaderBackPolicy.resolve(barsShown, autoTurnOn, zoomed)) {
            ReaderBackPolicy.Act.CLOSE_BARS -> {
                barsShown = false
                updateBarVisibility()
            }
            ReaderBackPolicy.Act.STOP_AUTO_TURN -> {
                stopAutoTurn(null)
                Feedback.info(this, "已停止自动翻页", bottomMarginDp = 50)
            }
            ReaderBackPolicy.Act.RESET_ZOOM -> {
                eachPageImage { if (it.isZoomed) it.resetToFit() }
                Feedback.info(this, "已还原画面缩放", bottomMarginDp = 50)
            }
            ReaderBackPolicy.Act.EXIT -> super.onBackPressed()
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (volKeyPage && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun nextPage() {
        // 窗口模式下各章页数不同：用入口章 pageCount 判章末会越界或误判（跨章后翻不动/翻过头）
        if (current < viewportPages() - 1) goTo(current + 1) else edgeHint(first = false)
    }

    private fun prevPage() {
        if (current > 0) goTo(current - 1) else edgeHint(first = true)
    }

    /**
     * 纵切时，一「页」内部还能分几段。翻页前先看当前页的段位：
     * - 还有下一段 → 只切段（不翻页），返回 true
     * - 已在末段 / 没开纵切 → 返回 false，交给正常翻页
     * 这样条漫那种超长图就能一段段看，而不是整页缩成细线。
     */
    private fun advanceSlice(forward: Boolean): Boolean {
        val iv: ZoomImageView? = if (continuous) {
            (vscroll.layoutManager as? LinearLayoutManager)
                ?.findViewByPosition(slotOfPage(current))
                ?.findViewById(R.id.page)
        } else {
            // ViewPager2 会同时留着相邻页（offscreenPageLimit=1），
            // getChildAt(0) 不一定是当前页，必须按「哪个 child 挂的是 current 页」来找。
            findPagerViewFor(current)
        }
        if (iv == null || iv.sliceSegments <= 1) return false
        return if (forward) iv.nextSlice() else iv.prevSlice()
    }

    /** 在 ViewPager2 内部 RecyclerView 里找到承载第 [position] 页的那个 page 视图 */
    private fun findPagerViewFor(position: Int): ZoomImageView? {
        val rv = (0 until pager.childCount).map { pager.getChildAt(it) }
            .filterIsInstance<RecyclerView>().firstOrNull() ?: return null
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val holder = rv.getChildViewHolder(child)
            if (holder.bindingAdapterPosition == position ||
                holder.absoluteAdapterPosition == position
            ) {
                child.findViewById<ZoomImageView>(R.id.page)?.let { return it }
            }
        }
        return null
    }

    /**
     * 挂接系统栏 inset 监听，显式消费 statusBars / navigationBars inset。
     *
     * NPE 兜底（沿用 [UiKit.padBottom] 教训）：首帧 `rootWindowInsets` 可能为 null，
     * 此时不能直接 `WindowInsetsCompat.toWindowInsetsCompat(null)`（内部 checkNotNull
     * 抛 NPE）。取不到就等首次全局布局再补一次，补一次即摘监听。
     */
    private fun attachReaderBarInsets() {
        val listener = View.OnApplyWindowInsetsListener { _, insets ->
            applyReaderBarInsets(WindowInsetsCompat.toWindowInsetsCompat(insets))
            insets
        }
        topBar.setOnApplyWindowInsetsListener(listener)
        bottomBar.setOnApplyWindowInsetsListener(listener)

        if (topBar.rootWindowInsets == null) {
            val vto = topBar.viewTreeObserver
            vto?.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    topBar.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    val raw = topBar.rootWindowInsets ?: return
                    applyReaderBarInsets(WindowInsetsCompat.toWindowInsetsCompat(raw))
                }
            })
        }
        window.decorView.requestApplyInsets()
    }

    /**
     * 按最近一次拿到的系统栏 inset 重算顶/底栏 padding（纯计算见 [ReaderBarInsets]）。
     *
     * insets 取不到（首帧未分发）时安静返回，不动现有 padding —— 避免叠出凭空空白；
     * 等首帧布局回调或下一次 inset 分发再补。
     */
    private fun applyReaderBarInsets(insets: WindowInsetsCompat?) {
        val ins = insets ?: lastBarInsets ?: return
        lastBarInsets = ins
        val statusTop = ins.getInsets(WindowInsetsCompat.Type.statusBars()).top
        val navBottom = ins.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        val pads = ReaderBarInsets.paddings(
            statusTop = statusTop,
            navBottom = navBottom,
            barsShown = barsShown,
            baseTopPadPx = UiKit.dp(this, 8),
            baseBottomPadPx = UiKit.dp(this, 4),
        )
        topBar.setPadding(
            topBar.paddingLeft, pads.topBarTop, topBar.paddingRight, topBar.paddingBottom,
        )
        bottomBar.setPadding(
            bottomBar.paddingLeft, bottomBar.paddingTop, bottomBar.paddingRight, pads.bottomBarBottom,
        )
    }

    /**
     * 进度滑块 thumb：视觉圆点 20dp（不要过大）；触控目标由 48dp 高的控件高度兜底
     * （布局 `seek` 用 `touch_min`）。椭圆在源码内画，避免额外 drawable 资源。
     */
    private fun setupSeekThumb() {
        val thumbSize = UiKit.dp(this, 20)
        val thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@ReaderActivity, R.color.reader_thumb))
            setSize(thumbSize, thumbSize)
        }
        seek.thumb = thumb
    }

    private fun updateBarVisibility() {
        topBar.visibility = if (barsShown) View.VISIBLE else View.GONE
        bottomBar.visibility = if (barsShown) View.VISIBLE else View.GONE
        // 常驻页码：只在工具栏收起时显示（工具栏在时底部已有 page_info，避免重复出现）。
        // 仍然受「显示指示栏」开关约束——不想看页码的用户可以关掉。
        // R81 / C-12：开启阅读信息浮层且含页码时由浮层统一显示，隐藏旧的常驻页码避免重复
        val infoActive = Prefs.readerInfoConfig(this).active()
        pageOverlay.visibility =
            if (!barsShown && Prefs.showIndicator(this) && !infoActive) View.VISIBLE else View.GONE
        updateReaderInfoContent()
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        // 「显示状态栏」开启时，即使沉浸阅读也保留系统状态栏
        val wantStatusBar = barsShown || Prefs.showStatusBar(this)
        if (wantStatusBar) {
            // 主题 Theme.Comic.Reader 带 windowFullscreen（保证首帧就是全屏，进入时不闪），
            // 它会给窗口打上 FLAG_FULLSCREEN。只 show(systemBars) 不够：状态栏是出来了，
            // 但窗口仍是全屏内容模式、content 从 y=0 开始 —— 顶栏被状态栏压住
            // （MuMu 模拟器实测：标题「fourkoma」与状态栏时间重叠）。
            // 显示状态栏时必须把 FLAG_FULLSCREEN 清掉，让布局给状态栏让位。
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            ctrl.show(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        } else {
            // 沉浸阅读：重新挂回 FLAG_FULLSCREEN，保证内容区铺满到屏幕边（不留状态栏黑条）
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // 边到边：DecorView 不再自动 fit 系统栏，顶/底栏避让由 [applyReaderBarInsets]
        // 把 statusBars / navigationBars inset 算进两栏自己的 padding。沉浸 ↔ 状态栏
        // 可见切换后强制重发一次 insets，并按当前 barsShown 重放避让；幂等 —— 同一状态
        // 重复调用不会叠加 padding。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.decorView.requestApplyInsets()
        applyReaderBarInsets(lastBarInsets)

        // 菜单自动收起：每次刷新都重新计时；隐藏状态立即取消（见 [autoHideBars]）
        window.decorView.removeCallbacks(autoHideBars)
        val hideSec = Prefs.menuAutoHideSec(this)
        if (barsShown && hideSec > 0) {
            window.decorView.postDelayed(autoHideBars, hideSec * 1000L)
        }
    }

    /**
     * R77 / C-06：阅读页在 manifest 里自处理 orientation|screenSize（旋转不重建 Activity）。
     * AUTO 布局按屏宽判定 —— 旋转 / 折叠屏展开后屏宽跨过（或跌回）阈值时要重算并排并重排，
     * 否则会停在旧布局上（该双不双 / 该单不单）。用户锁了方向时该回调也会按新配置触发。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val want = PageLayout.dualInMode(
            Prefs.pageLayout(this), continuous, newConfig.screenWidthDp
        )
        if (want != dualPage) {
            dualPage = want
            applyDual()
            syncWindow()
            adapter.notifyDataSetChanged()
        }
    }

    override fun onResume() {
        super.onResume()
        // 回到前台开始计阅读时长（配合 onPause 结算，精确到秒）
        markReadingStart()
        updateReaderInfoContent()
        scheduleInfoTick()
        // 从设置页回来：页面里只落 Prefs，这里统一重新应用（未改动时零开销）
        if (ReaderPrefsActivity.consumeDirty()) applyReaderSettings()
        val s = session ?: return
        if (ShelfMeta.isPrivate(this, s.comic.key) && !PrivateShelfLock.isUnlocked()) {
            // App 进入后台后会锁私密库；若用户回到了仍存活的私密阅读页，不继续露内容。
            finish()
        }
    }

    /**
     * 进程重建前把内存现场写进 Bundle：书 key / 章 / 页 / 页内比例。
     * 这一层只活过 Activity 重建，不落盘；onPause 的落盘兜底照旧。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val bk = bookKeyOf() ?: return
        val ratio = chapterKeyOf()?.let { Prefs.pageOffset(this, it) } ?: 0f
        val scene = ReaderScene(bk, currentChapter, current, ratio)
        outState.putString(KEY_SCENE, scene.encode())
    }

    override fun onStop() {
        super.onStop()
        // R50 / C-04：退后台释放增强缓存里的远端结果 —— 只留当前屏与相邻槽位（回前台大概率马上要用的那几页）
        val lm = vscroll.layoutManager as? LinearLayoutManager
        val first = lm?.findFirstVisibleItemPosition() ?: -1
        val last = lm?.findLastVisibleItemPosition() ?: -1
        val slots = if (first >= 0 && last >= first) {
            (first..last).flatMap { listOf(it - 1, it, it + 1) }.toSet()
        } else {
            setOf(current - 1, current, current + 1)
        }
        val prefixes = slots.mapNotNull { runCatching { adapter.superResPrefixForPosition(it) }.getOrNull() }
        val evicted = runCatching { SuperResCache.retainPrefixes(prefixes) }.getOrDefault(0)
        android.util.Log.i("SuperRes", "退后台裁剪增强缓存: 保留前缀=${prefixes.size} 逐出=$evicted")
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(infoTicker)
        // 离开前台先把本段阅读时长结算掉（不足 10 秒的碎段不再丢）
        flushReading()
        readSinceAt = 0L
        stopAutoScroll(null)
        stopAutoTurn(null)
        // 自动收起计时不留到后台（回前台时若仍显示工具栏，用户操作会重新触发刷新）
        window.decorView.removeCallbacks(autoHideBars)
        // 翻页即"最后阅读时间"：跨设备同步按这个时间戳比谁新，
        // 只在打开书时写的话，"在 A 机读到 50 页"会被"在 B 机刚打开"比下去（P2-⑯）
        //
        // 同样按**视口所在章**写。用 session.comic.key 的话，
        // 跨章后切后台会把第 2 章的页号记到第 1 章账上（onPositionChanged 已在对的
        // 键上写过，这里再按错键覆盖一次，等于把对的擦掉）。
        // 走节流器记账 + 直接写。`onPause` 是"确定要离开"的时刻，
        // 这一次必须落盘（不受节流限制），同时把内部状态同步过去 ——
        // 否则回到前台后 onPositionChanged 会为**同一页**再重写一遍。
        chapterKeyOf()?.let {
            progressThrottle.markWritten(it, current, SystemClock.elapsedRealtime())
            writeProgress(it, current)
        }
        // 书级也顺手落一次：onPause 是"确定要离开"的时刻，比滚动中的节流写更该记。
        // 要求 currentChapter >= 0：从书架直接打开的书没有章目录（chIndex=-1），
        // 写了也读不回来（parse 拒绝负章号），不如不写，让老路径继续管事。
        if (currentChapter >= 0) {
            bookKeyOf()?.let { bk ->
                val key = chapterKeyOf()
                val ratio = key?.let { Prefs.pageOffset(this, it) } ?: 0f
                Prefs.setLastPos(this, bk, ReadingPos(currentChapter, current, ratio))
            }
        }
        // 手动亮度：离开前台时落一次（拖动中不逐帧写盘）；仍跟随系统则清掉覆盖值
        Prefs.setReaderBrightnessOverride(
            this,
            if (brightnessOverride >= 0f) (brightnessOverride * 100).roundToInt() else ReaderBrightness.FOLLOW_SYSTEM
        )
    }

    /**
     * 内存压力：把已解码的页面缓存放掉（磁盘/压缩包不受影响，重新解码即可）。
     * 首页缓存有 [PageLoader.maxSize] 上限，但那是"正常情况"，系统喊内存紧张时应当更早让路。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            loader?.evictAll()
            // 边界 5：跨章之后同时活着好几个 loader，只放当前章那个等于没放
            // （最占内存的往往是刚预取进来的邻章）。磁盘/压缩包不受影响，重新解码即可。
            chapterLoaders.values.forEach { runCatching { it.evictAll() } }
            // R50 / C-04：内存告急时增强结果（可重算）整表让路
            SuperResCache.clear()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        statsTick?.cancel()
        statsTick = null
        // 进度节流的延迟补写：Activity 都销毁了就别再往 SharedPreferences 写了
        uiHandler.removeCallbacks(flushPendingRunnable)
        uiHandler.removeCallbacks(infoTicker)
        pager.removeCallbacks(autoTurnTick)
        uiHandler.removeCallbacks(hideBrightnessHint)
        // 退出阅读器还原全局作用域，否则「本书覆盖」会污染下一次打开的书
        Prefs.setReaderScope(null)
        runCatching { session?.close() }
        session = null
        loader?.evictAll()
        loader = null
        // S3 2.8：跨章开出来的 session 里，只有"当前章"那一个被 [session] 持有，
        // 其余全在 [chapterSessions]。退出时不逐个关，文件句柄/解码器要等 GC
        // 才释放 —— 连读几本之后很容易把内存吃穿（表现是别的书打开就崩）。
        chapterLoaders.values.forEach { runCatching { it.evictAll() } }
        chapterLoaders.clear()
        chapterSessions.forEach { (_, cs) -> runCatching { cs.close() } }
        chapterSessions.clear()
        chapterPool?.clear()
        chapterPool = null
        pageWindow = null
        prefetchJob?.cancel()
        prefetchJob = null
        // R50 / C-04：离开阅读器释放全部增强结果缓存（全局单例，不跟 Activity 一起回收）
        SuperResCache.clear()
    }
}

/**
 * 阅读器顶/底栏系统栏避让的纯计算（不碰 Android 视图，可单测）。
 *
 * 给定状态栏顶部 / 导航栏底部 inset 与工具栏是否展开，返回两栏应加的 padding（px）。
 * 沉浸态（[barsShown] = false）两栏 GONE，inset 不计入 padding。
 */
internal object ReaderBarInsets {
    data class Paddings(val topBarTop: Int, val bottomBarBottom: Int)

    /**
     * @param statusTop 状态栏顶部 inset（px）；null = 取不到按 0 计，负值钳到 0
     * @param navBottom 导航栏底部 inset（px）；null = 取不到按 0 计，负值钳到 0
     * @param barsShown 工具栏是否展开
     * @param baseTopPadPx 顶栏设计内边距（px，不含 inset）
     * @param baseBottomPadPx 底栏设计内边距（px，不含 inset）
     */
    fun paddings(
        statusTop: Int?,
        navBottom: Int?,
        barsShown: Boolean,
        baseTopPadPx: Int,
        baseBottomPadPx: Int,
    ): Paddings {
        val topInset = statusTop?.coerceAtLeast(0) ?: 0
        val bottomInset = navBottom?.coerceAtLeast(0) ?: 0
        val top = if (barsShown) baseTopPadPx + topInset else baseTopPadPx
        val bottom = if (barsShown) baseBottomPadPx + bottomInset else baseBottomPadPx
        return Paddings(top, bottom)
    }
}

/** R81 / C-12：阅读信息浮层时钟 / 电量刷新间隔（毫秒）。 */
private const val INFO_TICK_MS = 20_000L
