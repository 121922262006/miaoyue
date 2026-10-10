package com.dsh.comic

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_TITLE = "title"
        const val EXTRA_KIND = "kind"

        /** 统计打点间隔：只有 RESUMED 时计时（切后台不计）。 */
        private const val STATS_TICK_MS = 10_000L

        /** 夜间调光档位 → 遮罩不透明度（与 ReaderSettings.DIMS 一一对应）。 */
        private val DIM_ALPHAS = floatArrayOf(0f, 0.20f, 0.35f, 0.50f, 0.65f, 0.80f)
    }

    private lateinit var pager: ViewPager2
    private lateinit var vscroll: RecyclerView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var pageInfo: TextView
    private lateinit var btnFit: MaterialButton
    private lateinit var btnDir: MaterialButton
    private lateinit var btnMode: MaterialButton
    private lateinit var btnDual: MaterialButton
    private lateinit var btnSettings: MaterialButton
    private lateinit var btnAuto: MaterialButton
    private lateinit var loading: View

    private var session: ComicSession? = null
    private var loader: PageLoader? = null

    private var rtl = true
    private var continuous = false
    private var barsShown = false
    private var current = 0
    private var pageCount = 0
    private var lastTapAt = 0L
    private lateinit var adapter: PageAdapter

    // ---- 2026-10-09 增强 ----
    private var volKeyPage = false
    private var dualPage = false
    private var slideBrightness = true

    // ---- 阅读统计 / 夜间调光 / 墨水屏刷新 ----
    /** 遮光层（夜间调光）。 */
    private var dimView: View? = null

    /** 墨闪层（电纸书残影清除）。 */
    private var flashView: View? = null
    private var pagesSinceFlash = 0
    private var lastCountedPage = -1
    private var statsTick: Job? = null
    /** 当前手动亮度覆盖值；1f = 跟随系统（WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE） */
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
        setContentView(R.layout.activity_reader)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        pager = findViewById(R.id.pager)
        vscroll = findViewById(R.id.vscroll)
        topBar = findViewById(R.id.top_bar)
        bottomBar = findViewById(R.id.bottom_bar)
        seek = findViewById(R.id.seek)
        pageInfo = findViewById(R.id.page_info)
        btnFit = findViewById(R.id.btn_fit)
        btnDir = findViewById(R.id.btn_dir)
        btnMode = findViewById(R.id.btn_mode)
        btnDual = findViewById(R.id.btn_dual)
        btnSettings = findViewById(R.id.btn_settings)
        btnAuto = findViewById(R.id.btn_auto)
        loading = findViewById(R.id.loading)

        findViewById<TextView>(R.id.title).text = intent.getStringExtra(EXTRA_TITLE) ?: ""
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }

        rtl = Prefs.rtl(this)
        continuous = Prefs.continuous(this)
        volKeyPage = Prefs.volKeyPage(this)
        dualPage = Prefs.dualPage(this)
        slideBrightness = Prefs.slideBrightness(this)

        adapter = PageAdapter(
            this, { loader }, { fitModes[Prefs.fitMode(this).coerceIn(0, fitModes.size - 1)] },
            { x, y -> onPageTap(x, y) },
            { onPageLongPress() },
            { side, dy -> onEdgeDrag(side, dy) },
            { slideBrightness },
            { Prefs.sliceCount(this) },
            { rtl },
            { Prefs.wideSplit(this) && !continuous },
            { continuous },
            { if (continuous && dualPage) 2 else 1 }
        )
        pager.adapter = adapter
        vscroll.layoutManager = if (dualPage) GridLayoutManager(this, 2) else LinearLayoutManager(this)
        vscroll.adapter = adapter

        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                current = position
                onPositionChanged()
            }
        })
        vscroll.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as LinearLayoutManager
                current = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
                onPositionChanged()
                // 条漫页内进度：一页 800×6000 等于 8 屏，只记页号会让"读到一半退出"回到页首
                savePageOffset(lm)
            }
        })

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && pageCount > 0) goTo(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        btnAuto.setOnClickListener { toggleAutoScroll() }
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
            val next = (Prefs.fitMode(this) + 1) % fitModes.size
            Prefs.setFitMode(this, next)
            btnFit.text = fitLabels[next]
            adapter.notifyDataSetChanged()
        }
        btnDir.setOnClickListener {
            rtl = !rtl
            Prefs.setRtl(this, rtl)
            applyDirection()
        }
        btnMode.setOnClickListener {
            // 切模式必须先停自动滚动：连续滚动停了之后它还在给一个不可见的列表发滚动指令
            stopAutoScroll(null)
            continuous = !continuous
            Prefs.setContinuous(this, continuous)
            applyMode()
        }
        btnDual.setOnClickListener {
            stopAutoScroll(null)
            dualPage = !dualPage
            Prefs.setDualPage(this, dualPage)
            applyDual()
        }
        btnSettings.setOnClickListener {
            ReaderSettings.show(this) { applyReaderSettings() }
        }

        applyDirection()
        applyMode()
        applyDual()
        btnFit.text = fitLabels[Prefs.fitMode(this)]
        setupOverlays()
        applyReaderSettings()
        updateBarVisibility()
        startStatsTicker()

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
            session = s
            pageCount = s.pageCount
            // 书籍级设置覆盖：先把作用域切到这本书，再读任何阅读设置
            // （必须在构造 loader / applyReaderSettings 之前，否则读到的还是全局值）
            Prefs.setReaderScope(s.comic.key)
            loader = PageLoader(
                s,
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels,
                Prefs.resolutionScale(this@ReaderActivity),
                Prefs.cropBorders(this@ReaderActivity)
            )
            adapter.pageCount = pageCount
            seek.max = (pageCount - 1).coerceAtLeast(0)
            val resume = Prefs.lastPage(this@ReaderActivity, s.comic.key).coerceIn(0, (pageCount - 1).coerceAtLeast(0))
            val resumeOffset = Prefs.pageOffset(this@ReaderActivity, s.comic.key)
            goTo(resume, resumeOffset)
            onPositionChanged()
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
                //   打开那一刻页尺寸还没读到，itemHeightOf 只能退回"一屏"，算出的偏移会小一个数量级
                //   （实测：0.32 的进度只跳了 230px，而应该是 3072px）。
                //   用户在这之前已经碰过屏幕就不再动他（他在自己滑）。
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
                    Prefs.setFitMode(this@ReaderActivity, ZoomImageView.FitMode.FIT_WIDTH.ordinal)
                    Prefs.setWebtoonAutoApplied(this@ReaderActivity, s.comic.key, true)
                    continuous = true
                    applyReaderSettings()
                    goTo(resume, resumeOffset)
                    Feedback.info(this@ReaderActivity, "识别为条漫：已切到连续滚动 + 适应宽度", 70)
                }
                adapter.notifyDataSetChanged()
            }
        }
    }

    /** 自动滚动的帧间隔（约 60fps）；实际走的距离按真实耗时算，掉帧也不会忽快忽慢 */
    private val TICK_MS = 16L

    private fun goTo(pos: Int, ratio: Float = 0f) {
        current = pos.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        if (continuous) {
            // 显式跳页（进度条/目录）传 ratio=0：顺手清掉存储里的旧偏移，
            // 否则下次打开会拿"上一页的比例"去定位新页，落在中间而不是页首
            if (ratio <= 0f) session?.let { Prefs.setPageOffset(this, it.comic.key, 0f) }
            // 恢复页内偏移：item 高度已知（页尺寸已预热）时按比例定位，否则退回页首
            val h = itemHeightOf(current)
            val off = PageProgress.offsetPxFor(ratio, h)
            (vscroll.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(current, off)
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
        val s = session ?: return
        if (!continuous) {
            // 翻页模式下一页就是一屏：清掉旧的页内比例，
            // 否则用户之后切回连续滚动会莫名其妙落在页中间
            if (Prefs.pageOffset(this, s.comic.key) != 0f) Prefs.setPageOffset(this, s.comic.key, 0f)
            return
        }
        val pos = lm.findFirstVisibleItemPosition()
        if (pos < 0) return
        val v = lm.findViewByPosition(pos) ?: return
        val h = v.height
        if (!PageProgress.isMeaningful(h, resources.displayMetrics.heightPixels)) {
            // 短页：清掉旧比例，避免下次打开时按老比例偏移（那会跳过头）
            if (Prefs.pageOffset(this, s.comic.key) != 0f) Prefs.setPageOffset(this, s.comic.key, 0f)
            return
        }
        val ratio = PageProgress.ratioFor(v.top - vscroll.paddingTop, h)
        if (kotlin.math.abs(ratio - Prefs.pageOffset(this, s.comic.key)) > 0.01f) {
            Prefs.setPageOffset(this, s.comic.key, ratio)
        }
    }

    // ================= 自动滚动（条漫"躺着看"）=================

    private var autoScrollOn = false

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
                stopAutoScroll("已到底部")
                return
            }
            vscroll.postDelayed(this, TICK_MS)
        }
    }

    private fun toggleAutoScroll() {
        if (autoScrollOn) { stopAutoScroll(null); return }
        if (!continuous) {
            Feedback.info(this, "自动滚动只在「连续滚动」模式下可用（点下面的「翻页/连续」切换）", 60)
            return
        }
        if (AutoScroll.dpPerSec(Prefs.autoScrollLevel(this)) <= 0) {
            Feedback.info(this, "先在「设置 → 自动滚动速度」里选一个速度", 60)
            return
        }
        autoScrollOn = true
        lastTickMs = 0L          // 必须重置：否则第一帧会把"暂停的这段时间"也算进去，画面猛跳一段
        btnAuto.text = "暂停"
        vscroll.postDelayed(autoScrollTick, TICK_MS)
        val secs = AutoScroll.secondsPerScreen(
            Prefs.autoScrollLevel(this), resources.displayMetrics.heightPixels, resources.displayMetrics.density
        )
        Feedback.info(this, "自动滚动：${AutoScroll.labelOf(Prefs.autoScrollLevel(this))}（约 $secs 秒一屏，点屏幕暂停）", 62)
    }

    private fun stopAutoScroll(reason: String?) {
        if (!autoScrollOn) return
        autoScrollOn = false
        vscroll.removeCallbacks(autoScrollTick)
        btnAuto.text = "自动"
        if (reason != null) Feedback.info(this, "自动滚动已停止：$reason", 50)
    }

    /** 该页当前的 item 高度（连续+适宽+长条页才撑开；其它情况就是一屏） */
    private fun itemHeightOf(pos: Int): Int {
        val sz = session?.pageSizeCached(pos)
        val h = PageSizing.itemHeight(
            sz, resources.displayMetrics.widthPixels, continuous,
            fitModes[Prefs.fitMode(this).coerceIn(0, fitModes.size - 1)] == ZoomImageView.FitMode.FIT_WIDTH
        )
        return if (PageSizing.isSeamless(h)) h else resources.displayMetrics.heightPixels
    }

    private fun onPositionChanged() {
        if (pageCount <= 0) return
        val changed = current != lastCountedPage
        lastCountedPage = current
        seek.progress = current
        pageInfo.text = "${current + 1} / $pageCount"
        // 翻页即"最后阅读时间"：跨设备同步按这个时间戳比谁新，
        // 只在打开书时写的话，"在 A 机读到 50 页"会被"在 B 机刚打开"比下去（P2-⑯）
        session?.let {
            Prefs.setLastPage(this, it.comic.key, current)
            Prefs.setOpenedAt(this, it.comic.key, System.currentTimeMillis())
        }
        if (changed) {
            countPageRead()
            maybeEinkFlash()
        }
    }

    /**
     * 阅读相关的小时/页统计。
     *
     * 口径很朴素但够用：**只有 Activity 处于 RESUMED 时才计时**（切后台/锁屏不计），
     * 每 10 秒记一次；翻页在 [onPositionChanged] 里记。数据全在本地 SharedPreferences，
     * 不给任何人上传。
     */
    private fun startStatsTicker() {
        statsTick?.cancel()
        statsTick = lifecycleScope.launch {
            while (isActive) {
                delay(STATS_TICK_MS)
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    Prefs.addReadingSeconds(this@ReaderActivity, dayKey(), STATS_TICK_MS / 1000)
                    Prefs.addTotals(this@ReaderActivity, STATS_TICK_MS / 1000, 0)
                }
            }
        }
    }

    private fun countPageRead() {
        Prefs.addPagesRead(this, dayKey(), 1)
        Prefs.addTotals(this, 0, 1)
    }

    private fun dayKey(): String =
        java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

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
        btnDir.text = when (mode) {
            1 -> "左→右"
            2 -> "右→左"
            else -> if (rtl) "右→左" else "左→右"
        }
    }

    private fun applyMode() {
        pager.visibility = if (continuous) View.GONE else View.VISIBLE
        vscroll.visibility = if (continuous) View.VISIBLE else View.GONE
        btnMode.text = if (continuous) "滚动" else "翻页"
        // 预载：横向翻页用 offscreenPageLimit 预取相邻页；纵向连续由列表自带预取
        pager.offscreenPageLimit = 1
        if (continuous) vscroll.scrollToPosition(current)
    }

    /**
     * 双页模式（2026-10-09）：横向翻页时一屏并排两页（GridLayoutManager span=2）。
     * 用 ViewPager2 的 offscreenPageLimit 兼顾预加载；页数为奇数时最后一页单独显示。
     */
    private fun applyDual() {
        val lm = if (dualPage) {
            GridLayoutManager(this, 2).apply {
                // 「封面单页」：第 0 页独占一行，后面的页才两两成对。
                // 不做这个对齐，双页模式下整本书的跨页都会错位（用户调研里 PicaComic#304 /
                // venera#647 都在报「双页错位/跨页对不上」）。
                if (Prefs.dualCoverAlone(this@ReaderActivity)) {
                    spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                        override fun getSpanSize(position: Int): Int = if (position == 0) 2 else 1
                    }
                }
            }
        } else {
            LinearLayoutManager(this)
        }
        vscroll.layoutManager = lm
        btnDual.text = if (dualPage) "双页" else "单页"
        adapter.notifyDataSetChanged()
        if (continuous) vscroll.scrollToPosition(current)
    }

    /**
     * 从 Prefs 重新读取全部阅读设置并即时应用（设置抽屉里改完调这里）。
     * 处理：模式/方向/适配/纵切/预载/分辨率/状态栏/指示栏/音量键/滑亮度。
     */
    private fun applyReaderSettings() {
        continuous = Prefs.continuous(this)
        dualPage = Prefs.dualPage(this)
        rtl = if (Prefs.dirMode(this) == 0) Prefs.rtl(this) else Prefs.dirMode(this) == 2
        volKeyPage = Prefs.volKeyPage(this)
        slideBrightness = Prefs.slideBrightness(this)

        btnMode.text = if (continuous) "滚动" else "翻页"
        btnDual.text = if (dualPage) "双页" else "单页"
        btnFit.text = fitLabels[Prefs.fitMode(this).coerceIn(0, fitLabels.size - 1)]

        applyDirection()
        applyMode()
        applyDual()

        // 裁边：改开关后要清掉已解码页缓存并重绘，否则「拨了开关画面不变」（实测踩到）
        loader?.let { l ->
            val want = Prefs.cropBorders(this)
            if (want != l.cropBorders) {
                l.setCropBorders(want)
                adapter.notifyDataSetChanged()
            }
        }
        applyDim()

        // 指示栏（底部页码/进度条）显隐
        val indicator = if (Prefs.showIndicator(this)) View.VISIBLE else View.GONE
        seek.visibility = indicator
        pageInfo.visibility = indicator

        // 状态栏：需要沉浸时由 updateBarVisibility 统一处理
        updateBarVisibility()
        adapter.notifyDataSetChanged()
    }

    /**
     * 单击翻页区的分派。
     *
     * 预设对齐 Mihon 的 tap zones（用户调研里被反复提到的「点击区」）：
     * - 默认：左右各 1/3 翻页，中间 1/3 出工具栏；
     * - L 形：底部一整条翻页（左下=下一话方向、右下=上一话方向），上半屏出工具栏——单手拇指够得着；
     * - Kindle 式：只有最外侧 15% 是翻页区，其余全部出工具栏（防误触）；
     * - 仅边缘：同上但窄一些（12%），中间区连工具栏都不弹（纯阅读，防误触）；
     * - 左右各半：屏幕对半分，没有中间区（工具栏走长按/返回键）；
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
        //   右→左（日漫，rtl=true）：左侧 = 下一页，右侧 = 上一页
        //   左→右（国漫/美漫）：      右侧 = 下一页，左侧 = 上一页
        when (TapZones.resolve(Prefs.tapZone(this), rtl, x, y)) {
            TapZones.Action.NEXT -> tapNext()
            TapZones.Action.PREV -> tapPrev()
            TapZones.Action.MENU -> {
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
    private fun onPageLongPress() {
        val total = session?.pageCount ?: 0
        if (total <= 0) return
        val labels = arrayOf("保存这一页", "跳到第 N 页（共 $total 页）", "检查重复页")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("第 ${current + 1} / $total 页")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> saveCurrentPage()
                    1 -> askJumpToPage(total)
                    2 -> checkDuplicatePages()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 检查本书的重复页（页级去重，P1-⑬ 的补完）。
     *
     * 为什么**手动触发**而不是打开书就自动跑：这要逐页解码算指纹，
     * 一本 40 页的漫画约 1~3 秒、上百页的书更久；而绝大多数书并没有重复页，
     * 不该让每次翻书都付这个代价。
     *
     * 也**刻意不做"自动跳过重复页"**：页号被进度/书签/预加载/双页配对依赖
     * （见 HANDOFF「宽页拆分为什么复用切段而不加虚拟页」），在阅读链路上偷跳页
     * 会让页码与用户认知错位。这里只报告，处理与否交给用户。
     */
    private fun checkDuplicatePages() {
        val s = session ?: return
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
        val s = session ?: return
        val idx = current.coerceIn(0, (s.pageCount - 1).coerceAtLeast(0))
        val title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        val name = PageSave.fileName(title, idx + 1, s.pageCount)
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
                    bytes?.let { PageSave.save(this@ReaderActivity, it, name, PageSave.mimeOf("jpg")) }
                }.getOrNull()
            }
            loader.dismiss()
            if (where == null) Feedback.err(this@ReaderActivity, "保存失败（可能没有可写空间）", 26)
            else Feedback.ok(this@ReaderActivity, "已保存到 $where", 26)
        }
    }

    /** 跳到第 N 页 */
    private fun askJumpToPage(total: Int) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "1 - $total"
            setText((current + 1).toString())
            setSelectAllOnFocus(true)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("跳到第几页")
            .setView(input)
            .setPositiveButton("跳转") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n == null || n < 1 || n > total) {
                    Feedback.err(this, "请输入 1 - $total 之间的页码", 24)
                } else {
                    gotoPage(n - 1)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 跳到指定页（自动适配连续滚动 / 左右翻页两种模式） */
    private fun gotoPage(index: Int) {
        val s = session ?: return
        val i = index.coerceIn(0, (s.pageCount - 1).coerceAtLeast(0))
        current = i
        if (continuous) {
            vscroll.scrollToPosition(i)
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
            // 只在工具栏隐藏（沉浸阅读）时提示，避免跟工具栏文字打架
            Feedback.info(this, if (first) "已经是第一页了" else "已经是最后一页了", bottomMarginDp = 70)
        }
    }

    /**
     * 左/右缘上下滑动（2026-10-09）：左边调**屏幕亮度**，右边给一句提示。
     * brightnessOverride 只作用于本 Activity 的窗口，退出自动还原，不动系统设置。
     */
    private fun onEdgeDrag(side: Int, dy: Float) {
        if (side != -1) return       // 只做左缘调亮度；右缘保留（将来放音量）
        if (!slideBrightness) return
        val cur = if (brightnessOverride < 0f) {
            // 还没覆盖过：用当前窗口亮度（一般等于系统亮度）
            window.attributes.screenBrightness.takeIf { it >= 0f } ?: 0.5f
        } else brightnessOverride
        val next = (cur + dy * 1.2f).coerceIn(0.02f, 1f)
        brightnessOverride = next
        val lp = window.attributes
        lp.screenBrightness = next
        window.attributes = lp
    }

    /**
     * 音量键翻页（2026-10-09）。开启后音量键不再调音量，改成上一页/下一页。
     * 关闭时返回 false，走系统默认音量行为。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (volKeyPage && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event?.repeatCount ?: 0 == 0) {
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) prevPage() else nextPage()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (volKeyPage && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun nextPage() {
        if (current < pageCount - 1) goTo(current + 1) else edgeHint(first = false)
    }

    private fun prevPage() {
        if (current > 0) goTo(current - 1) else edgeHint(first = true)
    }

    /**
     * 纵切时，一「页」内部还能分几段。翻页前先看当前页的段位：
     *  - 还有下一段 → 只切段（不翻页），返回 true
     *  - 已在末段 / 没开纵切 → 返回 false，交给正常翻页
     * 这样条漫那种超长图就能一段段看，而不是整页缩成细线。
     */
    private fun advanceSlice(forward: Boolean): Boolean {
        val iv: ZoomImageView? = if (continuous) {
            (vscroll.layoutManager as? LinearLayoutManager)
                ?.findViewByPosition(current)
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

    private fun updateBarVisibility() {
        topBar.visibility = if (barsShown) View.VISIBLE else View.GONE
        bottomBar.visibility = if (barsShown) View.VISIBLE else View.GONE
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        // 「显示状态栏」开启时，即使沉浸阅读也保留系统状态栏
        val wantStatusBar = barsShown || Prefs.showStatusBar(this)
        if (wantStatusBar) {
            ctrl.show(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        } else {
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        WindowCompat.setDecorFitsSystemWindows(window, wantStatusBar)
    }

    override fun onPause() {
        super.onPause()
        stopAutoScroll(null)
        // 翻页即"最后阅读时间"：跨设备同步按这个时间戳比谁新，
        // 只在打开书时写的话，"在 A 机读到 50 页"会被"在 B 机刚打开"比下去（P2-⑯）
        session?.let {
            Prefs.setLastPage(this, it.comic.key, current)
            Prefs.setOpenedAt(this, it.comic.key, System.currentTimeMillis())
        }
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
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        statsTick?.cancel()
        statsTick = null
        // 退出阅读器还原全局作用域，否则「本书覆盖」会污染下一次打开的书
        Prefs.setReaderScope(null)
        runCatching { session?.close() }
        session = null
        loader?.evictAll()
        loader = null
    }
}
