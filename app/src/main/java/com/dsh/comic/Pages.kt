package com.dsh.comic

import android.content.res.Configuration
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.text.TextWatcher
import android.text.Editable
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.dsh.comic.source.Book
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.Json
import com.dsh.comic.color.BookQcReport
import com.dsh.comic.color.PaletteStore
import com.dsh.comic.llm.LlamaCppTranslator
import com.dsh.comic.llm.LlmModelManager
import com.dsh.comic.llm.LlmRuntime
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** 发现 / 缓存 / 设置三个页面的内容构建（卡片式列表） */
object Pages {

    /**
     * 设置页「离线预增强」进度轮询的句柄。
     *
     * `buildSettings` 每次切开关都会 `removeAllViews` 重建整页 —— 不取消旧的轮询，
     * 每切一次就多一个协程在写已经不在屏幕上的 TextView，越切越多。
     * 文件级单例（同一时刻只有一个设置页），重建前 cancel 掉。
     */
    private var progressPollJob: Job? = null

    internal val FIT_LABELS = arrayOf("整页", "适宽", "适高", "原始")
    // 这里**必须**和 Prefs.resolution 的合法域（0..3，见 Prefs.resolutionScale
    // 的 `3 -> 100`）以及 ReaderSettings.RES 完全对齐。原来只写了 3 项：
    // · 档位 3（原图）在设置页显示不出来 → 用户在阅读器里选了原图，回设置页却显示「默认」；
    // · 从档位 3 点一下会用 `coerceIn(0,2)` 压成 2 再 +1 取模 → 跳到 0，**跳过 1/2**。
    internal val RES_LABELS = arrayOf("省流量", "默认", "高清", "原图")
    internal val CLEAN_LABELS = arrayOf("从不", "超过 1 天", "超过 3 天", "超过 7 天")
    /** 下标 = Prefs.darkMode + 1 */
    internal val DARK_LABELS = arrayOf("跟随系统", "关", "开")
    internal val DIR_LABELS = arrayOf("系统默认", "左 → 右", "右 → 左")
    internal val SLICE_LABELS = arrayOf("不切割", "切 2 段", "切 3 段", "切 4 段")

    // ---- 发现页「搜漫画」 ----
    /** 跨源搜索并发度（与 OnlineActivity.SEARCH_CONCURRENCY 同口径：6 是实测比较稳的值）。 */
    private const val SEARCH_CONCURRENCY = 6
    /** 单个源的搜索上限；超时算失败，不拖住整批。 */
    private const val SEARCH_TIMEOUT_MS = 15_000L
    /** R67：常用源优先通道更宽的超时（常用源多半可用，但站慢时别和普通源一起被砍）。 */
    private const val SEARCH_COMMON_TIMEOUT_MS = 22_000L
    /** 结果最多渲染这么多条（再多没人翻，且封面是并发网络请求）。 */
    private const val MAX_RESULTS = 60
    /** 发现页「推荐」补充来源：explore 拉不到内容时，用这些热门词轮换着去各源搜索。 */
    private val HOT_WORDS = arrayOf("海贼王", "火影忍者", "进击的巨人", "鬼灭之刃", "咒术回战", "间谍过家家")

    // ==================================================================
    // 设置页
    // ==================================================================

    /**
     * 书库索引里的 `(书名, key)` 列表，key = `originUri` 的 lastPathSegment（与 `Comic.key` 同口径）。
     *
     * 设置页「术语表」和「上色调色板」两个入口各抄了一份
     * 「读 `comics/index.json` + 手写 JSONArray 遍历」的 20 行代码 —— 完全一样，
     * 改口径时漏一处就会让两个入口对不上书。收成一个函数，顺带复用 [ComicCache.list]
     * （它本来就解析同一个文件，字段名/缺省值只有一处）。
     */
    private fun libraryBookKeys(a: android.content.Context): List<Pair<String, String>> =
        runCatching {
            ComicCache.list(a).mapNotNull { e ->
                val key = android.net.Uri.parse(e.originUri).lastPathSegment
                    ?: return@mapNotNull null
                e.title.ifBlank { "未命名" } to key
            }
        }.getOrDefault(emptyList())

    /**
     * 「PC 地址」输入框（服务端上色）。
     *
     * 存完**立刻探活**一次，结果用对话框显示而不是 toast ——
     * 这个后端的失败模式是「一页都没落盘，也不报错」，用户自己分不清
     * 「PC 没开 / 地址填错 / 端口不对 / 被明文策略拦了」，而探活正好把这几件事分开。
     * 用对话框是因为 `Feedback` 的提示条只有 2.2 秒、最多 3 行，装不下错误原因。
     *
     * 探活走 IO 线程（`probe` 是同步阻塞的，最长 4 s 连接超时）。
     */
    private fun serverUrlDialog(a: LibraryActivity, onDone: () -> Unit) {
        val et = EditText(a).apply {
            hint = "http://192.168.1.8:8765"
            setText(Prefs.serverColorizeUrl(a))
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        android.app.AlertDialog.Builder(a)
            .setTitle("PC 地址")
            .setMessage(
                "填运行上色服务端的那台电脑的局域网地址（含端口）。\n" +
                    "手机和 PC 要在同一个 Wi-Fi 下。"
            )
            .setView(et)
            .setPositiveButton("保存并测试") { _, _ ->
                val url = et.text.toString().trim()
                Prefs.setServerColorizeUrl(a, url)
                if (url.isEmpty()) {
                    a.flash("已清空：服务端上色不可用")
                    onDone()
                    return@setPositiveButton
                }
                a.flash("正在连接 $url …")
                a.lifecycleScope.launch {
                    val msg = withContext(Dispatchers.IO) { ServerColorizeBackend.probe(url) }
                    if (a.isDestroyed || a.isFinishing) return@launch
                    val ok = msg.contains("连接成功")
                    android.app.AlertDialog.Builder(a)
                        .setTitle(if (ok) "连接成功" else "连接失败")
                        .setMessage(msg)
                        .setPositiveButton(android.R.string.ok) { _, _ -> onDone() }
                        .setOnCancelListener { onDone() }
                        .show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun buildSettings(a: LibraryActivity, box: LinearLayout) {
        box.removeAllViews()

        // 页头：原来第一行直接是 12sp 灰字「阅读偏好」贴状态栏，
        // 页面没有视觉起点，分组标题和页面名混在同一层级。
        box.addView(UiKit.pageHeader(a, "设置"))

        // - ----- ---- 阅读偏好 - ----- ----
        box.addView(UiKit.groupTitle(a, "阅读偏好"))
        box.addView(UiKit.rowValue(a, R.drawable.ic_swap, "翻页方向",
            DIR_LABELS.getOrElse(Prefs.dirMode(a)) { DIR_LABELS[0] }) {
            val n = (Prefs.dirMode(a).coerceIn(0, DIR_LABELS.size - 1) + 1) % DIR_LABELS.size
            Prefs.setDirMode(a, n); Prefs.setRtl(a, n == 2)
            buildSettings(a, box); a.flash("翻页方向：" + DIR_LABELS[n])
        })
        box.addView(UiKit.rowValue(a, R.drawable.ic_fit, "默认适配",
            FIT_LABELS.getOrElse(Prefs.fitMode(a)) { FIT_LABELS[0] }) {
            // 所有「档位数组下标」都要先钳制。
            // Prefs 里这些档位是裸 getInt（默认值只在键不存在时生效），
            // 旧版本残留 / 手动改过的值可能越界 → `FIT_LABELS[i]` 直接 AIOOBE 崩在设置页。
            val n = (Prefs.fitMode(a).coerceIn(0, FIT_LABELS.size - 1) + 1) % FIT_LABELS.size
            Prefs.setFitMode(a, n); buildSettings(a, box); a.flash("默认适配：" + FIT_LABELS[n])
        })
        box.addView(UiKit.rowValue(a, R.drawable.ic_book, "阅读方式",
            ReaderSettings.modeLabel(a)) {
            // 左右翻页 → 纵向连续 → 横向连续 三态循环
            val next = when {
                !Prefs.continuous(a) -> 1
                Prefs.dualPage(a) -> 0
                else -> 2
            }
            Prefs.setContinuous(a, next != 0)
            Prefs.setDualPage(a, next == 2)
            // R77 / C-06：布局维度同步（横向连续 = 双页并排；其余落回单页）
            Prefs.setPageLayout(a, if (next == 2) PageLayout.DOUBLE else PageLayout.SINGLE)
            buildSettings(a, box); a.flash("阅读方式：" + ReaderSettings.modeLabel(a))
        })
        box.addView(UiKit.rowValue(a, R.drawable.ic_slice, "纵切",
            SLICE_LABELS.getOrElse(Prefs.sliceCount(a)) { SLICE_LABELS[0] }) {
            val n = (Prefs.sliceCount(a).coerceIn(0, SLICE_LABELS.size - 1) + 1) % SLICE_LABELS.size
            Prefs.setSliceCount(a, n); buildSettings(a, box); a.flash("纵切：" + SLICE_LABELS[n])
        })
        // 「预载 N 页」开关已下线：阅读器邻页预取由 PageAdapter 内部跨度控制，
        // 不消费 reader_preload_pages 键（兼容旧值见 Prefs.preloadPages 的注释）。
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_volume, "音量键翻页", Prefs.volKeyPage(a)) { on ->
            Prefs.setVolKeyPage(a, on)
            a.flash(if (on) "音量键改为翻页" else "音量键恢复调音量")
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_brightness, "左缘滑动调亮度",
            Prefs.slideBrightness(a)) { on ->
            Prefs.setSlideBrightness(a, on)
            a.flash(if (on) "左缘上下滑可调亮度" else "已关闭边缘调亮度")
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_bar_top, "显示状态栏",
            Prefs.showStatusBar(a)) { on ->
            Prefs.setShowStatusBar(a, on)
            a.flash(if (on) "阅读时保留系统状态栏" else "阅读时进入全屏沉浸")
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_bar_bottom, "显示指示栏",
            Prefs.showIndicator(a)) { on ->
            Prefs.setShowIndicator(a, on)
            a.flash(if (on) "显示底部页码与进度" else "隐藏底部页码与进度")
        })

        box.addView(UiKit.gap(a))

        // - ----- ---- 外观 - ----- ----
        box.addView(UiKit.groupTitle(a, "外观"))
        // 三态：开关只有开/关，会丢掉"跟随系统"，所以用值行循环
        box.addView(UiKit.rowValue(a, R.drawable.ic_settings, "暗黑模式",
            DARK_LABELS.getOrElse(Prefs.darkMode(a) + 1) { DARK_LABELS[0] }) {
            val next = ((Prefs.darkMode(a).coerceIn(-1, 1) + 2) % 3) - 1
            Prefs.setDarkMode(a, next)
            AppCompatDelegate.setDefaultNightMode(
                when (next) {
                    1 -> AppCompatDelegate.MODE_NIGHT_YES
                    0 -> AppCompatDelegate.MODE_NIGHT_NO
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
            // 【修复】这里**不能**只 `buildSettings(a, box)`：
            // `setDefaultNightMode` 只影响之后新建的 View，**已经 inflate 的根布局
            // 背景（`@color/bg_page`）不会重刷** —— 结果就是「背景日间 + 文字夜间」，
            // 设置页行标题 #F0EAE5 画在 #FAF7F3 上，几乎完全看不见（真机 P0）。
            // 显式 recreate 让整棵树按新配置重建，背景和文字才会一致。
            a.recreate()
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_waterfall, "瀑布流显示", Prefs.waterfall(a)) { on ->
            Prefs.setWaterfall(a, on)
            a.applySpan()
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_cover_band, "总是显示顶栏封面",
            Prefs.showHeaderCover(a)) { on ->
            Prefs.setShowHeaderCover(a, on)
            a.refreshHeader()
        })

        box.addView(UiKit.gap(a))

        // - ----- ---- 性能 - ----- ----
        box.addView(UiKit.groupTitle(a, "性能"))
        box.addView(UiKit.rowValue(a, R.drawable.ic_concurrent, "搜索并发",
            "${Prefs.searchConcurrency(a)} 个源同时搜") {
            val opts = intArrayOf(3, 6, 9)
            val cur = opts.indexOfFirst { it == Prefs.searchConcurrency(a) }.coerceAtLeast(0)
            val n = opts[(cur + 1) % opts.size]
            Prefs.setSearchConcurrency(a, n)
            buildSettings(a, box)
            a.flash("搜索并发：$n（越大越快，也越容易被源站限流）")
        })
        // R79 / B-07：元数据 / 标签远程接口节流调度器（并发上限 + 相邻请求最小间隔；失败按域名退避 15 分钟，连续 3 次失败熔断 15 分钟）
        box.addView(UiKit.rowValue(a, R.drawable.ic_concurrent, "元数据并发",
            "${Prefs.metaThrottleConcurrency(a)} 个请求同时（刮削 / 封面）") {
            val opts = MetaThrottle.CONCURRENCY_CHOICES
            val cur = opts.indexOfFirst { it == Prefs.metaThrottleConcurrency(a) }.coerceAtLeast(0)
            val n = opts[(cur + 1) % opts.size]
            Prefs.setMetaThrottleConcurrency(a, n)
            buildSettings(a, box)
            a.flash("元数据并发：$n（刮削与封面抓取共用）")
        })
        box.addView(UiKit.rowValue(a, R.drawable.ic_concurrent, "元数据请求间隔",
            Prefs.metaThrottleIntervalMs(a).let { if (it == 0L) "不限" else "$it ms" }) {
            val opts = MetaThrottle.INTERVAL_CHOICES
            val cur = opts.indexOfFirst { it == Prefs.metaThrottleIntervalMs(a) }.coerceAtLeast(0)
            val ms = opts[(cur + 1) % opts.size]
            Prefs.setMetaThrottleIntervalMs(a, ms)
            buildSettings(a, box)
            a.flash(if (ms == 0L) "元数据请求间隔：不限" else "元数据请求间隔：$ms ms（越大越不容易被限流）")
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_cross_page, "跨页上下文（翻译）", Prefs.crossPageContext(a)) { on ->
            Prefs.setCrossPageContext(a, on)
            a.flash(if (on) "翻译带上一页末两句：更连贯，但更耗 prefill" else "跨页上下文已关")
        })
        // 翻译诊断日志：默认关，只在排查 OCR/译文问题时临时开；记录的数据不参与翻译/渲染决策。
        val (diagRow, _) = UiKit.rowSwitchSub(
            a, R.drawable.ic_translate, "翻译诊断日志",
            "仅排查问题时开启，不影响翻译结果",
            Prefs.translateDiag(a),
        ) { on ->
            Prefs.setTranslateDiag(a, on)
            a.flash(if (on) "诊断日志已开（复盘后请关闭）" else "诊断日志已关")
        }
        box.addView(diagRow)
        // 翻译风格后缀（只追加一句要求，三条硬规则锁死）。
        // 不开放完整 system prompt：那是反复踩坑调出来的（删"要求："→ 模型复述整段 → 整页降级）。
        box.addView(UiKit.rowValue(a, R.drawable.ic_translate, "翻译风格（自定义）",
            Prefs.llmStyleSuffix(a).ifEmpty { "默认" }) {
            val cur = Prefs.llmStyleSuffix(a)
            val et = EditText(a).apply {
                hint = "例如：用敬语、更口语一些"
                setText(cur)
                setSingleLine()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            }
            val wrap = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0) }
            wrap.addView(et)
            wrap.addView(TextView(a).apply {
                text = "只追加一句风格要求到提示词末尾，不改变" +
                    "「只输出译文 / 占位符保留 / 行数对齐」三条硬规则。\n" +
                    "留空恢复默认。换行和结构标记会被忽略；最多 60 字。\n" +
                    "⚠ 改措辞可能影响翻译质量，建议改完翻一页看看。"
                textSize = 11f
                setPadding(0, dp(a, 8), 0, 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
            })
            android.app.AlertDialog.Builder(a)
                .setTitle("翻译风格")
                .setView(wrap)
                .setPositiveButton("保存") { _, _ ->
                    // ★ 审核修正：原来只要清洗结果是空就提示「已恢复默认风格」，
                    // 于是用户输了一句含换行/「要求：」的话，被整句拒掉后界面还夸他恢复默认 ——
                    // 输入被静默吞掉是最难自查的一类反馈。这里按「空输入 / 被拒 / 正常」分别提示。
                    val raw = et.text.toString().trim()
                    val cleaned = com.dsh.comic.llm.LlmPrompt.sanitizeStyleSuffix(raw)
                    Prefs.setLlmStyleSuffix(a, cleaned)
                    buildSettings(a, box)
                    a.flash(
                        when {
                            raw.isEmpty() -> "已恢复默认风格"
                            cleaned.isEmpty() ->
                                "这段内容不被接受（不能含换行或「要求：」等结构标记），已保持默认风格"
                            else -> "风格已保存：$cleaned"
                        }
                    )
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
        box.addView(UiKit.rowValue(a, R.drawable.ic_resolution, "分辨率调节",
            RES_LABELS.getOrElse(Prefs.resolution(a)) { RES_LABELS[1] }) {
            val n = (Prefs.resolution(a).coerceIn(0, RES_LABELS.size - 1) + 1) % RES_LABELS.size
            Prefs.setResolution(a, n); buildSettings(a, box); a.flash("分辨率：" + RES_LABELS[n])
        })
        box.addView(UiKit.rowValue(a, R.drawable.ic_cache, "自动清理图片缓存",
            CLEAN_LABELS.getOrElse(Prefs.autoClean(a)) { CLEAN_LABELS[2] }) {
            val n = (Prefs.autoClean(a).coerceIn(0, CLEAN_LABELS.size - 1) + 1) % CLEAN_LABELS.size
            Prefs.setAutoClean(a, n); buildSettings(a, box); a.flash("自动清理：" + CLEAN_LABELS[n])
        })

        box.addView(UiKit.gap(a))

        // - ----- ---- 详情页展示 - ----- ----
        // 这五行原来全是 ic_info —— 真机截图里连排三个 ⓘ，
        // 等于没有图标。改成各自语义图标（ic_person / ic_tag / ic_chapter /
        // ic_schedule / ic_source 均为本次新增）。
        box.addView(UiKit.groupTitle(a, "详情页展示"))
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_person, "作者", Prefs.detailFieldVisible(a, Prefs.DETAIL_AUTHOR)) { on ->
            Prefs.setDetailFieldVisible(a, Prefs.DETAIL_AUTHOR, on)
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_tag, "类型", Prefs.detailFieldVisible(a, Prefs.DETAIL_KIND)) { on ->
            Prefs.setDetailFieldVisible(a, Prefs.DETAIL_KIND, on)
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_chapter, "最新章", Prefs.detailFieldVisible(a, Prefs.DETAIL_LAST)) { on ->
            Prefs.setDetailFieldVisible(a, Prefs.DETAIL_LAST, on)
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_schedule, "更新时间", Prefs.detailFieldVisible(a, Prefs.DETAIL_UPDATE)) { on ->
            Prefs.setDetailFieldVisible(a, Prefs.DETAIL_UPDATE, on)
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_source, "书源名", Prefs.detailFieldVisible(a, Prefs.DETAIL_SOURCE)) { on ->
            Prefs.setDetailFieldVisible(a, Prefs.DETAIL_SOURCE, on)
        })

        box.addView(UiKit.gap(a))

        // - ----- ---- 数据 - ----- ----
        box.addView(UiKit.groupTitle(a, "数据"))
        box.addView(UiKit.rowChevron(a, R.drawable.ic_shelf, "管理书架合集", "重命名 / 解散") {
            a.manageCollections()
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_duplicate, "查找重复书", "按首图指纹比对") {
            a.findDuplicates()
        })
        // R105：导出命名模板（参考 lanyeeee/copymanga-downloader 的命名模板思路，独立实现）
        box.addView(UiKit.rowValue(a, R.drawable.ic_folder, "导出命名模板",
            Prefs.exportNameTemplate(a).ifEmpty { "默认：{title}" }) {
            val et = EditText(a).apply {
                hint = "{title}-{author}"
                setText(Prefs.exportNameTemplate(a))
                setSingleLine()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            }
            val wrap = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0) }
            wrap.addView(et)
            wrap.addView(TextView(a).apply {
                text = "可用变量：{title} 书名、{author} 作者、{date} 日期（如 20270102）。\n" +
                    "留空恢复默认（{title}）；未知变量原样保留。\n" +
                    "非法字符自动换成 _，过长自动截断；批量导出同名仍自动加 (2) 序号。"
                textSize = 11f
                setPadding(0, dp(a, 8), 0, 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
            })
            android.app.AlertDialog.Builder(a)
                .setTitle("导出命名模板")
                .setView(wrap)
                .setPositiveButton("保存") { _, _ ->
                    val raw = et.text.toString().trim()
                    val cleaned = ExportNameTemplate.normalizeTemplate(raw)
                    Prefs.setExportNameTemplate(a, cleaned)
                    buildSettings(a, box)
                    a.flash(if (cleaned.isEmpty()) "已恢复默认导出命名" else "已保存导出模板：$cleaned")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_download, "跨设备进度同步",
            if (!SyncEngine.configured(a)) "未配置"
            else Prefs.syncLastSummary(a).ifEmpty { "${Prefs.syncDir(a)} · ${Prefs.syncUser(a)}" }) {
            showSyncDialog(a)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_recent, "追更",
            //）：锁定态的"多少部"不把私密书算进去
            "${Follow.list(a).count { !PrivateShelf.isHidden(a, it.key) }} 部 · 每 ${Prefs.followIntervalHours(a)} 小时") {
            Follow.showSettings(a)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_download, "在线书更新",
            if (!Prefs.onlineUpdateEnabled(a)) "已关闭"
            else Prefs.onlineLastSummary(a).ifEmpty {
                "${OnlineBooks.list(a).count { !PrivateShelf.isHidden(a, it.key) }} 部 · " +
                    "每 ${Prefs.onlineUpdateIntervalHours(a)} 小时"
            }) {
            showOnlineUpdateDialog(a)
        })
        // 追更日历（缺项）：把在线书的「下次预计更新」按天排开，回答"接下来几天哪本更"
        box.addView(UiKit.rowChevron(a, R.drawable.ic_recent, "追更日历", followCalendarBrief(a)) {
            showFollowCalendar(a)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_chart, "阅读统计", statsBrief(a)) {
            showStatsDialog(a)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_lock, "私密库（PIN）",
            when {
                !PrivateShelfLock.isConfigured(a) -> "未设置"
                PrivateShelfLock.isUnlocked() -> "已解锁"
                else -> "已锁定"
            }) {
            a.managePrivacy()
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_download, "备份全部数据",
            "进度 · 源 · 订阅 · 偏好") { a.backupTo() })
        // 自动备份：每天静默写一份到内部目录（保留最近 7 份）。
        // 默认开 —— 零权限零网络的兜底，手动导出那条路不受影响。
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_download, "自动备份（每天一次）",
            Prefs.autoBackupOn(a)) { v ->
            Prefs.setAutoBackupOn(a, v)
            AutoBackupWorker.reschedule(a)
            buildSettings(a, box)
            a.flash(if (v) "自动备份已开启（每天一次）" else "自动备份已关闭")
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_archive, "立即备份",
            "上次：" + AutoBackup.describeLast(Prefs.lastAutoBackupAt(a), System.currentTimeMillis())) {
            AutoBackupWorker.runNow(a)
            a.flash("已开始备份（完成后这里会更新时间）")
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_folder, "从备份恢复…", "选一个备份文件") {
            a.restoreFrom()
        })
        // 批量翻译队列（串行多本）。
        //
        // 原来整本翻译只能在阅读器里一本一本跑，人得守着。这里给一个队列：
        // 选多本 → 入队 → 串行跑完。串行不是偷懒：OCR 服务有全局锁、
        // Ollama 限并发 1，并行只会互相抢锁还把每页几十 MB 的位图翻倍。
        val qItems = com.dsh.comic.tasks.TranslateQueue.reconcile(a, com.dsh.comic.tasks.TranslateQueueRunner.isRunning)
        val qPending = qItems.count { !it.isTerminal }
        val qRunning = com.dsh.comic.tasks.TranslateQueueRunner.isRunning
        box.addView(UiKit.rowChevron(a, R.drawable.ic_translate, "批量翻译（多本排队）",
            when {
                qRunning -> "运行中 · 还剩 $qPending 本"
                qItems.isEmpty() -> "未添加书籍"
                qPending == 0 -> "队列已完成（${qItems.size} 本）"
                else -> {
                    val total = qItems.sumOf { it.total }
                    val done = qItems.sumOf { it.done }
                    val eta = ((total - done).coerceAtLeast(0) * 4 / 60)
                    "待翻译 $qPending 本 · 剩 ${total - done} 页 · 约 $eta 分钟"
                }
            }
        ) {
            val lines = ArrayList<String>()
            for ((i, it) in qItems.withIndex()) {
                val mark = when (it.status) {
                    com.dsh.comic.tasks.TranslateQueue.RUNNING -> "▶"
                    com.dsh.comic.tasks.TranslateQueue.DONE -> "✓"
                    com.dsh.comic.tasks.TranslateQueue.FAILED -> "✗"
                    else -> "　"
                }
                val tail = com.dsh.comic.tasks.TranslateQueue.statusTail(it)
                lines += "$mark ${i + 1}. ${it.title}\n      $tail"
            }
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle("批量翻译队列")
                .setMessage(
                    if (lines.isEmpty()) "还没有加入任何书。\n\n点「添加书籍」从书架多选，加入后会自动开始跑。"
                    else lines.joinToString("\n\n")
                )
                .setPositiveButton("添加书籍") { _, _ ->
                    // 用**书架当前列表**，不是 ComicCache —— 后者只有已缓存的书，
// 而书架上大多是直接读外部存储的（这就是「有书却加不进来」的原因）
                    val comics = runCatching {
                        (a as? com.dsh.comic.LibraryActivity)?.shelfComics()
                            ?: com.dsh.comic.ComicCache.comics(a)
                    }.getOrDefault(emptyList())
                    if (comics.isEmpty()) {
                        Feedback.warn(a, "书架是空的", 25)
                    } else {
                        val names = comics.map { it.title }.toTypedArray()
                        val checked = BooleanArray(comics.size) { idx ->
                            qItems.any { it.bookKey == comics[idx].key && !it.isTerminal }
                        }
                        androidx.appcompat.app.AlertDialog.Builder(a)
                            .setTitle("选择要翻译的书")
                            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                                checked[which] = isChecked
                            }
                            .setPositiveButton("加入队列") { _, _ ->
                                val add = comics.filterIndexed { idx, _ -> checked[idx] }.map {
                                    com.dsh.comic.tasks.TranslateQueue.Item(
                                        bookKey = it.key,
                                        title = it.title,
                                        total = it.pageCount,
                                        // 存下原始信息：书架上大多是 SAF 书（不在 ComicCache 里），
                                        // 只按 key 去缓存找会一本都找不到，执行器要靠这几项重建 Comic
                                        uri = it.uri.toString(),
                                        kind = it.kind.name,
                                        sizeBytes = it.sizeBytes,
                                    )
                                }
                                com.dsh.comic.tasks.TranslateQueue.enqueue(a, add)
                                com.dsh.comic.tasks.TranslateQueueRunner.start(a)
                                // 补一次排期：Worker 可能已在之前那次 success 掉了，
                                // 新入队的书要在下次充电窗口被接上（KEEP 幂等，已在跑也无副作用）
                                com.dsh.comic.tasks.TranslateNightWorker.enqueue(a)
                                buildSettings(a, box)
                                a.flash("已加入 ${add.size} 本，开始串行翻译")
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
                .setNeutralButton(if (qRunning) "停止" else "开始") { _, _ ->
                    if (qRunning) {
                        com.dsh.comic.tasks.TranslateQueueRunner.stop()
                        a.flash("已请求停止：当前页跑完就停")
                    } else {
                        com.dsh.comic.tasks.TranslateQueueRunner.start(a)
                        a.flash("队列已开始")
                    }
                    buildSettings(a, box)
                }
                .setNegativeButton(if (qItems.any { it.isTerminal }) "清除已完成" else "关闭") { _, _ ->
                    com.dsh.comic.tasks.TranslateQueue.clearFinished(a)
                    buildSettings(a, box)
                }
                .show()
        })

        // 夜间自动翻译。只对**队列**生效，手动点「开始」不受影响。
        // 默认关：翻译走云端 OCR/LLM，耗电耗流量，不能像备份那样新装即开。
        val (nightRow, _) = UiKit.rowSwitchSub(
            a, R.drawable.ic_translate, "夜间自动翻译（充电时）",
            com.dsh.comic.tasks.TranslateNightWorker.statusText(a),
            Prefs.translateNightOn(a),
        ) { v ->
            Prefs.setTranslateNightOn(a, v)
            if (v) {
                com.dsh.comic.tasks.TranslateNightWorker.enqueue(a)
                a.flash("已开启：充电后自动续跑翻译队列")
            } else {
                com.dsh.comic.tasks.TranslateNightWorker.cancel(a)
                a.flash("已关闭夜间自动翻译")
            }
            buildSettings(a, box)
        }
        box.addView(nightRow)

        // C1 离线预增强：充电时把书库里的书提前增强好落盘（默认关，会占磁盘）。
        //
        // 副标题改成**实时进度**。原来只有一个开关，而 Worker 里
        // `setProgress(KEY_DONE/KEY_TOTAL/KEY_SAVED)` 一直在写、**没有任何地方读** ——
        // AI 上色真机 20~30 秒/页（原话的 4~5 秒是桌面 CPU 的数字）、一本要一个多小时，
        // 这期间用户完全看不到"在跑还是没跑"，
        // 很容易当成功能坏了。
        val enhanceOn = Prefs.offlineEnhanceOn(a)
        val (enhanceRow, enhanceSub) = UiKit.rowSwitchSub(
            a, R.drawable.ic_download, "离线预增强（充电时）",
            if (enhanceOn) "查询进度…" else "关闭时不会预增强",
            enhanceOn,
        ) { v ->
            Prefs.setOfflineEnhanceOn(a, v)
            if (v) OfflineEnhanceWorker.enqueueForLibrary(a) else OfflineEnhanceWorker.cancelAll(a)
            buildSettings(a, box)
            a.flash(if (v) "已排期：充电时预增强书库" else "离线预增强已关闭")
        }
        box.addView(enhanceRow)
        if (enhanceOn) {
            // 3 秒一刷：`.get` 是阻塞的 ListenableFuture，必须放 IO。
            // 先 cancel 旧协程再起新的 —— 见 progressPollJob 的注释。
            progressPollJob?.cancel()
            progressPollJob = a.lifecycleScope.launch {
                while (isActive) {
                    val t = withContext(Dispatchers.IO) {
                        OfflineEnhanceWorker.progressSummary(a)
                    }
                    if (!isActive) break
                    enhanceSub.text = t
                    delay(3000)
                }
            }
        } else {
            progressPollJob?.cancel()
            progressPollJob = null
        }
        // 上色自检报告。门禁拦下的页**不产 jpg**，所以"已落盘 N 页"
        // 里根本看不到它们；只在 logcat 留一行 = 跑完就没了。这里给用户一个入口，
        // 看到"哪本书被挡了几页、第几页因为哪项超标"。
        // 只列**当前后端+档位**：报告按后端分文件，其它后端的结果是另一回事。
        val qcBackendId = EnhanceBackends.currentId(a)
        val qcLevel = Prefs.superResLevel(a)
        val qcBooks = runCatching {
            ComicCache.comics(a).mapNotNull { c ->
                val es = BookQcReport.read(a, c.key, qcLevel, qcBackendId)
                if (es.isEmpty()) null else c.title to es
            }
        }.getOrDefault(emptyList())
        val qcFlagged = qcBooks.sumOf { pair -> pair.second.count { it.rejected } }
        box.addView(UiKit.rowChevron(
            a, R.drawable.ic_warn, "上色自检记录",
            if (qcBooks.isEmpty()) "暂无（上色跑完后才有）"
            else "${qcBooks.size} 本 · $qcFlagged 页被挡 · 点开看",
        ) {
            if (qcBooks.isEmpty()) {
                Feedback.ok(a, "还没有自检记录（上色跑完后才有）", 24)
                return@rowChevron
            }
            val titles = qcBooks.map { (title, es) -> "$title · ${BookQcReport.summary(es)}" }
                .toTypedArray<CharSequence>()
            android.app.AlertDialog.Builder(a)
                .setTitle("上色自检记录 · ${qcBooks.size} 本")
                .setItems(titles) { _, which ->
                    val (title, es) = qcBooks[which]
                    val text = es.sortedBy { it.index }.joinToString("\n") { it.describe() }
                    val tv = TextView(a).apply {
                        this.text = text
                        textSize = 11f
                        setTextColor(UiKit.cValue(a))
                        typeface = android.graphics.Typeface.MONOSPACE
                        setTextIsSelectable(true)
                        setPadding(UiKit.dp(a, 16), UiKit.dp(a, 10), UiKit.dp(a, 16), UiKit.dp(a, 6))
                    }
                    val sv = android.widget.ScrollView(a).apply { addView(tv) }
                    android.app.AlertDialog.Builder(a)
                        .setTitle("$title · ${BookQcReport.summary(es)}")
                        .setView(sv)
                        .setNeutralButton("复制全部") { _, _ ->
                            val cm = a.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("上色自检记录", text))
                            a.flash("已复制，粘给开发者即可")
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
                .setNegativeButton("关闭", null)
                .show()
        })

        // 增强方式（后端）：锐化/放大 vs AI 上色。
        // 选择与离线任务/阅读端共用同一份（Prefs → EnhanceBackends.currentId），
        // 切换后**已有结果按后端分目录**，互不覆盖，不用重算也不会串。
        val curBackendId = EnhanceBackends.currentId(a)
        val colorOk = runCatching { ColorizeBackend.available(a) }.getOrDefault(false)
        // 标签里带上**成本**。原来只写"黑白页变彩，慢"，
        // "慢"到什么程度、"占多少磁盘"用户完全不知道，而这是选它之前就该知道的：
        // 结果按 JPEG 落盘、每页数百 KB，一本可能上百 MB。
        //
        // 把「4~5 秒/页」改成实测值。那个数字是**桌面 CPU** 的
        // （`colorize_eval.py` 的 3.4~5.1 s/页），被搬到手机上当承诺用了 ——
        // 真机（Huawei JLN-AL00 / Kirin 960）实测 **20~30 秒/页**，差一个数量级。
        // 一本 200 页按 25 s/页 = 83 分钟，而且单轮预算只有 8 分钟（每轮约 19 页），
        // 要跑 11 个充电窗口才跑完 —— 用户有权在选它之前知道这件事。
        // 实测手机端上色不达标 —— 单一基准色相统一涂，发色对了、肤色陪葬。
        // 代码保留（PC 后端复用同一套 palette 逻辑），但标签上必须明说是实验，
        // 否则用户会以为"选它就能得到彩色漫画"。默认后端本来就是 cpu（OfflineEnhance.DEFAULT_BACKEND），
        // 全新安装不会走到这条路上，所以这里只需改文案，不动默认值。
        val colorLabel =
            if (colorOk) "AI 上色（实验，建议用 PC 后端；约 20~30 秒/页，占磁盘）"
            else "AI 上色（模型不可用）"
        // 多了「服务端上色」（PC 跑 1.7 GB 扩散模型，见 ServerColorizeBackend）。
        // 它必须和 `color` **并列**而不是替换：端侧适合没网/离线，服务端适合质量优先，
        // 而且两者落盘目录不同（后端 id 编进了路径），切换不会互相覆盖。
        // 没配地址时也照样列出来 —— 用户得先看见这一项，才知道要去填地址。
        val serverOk = runCatching { ServerColorizeBackend.available(a) }.getOrDefault(false)
        val serverLabel =
            if (serverOk) "服务端上色（PC 算，质量最好，需同一局域网）" else "服务端上色（还没填 PC 地址）"
        val backendOpts = listOf(
            OfflineEnhance.DEFAULT_BACKEND, ColorizeBackend.id, ServerColorizeBackend.id,
        )
        val backendLabels = arrayOf(
            "锐化 / 放大（快，不改内容）", colorLabel, serverLabel,
        )
        val backendIdx = backendOpts.indexOf(curBackendId).coerceAtLeast(0)
        box.addView(UiKit.rowChevron(a, R.drawable.ic_recent, "预增强方式",
            backendLabels[backendIdx]
        ) {
            android.app.AlertDialog.Builder(a)
                .setTitle("预增强方式")
                .setSingleChoiceItems(backendLabels, backendIdx) { d, which ->
                    val picked = backendOpts[which]
                    if (picked == ColorizeBackend.id && !colorOk) {
                        a.flash("模型没装上，AI 上色不可用")
                        d.dismiss()
                        buildSettings(a, box)
                    } else if (picked == ServerColorizeBackend.id && !serverOk) {
                        // 选了但没地址 = 每页都会跳过。别让用户带着这个状态退出设置页，
                        // 直接把他送到地址输入框。
                        d.dismiss()
                        serverUrlDialog(a) {
                            // ★ 只有真填了地址才算选中。`EnhanceBackends.choose` 会在
                            // 「首选不可用」时兜底成 `cpu`，所以先存后端再存地址的话，
                            // 设置页会立刻把这一项弹回「锐化/放大」，看起来像没保存成功。
                            if (ServerColorizeBackend.available(a)) {
                                Prefs.setEnhanceBackend(a, ServerColorizeBackend.id)
                                a.flash("已切换到服务端上色")
                            }
                            buildSettings(a, box)
                        }
                    } else {
                        Prefs.setEnhanceBackend(a, picked)
                        // ★ 原来直接拼 `$picked` —— 那是内部 id（"cpu"/"color"），
                        // 用户会看到「已切换：color（下次充电时生效…）」。换成中文名。
                        val pickedName = when (picked) {
                            ColorizeBackend.id -> "AI 上色"
                            ServerColorizeBackend.id -> "服务端上色"
                            else -> "锐化 / 放大"
                        }
                        a.flash("已切换：$pickedName（下次充电时生效，已有结果不受影响）")
                        d.dismiss()
                        buildSettings(a, box)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
        // 服务端地址：只在选了 server 后端时出现。常驻一个用不上的输入项只会让设置页变长。
        if (curBackendId == ServerColorizeBackend.id) {
            val srv = Prefs.serverColorizeUrl(a)
            box.addView(UiKit.rowValue(a, R.drawable.ic_open_in_browser, "PC 地址",
                srv.ifBlank { "未设置（点此填写）" }
            ) {
                serverUrlDialog(a) { buildSettings(a, box) }
            })
            // 质量档。四档不是"猜的档位"，是 4 本书的真值实测
            // （ΔE76 + 秒/页），所以把数字直接写在选项里——用户有权在选之前知道
            // "最高"要花 20 秒/页换 1.3 个 ΔE 到底值不值。
            // 两个参数（res / ensemble）由后端拼进 `/colorize`，见 ServerColorizeBackend.Quality。
            val q = ServerColorizeBackend.Quality.ofPrefs(a)
            box.addView(UiKit.rowValue(a, R.drawable.ic_chart, "上色质量",
                "${q.label} · ${q.cost}"
            ) {
                val qs = ServerColorizeBackend.Quality.values()
                val labels = Array(qs.size) { "${qs[it].label} —— ${qs[it].cost}" }
                val cur = qs.indexOfFirst { it == q }.coerceAtLeast(0)
                android.app.AlertDialog.Builder(a)
                    .setTitle("上色质量（PC 算，越高质量越慢）")
                    .setSingleChoiceItems(labels, cur) { d, which ->
                        Prefs.setServerColorizeQuality(a, which)
                        d.dismiss()
                        buildSettings(a, box)
                        a.flash("上色质量：${qs[which].label}")
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            })
        }
        // 占用是**三层目录遍历**（每本书一个目录、每档一个子目录、
        // 每页一个文件），4000 页就是 4000 次 `length`。原来同步算在 buildSettings 里，
        // 而设置页每次切页都会重建 —— 上色跑得多的机器上，切一次设置页就顿一下。
        // 现在先摆「计算中…」，后台算完回填（tag 做 token，防止旧的算完盖掉新的）。
        val (offRow, offValue) = UiKit.rowChevronPair(a, R.drawable.ic_delete, "清除离线预增强",
            "计算中…") {
            val off = Prefs.offlineEnhanceOn(a)
            // 先关排期再删文件：不然删到一半任务又把新结果写回来
            Prefs.setOfflineEnhanceOn(a, false)
            OfflineEnhanceWorker.cancelAll(a)
            // 删文件同样是遍历，也不能放主线程
            a.lifecycleScope.launch {
                val freed = withContext(Dispatchers.IO) { OfflineEnhanceStore.clearAll(a) }
                if (a.isDestroyed || a.isFinishing) return@launch
                buildSettings(a, box)
                a.flash("已清除 ${fmt(freed)}" + if (off) "（预增强已关）" else "")
            }
        }
        box.addView(offRow)
        val offToken = Any()
        offValue.tag = offToken
        a.lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) { OfflineEnhanceStore.totalBytes(a) }
            // 页面被重建过就丢弃这次结果（tag 已经不是我们的 token）
            if (offValue.tag !== offToken || a.isDestroyed) return@launch
            offValue.text = "当前占用 ${fmt(bytes)}"
        }
        // 生肉翻译：在线译文走彩云小译（国内直连）。默认官方测试 Token，可换自己的。
        box.addView(UiKit.rowChevron(a, R.drawable.ic_translate, "翻译 API Token",
            if (Prefs.caiyunToken(a) == PageTranslator.PUBLIC_TOKEN)
                "默认测试 Token（建议换成自己的）"
            else
                "已使用自定义 Token"
        ) {
            val et = EditText(a).apply {
                hint = "彩云小译 Token"
                setText(Prefs.caiyunToken(a)); maxLines = 1
                inputType = android.text.InputType.TYPE_CLASS_TEXT
            }
            val box2 = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0)
            }
            box2.addView(et)
            box2.addView(TextView(a).apply {
                text = "阅读器「翻译本页」用它在线上把日文译成中文（OCR 在本地，译文走网络）。\n" +
                    "去 platform.caiyunapp.com 注册可申请自己的 Token（免费 100 万字/月，测试 Token 不保证可用）；\n" +
                    "彩云不可用时自动尝试 Google 翻译（仅海外网络可达）。同一条译文只翻一次，之后走本机缓存。"
                textSize = 11f
                setPadding(0, dp(a, 8), 0, 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
            })
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle("翻译 API Token")
                .setView(box2)
                .setPositiveButton("保存") { _, _ ->
                    Prefs.setCaiyunToken(a, et.text.toString())
                    buildSettings(a, box)
                    a.flash("翻译 Token 已保存")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
        // 云端 LLM 通道：OpenAI 兼容端点，典型用法是自建 Sakura。
        // 与彩云/Google 那两级「通用机翻」的本质区别：这一级复用本地 LLM 那一套
        // prompt / 术语表 / 掩码 / 跨页上下文 / 质量闸门。
        // ⚠ 隐私：开了这一级，**日文原文会发到该端点**，所以默认关、且文案必须写明。
        // 入口改成「配置列表」。
        //
        // 原来的痛点（用户原话）：「每次换个模型都要改一次，用 deepseek 也要换一个 key」——
        // 换端点要重填 URL/Key/模型三项，漏一项就静默降级到彩云。
        // 现在：点这一行 → 列出所有配置 → 点一下切换；要加新的才进编辑框。
        // editIdx = null 为新增（字段留空）；非 null 为就地编辑当前配置（回填名称/地址/模型，Key 不回显）。
        val openCloudEditor: (Int?) -> Unit = { editIdx ->
            val profilesBefore = Prefs.cloudProfiles(a)
            val editIndex = editIdx?.takeIf { it in profilesBefore.indices }
            val editing = editIndex?.let { profilesBefore[it] }
            val prefill = com.dsh.comic.llm.CloudProfileEdit.prefill(editing)
            val on = UiKit.tintSwitch(a, androidx.appcompat.widget.SwitchCompat(a).apply {
                text = "启用云端 LLM 通道"
                isChecked = Prefs.cloudLlmOn(a)
                setPadding(0, dp(a, 4), 0, dp(a, 4))
            })
            val etName = EditText(a).apply {
                hint = "配置名（如 家里 Sakura / DeepSeek）"
                maxLines = 1
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                setText(prefill.name)
            }
            // **新增配置时字段一律留空**（prefill 为全空）。
            // 原来三个字段都预填「当前生效配置」的值，用户输入会**追加**在后面，
            // 拼出 `https://api.deepseek.com/https://xxx…` 这种垃圾配置，保存后才发现
            // （真机踩到，还连累 model 变成 `sakura-7bdeepseek-chat`）。
            // 编辑时回填的是**被编辑的那一条**（不是当前生效配置），保存走替换而不是追加。
            val etUrl = EditText(a).apply {
                hint = "https://…/v1/chat/completions"
                maxLines = 1
                inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
                setText(prefill.url)
            }
            val etKey = EditText(a).apply {
                // 编辑时不回显已有 Key：留空保存沿用原 Key（见 CloudProfileEdit.resolveKey）。
                hint = com.dsh.comic.llm.CloudProfileEdit.keyHint(editing != null)
                maxLines = 1
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val etModel = EditText(a).apply {
                hint = "模型名（如 sakura-7b / deepseek-chat）"
                maxLines = 1
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                setText(prefill.model)
            }
            // 云端 OCR 地址已从这里**移走**（提成设置页独立一行）。
            // 留在这儿的副作用是：保存任意一条 LLM 配置都会顺带覆盖全局 OCR 地址，
            // 并把新建的那条设为当前 —— 只想改 OCR 端口的人被迫动 LLM 配置。
            val box3 = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0)
            }
            // 主流大模型预设（只填 URL+模型名，不含 Key）。横向滚动避免按钮挤成一团。
            val presets = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(a, 8), 0, 0)
            }
            com.dsh.comic.llm.CloudLlmPresets.ALL.forEach { preset ->
                presets.addView(android.widget.Button(a, null, android.R.attr.buttonStyleSmall).apply {
                    text = preset.name
                    textSize = 11f
                    setOnClickListener {
                        etName.setText(preset.name)
                        etUrl.setText(preset.baseUrl)
                        etModel.setText(preset.model)
                        if (preset.note.isNotEmpty()) a.flash(preset.note)
                    }
                })
            }
            val presetScroll = android.widget.HorizontalScrollView(a).apply {
                isHorizontalScrollBarEnabled = false
                addView(presets)
            }
            box3.addView(on)
            box3.addView(presetScroll)
            box3.addView(etName)
            box3.addView(etUrl)
            box3.addView(etKey)
            box3.addView(etModel)
            box3.addView(TextView(a).apply {
                text = "云端主流大模型 / 自建 Sakura 端点（本地模型未启用或未覆盖的行才会用）。" +
                    "prompt / 术语表 / 掩码 / 跨页上下文 / 质量闸门 / 坏行单句重问与本地完全同一套。\n\n" +
                    "⚠ 开启后「日文原文会发送到该服务」，请只填你自己信任的端点，不要把 Key 发给他人。\n\n" +
                    "点上面预设会自动填 URL 和模型名，只需粘自己的 Key；地址填基址或完整的 /chat/completions 都行。\n" +
                    "自建 Sakura：Ollama 跑 sakura-v2 → http://192.168.x.x:11434/v1（模型名填 ollama list 里的名字，Key 留空）。\n" +
                    "详见仓库 docs/云端翻译自建指南.md。想在外面（移动数据）也能用：电脑和手机都装 Tailscale，把地址换成电脑的 100.x 地址即可。"
                textSize = 11f
                setPadding(0, dp(a, 8), 0, 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
            })
            val dlg = androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle(if (editing != null) "编辑云端 LLM 配置" else "云端 LLM 翻译")
                .setView(box3)
                .setPositiveButton(if (editing != null) "保存修改" else "保存为配置") { _, _ ->
                    val url = etUrl.text.toString().trim()
                    if (url.isNotEmpty()) {
                        CleartextPolicy.hint(url)?.let { Feedback.warn(a, it, 30) }
                    }
                    // ★ 存成**一条配置**而不是三个散字段：
                    // 这样以后切换端点只需点一下，不用重填 URL/Key/模型。
                    // 编辑态由 CloudProfileEdit 原位替换（Key 留空沿用原 Key），新增才追加。
                    val form = com.dsh.comic.llm.CloudProfileEdit.Form(
                        name = etName.text.toString(),
                        url = url,
                        keyInput = etKey.text.toString(),
                        model = etModel.text.toString(),
                    )
                    val list = com.dsh.comic.llm.CloudProfileEdit.apply(profilesBefore, editIndex, form)
                    Prefs.setCloudProfiles(a, list)
                    Prefs.setCloudProfileIndex(
                        a, com.dsh.comic.llm.CloudProfileEdit.targetIndex(profilesBefore.size, editIndex, list.size)
                    )
                    // 这里**不再**动 OCR 地址（已提成设置页独立一行）。
                    // 原来这一行会让「新建 LLM 配置」顺带覆盖全局 OCR 地址。
                    Prefs.setCloudLlmOn(a, on.isChecked && url.isNotEmpty())
                    buildSettings(a, box)
                    val savedName = list.getOrNull(Prefs.cloudProfileIndex(a))?.name ?: ""
                    a.flash(if (editing != null) "已更新配置「$savedName」" else "已保存配置「$savedName」")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton("测试连接", null)
                .show()
            // 「测试连接」：保存前先用当前输入测一次，避免存完翻页才发现 Key/URL/模型写错。
            // 编辑态 Key 留空时用原 Key 测（输入新 Key 则用新 Key，但绝不回显）。
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                val probeProfile = Prefs.CloudProfile(
                    name = etName.text.toString().trim(),
                    url = etUrl.text.toString().trim(),
                    key = com.dsh.comic.llm.CloudProfileEdit.resolveKey(editing, etKey.text.toString()),
                    model = etModel.text.toString().trim(),
                )
                val loading = Feedback.loading(a, "正在测试连接…")
                a.lifecycleScope.launch {
                    val r = withContext(Dispatchers.IO) {
                        com.dsh.comic.llm.CloudLlmProbe.probe(probeProfile)
                    }
                    loading.dismiss()
                    if (r.ok) Feedback.ok(a, r.message, 48) else Feedback.err(a, r.message, 48)
                }
            }
        }

        // 配置列表入口：一行显示当前配置，点开是「切换 / 新增 / 删除」
        val profiles = Prefs.cloudProfiles(a)
        val active = Prefs.activeCloudProfile(a)
        box.addView(UiKit.rowChevron(a, R.drawable.ic_translate, "云端 LLM 翻译",
            when {
                !Prefs.cloudLlmOn(a) -> "未启用（走本地 / 彩云 / Google）"
                active == null -> "已开启，点进来新增配置（含主流大模型预设）"
                else -> "已开启 · ${active.name}（${active.model}）"
            }
        ) {
            val cur = Prefs.cloudProfiles(a)
            // 列表改用**带图标的行**（UiKit.rowAction），不再用 emoji 文本项：
            // 原来靠 "✓ / ＋ / 🗑" 这些字符撑排面，跟全站图标风格不搭，删除那个
            // 垃圾桶 emoji 在不同 ROM 上还长得不一样（真机上很突兀）。
            val sheet = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(a, 8), 0, dp(a, 8))
            }
            val active = Prefs.cloudProfileIndex(a)
            // 切换后**就地刷新本列表**。
            // 原来点一行只重建了下面的设置页，弹窗里的勾选和「（当前）」留在原地，
            // 看起来像"点了没反应"，必须关掉重开才看到切换成功（真机反馈）。
            // 所以这里保留每行的图标/标题/副标题引用，点完立刻改它们。
            // 元素类型必须是 ViewGroup（不能写 View）：repaint 里要 getChildAt 改图标，
            // View 上没有这个方法 —— 上一版就是这里编译不过。
            val rows = ArrayList<Triple<android.view.ViewGroup, android.widget.TextView, android.widget.TextView>>()
            fun repaint(nowIdx: Int) {
                rows.forEachIndexed { i, (row, title, value) ->
                    // 只有当前生效的那条打勾；其余用翻译图标。
                    (row.getChildAt(0) as? android.widget.ImageView)
                        ?.setImageResource(if (i == nowIdx) R.drawable.ic_check_all else R.drawable.ic_translate)
                    title.text = cur[i].name + if (i == nowIdx) "（当前）" else ""
                    value.text = cur[i].model
                }
            }
            for ((i, p) in cur.withIndex()) {
                val (row, value) = UiKit.rowActionPair(
                    a,
                    // 只有当前生效的那条打勾；其余用翻译图标。
                    // 之前一律打勾，两条配置看起来"都被选中"，反而误导。
                    if (i == active) R.drawable.ic_check_all else R.drawable.ic_translate,
                    p.name + if (i == active) "（当前）" else "",
                    p.model,
                ) {
                    Prefs.setCloudProfileIndex(a, i)
                    Prefs.setCloudLlmOn(a, true)
                    repaint(i)
                    buildSettings(a, box)
                    a.flash("已切换到「${p.name}」")
                }
                rows += Triple(row, row.getChildAt(1) as android.widget.TextView, value)
                sheet.addView(row)
            }
            var listDlg: androidx.appcompat.app.AlertDialog? = null
            if (cur.isNotEmpty()) sheet.addView(UiKit.gap(a, 6))
            sheet.addView(
                UiKit.rowAction(a, R.drawable.ic_translate, "编辑当前配置", null) {
                    val idx = Prefs.cloudProfileIndex(a)
                    listDlg?.dismiss()
                    if (idx >= 0) openCloudEditor(idx)
                }
            )
            sheet.addView(
                UiKit.rowAction(a, R.drawable.ic_add_folder, "新增配置", null) {
                    listDlg?.dismiss()
                    openCloudEditor(null)
                }
            )
            if (cur.isNotEmpty()) {
                sheet.addView(
                    UiKit.rowAction(a, R.drawable.ic_delete, "删除当前配置", null) {
                        val idx = Prefs.cloudProfileIndex(a)
                        val name = cur.getOrNull(idx)?.name ?: ""
                        // 删除前确认一次：配置里含 Key/地址，误触后只能重填。
                        androidx.appcompat.app.AlertDialog.Builder(a)
                            .setTitle("删除配置「$name」？")
                            .setMessage("只删除这一条云端 LLM 配置（地址 / Key / 模型名），不影响其他配置和已缓存译文。")
                            .setPositiveButton("删除") { _, _ ->
                                val left = cur.toMutableList().also { it.removeAt(idx.coerceIn(0, cur.size - 1)) }
                                Prefs.setCloudProfiles(a, left)
                                Prefs.setCloudProfileIndex(a, 0)
                                listDlg?.dismiss()
                                buildSettings(a, box)
                                a.flash("已删除「$name」")
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                )
            }
            if (cur.isEmpty()) {
                // 一条都没有：直接进编辑框，少一次点击
                openCloudEditor(null)
                return@rowChevron
            }
            val created = androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle("云端 LLM 配置")
                .setView(sheet)
                .setNegativeButton("关闭", null)
                .setNeutralButton("测试当前", null)
                .show()
            listDlg = created
            created.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                val p = Prefs.activeCloudProfile(a) ?: return@setOnClickListener
                val loading = Feedback.loading(a, "正在测试「${p.name}」…")
                a.lifecycleScope.launch {
                    val r = withContext(Dispatchers.IO) {
                        com.dsh.comic.llm.CloudLlmProbe.probe(p)
                    }
                    loading.dismiss()
                    if (r.ok) Feedback.ok(a, r.message, 48) else Feedback.err(a, r.message, 48)
                }
            }
        })
        // **清除全部译文**（全局）。
        //
        // 单本清理在阅读器长按菜单里，但「书架上每本都被翻过、且都带旧版本脏数据」
        // 时一本本点根本清不完（实测：3070 条记录里 300 页被重复翻，第 7 页 24 次）。
        // 这里给一个整目录清理入口，并在确认框里说清「删什么、不删什么」。
        run {
            val kb = com.dsh.comic.translate.TranslateStore.totalBytesKb(a)
            val books = com.dsh.comic.translate.TranslateStore.bookCount(a)
            box.addView(UiKit.rowChevron(a, R.drawable.ic_delete, "清除全部译文",
                if (kb <= 0) "没有译文缓存" else "$books 本 · 约 ${fmt(kb.toLong() * 1024)}"
            ) {
                androidx.appcompat.app.AlertDialog.Builder(a)
                    .setTitle("清除全部译文")
                    .setMessage(
                        "会删除所有书的译文、渲染图、整本翻译断点和待翻译队列条目" +
                            "（${books} 本，约 ${fmt(kb.toLong() * 1024)}）。\n\n" +
                            "原始漫画文件不受影响；清除后需要重新翻译。\n\n" +
                            "适用场景：旧版本留下的重复/低质量译文，想一次性重来。"
                    )
                    .setPositiveButton("全部清除") { _, _ ->
                        // 先停掉在途队列：否则后台仍会逐页写译文/断点，清空后磁盘又长出新译文、通知栏还在跑。
                        if (com.dsh.comic.tasks.TranslateQueueRunner.isRunning) {
                            com.dsh.comic.tasks.TranslateQueueRunner.abort()
                        }
                        val freed = com.dsh.comic.translate.TranslateStore.clearAll(a)
                        // 断点 task.json 已随译文目录删除，队列 SP 里残留的 DONE/陈旧计数也要清掉，
                        // 否则重进设置页还能看到已完成/失败的旧条目。
                        com.dsh.comic.tasks.TranslateQueue.clearAll(a)
                        buildSettings(a, box)
                        a.flash("已清除，释放 ${fmt(freed.toLong() * 1024)}")
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            })
        }
        // 云端识别服务（OCR）提成**独立一行**。
        //
        // 原来它只存在于「云端 LLM 翻译 → 新增配置」对话框里（etOcr），而那个对话框的
        // 保存按钮会顺带 `setCloudOcrUrl` + 把新建配置设为当前 + 重设开关 ——
        // 也就是「只想改一下 OCR 端口」也得凭空造一条 LLM 配置、还把当前配置切走。
        // OCR 地址本来就是**全局单值**（CloudProfile 只有 name/url/key/model，没有 ocr 字段），
        // 挂在配置对话框里纯属历史遗留，这里给它自己的入口，并把对话框里那个字段删掉。
        val (ocrOnRow, _) = UiKit.rowSwitchSub(
            a, R.drawable.ic_translate, "允许使用云端 OCR 服务",
            if (Prefs.cloudOcrManualOn(a)) "已开启：识别时会把整页图片上传到配置的地址"
            else "已关闭（默认）：只用本机 ML Kit，配了地址也不自动上传",
            Prefs.cloudOcrManualOn(a),
        ) { on ->
            Prefs.setCloudOcrManualOn(a, on)
            a.flash(if (on) "已允许云端 OCR；请确认地址可达" else "已关闭云端 OCR，只用本机识别")
            buildSettings(a, box)
        }
        box.addView(ocrOnRow)
        val ocrUrlNow = Prefs.cloudOcrUrl(a)
        box.addView(UiKit.rowChevron(a, R.drawable.ic_translate, "云端识别服务（OCR）",
            when {
                ocrUrlNow.isNotEmpty() -> ocrUrlNow
                Prefs.cloudOcrUrlLan(a).isNotEmpty() || Prefs.cloudOcrUrlWan(a).isNotEmpty() ->
                    "三级自动切换 · " + listOfNotNull(
                        Prefs.cloudOcrUrlLan(a).takeIf { it.isNotEmpty() }?.let { "在家" },
                        Prefs.cloudOcrUrlWan(a).takeIf { it.isNotEmpty() }?.let { "外出" },
                    ).joinToString(" → ") +
                        (if (Prefs.cloudOcrFallbackLocal(a)) " → 本机" else "")
                else -> "未启用（只用本机 ML Kit）"
            }
        ) {
            // **三级端点**，自动切换。
            //
            // ① 在家（局域网）：1.3 秒/页，最快。3 秒超时——连不上说明不在家，别浪费时间。
            // ② 外出（公网/隧道）：约 6 秒/页，走 VPS 反向隧道，家里电脑开着就可用。
            // ③ 都连不上：回退本机 ML Kit（覆盖率低但不会让队列一页不跑）。
            val etLan = android.widget.EditText(a).apply {
                setText(Prefs.cloudOcrUrlLan(a))
                hint = "在家：http://192.168.x.x:8770/ocr"
                maxLines = 1
                inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            val etWan = android.widget.EditText(a).apply {
                setText(Prefs.cloudOcrUrlWan(a))
                hint = "外出：https://你的隧道域名/ocr"
                maxLines = 1
                inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            val fallback = UiKit.tintSwitch(a, androidx.appcompat.widget.SwitchCompat(a).apply {
                text = "两个都连不上时用本机 ML Kit（不中止批量任务）"
                textSize = 12f
                isChecked = Prefs.cloudOcrFallbackLocal(a)
                setPadding(0, dp(a, 8), 0, 0)
            })
            val pad = android.widget.LinearLayout(a).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0)
            }
            pad.addView(android.widget.TextView(a).apply {
                text = "① 在家（局域网，最快）"
                textSize = 11f
                setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
            })
            pad.addView(etLan)
            pad.addView(android.widget.TextView(a).apply {
                text = "② 外出（公网 / VPS 反向隧道）"
                textSize = 11f
                setPadding(0, dp(a, 8), 0, 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
            })
            pad.addView(etWan)
            pad.addView(fallback)
            pad.addView(android.widget.TextView(a).apply {
                text = "PC 上的 comic-text-detector + manga-ocr。\n" +
                    "按 ①②③ 顺序自动切换：① 用 3 秒短超时（不在家就别等），" +
                    "② 给 12 秒连接超时。\n\n" +
                    "两个都留空 = 只用本机 ML Kit（识别率低很多）。"
                textSize = 11f
                setPadding(0, dp(a, 8), 0, 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
            })
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle("云端识别服务（OCR）")
                .setView(pad)
                .setPositiveButton("保存") { _, _ ->
                    Prefs.setCloudOcrUrlLan(a, etLan.text.toString())
                    Prefs.setCloudOcrUrlWan(a, etWan.text.toString())
                    Prefs.setCloudOcrFallbackLocal(a, fallback.isChecked)
                    // 旧单值清掉，避免与三级配置打架
                    Prefs.setCloudOcrUrl(a, "")
                    buildSettings(a, box)
                    a.flash("已保存（自动切换已启用）")
                }
                .setNeutralButton("清空") { _, _ ->
                    Prefs.setCloudOcrUrl(a, "")
                    Prefs.setCloudOcrUrlLan(a, "")
                    Prefs.setCloudOcrUrlWan(a, "")
                    buildSettings(a, box)
                    a.flash("已清空，只用本机 ML Kit")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })

        // 用户可选：翻译优先云端大模型（公开版默认 false = 本地优先）。云端配置类硬错误不误走彩云，仍可回落本地。
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_translate, "翻译优先：云端大模型",
            Prefs.translateCloudFirst(a)) { on ->
            Prefs.setTranslateCloudFirst(a, on)
            a.toastOk(
                if (on) "顺序：云端大模型 → 本地模型 → 彩云 → Google"
                else "顺序：本地模型 → 云端大模型 → 彩云 → Google"
            )
        })

        // 本地翻译模型（llama.cpp JNI，完全离线）：下载/启用/删除 GGUF。
        // 选中 ≠ 生效：还要文件下载完整 + native 加载成功，任一失败翻译自动走在线降级，
        // 所以这里的状态展示按「未下载 / 已下载 / 已就绪」三档，跟 isReady 对齐。
        //
        // 这一行的文案会**自己变**（模型被 `onTrimMemory` 释放 / 被
        // `MangaOcr` 就地加载）。用 rowChevronPair 把右侧 TextView 交给 Activity 存着，
        // 状态一变就地改这一行 —— 不然用户看到的是一句谎话（见 LibraryActivity.llmRowValue）。
        val (llmRow, llmValue) = UiKit.rowChevronPair(
            a, R.drawable.ic_translate, "本地翻译模型", llmModelSummary(a)
        ) {
            showLlmModelDialog(a, box)
        }
        a.llmRowValue = llmValue
        box.addView(llmRow)
        // 术语表入口：设置页没有「当前书」概念，弹列表让用户挑。
        // 不能只列「已存在的术语表文件」——那样第一条永远建不出来（目录是空的就进不去，
        // 进不去就建不了，死循环）。所以改为以**书库里的书**为主，已有的打个勾。
        box.addView(UiKit.rowChevron(a, R.drawable.ic_translate, "术语表",
            "管理全书译法的固定用词") {
            val existing = runCatching {
                java.io.File(a.filesDir, "glossary")
                    .listFiles { f -> f.isFile && f.name.endsWith(".json") }
                    ?.map { it.name.removeSuffix(".json") }
                    .orEmpty()
            }.getOrDefault(emptyList()).toSet()
            // 书库索引里每本书的 key = originUri 的 lastPathSegment（与 Comic.key 同口径）
            val books = libraryBookKeys(a)
            val items = ArrayList<Pair<String, String>>()
            books.forEach { (t, k) -> items += (if (k in existing) "✓ $t" else t) to k }
            // 有术语表但书已不在书库里的，也列出来，否则用户看不到它
            existing.filter { k -> books.none { it.second == k } }
                .forEach { items += "✓ $it" to it }
            if (items.isEmpty()) {
                androidx.appcompat.app.AlertDialog.Builder(a)
                    .setTitle("术语表")
                    .setMessage("书库是空的。先导入一本书，翻译几页之后再回来。")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else {
                androidx.appcompat.app.AlertDialog.Builder(a)
                    .setTitle("选择要管理术语表的书")
                    .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                        a.startActivity(
                            android.content.Intent(a, GlossaryActivity::class.java)
                                .putExtra(GlossaryActivity.EXTRA_BOOK_KEY, items[which].second)
                                .putExtra(GlossaryActivity.EXTRA_BOOK_TITLE, items[which].first.removePrefix("✓ "))
                        )
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        })
        // 上色调色板：ColorizeBackend 建板后刻意不逐页更新（防基准漂移，见 paletteSnap 注释）。
        // 换了风格对不上的书，在这里清掉色板，下一次上色会用那一页重新建板。
        box.addView(UiKit.rowChevron(a, R.drawable.ic_palette, "上色调色板",
            "清掉某本书的色板，下次上色重建") {
            val existing = runCatching {
                java.io.File(a.filesDir, "palette")
                    .listFiles { f -> f.isFile && f.name.endsWith(".json") }
                    ?.map { it.name.removeSuffix(".json") }
                    .orEmpty()
            }.getOrDefault(emptyList()).toSet()
            // 书库 key 与术语表同一口径：originUri 的 lastPathSegment
            val books = libraryBookKeys(a)
            val items = ArrayList<Pair<String, String>>()
            books.forEach { (t, k) -> items += (if (k in existing) "✓ $t" else t) to k }
            // 色板还在但书已不在书库里的，也列出来，否则清不掉
            existing.filter { k -> books.none { it.second == k } }
                .forEach { items += "✓ $it" to it }
            if (items.isEmpty()) {
                androidx.appcompat.app.AlertDialog.Builder(a)
                    .setTitle("上色调色板")
                    .setMessage("书库是空的。先用 AI 上色处理一页，之后这里就能管理色板。")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else {
                androidx.appcompat.app.AlertDialog.Builder(a)
                    .setTitle("选择要管理色板的书")
                    .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                        val key = items[which].second
                        val title = items[which].first.removePrefix("✓ ")
                        if (key !in existing) {
                            a.flash("这本书还没有色板（上色一页后会自动建板）")
                        } else {
                            androidx.appcompat.app.AlertDialog.Builder(a)
                                .setTitle(title)
                                .setItems(arrayOf("查看 / 钉色板（改全书主色）", "清除色板（下次上色重建）")) { _, which2 ->
                                    when (which2) {
                                        0 -> showPaletteEditor(a, key, title)
                                        else -> androidx.appcompat.app.AlertDialog.Builder(a)
                                            .setTitle("清除色板？")
                                            .setMessage("清掉后这本书的跨页色彩基准会丢失；下次上色会用那一页重新建板，之前各页的颜色不会再统一到新基准。")
                                            .setPositiveButton("清除") { _, _ ->
                                                PaletteStore.clear(a, key)
                                                a.flash("色板已清除，下次上色将重建")
                                            }
                                            .setNegativeButton(android.R.string.cancel, null)
                                            .show()
                                    }
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        })
        box.addView(UiKit.rowAction(a, R.drawable.ic_settings, "清除全部阅读进度") {
            confirmClear(
                a, "清除全部阅读进度？",
                "将清掉 ${a.progressCount()} 本书的阅读位置。\n\n" +
                    "清除后这些书都会从第 1 页开始（漫画文件、合集与标签不受影响）。\n\n" +
                    "崩溃/失败诊断日志不受影响，可在调试区单独清除。",
                "清除"
            ) { Prefs.clearAllProgress(a) { key -> !PrivateShelf.isHidden(a, key) }; a.refreshShelf(); a.flash("已清除全部阅读进度") }
        })
        box.addView(UiKit.rowAction(a, R.drawable.ic_cache, "清空封面缓存",
            a.coverCacheSummary()) {
            confirmClear(a, "清空封面缓存？", a.coverCacheClearPrompt(), "清空") {
                CoverLoader.clear(a); buildSettings(a, box); a.flash("封面缓存已清空")
            }
        })
        box.addView(UiKit.rowAction(a, R.drawable.ic_settings, "重新选择漫画文件夹") {
            a.pickFolder()
        })

        box.addView(UiKit.gap(a))

        // - ----- ---- 子页入口 - ----- ----
        box.addView(UiKit.groupTitle(a, "更多"))
        box.addView(UiKit.rowChevron(a, R.drawable.ic_settings, "阅读器设置") {
            showReaderSettings(a)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_discover, "订阅管理",
            "${Prefs.enabledSources(a).size} 个") {
            a.switchTab(LibraryActivity.TAB_DISCOVER)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_cache, "缓存管理") {
            a.switchTab(LibraryActivity.TAB_CACHE)
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_discover, "网络来源",
            "${Prefs.remoteSources(a).size} 个") {
            a.startActivity(android.content.Intent(a, RemoteActivity::class.java))
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_search, "在线漫画（书源）",
            "${SourceStore.list(a).size} 个") {
            a.startActivity(android.content.Intent(a, OnlineActivity::class.java))
        })
        box.addView(UiKit.rowChevron(a, R.drawable.ic_discover, "Mihon 扩展（实验）",
            "APK 扩展") {
            a.startActivity(android.content.Intent(a, MihonActivity::class.java))
        })
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_download, "启动时检查源订阅更新",
            Prefs.repoAutoCheck(a)) { on ->
            Prefs.setRepoAutoCheck(a, on)
            a.toastOk(if (on) "启动时会静默比对新版本（一天最多一次）" else "不再自动检查源订阅")
        })
        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "导入漫画文件",
            "整批收进书架") { a.importFolderPick() })
        box.addView(UiKit.rowAction(a, R.drawable.ic_scan, "扫描手机上的漫画",
            "下载目录 / 存储卡") { a.scanDeviceForComics() })
        box.addView(UiKit.gap(a))

        // - ----- ---- 关于 - ----- ----
        box.addView(UiKit.groupTitle(a, "关于"))
        // 翻译失败记录：崩溃是「App 没了」，失败是「这页没翻成」——
        // 后者安静得多：一本 200 页挂 30 页，界面上只是"完成（失败 30）"，
        // 翻回去才发现哪页还是日文，而且跑完就再也查不到原因。
        // 有才显眼（>0 报条数），没有也保留这一行 —— 用户得知道证据在哪。
        val failCount = runCatching { FailureLog.count(a) }.getOrDefault(0)
        box.addView(UiKit.rowChevron(
            a, R.drawable.ic_warn, "翻译失败记录",
            if (failCount > 0) "近 24 小时 $failCount 处 · 点开看" else "近 24 小时无"
        ) {
            val entries = runCatching { FailureLog.recent(a) }.getOrDefault(emptyList())
            if (entries.isEmpty()) {
                Feedback.ok(a, "近 24 小时没有失败记录（这是好事）", 24)
                return@rowChevron
            }
            val df = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            val text = buildString {
                val byArea = entries.groupingBy { it.area }.eachCount()
                appendLine("共 ${entries.size} 处 · " + byArea.entries.joinToString(" · ") { "${FailureLog.areaLabel(it.key)} ${it.value}" })
                appendLine()
                entries.forEach { e ->
                    append(df.format(java.util.Date(e.ts))).append("  ")
                    if (e.page >= 0) append("第 ${e.page + 1} 页  ")
                    append(e.msg).append('\n')
                }
            }
            val tv = TextView(a).apply {
                this.text = text.trim()
                textSize = 11f
                setTextColor(UiKit.cValue(a))
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(UiKit.dp(a, 16), UiKit.dp(a, 10), UiKit.dp(a, 16), UiKit.dp(a, 6))
            }
            val sv = android.widget.ScrollView(a).apply { addView(tv) }
            android.app.AlertDialog.Builder(a)
                .setTitle("翻译失败记录 · 近 24 小时")
                .setView(sv)
                .setNeutralButton("复制全部") { _, _ ->
                    val cm = a.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("翻译失败记录", text))
                    Feedback.ok(a, "已复制，粘给开发者即可", 24)
                }
                .setPositiveButton("清空") { _, _ ->
                    FailureLog.clear(a)
                    buildSettings(a, box)
                    a.flash("失败记录已清空")
                }
                .setNegativeButton("关闭", null)
                .show()
        })
        // 崩溃日志：这个 App 之前完全没有崩溃捕获，排查全靠
        // 「手机连着电脑 + 崩溃时正好在抓 logcat」，实际几乎不可能。
        // 有才显眼（>0 时副标题报条数），干净时也保留这一行 —— 用户需要知道
        // 「这个功能在哪」，否则下次真崩了还是找不到。
        val crashCount = runCatching { CrashLog.count(a) }.getOrDefault(0)
        box.addView(UiKit.rowChevron(
            a, R.drawable.ic_bug, "崩溃日志",
            if (crashCount > 0) "$crashCount 次 · 点开看" else "无"
        ) {
            val text = runCatching { CrashLog.read(a) }.getOrDefault("")
            if (text.isBlank()) {
                Feedback.ok(a, "没有崩溃记录（这是好事）", 24)
                return@rowChevron
            }
            val tv = TextView(a).apply {
                this.text = text.trim()
                textSize = 11f
                setTextColor(UiKit.cValue(a))
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(UiKit.dp(a, 16), UiKit.dp(a, 10), UiKit.dp(a, 16), UiKit.dp(a, 6))
            }
            val sv = android.widget.ScrollView(a).apply { addView(tv) }
            android.app.AlertDialog.Builder(a)
                .setTitle("崩溃日志 · ${fmt(CrashLog.bytes(a))}")
                .setView(sv)
                .setNeutralButton("复制全部") { _, _ ->
                    val cm = a.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("崩溃日志", text))
                    Feedback.ok(a, "已复制，粘给开发者即可", 24)
                }
                .setPositiveButton("清空") { _, _ ->
                    CrashLog.clear(a)
                    buildSettings(a, box)
                    a.flash("崩溃日志已清空")
                }
                .setNegativeButton("关闭", null)
                .show()
        })
        // 启动时静默检查更新（2026-12-19）：每天最多一次、只查 GitHub Release 最新 tag；
        // 关掉后只有手动点「版本」才联网。与 UpdateChecker 的隐私说明保持一致。
        box.addView(UiKit.rowSwitch(a, R.drawable.ic_schedule, "启动时检查更新",
            Prefs.updateAutoCheck(a)) { on ->
            Prefs.setUpdateAutoCheck(a, on)
        })
        // 「版本」是 ic_info 唯一正当的用途（它就是"关于"信息）。
        // 本次把其余 8 处滥用全换成了语义图标，这里**故意保留**，别再换掉。
        //
        // 2026-12-13：改成可点 = 检查更新。项目只走 GitHub Release 分发、没有商店的
        // 更新通道，不给这个入口的话用户永远不知道有新版本 —— 60→27 MB 这种改进
        // 发出去也没人升级。只在点击时请求一次，不自动轮询（见 UpdateChecker 的隐私说明）。
        // 2026-12-19：启动静默检查（或上次手动检查）发现的新版本存在 Prefs 里，
        // 这一行直接显示「有新版本 vX」——不用点进去才知道有新版本。
        // 是否仍比当前版本新交给 hasNewerTag 判定：升级之后旧记录自动失效。
        val available = Prefs.updateAvailableTag(a)
        val verValue = if (UpdateChecker.hasNewerTag(available, BuildConfig.VERSION_NAME))
            "有新版本 $available" else BuildConfig.VERSION_NAME
        box.addView(UiKit.rowAction(a, R.drawable.ic_info, "版本", verValue) {
            checkForUpdate(a, box)
        })
        // 原文案「本地文件 + 公开 RSS + 自备书源」实测宽约 610px，
        // 超过 UiKit.value 的半屏上限（540px），折成两行且把「自备书源」从中间
        // 劈成「自备」+「书源」，行高也被撑到 106px（其它行 65px），整页行距节奏断掉。
        // 注：像素实测两行右边缘都在 1030~1034，
        // gravity=END 是生效的，缺陷只是折行本身。
        // 去掉「公开」这个修饰（RSS 本来就是公开订阅源，不是自备的）后约 508px，一行放得下。
        box.addView(UiKit.rowAction(a, R.drawable.ic_book, "内容来源",
            "本地文件 + RSS + 自备书源") {})
        // R125：连续设置行统一收进 16dp 圆角分组卡（组内 1dp 细线、组间原 groupTitle + gap 大间隔不变）。
        UiKit.groupRowsInCards(box)
    }

    private fun showReaderSettings(a: LibraryActivity) {
        // 阅读设置已是独立页面（原底部抽屉已移除）：书架/阅读中两个入口都跳它。
        // 改动立即落 Prefs；阅读器 onResume 消费变更标记统一应用，书架侧无需重排。
        a.startActivity(android.content.Intent(a, ReaderPrefsActivity::class.java))
    }

    // ==================================================================
    // 检查更新（只走 GitHub Release，没有商店通道）
    // ==================================================================

    /**
     * 防连点：检查一次要联网，用户容易以为没反应就反复点。
     * object 上的单值够用 —— 设置页同时只会有一个实例在跑。
     */
    @Volatile
    private var checkingUpdate = false

    /** 点「版本」触发：查最新 Release，比版本，有新的才弹框。 */
    private fun checkForUpdate(a: LibraryActivity, box: LinearLayout) {
        if (checkingUpdate) return
        checkingUpdate = true
        Feedback.info(a, "正在检查更新…", 78)
        a.lifecycleScope.launch {
            val latest = withContext(Dispatchers.IO) {
                runCatching { UpdateChecker.fetchLatest() }.getOrNull()
            }
            checkingUpdate = false
            if (latest == null) {
                Feedback.err(a, "检查失败：网络不通，或 GitHub 暂时访问不了", 78)
                return@launch
            }
            if (!UpdateChecker.isNewer(latest.tag, BuildConfig.VERSION_NAME)) {
                // 手动确认已是最新：清掉之前存的「有新版本」，并刷新「版本」行
                Prefs.setUpdateAvailableTag(a, "")
                buildSettings(a, box)
                Feedback.ok(a, "已是最新版（${BuildConfig.VERSION_NAME}）", 78)
                return@launch
            }
            // 记下来：设置页「版本」行显示「有新版本 vX」，启动检查也省得再查一次
            Prefs.setUpdateAvailableTag(a, latest.tag)
            buildSettings(a, box)
            showUpdateDialog(a, latest)
        }
    }

    /**
     * 有新版本时的对话框。
     *
     * 说明正文是 Release 的 Markdown，交给 [UpdateChecker.formatReleaseNotes] 剥成
     * 纯文本再截断（不剥的话 `**`、`[English](#english)` 会原样显示，真机实测过）。
     *
     * 2026-12-20：资产里挑得出与本机 ABI 匹配的包时，加「应用内下载」——
     * 27 MB 的包国内直连 GitHub 实测 ~50 KB/s，浏览器下载基本下不完；
     * 应用内走镜像（gh-proxy）+ 断点续传 + sha256 校验，装完自动拉起安装器。
     * 挑不出包（32 位纯设备）时保持原行为，让用户去下载页自己挑。
     */
    fun showUpdateDialog(a: LibraryActivity, latest: UpdateChecker.Latest) {
        val notes = UpdateChecker.formatReleaseNotes(latest.notes)
        val msg = buildString {
            append("当前版本：").append(BuildConfig.VERSION_NAME)
            append("\n最新版本：").append(latest.tag)
            if (notes.isNotEmpty()) append("\n\n").append(notes)
            if (latest.apk != null) {
                append("\n\n将下载：").append(latest.apk.name)
                append("（").append(UpdateDownloader.fmtBytes(latest.apk.size)).append("）")
            } else {
                append("\n\n下载页里 arm64 的包给手机、x86_64 给模拟器。")
            }
        }
        val b = androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("有新版本")
            .setMessage(msg)
        if (latest.apk != null) {
            b.setPositiveButton("应用内下载") { _, _ -> startUpdateDownload(a, latest) }
            b.setNeutralButton("浏览器下载页") { _, _ ->
                openReleasePage(a)
            }
            b.setNegativeButton("以后再说", null)
        } else {
            b.setPositiveButton("去下载") { _, _ ->
                openReleasePage(a)
            }
            b.setNegativeButton("以后再说", null)
        }
        b.show()
    }

    /** 用浏览器打开 Release 下载页（应用内下载的兜底路径）。 */
    private fun openReleasePage(a: LibraryActivity) {
        runCatching {
            a.startActivity(
                android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(UpdateChecker.RELEASES_PAGE)
                )
            )
        }.onFailure {
            Feedback.err(a, "打不开浏览器，手动访问：${UpdateChecker.RELEASES_PAGE}", 78)
        }
    }

    /**
     * 应用内下载更新包：进度条 / 取消 / 失败重试（可续传）/ 装完拉起安装器。
     *
     * 交互与 [startLlmDownload] 同款（用户已经在这套交互上建立预期：取消会保留
     * 断点、失败弹「重试」），实现上各自独立 —— 那边校验的是 GGUF 文件头，
     * 这边校验 sha256 + 精确大小，没有可共享的"万能下载器"。
     */
    private fun startUpdateDownload(a: LibraryActivity, latest: UpdateChecker.Latest) {
        val asset = latest.apk ?: return
        // ★ 已下载并校验通过的包直接拉安装，不清目录 ——
        // 缺「安装未知应用」授权时 installUpdate() 会引导去授权页，用户授权后
        // 回来点版本应能直接装，不该把 27MB 白下第二遍（实测复现过）。
        // 也不要清 .part 断点：download() 内部按 206/200 自己处理续传与覆盖重写，
        // 这里先 cleanup 反而会毁掉取消后保留的断点，「重新下载会接着下」是假的。
        if (UpdateDownloader.isReady(a, asset)) {
            installUpdate(a, asset)
            return
        }

        val bar = android.widget.ProgressBar(
            a, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 1000
            progress = 0
            isIndeterminate = true   // 连接中 / 总大小未知
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(a, R.color.accent)
            )
        }
        val status = TextView(a).apply {
            text = "连接中…"
            setTextColor(UiKit.cValue(a))
            textSize = 13f
            setPadding(0, dp(a, 10), 0, 0)
        }
        val content = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0)
            addView(bar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(status)
        }
        val prog = androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("下载 ${latest.tag}")
            .setView(content)
            .setCancelable(false)
            .setNegativeButton("取消", null)
            .show()

        var lastUiAt = 0L
        var lastSampleAt = 0L
        var lastSampleBytes = 0L
        var speedBps = 0.0
        val job = a.lifecycleScope.launch {
            val r = UpdateDownloader.download(a, asset) { got, total ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastUiAt < 100 && got < total) return@download
                if (lastSampleAt > 0 && now > lastSampleAt) {
                    val inst = (got - lastSampleBytes) * 1000.0 / (now - lastSampleAt)
                    speedBps = if (speedBps <= 0.0) inst else speedBps * 0.7 + inst * 0.3
                }
                lastSampleAt = now
                lastSampleBytes = got
                lastUiAt = now
                val pct = if (total > 0) (got * 1000 / total).toInt().coerceIn(0, 1000) else 0
                val line = com.dsh.comic.llm.LlmModelManager.fmtProgress(got, total, speedBps)
                a.runOnUiThread {
                    bar.isIndeterminate = total <= 0
                    if (total > 0) bar.progress = pct
                    status.text = line
                }
            }
            prog.dismiss()
            when (r) {
                is UpdateDownloader.Result.Ok -> installUpdate(a, asset)
                is UpdateDownloader.Result.Failed -> showUpdateDownloadFailed(a, latest, r)
            }
        }
        prog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            job.cancel()
            UpdateDownloader.cancelActiveDownload()
            prog.dismiss()
            val kept = UpdateDownloader.partBytes(a, asset)
            a.flash(
                if (kept > 0) "已暂停（已下载 ${UpdateDownloader.fmtBytes(kept)}），重新下载会接着下"
                else "已取消下载"
            )
        }
    }

    /** 校验通过的 APK 拉起安装器；缺授权时给一句指路的提示。 */
    private fun installUpdate(a: LibraryActivity, asset: UpdateChecker.Apk) {
        val ok = UpdateDownloader.install(a, UpdateDownloader.file(a, asset))
        if (ok) {
            a.flash("已交给系统安装")
        } else {
            // 包已校验通过留在 update/ 目录，授权回来点版本会直接安装，不用重下
            a.flash("请允许「安装未知应用」后，回设置页点「版本」直接安装")
        }
    }

    /** 更新包下载失败：原因 + 断点是否保留 + 「重试」。与 showDownloadFailed 同结构。 */
    private fun showUpdateDownloadFailed(
        a: LibraryActivity,
        latest: UpdateChecker.Latest,
        r: UpdateDownloader.Result.Failed,
    ) {
        val asset = latest.apk ?: return
        val kept = if (r.keptPartial) UpdateDownloader.partBytes(a, asset) else 0L
        val tail = when {
            r.keptPartial && kept > 0 ->
                "\n\n已下载的 ${UpdateDownloader.fmtBytes(kept)} 已保留，点「重试」从断点继续。"
            r.keptPartial -> "\n\n点「重试」会重新开始下载。"
            else -> "\n\n点「重试」会从头下载。"
        }
        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("下载失败")
            .setMessage(r.reason + tail)
            .setPositiveButton("重试") { _, _ -> startUpdateDownload(a, latest) }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ==================================================================
    // 本地翻译模型（llama.cpp）管理
    // ==================================================================

    /** 「本地翻译模型」那行的摘要文案。 */
    fun llmModelSummary(a: LibraryActivity): String {
        // 下载进行中：设置页这一行直接显示实时进度（v0.13.459），
        // 不必只靠下载对话框里的进度条；下载结束/取消后状态清空，恢复常规摘要。
        LlmModelManager.activeDownloadState()?.let { d ->
            val nm = LlmModelManager.bundledModels().firstOrNull { it.id == d.modelId }?.name ?: d.modelId
            return "正在下载 $nm · ${LlmModelManager.fmtProgress(d.got, d.total, d.speedBps)}"
        }
        val id = Prefs.llmModelId(a)
        if (id.isEmpty()) return "未启用（走在线翻译）"
        val m = LlmModelManager.bundledModels().firstOrNull { it.id == id }
            ?: return "未启用（走在线翻译）"
        return when {
            // ★ 用 isReadyFor(选中的 id) 而不是 isReady：后者只要"加载了随便哪个模型"
            // 就为真，会把旧模型的状态显示成新模型的（真机踩过：
            // 显示「3B 已就绪」实际跑 1.5B，测出一组假数据）。
            LlamaCppTranslator.isReadyFor(id) -> "${m.name} · 已就绪"
            LlamaCppTranslator.isReady() ->
                "${m.name} · 已下载，待加载（当前实际跑的是 ${
                    LlamaCppTranslator.loadedModelIdOrNull()?.let { lid ->
                        LlmModelManager.bundledModels().firstOrNull { it.id == lid }?.name ?: lid
                    } ?: "其他"
                }）"
            LlmModelManager.isDownloaded(a, m) -> "${m.name} · 已下载，待加载"
            else -> "${m.name} · 未下载"
        }
    }

    /**
     * 模型选择弹窗的纯展示逻辑（不依赖 Context / Android 控件，便于单测）。
     *
     * 状态口径与旧版纯文本列表一一对应：
     * - 已下载且当前加载的就是它 → [LlmModelStatus.READY]（旧「✓ 名称（已就绪）」）
     * - 已下载待加载 → [LlmModelStatus.DOWNLOADED]（旧「名称（已下载，点按启用）」）
     * - 下载进行中 → [LlmModelStatus.DOWNLOADING]
     * - 下载失败（清单外传入）→ [LlmModelStatus.FAILED]
     * - 有 .part 残留（中断 / 取消）→ [LlmModelStatus.PAUSED]
     * - 无公开直链 → [LlmModelStatus.NO_LINK]（旧「无直链 · 用「从文件导入」」）
     * - 其余 → [LlmModelStatus.NOT_DOWNLOADED]
     */
    internal enum class LlmModelStatus {
        READY, DOWNLOADED, DOWNLOADING, FAILED, PAUSED, NO_LINK, NOT_DOWNLOADED, UNKNOWN,
    }

    /** 徽标语义色阶：只决定文字取哪支语义色，具体色值仍从 colors.xml 取。 */
    internal enum class LlmBadgeTone { OK, INFO, WARN, ERR, NEUTRAL }

    internal object LlmModelRow {
        /** 模型名单行截断上限（字符）；超出末尾加省略号。 */
        const val NAME_MAX_CHARS = 24

        fun statusOf(
            downloaded: Boolean,
            readyFor: Boolean,
            downloading: Boolean,
            failed: Boolean,
            hasPartial: Boolean,
            hasUrl: Boolean,
        ): LlmModelStatus = when {
            downloading -> LlmModelStatus.DOWNLOADING
            failed -> LlmModelStatus.FAILED
            readyFor && downloaded -> LlmModelStatus.READY
            downloaded -> LlmModelStatus.DOWNLOADED
            hasPartial -> LlmModelStatus.PAUSED
            !hasUrl -> LlmModelStatus.NO_LINK
            else -> LlmModelStatus.NOT_DOWNLOADED
        }

        fun badgeText(status: LlmModelStatus): String = when (status) {
            LlmModelStatus.READY -> "已就绪"
            LlmModelStatus.DOWNLOADED -> "已下载"
            LlmModelStatus.DOWNLOADING -> "下载中"
            LlmModelStatus.FAILED -> "下载失败"
            LlmModelStatus.PAUSED -> "已中断"
            LlmModelStatus.NO_LINK -> "需导入"
            LlmModelStatus.NOT_DOWNLOADED -> "未下载"
            LlmModelStatus.UNKNOWN -> "未知"
        }

        fun badgeTone(status: LlmModelStatus): LlmBadgeTone = when (status) {
            LlmModelStatus.READY -> LlmBadgeTone.OK
            LlmModelStatus.DOWNLOADED -> LlmBadgeTone.INFO
            LlmModelStatus.DOWNLOADING -> LlmBadgeTone.INFO
            LlmModelStatus.FAILED -> LlmBadgeTone.ERR
            LlmModelStatus.PAUSED -> LlmBadgeTone.ERR
            LlmModelStatus.NO_LINK -> LlmBadgeTone.WARN
            LlmModelStatus.NOT_DOWNLOADED -> LlmBadgeTone.NEUTRAL
            LlmModelStatus.UNKNOWN -> LlmBadgeTone.NEUTRAL
        }

        /**
         * 尺寸列文本：有直链给近似体积（十进制 GB，口径同 [LlmModelManager.fmtGigabytes]）；
         * 无直链不挂体积（旧版就不在无直链模型上写「约 x GB」误导用户）。
         */
        fun sizeText(hasUrl: Boolean, approxBytes: Long): String =
            if (hasUrl) LlmModelManager.fmtGigabytes(approxBytes) else "无直链"

        /** 模型名截断：空白兜底「未命名」；超长截断到 [maxChars] 并加省略号。 */
        fun truncateName(name: String, maxChars: Int = NAME_MAX_CHARS): String {
            val t = name.trim()
            if (t.isEmpty()) return "未命名"
            return if (t.length <= maxChars) t else t.substring(0, maxChars).trimEnd() + "…"
        }

        /**
         * 无障碍描述：模型名 + 状态徽标 + 尺寸列 + 是否选中。
         * 卡片内的徽标 / 勾选图标是纯装饰，不单独进读屏，全部汇总到这一条描述里。
         */
        fun describe(name: String, badge: String, size: String, selected: Boolean): String {
            val sel = if (selected) "，已选中" else "，未选中"
            return "$name，$badge，$size$sel"
        }
    }

    private fun showLlmModelDialog(a: LibraryActivity, box: LinearLayout) {
        val models = LlmModelManager.bundledModels()
        val cur = Prefs.llmModelId(a)
        val active = LlmModelManager.activeDownloadState()

        // 标题区（沿用 v0.13.459 的存储占用汇总：已下载体积 + 未完成 .part + 可清理提示）。
        val usage = LlmModelManager.storageUsage(a)
        val titleBox = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dim(a, R.dimen.spacing_20), dim(a, R.dimen.spacing_16),
                dim(a, R.dimen.spacing_20), 0,
            )
            addView(TextView(a).apply {
                text = "本地翻译模型（下载后完全离线、零外传）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(a, R.dimen.text_title))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(UiKit.cTitle(a))
            })
            addView(TextView(a).apply {
                text = LlmModelManager.fmtStorageSummary(usage)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(a, R.dimen.text_caption))
                setPadding(0, dim(a, R.dimen.spacing_4), 0, 0)
                setTextColor(UiKit.cValue(a))
            })
        }

        val listColumn = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        // 首行固定为「不使用（走在线翻译）」：回调与旧版纯文本列表一致。
        val onlineSelected = cur.isEmpty()
        listColumn.addView(
            llmModelOptionRow(
                a,
                title = "不使用（走在线翻译）",
                badgeText = "在线",
                badgeTone = LlmBadgeTone.NEUTRAL,
                sizeText = "—",
                selected = onlineSelected,
                onClick = Runnable {
                    Prefs.setLlmModelId(a, "")
                    a.lifecycleScope.launch { LlmRuntime.reload() }
                    a.flash("已停用本地模型，翻译走在线")
                    buildSettings(a, box)
                },
            ),
        )

        models.forEach { m ->
            val downloaded = LlmModelManager.isDownloaded(a, m)
            val readyFor = LlamaCppTranslator.isReadyFor(m.id)
            val downloading = active?.modelId == m.id
            val partial = LlmModelManager.partBytes(a, m) > 0
            val hasUrl = m.url.isNotBlank()
            val status = LlmModelRow.statusOf(
                downloaded = downloaded,
                readyFor = readyFor,
                downloading = downloading,
                failed = false,
                hasPartial = partial,
                hasUrl = hasUrl,
            )
            val badge = LlmModelRow.badgeText(status)
            val tone = LlmModelRow.badgeTone(status)
            // 下载中的尺寸列展示实时进度（口径同下载对话框）；其余状态给体积 / 无直链。
            val size = if (downloading && active != null) {
                LlmModelManager.fmtProgress(active.got, active.total, active.speedBps)
            } else {
                LlmModelRow.sizeText(hasUrl, m.approxBytes)
            }
            val selected = cur == m.id
            listColumn.addView(
                llmModelOptionRow(
                    a,
                    title = LlmModelRow.truncateName(m.name),
                    badgeText = badge,
                    badgeTone = tone,
                    sizeText = size,
                    selected = selected,
                    onClick = Runnable { onLlmModelPicked(a, m, box) },
                ),
            )
        }

        // 列表区独立滚动；「从文件导入 / 取消」走平台按钮面板，固定在列表下方，
        // 长列表不会把按钮挤走，末行也不会被按钮区裁切。
        val scroll = android.widget.ScrollView(a).apply { addView(listColumn) }
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleBox)
            addView(scroll)
        }
        androidx.appcompat.app.AlertDialog.Builder(a)
            .setView(root)
            // 无直链模型（Sakura 自制量化）只能走这条路：
            // 系统文件选择器挑 .gguf → 按大小匹配清单 → 复制进 files/llm/。
            .setNeutralButton("从文件导入…") { _, _ -> a.pickModelFile() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 模型选择弹窗的一行卡片（单选列表）。
     * 结构：模型名（单行截断）+ 状态徽标 + 尺寸列；选中态靠卡片底色 / 描边 + 右侧勾选，
     * 不只靠 ✓ 前缀。点击行为由 [onClick] 决定，与旧版纯文本列表的回调一一对应。
     */
    private fun llmModelOptionRow(
        a: LibraryActivity,
        title: String,
        badgeText: String,
        badgeTone: LlmBadgeTone,
        sizeText: String,
        selected: Boolean,
        onClick: Runnable,
    ): LinearLayout {
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dim(a, R.dimen.touch_min)
            setPadding(
                dim(a, R.dimen.spacing_16), dim(a, R.dimen.spacing_12),
                dim(a, R.dimen.spacing_16), dim(a, R.dimen.spacing_12),
            )
            background = ContextCompat.getDrawable(
                a,
                if (selected) R.drawable.bg_llm_model_card_selected else R.drawable.bg_llm_model_card,
            )
            isClickable = true
            contentDescription = LlmModelRow.describe(title, badgeText, sizeText, selected)
            setOnClickListener { onClick.run() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dim(a, R.dimen.spacing_8) }
        }

        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(a).apply {
            text = title
            setTextColor(UiKit.cTitle(a))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(a, R.dimen.text_body))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val sub = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dim(a, R.dimen.spacing_4), 0, 0)
        }
        // 状态徽标：pill 底复用现有 chip 背景，文字取语义色；纯装饰，不单独进读屏。
        sub.addView(TextView(a).apply {
            text = badgeText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(a, R.dimen.text_caption))
            setTextColor(ContextCompat.getColor(a, llmBadgeColorRes(badgeTone)))
            background = ContextCompat.getDrawable(a, R.drawable.bg_chip)
            setPadding(
                dim(a, R.dimen.spacing_8), dim(a, R.dimen.spacing_4),
                dim(a, R.dimen.spacing_8), dim(a, R.dimen.spacing_4),
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        sub.addView(TextView(a).apply {
            text = sizeText
            setTextColor(UiKit.cValue(a))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(a, R.dimen.text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { marginStart = dim(a, R.dimen.spacing_8) }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        col.addView(sub)
        row.addView(col)

        // 右侧勾选：选中态强化，纯装饰；行描述已汇总到 row.contentDescription。
        if (selected) {
            row.addView(ImageView(a).apply {
                setImageResource(R.drawable.ic_ok)
                setColorFilter(UiKit.cTitle(a))
                layoutParams = LinearLayout.LayoutParams(
                    dim(a, R.dimen.icon_size), dim(a, R.dimen.icon_size),
                ).apply { marginStart = dim(a, R.dimen.spacing_12) }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
        return row
    }

    private fun llmBadgeColorRes(tone: LlmBadgeTone): Int = when (tone) {
        LlmBadgeTone.OK -> R.color.ok
        LlmBadgeTone.INFO -> R.color.info
        LlmBadgeTone.WARN -> R.color.warn
        LlmBadgeTone.ERR -> R.color.err
        LlmBadgeTone.NEUTRAL -> R.color.text_value
    }

    /** 读 dimens token（像素）。 */
    private fun dim(a: LibraryActivity, res: Int): Int =
        a.resources.getDimensionPixelSize(res)

    /** 读 dimens token（字号，sp）：getDimension 回的是像素，按 scaledDensity 折回 sp。 */
    private fun sp(a: LibraryActivity, res: Int): Float =
        a.resources.getDimension(res) / a.resources.displayMetrics.scaledDensity

    private fun onLlmModelPicked(a: LibraryActivity, m: LlmModelManager.Model, box: LinearLayout) {
        if (LlmModelManager.isDownloaded(a, m)) {
            // 已下载：给「启用 / 删除」两个动作，长按在标准列表里做不了
            val opts = arrayOf("启用（翻译优先走本地）", "删除模型文件（释放空间）")
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle(m.name)
                .setItems(opts) { _, which ->
                    when (which) {
                        0 -> {
                            Prefs.setLlmModelId(a, m.id)
                            a.flash("正在加载模型…")
                            a.lifecycleScope.launch {
                                LlmRuntime.reload()
                                // 用 isReadyFor(m.id) 收尾：reload 之后如果加载的还是
                                // 别的模型（比如 close 失败、native 还挂着旧的），
                                // 这里要说"失败"而不是骗人说"已就绪"。
                                val okNow = LlamaCppTranslator.isReadyFor(m.id)
                                a.flash(
                                    if (okNow) "模型已就绪，翻译将优先走本地"
                                    else "模型加载失败（内存不足或文件损坏），翻译走在线"
                                )
                                buildSettings(a, box)
                            }
                        }
                        else -> {
                            val wasSelected = Prefs.llmModelId(a) == m.id
                            if (wasSelected) Prefs.setLlmModelId(a, "")
                            a.lifecycleScope.launch {
                                if (wasSelected) LlamaCppTranslator.close()
                                val ok = LlmModelManager.delete(a, m)
                                a.flash(if (ok) "已删除，空间已释放" else "删除失败（文件被占用？）")
                                buildSettings(a, box)
                            }
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        // 没有下载直链（Sakura 自制量化）：别弹「从 hf-mirror.com 下载」的确认框再失败，
        // 直接说清楚只能走「从文件导入」。
        if (m.url.isBlank()) {
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle(m.name)
                .setMessage(
                    "这个模型没有公开下载直链（本地自制量化），App 内无法直接下载。\n\n" +
                        "请先把 .gguf 文件放到手机里，再点「去导入」选中它（按文件大小自动识别）。"
                )
                .setPositiveButton("去导入") { _, _ -> a.pickModelFile() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        // 未下载：空间预检 → 确认 → 带进度下载（断点由 LlmModelManager 自己续）
        if (a.filesDir.usableSpace < m.approxBytes + 500L * 1024 * 1024) {
            a.flash("存储空间不足：需要约 ${LlmModelManager.fmtGigabytes(m.approxBytes)}，请先清理")
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("下载 ${m.name}")
            // ★ 括号不能省：`.` 的优先级高于 `+`，写成
            // "A %.1f" + "B".format(x) 时 format 只作用于 "B"，
            // A 里的 %.1f 会原样显示给用户（真机实测踩到）。
            .setMessage(
                ("约 ${LlmModelManager.fmtGigabytes(m.approxBytes)}，从国内镜像（hf-mirror.com / ModelScope）下载。" +
                    "支持断点续传：取消或中断后重新下载会接着下。") +
                    // 2026-12-21 评测证伪的模型（qwen2.5-3b-q4）仍允许下载，但下载前必须看到风险
                    (if (m.deprecated) "\n\n注意：该模型评测中约三成句子照抄日文原文，暂停作为主力推荐；手机端建议改用 Qwen2.5 1.5B (Q4)。" else "") +
                    (if (m.warning.isNotEmpty()) "\n\n注意：${m.warning}" else "")
            )
            .setPositiveButton("下载") { _, _ -> startLlmDownload(a, m, box) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 模型下载对话框：进度条 + 百分比 / 已下 MB / 速度，取消真的能停（断连接 + 取消协程），
     * 失败弹「重试 / 关闭」，重试从 `.part` 断点续传。
     *
     * 进度回调在 IO 线程且每 256 KB 一次（1 GB ≈ 4000 次）—— 节流到 ~100ms 一次
     * 再切主线程，别让 UI 线程被进度刷新淹掉。
     */
    private fun startLlmDownload(a: LibraryActivity, m: LlmModelManager.Model, box: LinearLayout) {
        val bar = android.widget.ProgressBar(
            a, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 1000
            progress = 0
            isIndeterminate = true   // 连接中 / 总大小未知
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(a, R.color.accent)
            )
        }
        val status = TextView(a).apply {
            text = "连接中…"
            setTextColor(UiKit.cValue(a))
            textSize = 13f
            setPadding(0, dp(a, 10), 0, 0)
        }
        val content = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0)
            addView(bar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(status)
        }
        val prog = androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("下载 ${m.name}")
            .setView(content)
            .setCancelable(false)
            .setNegativeButton("取消", null)
            .show()

        var lastUiAt = 0L
        var lastSampleAt = 0L
        var lastSampleBytes = 0L
        var speedBps = 0.0
        val job = a.lifecycleScope.launch {
            try {
                val r = LlmModelManager.download(a, m) { got, total ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastUiAt < 100 && got < total) return@download
                    if (lastSampleAt > 0 && now > lastSampleAt) {
                        val inst = (got - lastSampleBytes) * 1000.0 / (now - lastSampleAt)
                        // 指数滑动平均，速度数字不来回跳
                        speedBps = if (speedBps <= 0.0) inst else speedBps * 0.7 + inst * 0.3
                    }
                    lastSampleAt = now
                    lastSampleBytes = got
                    lastUiAt = now
                    val pct = if (total > 0) (got * 1000 / total).toInt().coerceIn(0, 1000) else 0
                    val line = LlmModelManager.fmtProgress(got, total, speedBps)
                    // 进程级快照：设置页「本地翻译模型」那一行同步显示下载进度。
                    LlmModelManager.updateDownloadState(LlmModelManager.DownloadState(m.id, got, total, speedBps))
                    a.runOnUiThread {
                        bar.isIndeterminate = total <= 0
                        if (total > 0) bar.progress = pct
                        status.text = line
                        a.llmRowValue?.text = llmModelSummary(a)
                    }
                }
                prog.dismiss()
                LlmModelManager.updateDownloadState(null)
                when (r) {
                    is LlmModelManager.DownloadResult.Ok -> {
                        Prefs.setLlmModelId(a, m.id)
                        a.flash("下载完成，正在加载模型…")
                        LlmRuntime.reload()
                        a.flash(
                            if (LlamaCppTranslator.isReadyFor(m.id)) "模型已就绪，翻译将优先走本地"
                            else "模型加载失败，翻译走在线（文件已保留）"
                        )
                    }
                    // ★ 失败原因要照实说：校验类失败会把 .part 删掉，这时候再说
                    // 「已保留进度」就是骗人 —— 用户重试从 0 开始，还以为是自己网络的问题。
                    // 弹框给「重试」：原来只 flash 一句，用户得重新点模型 → 确认下载两步才回到这里。
                    is LlmModelManager.DownloadResult.Failed -> showDownloadFailed(a, m, r, box)
                }
                buildSettings(a, box)
            } finally {
                // 正常结束、取消、Activity 销毁任何一条路径都不能把「正在下载」留在设置行上
                LlmModelManager.updateDownloadState(null)
                runCatching { prog.dismiss() }
            }
        }
        prog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            // 取消协程 + 断开连接：阻塞在 read() 里的下载立刻退出（否则要等下一个块 / 30s 超时）
            job.cancel()
            LlmModelManager.cancelActiveDownload()
            LlmModelManager.updateDownloadState(null)
            prog.dismiss()
            val kept = LlmModelManager.partBytes(a, m)
            a.flash(
                if (kept > 0) "已暂停（已下载 ${LlmModelManager.fmtBytes(kept)}），重新下载会接着下"
                else "已取消下载"
            )
            buildSettings(a, box)
        }
    }

    /** 下载失败：照实说原因 + 断点是否保留，并给一个「重试」（从断点续传）。 */
    private fun showDownloadFailed(
        a: LibraryActivity,
        m: LlmModelManager.Model,
        r: LlmModelManager.DownloadResult.Failed,
        box: LinearLayout,
    ) {
        // 没有直链的模型重试多少次都一样：不给「重试」，指去「从文件导入」。
        if (m.url.isBlank()) {
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle("下载失败")
                .setMessage(r.reason + "\n\n这个模型没有下载直链，请改用「从文件导入…」选择本地 .gguf 文件。")
                .setNegativeButton("关闭", null)
                .show()
            return
        }
        val kept = if (r.keptPartial) LlmModelManager.partBytes(a, m) else 0L
        val tail = when {
            r.keptPartial && kept > 0 ->
                "\n\n已下载的 ${LlmModelManager.fmtBytes(kept)} 已保留，点「重试」从断点继续。"
            r.keptPartial -> "\n\n点「重试」会重新开始下载。"
            else -> "\n\n点「重试」会从头下载。"
        }
        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("下载失败")
            .setMessage(r.reason + tail)
            .setPositiveButton("重试") { _, _ -> startLlmDownload(a, m, box) }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ==================================================================
    // 钉色板（AI 上色跨页一致性的手动修正）
    // ==================================================================

    /**
     * 查看并编辑一本书的调色板。
     *
     * 交互设计（刻意最小化）：色板以色块横排展示；点色块弹「移除」，底部可手动
     * 添加 #RRGGBB。不做完整取色器 —— 钉色的真实需求是"把模型吸歪的某个主色
     * 拿掉"或"补一个固定的角色色"，移除+补色就够；要精调色值的专业场景很少。
     *
     * 改动直接生效于之后的上色：已上色落盘的结果不会重算（与预增强的目录
     * 约定一致），重翻那一页会得到新色板吸附后的效果。
     */
    private fun showPaletteEditor(a: LibraryActivity, bookKey: String, title: String) {
        val pal = PaletteStore.load(a, bookKey) ?: run {
            a.flash("色板不存在（可能刚被清除）")
            return
        }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 16), dp(a, 20), 0)
        }
        val swatchRow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        fun renderSwatches(colors: List<Int>) {
            swatchRow.removeAllViews()
            colors.forEachIndexed { idx, c ->
                val sw = View(a)
                sw.layoutParams = LinearLayout.LayoutParams(dp(a, 28), dp(a, 28)).apply {
                    marginEnd = dp(a, 6)
                }
                sw.setBackgroundColor(c)
                sw.setOnClickListener {
                    androidx.appcompat.app.AlertDialog.Builder(a)
                        .setTitle("移除第 ${idx + 1} 个颜色？")
                        .setMessage("移除后这本书上色时不再吸附到这个颜色。")
                        .setPositiveButton("移除") { _, _ ->
                            val next = colors.toMutableList().also { it.removeAt(idx) }
                            if (next.isEmpty()) {
                                a.flash("至少要留一个颜色（全删等于没有色板）")
                                return@setPositiveButton
                            }
                            savePalette(a, bookKey, pal.samplePages, next)
                            renderSwatches(next)
                            a.flash("已移除，下次上色生效")
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
                swatchRow.addView(sw)
            }
        }
        renderSwatches(pal.colors)
        box.addView(TextView(a).apply {
            text = "当前 ${pal.colors.size} 色（采样 ${pal.samplePages} 页）。点色块可移除："
            textSize = 13f
        })
        box.addView(swatchRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(a, 10)
        })
        val et = EditText(a).apply {
            hint = "#RRGGBB，如 8B5A2B（发色/瞳色补钉用）"
            maxLines = 1
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        box.addView(et, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(a, 14)
        })
        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("色板 · $title")
            .setView(box)
            .setPositiveButton("添加颜色") { _, _ ->
                val hex = et.text.toString().trim().removePrefix("#")
                val c = runCatching {
                    0xFF000000.toInt() or hex.toLong(16).toInt()
                }.getOrNull()
                if (c == null || hex.length !in 6..8) {
                    a.flash("颜色格式不对（要 #RRGGBB 六位十六进制）")
                } else {
                    savePalette(a, bookKey, pal.samplePages, pal.colors + c)
                    a.flash("已添加，下次上色生效")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 按 PaletteStore 的 schema 写回色板（保持原采样页数，只换颜色列表）。 */
    private fun savePalette(a: LibraryActivity, bookKey: String, samplePages: Int, colors: List<Int>) {
        PaletteStore.save(
            a, bookKey,
            PaletteStore.BookPalette(
                bookKey = bookKey,
                colors = colors,
                samplePages = samplePages,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    // ==================================================================
    // 发现页 · 搜漫画（用已导入的书源跨源搜索）
    // ==================================================================

    /**
     * 发现页顶部的「搜漫画」区块。
     *
     * 背景：发现页原来**只有 RSS 订阅管理** —— "想用自己导的书源找一本漫画"得绕到
     * 「设置 → 更多 → 在线漫画」，等于没有入口（用户反馈"发现页过于简陋、无法用已有源搜索"）。
     * 这里把跨源搜索直接摆到发现页：输入书名 → 并发搜所有启用源 → 结果卡片 →
     * 点进 [OnlineActivity] 的详情页选章抓图。
     *
     * 与 [OnlineActivity] 共用同一套引擎（[SourceEngine.search]）、同一套并发纪律
     * （[SEARCH_CONCURRENCY] + 单源 [SEARCH_TIMEOUT_MS] 超时）与同一份封面缓存（[OnlineCover]）。
     */
    fun buildComicSearch(a: LibraryActivity, box: LinearLayout) {
        val wrap = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        wrap.setPadding(UiKit.dp(a, 12), UiKit.dp(a, 10), UiKit.dp(a, 12), UiKit.dp(a, 2))

        wrap.addView(UiKit.text(a, "搜漫画", 15f, UiKit.cTitle(a), true))
        val sub = UiKit.text(
            a,
            "用已导入的书源跨源搜索。点结果进详情，选一章即抓图入库、断网可读。",
            12f, UiKit.cValue(a)
        )
        sub.setPadding(0, UiKit.dp(a, 2), 0, UiKit.dp(a, 6))
        wrap.addView(sub)

        val et = EditText(a).apply {
            hint = "输入书名"
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiKit.cTitle(a))
            setHintTextColor(UiKit.cValue(a))
            setText(a.comicQuery)
            setPadding(UiKit.dp(a, 14), UiKit.dp(a, 8), UiKit.dp(a, 14), UiKit.dp(a, 8))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = UiKit.dp(a, 10).toFloat()
                setColor(ContextCompat.getColor(a, R.color.bg_row))
                setStroke(UiKit.dp(a, 1), ContextCompat.getColor(a, R.color.hairline))
            }
        }
        val resultBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        fun renderResults() {
            resultBox.removeAllViews()
            val enabled = SourceStore.enabled(a)
            when {
                enabled.isEmpty() -> resultBox.addView(
                    comicHint(a, if (SourceStore.list(a).isEmpty())
                        a.getString(R.string.discover_no_sources_hint)
                    else a.getString(R.string.discover_sources_disabled_hint))
                )
                a.comicSearching -> resultBox.addView(comicHint(a, "搜索中…（常用源优先，有结果的源会陆续出现）"))
                a.comicQuery.isBlank() -> resultBox.addView(
                    comicHint(a, "已启用 ${enabled.size} 个书源。输入书名后点「搜索」，跨源结果会按作品聚合。")
                )
                a.comicResults.isEmpty() -> resultBox.addView(
                    comicHint(a, "没搜到「${a.comicQuery}」。换个关键词，或去在线漫画里体检一下书源。")
                )
                else -> {
                    val results = a.comicResults
                    val usage = CommonSourceStore.usageMap(a)
                    val pinned = CommonSourceStore.pinned(a)
                    val aggregated = DiscoverSearchModel.aggregate(results, usage, pinned)
                    val srcCount = results.map { it.first.id }.distinct().size
                    resultBox.addView(comicHint(
                        a,
                        "找到 ${results.size} 条 · 聚合为 ${aggregated.size} 部作品 · 来自 $srcCount 个源"
                    ))
                    // R67：保留按源查看 / 筛选（横向 chips：全部聚合 + 每个命中源）
                    val facets = DiscoverSearchModel.sourceFacets(results)
                    if (a.comicFilterSource != null && facets.none { it.first.id == a.comicFilterSource }) {
                        a.comicFilterSource = null
                    }
                    val chips = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
                    fun addChip(label: String, on: Boolean, onClick: () -> Unit) {
                        chips.addView(TextView(a).apply {
                            text = label
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            setTextColor(if (on) Color.WHITE else UiKit.cTitle(a))
                            setPadding(UiKit.dp(a, 11), UiKit.dp(a, 5), UiKit.dp(a, 11), UiKit.dp(a, 5))
                            background = android.graphics.drawable.GradientDrawable().apply {
                                cornerRadius = UiKit.dp(a, 13).toFloat()
                                setColor(ContextCompat.getColor(a, if (on) R.color.accent else R.color.bg_row))
                                if (!on) setStroke(UiKit.dp(a, 1), ContextCompat.getColor(a, R.color.hairline))
                            }
                            setOnClickListener { onClick() }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { marginEnd = UiKit.dp(a, 6) }
                        })
                    }
                    addChip("全部聚合（${aggregated.size}）", a.comicFilterSource == null) {
                        a.comicFilterSource = null
                        renderResults()
                    }
                    facets.forEach { (s, n) ->
                        addChip("${s.name.ifBlank { s.id }}（$n）", a.comicFilterSource == s.id) {
                            a.comicFilterSource = s.id
                            renderResults()
                        }
                    }
                    resultBox.addView(android.widget.HorizontalScrollView(a).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(chips)
                    })
                    val filter = a.comicFilterSource
                    if (filter != null) {
                        val list = DiscoverSearchModel.filterBySource(results, filter)
                        list.take(MAX_RESULTS).forEach { (s, b) ->
                            resultBox.addView(comicResultCard(a, s, b) { openOnlineDetail(a, s, b) })
                        }
                        if (list.size > MAX_RESULTS) {
                            resultBox.addView(comicHint(a, "只显示前 $MAX_RESULTS 条；书名更精确可缩小范围。"))
                        }
                    } else {
                        aggregated.take(MAX_RESULTS).forEach { g ->
                            resultBox.addView(aggregatedResultCard(a, g) { s, b -> openOnlineDetail(a, s, b) })
                        }
                        if (aggregated.size > MAX_RESULTS) {
                            resultBox.addView(comicHint(a, "只显示前 $MAX_RESULTS 部；书名更精确可缩小范围。"))
                        }
                    }
                }
            }
        }

        fun doSearch() {
            val key = et.text.toString().trim()
            if (key.isEmpty()) { a.flash("先输入书名"); return }
            val srcs = SourceStore.enabled(a)
            if (srcs.isEmpty()) { a.flash("还没有启用的书源"); return }
            a.comicQuery = key
            a.comicSearching = true
            a.comicResults = emptyList()
            a.comicFilterSource = null
            renderResults()
            a.lifecycleScope.launch {
                val usage = CommonSourceStore.usageMap(a)
                val pinned = CommonSourceStore.pinned(a)
                val plan = DiscoverSearchModel.planSearch(srcs, usage, pinned)
                val maxConc = Prefs.searchConcurrency(a).coerceAtLeast(1)
                // 常用源优先通道：独立并发额度（不排在普通源后面等槽位），超时更宽。
                val commonGate = Semaphore(maxConc)
                val normalSlots = maxOf(1, maxConc - plan.common.size.coerceAtMost(maxOf(0, maxConc - 1)))
                val normalGate = Semaphore(normalSlots)
                val out = java.util.Collections.synchronizedList(mutableListOf<Pair<ComicSource, Book>>())
                fun launchSearch(s: ComicSource, gate: Semaphore, timeoutMs: Long) =
                    launch(Dispatchers.IO) {
                        gate.withPermit {
                            runCatching { withTimeout(timeoutMs) { SourceEngine.search(s, key) } }
                                .getOrNull()
                                ?.forEach { out.add(s to it) }
                        }
                    }
                val commonJobs = plan.common.map { launchSearch(it, commonGate, SEARCH_COMMON_TIMEOUT_MS) }
                val normalJobs = plan.normal.map { launchSearch(it, normalGate, SEARCH_TIMEOUT_MS) }
                (commonJobs + normalJobs).joinAll()
                a.comicSearching = false
                a.comicResults = out.toList()
                // 发现页热度：搜索命中的书各 +1（作为「搜索数当热度」的本地信号）
                out.forEach { (_, b) -> if (b.name.isNotBlank()) HotStats.hit(a, b.name) }
                renderResults()
            }
        }

        val btn = MaterialButton(a).apply {
            text = "搜索"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0; minimumWidth = 0
            setOnClickListener { doSearch() }
        }
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(et, LinearLayout.LayoutParams(0, UiKit.dp(a, 44), 1f))
        row.addView(btn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(a, 44)
        ).apply { marginStart = UiKit.dp(a, 8) })
        wrap.addView(row)

        // 软键盘上直接回车即搜
        et.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        et.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            ) { doSearch(); true } else false
        }

        wrap.addView(resultBox)
        renderResults()
        box.addView(wrap)
    }

    private fun comicHint(a: LibraryActivity, s: String): View =
        UiKit.text(a, s, 12f, UiKit.cValue(a)).apply {
            setPadding(UiKit.dp(a, 4), UiKit.dp(a, 6), UiKit.dp(a, 4), UiKit.dp(a, 6))
        }

    /** R67：聚合结果卡：同一作品多源命中合并成一张；标注来自 N 个源，可展开选源。 */
    private fun aggregatedResultCard(
        a: LibraryActivity,
        g: DiscoverSearchModel.AggregatedBook,
        onOpen: (ComicSource, Book) -> Unit,
    ): View {
        val outer = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(a, 8) }
        }
        // 书源表只查一次：结果多时每个来源行都去 SourceStore.list 会反复解析整份书源 JSON。
        val byId = SourceStore.list(a).associateBy { it.id }
        val primary = g.primary
        val main = UiKit.card(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10))
            setOnClickListener {
                byId[primary.sourceId]?.let { onOpen(it, primary.book) }
            }
            Feedback.pressEffect(this)
        }
        val cover = ImageView(a).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(ContextCompat.getColor(a, R.color.bg_cover_ph))
            UiKit.roundedOutline(this, a.resources.getDimension(R.dimen.radius_cover))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        main.addView(
            cover,
            LinearLayout.LayoutParams(
                UiKit.dp(a, CoverVisualSpec.THUMB_W_DP),
                UiKit.dp(a, CoverVisualSpec.thumbHeightDp()),
            ),
        )
        val info = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(a, 10), 0, 0, 0)
        }
        info.addView(UiKit.text(a, g.title.ifEmpty { "（无标题）" }, 14f, UiKit.cTitle(a), true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val usage = CommonSourceStore.usage(a, primary.sourceId)
        val pinned = primary.sourceId in CommonSourceStore.pinned(a)
        val meta = listOf(
            g.author,
            if (g.sourceCount > 1) "来自 ${g.sourceCount} 个源" else "来自 1 个源 · ${primary.sourceName}",
            if (pinned) "已置顶" else if (usage > 0) "常用源优先" else "",
        ).filter { it.isNotEmpty() }.joinToString(" · ")
        if (meta.isNotEmpty()) {
            info.addView(UiKit.text(a, meta, 12f, UiKit.cValue(a)).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, UiKit.dp(a, 3), 0, 0)
            })
        }
        if (primary.book.lastChapter.isNotEmpty()) {
            info.addView(UiKit.text(a, "最新：${primary.book.lastChapter}", 11f, UiKit.cValue(a)).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, UiKit.dp(a, 2), 0, 0)
            })
        }
        main.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (primary.book.coverUrl.isNotEmpty()) {
            a.lifecycleScope.launch {
                val bmp = OnlineCover.load(primary.book.coverUrl)
                if (bmp != null) cover.setImageBitmap(bmp)
            }
        }
        outer.addView(main)
        if (g.sourceCount > 1) {
            val sourcesBox = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(UiKit.dp(a, 12), UiKit.dp(a, 4), UiKit.dp(a, 2), UiKit.dp(a, 2))
            }
            val toggle = UiKit.text(
                a, "来自 ${g.sourceCount} 个源 · 展开选源 ▾", 11f,
                ContextCompat.getColor(a, R.color.accent_deep)
            ).apply {
                setPadding(UiKit.dp(a, 4), UiKit.dp(a, 5), UiKit.dp(a, 4), UiKit.dp(a, 5))
                isClickable = true
                setOnClickListener {
                    val show = sourcesBox.visibility != View.VISIBLE
                    sourcesBox.visibility = if (show) View.VISIBLE else View.GONE
                    text = "来自 ${g.sourceCount} 个源 · " + if (show) "收起选源 ▴" else "展开选源 ▾"
                }
            }
            outer.addView(toggle)
            for (h in g.hits) {
                val ss = byId[h.sourceId] ?: continue
                val row = UiKit.text(
                    a,
                    "${h.sourceName} · ${h.book.lastChapter.ifBlank { "查看详情" }}  ›",
                    12f, UiKit.cTitle(a)
                ).apply {
                    setPadding(UiKit.dp(a, 6), UiKit.dp(a, 8), UiKit.dp(a, 6), UiKit.dp(a, 8))
                    setOnClickListener { onOpen(ss, h.book) }
                }
                sourcesBox.addView(row)
            }
            outer.addView(sourcesBox)
        }
        return outer
    }

    /** 一条搜索结果：封面 + 书名 / 作者 · 来源 / 最新章。点一下进详情。 */
    private fun comicResultCard(a: LibraryActivity, s: ComicSource, b: Book, onOpen: () -> Unit): View {
        val card = UiKit.card(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10))
            setOnClickListener { onOpen() }
            Feedback.pressEffect(this)
        }
        val cover = ImageView(a).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(ContextCompat.getColor(a, R.color.bg_cover_ph))
            UiKit.roundedOutline(this, a.resources.getDimension(R.dimen.radius_cover))
            // 装饰封面：行内容（标题/来源）在旁边，TalkBack 不需要念它
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        card.addView(
            cover,
            LinearLayout.LayoutParams(
                UiKit.dp(a, CoverVisualSpec.THUMB_W_DP),
                UiKit.dp(a, CoverVisualSpec.thumbHeightDp()),
            ),
        )

        val info = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(a, 10), 0, 0, 0)
        }
        info.addView(UiKit.text(a, b.name.ifEmpty { "（无标题）" }, 14f, UiKit.cTitle(a), true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val meta = listOf(b.author, s.name).filter { it.isNotEmpty() }.joinToString(" · ")
        if (meta.isNotEmpty()) {
            info.addView(UiKit.text(a, meta, 12f, UiKit.cValue(a)).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, UiKit.dp(a, 3), 0, 0)
            })
        }
        if (b.lastChapter.isNotEmpty()) {
            info.addView(UiKit.text(a, "最新：${b.lastChapter}", 11f, UiKit.cValue(a)).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, UiKit.dp(a, 2), 0, 0)
            })
        }
        card.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        if (b.coverUrl.isNotEmpty()) {
            a.lifecycleScope.launch {
                val bmp = OnlineCover.load(b.coverUrl)
                if (bmp != null) cover.setImageBitmap(bmp)
            }
        }
        return card
    }

    /** 点结果 → 打开在线漫画的详情页（带书源 id + 书的 JSON，见 [OnlineIntent]）。 */
    private fun openOnlineDetail(a: LibraryActivity, s: ComicSource, b: Book) {
        // 点开详情 = 比搜索更强的兴趣信号，热度 +2；同时计入常用书源（R67）
        HotStats.hit(a, b.name, HotStats.openWeight())
        CommonSourceStore.hit(a, s.id, 2)
        a.startActivity(android.content.Intent(a, OnlineActivity::class.java).apply {
            putExtra(OnlineIntent.EXTRA_SOURCE_ID, s.id)
            putExtra(OnlineIntent.EXTRA_BOOK_JSON, Json.encode(b.toJson()))
        })
    }

    // ==================================================================
    // 发现页（订阅源管理：搜索 / 添加 / 导入 OPML / 多选批量 / 禁用 / 删除）
    // ==================================================================
    fun buildDiscover(a: LibraryActivity, box: LinearLayout) {
        box.removeAllViews()

        // - ----- ---- 顶部：常用书源 - ----- ----
        buildSourceQuickBar(a, box)

        // - ----- ---- 搜漫画（用已导入的书源） ----- -----
        buildComicSearch(a, box)
        box.addView(UiKit.gap(a))

        // - ----- ---- 推荐流：未在书架 / 未缓存的新书 - ----- ----
        buildRecommendFeed(a, box)
        box.addView(UiKit.gap(a))

        // 订阅源管理默认收起，避免发现页被十几个源的长列表撑爆（点「我的订阅源」再展开）
        val manageBox = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        // - ----- ---- 顶部操作条 - ----- ----
        val bar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 12), UiKit.dp(a, 12), UiKit.dp(a, 4))
        }
        // 三个按钮挤一行：第一个吃剩余宽度（weight=1），另外两个 wrap_content。
        // 真机上「+ 添加订阅源」正好卡在临界 —— 文字折成两行，而按钮高度锁死 40dp，
        // 第二行直接被裁掉，只剩「+ 添加订」加半个「阅」。三处一起收紧：
        // 文案去掉「源」字、关掉 M3 默认的 24dp 横向 inset、强制单行。
        bar.addView(MaterialButton(a).apply {
            text = "+ 添加订阅"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0; minimumWidth = 0
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(UiKit.dp(a, 8), 0, UiKit.dp(a, 8), 0)
            layoutParams = LinearLayout.LayoutParams(0, UiKit.dp(a, 40), 1f)
            setOnClickListener { showAddSourceDialog(a) { a.rebuildDiscover() } }
        })
        bar.addView(MaterialButton(a, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "导入 OPML"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0; minimumWidth = 0
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(a, 40)
            ).apply { marginStart = UiKit.dp(a, 8) }
            setOnClickListener { a.importOpml() }
        })
        bar.addView(MaterialButton(a, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "恢复内置"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minWidth = 0; minimumWidth = 0
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(a, 40)
            ).apply { marginStart = UiKit.dp(a, 8) }
            setOnClickListener {
                val n = Prefs.restoreBuiltins(a)
                a.flash(if (n > 0) "已恢复 $n 个内置源" else "内置源都还在")
                a.rebuildDiscover()
            }
        })

        // - ----- ---- 搜索框 - ----- ----
        val search = android.widget.EditText(a).apply {
            hint = "搜索名称 / 网址 / 描述"
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiKit.cTitle(a))
            setHintTextColor(UiKit.cValue(a))
            setText(a.discQuery)
            setPadding(UiKit.dp(a, 14), UiKit.dp(a, 8), UiKit.dp(a, 14), UiKit.dp(a, 8))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = UiKit.dp(a, 10).toFloat()
                setColor(ContextCompat.getColor(a, R.color.bg_row))
                setStroke(UiKit.dp(a, 1), ContextCompat.getColor(a, R.color.hairline))
            }
        }
        val searchWrap = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 12), 0, UiKit.dp(a, 12), UiKit.dp(a, 4))
        }
        searchWrap.addView(search, LinearLayout.LayoutParams(
            0, UiKit.dp(a, 42), 1f
        ))
        val clearSearch = TextView(a).apply {
            text = "清空"
            contentDescription = "清空订阅源搜索词"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(a, R.color.accent_deep))
            gravity = Gravity.CENTER
            visibility = if (search.text.isEmpty()) View.GONE else View.VISIBLE
            setOnClickListener {
                search.setText("")
                search.setSelection(0)
                search.clearFocus()
                val imm = a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(search.windowToken, 0)
            }
        }
        Feedback.pressEffect(clearSearch)
        searchWrap.addView(clearSearch, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(a, 40)
        ).apply { marginStart = UiKit.dp(a, 6) })

        // - ----- ---- 先建容器与函数，再创建视图 - ----- ----
        // 这里**不再**快照 `Prefs.sources(a)`。
        // 原实现把 `all` 捕获一次，而 `rebuildList` 会被反复调用
        // （每次搜索输入 / 点分类 chip / 来源卡片里的增删启用）。于是
        // 「共 N 个 · 启用 M」永远停在**打开这一页那一刻**的数字 ——
        // 新增一个源、或启用/禁用之后，这里不会跟着变（用户看到的计数是错的）。
        // 改成每次重建时现取（`discoverList` 本来就是这个刷新粒度）。
        val cats = ArrayList<String>()
        cats.add("全部")
        Prefs.sources(a).map { it.category }.distinct().sorted().forEach { cats.add(it) }

        val chips = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val chipViews = ArrayList<TextView>()
        val listBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val hsv = android.widget.HorizontalScrollView(a).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(UiKit.dp(a, 12), 0, UiKit.dp(a, 12), UiKit.dp(a, 6))
            addView(chips)
        }

        fun styleChips() {
            for (tv in chipViews) {
                val on = tv.text.toString() == a.discCat
                // 选中态底色现在是 accent（见 chipBg），字必须换成 on_accent：
                // 白字压 #FF7A59 只有 2.7:1，暖橘底上白字是糊的。
                tv.setTextColor(
                    ContextCompat.getColor(a, if (on) R.color.on_accent else R.color.text_title)
                )
                tv.background = chipBg(a, on)
            }
        }

        // R121：选中 chip 未完整露出时才滚动（点击平滑、初始/展开直接定位）
        fun scrollSelectedChip(animate: Boolean) {
            val idx = chipViews.indexOfFirst { it.text.toString() == a.discCat }
            if (idx < 0) return
            val tv = chipViews[idx]
            val viewW = hsv.width
            val contentW = chips.width + UiKit.dp(a, 8)
            if (viewW <= 0 || contentW <= 0) return
            val target = DiscoverManageModel.chipScrollTarget(
                currentScrollX = hsv.scrollX,
                itemLeft = tv.left,
                itemRight = tv.right,
                viewportWidth = viewW,
                contentWidth = contentW,
                horizontalPadding = UiKit.dp(a, 12),
            )
            if (target == hsv.scrollX) return
            if (animate) hsv.smoothScrollTo(target, 0) else hsv.scrollTo(target, 0)
        }

        var resetFilterAction: () -> Unit = {}

        fun rebuildList() {
            listBox.removeAllViews()
            val list = a.discoverList()
            val all = Prefs.sources(a)          // ← 每次现取，计数才跟得上增删启用
            val sum = UiKit.text(
                a,
                "共 ${all.size} 个 · 启用 ${all.count { it.enabled }} · 显示 ${list.size}" +
                    if (a.selectMode) " ｜ 多选：点条目勾选" else " ｜ 长按可多选",
                12f, UiKit.cValue(a)
            )
            sum.setPadding(UiKit.dp(a, 16), UiKit.dp(a, 4), UiKit.dp(a, 16), UiKit.dp(a, 6))
            listBox.addView(sum)

            val empty = DiscoverManageModel.emptyState(all.size, list.size, a.discCat, a.discQuery)
            if (empty != null) {
                val t = UiKit.text(a, empty.message, 13f, UiKit.cValue(a))
                t.setPadding(
                    UiKit.dp(a, 18), UiKit.dp(a, 12), UiKit.dp(a, 18),
                    if (empty.actionLabel != null) UiKit.dp(a, 4) else UiKit.dp(a, 12),
                )
                listBox.addView(t)
                val actionLabel = empty.actionLabel
                if (actionLabel != null) {
                    val btn = TextView(a).apply {
                        text = actionLabel
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(ContextCompat.getColor(a, R.color.accent_deep))
                        setPadding(UiKit.dp(a, 14), UiKit.dp(a, 8), UiKit.dp(a, 14), UiKit.dp(a, 8))
                        background = chipBg(a, false)
                        minHeight = UiKit.dp(a, 38)
                        gravity = Gravity.CENTER
                        setOnClickListener { resetFilterAction() }
                    }
                    Feedback.pressEffect(btn)
                    val wrap = LinearLayout(a).apply {
                        setPadding(UiKit.dp(a, 18), 0, UiKit.dp(a, 18), UiKit.dp(a, 12))
                    }
                    wrap.addView(btn)
                    listBox.addView(wrap)
                }
                return
            }
            for (s in list) listBox.addView(sourceCard(a, s) { rebuildList() })
        }

        resetFilterAction = {
            val (cat, q) = DiscoverManageModel.resetFilter()
            a.discCat = cat
            a.discQuery = q
            if (search.text.toString() != q) {
                search.setText(q)
                search.setSelection(0)
            }
            search.clearFocus()
            val imm = a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(search.windowToken, 0)
            styleChips()
            rebuildList()
            scrollSelectedChip(animate = false)
        }

        // - ----- ---- 按顺序装配（全部进 manageBox，默认收起） ----- -----
        manageBox.addView(bar)
        manageBox.addView(searchWrap)
        manageBox.addView(hsv)
        for (c in cats) {
            val tv = TextView(a).apply {
                text = c
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(UiKit.dp(a, 14), UiKit.dp(a, 6), UiKit.dp(a, 14), UiKit.dp(a, 6))
                setOnClickListener {
                    a.discCat = c
                    styleChips()
                    rebuildList()
                    scrollSelectedChip(animate = true)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiKit.dp(a, 8) }
            }
            chipViews.add(tv)
            chips.addView(tv)
        }

        manageBox.addView(listBox)
        styleChips()
        rebuildList()
        hsv.post { scrollSelectedChip(animate = false) }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                a.discQuery = s?.toString() ?: ""
                clearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                rebuildList()
            }
        })

        // - ----- ---- 我的订阅源（默认收起，点开才看长列表） ----- -----
        lateinit var manageHeaderRow: View
        lateinit var manageHeaderValue: TextView
        val headerPair = UiKit.rowChevronPair(
            a, R.drawable.ic_discover, "我的订阅源",
            DiscoverManageModel.headerValue(Prefs.sources(a).size, manageBox.visibility == View.VISIBLE)
        ) {
            val expand = manageBox.visibility != View.VISIBLE
            manageBox.visibility = if (expand) View.VISIBLE else View.GONE
            val hv = DiscoverManageModel.headerValue(Prefs.sources(a).size, expand)
            manageHeaderValue.text = hv
            manageHeaderRow.contentDescription = LibraryA11y.rowDescription("我的订阅源", hv)
            if (expand) hsv.post { scrollSelectedChip(animate = false) }
        }
        manageHeaderRow = headerPair.first
        manageHeaderValue = headerPair.second
        box.addView(manageHeaderRow)
        box.addView(manageBox)
    }

    // ==================================================================
    // 发现页 v4：常用书源 + 推荐流（未在书架/未缓存的新书）
    // ==================================================================

    /** R67：发现页「书源插件」区（皮皮喵式小图标栅格）：常用源优先，长按置顶/隐藏，点击进源内 Tab 页。 */
    private fun buildSourceQuickBar(a: LibraryActivity, box: LinearLayout) {
        val all = SourceStore.list(a)
        if (all.isEmpty()) return
        val usage = CommonSourceStore.usageMap(a)
        val pinned = CommonSourceStore.pinned(a)
        val hidden = CommonSourceStore.hidden(a)
        val cards = SourcePluginModel.pluginCards(all, usage, pinned, hidden)
        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 16), UiKit.dp(a, 8), UiKit.dp(a, 10), UiKit.dp(a, 2))
        }
        head.addView(
            UiKit.text(a, SourcePluginModel.quickGridTitle(cards.size), 15f, UiKit.cTitle(a), true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        head.addView(UiKit.text(a, "管理 / 更多 ›", 13f, ContextCompat.getColor(a, R.color.accent_deep)).apply {
            setPadding(UiKit.dp(a, 10), UiKit.dp(a, 6), UiKit.dp(a, 6), UiKit.dp(a, 6))
            isClickable = true
            setOnClickListener { showSourcePluginManage(a) }
        })
        box.addView(head)
        // 有源但全被隐藏时保留标题栏：否则「管理 / 更多」入口跟着消失，用户再也恢复不了。
        if (cards.isEmpty()) {
            box.addView(UiKit.text(a, "书源插件已全部隐藏，点右上「管理 / 更多」恢复", 11f, UiKit.cValue(a)).apply {
                setPadding(UiKit.dp(a, 16), UiKit.dp(a, 2), UiKit.dp(a, 16), UiKit.dp(a, 6))
            })
            return
        }
        val palette = intArrayOf(
            Color.parseColor("#FF7A59"), Color.parseColor("#F2A65A"), Color.parseColor("#4FB286"),
            Color.parseColor("#5B8DEF"), Color.parseColor("#9B6BDF"), Color.parseColor("#D96BA0"),
        )
        val grid = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        for (chunk in cards.take(12).chunked(4)) {
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(UiKit.dp(a, 8), UiKit.dp(a, 2), UiKit.dp(a, 8), UiKit.dp(a, 2))
            }
            for (c in chunk) {
                val s = c.source
                val cell = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(UiKit.dp(a, 2), UiKit.dp(a, 4), UiKit.dp(a, 2), UiKit.dp(a, 4))
                    isClickable = true
                    setOnClickListener {
                        CommonSourceStore.hit(a, s.id, 1)
                        a.startActivity(android.content.Intent(a, SourcePluginActivity::class.java).apply {
                            putExtra(SourcePluginActivity.EXTRA_SOURCE_ID, s.id)
                        })
                    }
                    setOnLongClickListener {
                        androidx.appcompat.app.AlertDialog.Builder(a)
                            .setTitle(s.name.ifBlank { s.id })
                            .setItems(arrayOf(
                                if (c.pinned) "取消置顶" else "置顶常用源",
                                if (c.hidden) "取消隐藏" else "隐藏该插件",
                            )) { _, which ->
                                if (which == 0) CommonSourceStore.setPinned(a, s.id, !c.pinned)
                                else CommonSourceStore.setHidden(a, s.id, !c.hidden)
                                a.rebuildDiscover()
                            }
                            .show()
                        true
                    }
                }
                val icon = TextView(a).apply {
                    text = s.name.trim().take(1).ifEmpty { "源" }
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(Color.WHITE)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = UiKit.dp(a, 12).toFloat()
                        setColor(palette[(s.id.hashCode() and Int.MAX_VALUE) % palette.size])
                    }
                }
                cell.addView(icon, LinearLayout.LayoutParams(UiKit.dp(a, 44), UiKit.dp(a, 44)))
                cell.addView(UiKit.text(a, s.name.ifBlank { s.id }, 11f, UiKit.cTitle(a)).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(0, UiKit.dp(a, 3), 0, 0)
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                val status = when {
                    c.pinned -> "置顶"
                    c.usage > 0 -> "常用 ${c.usage}"
                    else -> SourcePluginModel.healthLabel(c)
                }
                cell.contentDescription = "${s.name.ifBlank { s.id }} 书源插件 · $status"
                cell.addView(UiKit.text(
                    a, status, 9f,
                    if (c.pinned || c.usage > 0) ContextCompat.getColor(a, R.color.accent_deep) else UiKit.cValue(a)
                ))
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            // 补齐空位，避免最后一行图标被拉伸
            repeat(SourcePluginModel.quickGridTrailingSpacers(chunk.size)) {
                row.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
            }
            grid.addView(row)
        }
        box.addView(grid)
        box.addView(UiKit.text(a, "点开插件看 最新 / 推荐 / 日榜；长按可置顶或隐藏（共 ${all.size} 个书源，这里按常用度排前 ${minOf(12, cards.size)} 个）", 10f, UiKit.cValue(a)).apply {
            setPadding(UiKit.dp(a, 16), 0, UiKit.dp(a, 16), UiKit.dp(a, 4))
        })
    }

    /** R67 / R120：「管理 / 更多」——搜索过滤、原弹窗内原位刷新（保留滚动位置不闪退重开）、点行进源、防误触。 */
    private fun showSourcePluginManage(a: LibraryActivity) {
        val all = SourceStore.list(a)
        val accent = ContextCompat.getColor(a, R.color.accent_deep)
        val list = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(a, 16), UiKit.dp(a, 4), UiKit.dp(a, 16), UiKit.dp(a, 8))
        }
        val search = android.widget.EditText(a).apply {
            hint = "搜索书源名称"
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiKit.cTitle(a))
            setHintTextColor(UiKit.cValue(a))
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 6), UiKit.dp(a, 12), UiKit.dp(a, 6))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = UiKit.dp(a, 10).toFloat()
                setColor(ContextCompat.getColor(a, R.color.bg_row))
                setStroke(UiKit.dp(a, 1), ContextCompat.getColor(a, R.color.hairline))
            }
        }
        list.addView(search, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(a, 40)))
        val actions = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val clearUsageBtn = UiKit.text(a, "清空常用统计", 12f, accent).apply {
            setPadding(UiKit.dp(a, 8), UiKit.dp(a, 8), UiKit.dp(a, 12), UiKit.dp(a, 8))
            minimumHeight = UiKit.dp(a, 40)
            gravity = Gravity.CENTER
            isClickable = true
            Feedback.pressEffect(this)
        }
        val unhideBtn = UiKit.text(a, "全部取消隐藏", 12f, accent).apply {
            setPadding(UiKit.dp(a, 8), UiKit.dp(a, 8), UiKit.dp(a, 12), UiKit.dp(a, 8))
            minimumHeight = UiKit.dp(a, 40)
            gravity = Gravity.CENTER
            isClickable = true
            Feedback.pressEffect(this)
        }
        actions.addView(clearUsageBtn)
        actions.addView(unhideBtn)
        list.addView(actions)
        val summary = UiKit.text(a, "", 11f, UiKit.cValue(a))
        list.addView(summary)
        val rowsBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        list.addView(rowsBox)
        val scroll = android.widget.ScrollView(a).apply { addView(list) }

        fun refresh(resetScroll: Boolean = false) {
            val keepY = scroll.scrollY
            val usage = CommonSourceStore.usageMap(a)
            val pinned = CommonSourceStore.pinned(a)
            val hidden = CommonSourceStore.hidden(a)
            val allRows = SourcePluginModel.allSourceRows(all, usage, pinned, hidden)
            val shown = SourcePluginModel.filterManageRows(allRows, search.text?.toString().orEmpty())
            summary.text = SourcePluginModel.manageSummaryText(allRows, shown)
            unhideBtn.isEnabled = hidden.isNotEmpty()
            unhideBtn.alpha = if (hidden.isNotEmpty()) 1f else 0.4f
            rowsBox.removeAllViews()
            if (shown.isEmpty()) {
                rowsBox.addView(UiKit.text(a, "没有匹配的书源", 12f, UiKit.cValue(a)).apply {
                    setPadding(0, UiKit.dp(a, 14), 0, UiKit.dp(a, 14))
                })
            }
            for (c in shown) {
                val s = c.source
                val row = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiKit.dp(a, 2), 0, UiKit.dp(a, 2))
                }
                val info = UiKit.text(
                    a,
                    "${if (c.pinned) "📌 " else ""}${s.name.ifBlank { s.id }} · 常用 ${c.usage} 次 · ${SourcePluginModel.healthLabel(c)}" +
                        (if (c.hidden) " · 已隐藏" else "") + (if (!s.enabled) " · 已停用" else ""),
                    12f, if (c.hidden || !s.enabled) UiKit.cValue(a) else UiKit.cTitle(a)
                ).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(UiKit.dp(a, 4), UiKit.dp(a, 8), UiKit.dp(a, 6), UiKit.dp(a, 8))
                    minimumHeight = UiKit.dp(a, 40)
                    isClickable = true
                    Feedback.pressEffect(this)
                    setOnClickListener {
                        if (!s.enabled) {
                            android.widget.Toast.makeText(a, "该源已停用", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            CommonSourceStore.hit(a, s.id, 1)
                            refresh()
                            a.startActivity(android.content.Intent(a, SourcePluginActivity::class.java).apply {
                                putExtra(SourcePluginActivity.EXTRA_SOURCE_ID, s.id)
                            })
                        }
                    }
                }
                row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(UiKit.text(a, if (c.pinned) "取消置顶" else "置顶", 11f, accent).apply {
                    setPadding(UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10))
                    minimumHeight = UiKit.dp(a, 40)
                    gravity = Gravity.CENTER
                    isClickable = true
                    Feedback.pressEffect(this)
                    setOnClickListener {
                        CommonSourceStore.setPinned(a, s.id, !c.pinned)
                        refresh()
                        a.rebuildDiscover()
                    }
                })
                row.addView(UiKit.text(a, if (c.hidden) "显示" else "隐藏", 11f, accent).apply {
                    setPadding(UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10), UiKit.dp(a, 10))
                    minimumHeight = UiKit.dp(a, 40)
                    gravity = Gravity.CENTER
                    isClickable = true
                    Feedback.pressEffect(this)
                    setOnClickListener {
                        CommonSourceStore.setHidden(a, s.id, !c.hidden)
                        refresh()
                        a.rebuildDiscover()
                    }
                })
                rowsBox.addView(row)
            }
            val targetY = if (resetScroll) 0 else keepY
            scroll.post { scroll.scrollTo(0, targetY) }
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refresh(resetScroll = true) }
        })
        clearUsageBtn.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle("清空常用统计？")
                .setMessage("仅清空各书源的使用次数与最近使用记录统计，不影响置顶与隐藏设置。")
                .setPositiveButton("清空") { _, _ ->
                    CommonSourceStore.clearUsage(a)
                    refresh()
                    a.rebuildDiscover()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        unhideBtn.setOnClickListener {
            if (CommonSourceStore.hidden(a).isEmpty()) return@setOnClickListener
            for (id in CommonSourceStore.hidden(a)) CommonSourceStore.setHidden(a, id, false)
            refresh()
            a.rebuildDiscover()
        }
        refresh()
        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("书源插件管理")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 推荐流：并发从各源发现页拉一页，过滤「已在书架 / 已缓存」，按热度+更新时间排序。 */
    private fun buildRecommendFeed(a: LibraryActivity, box: LinearLayout) {
        // 发现页改成**建一次就复用**（切页签不再重新联网拉推荐），
        // 所以必须补一个显式的「换一批」—— 否则这一屏会一直停在
        // "打开 App 那一刻"的样子，用户会以为推荐坏了。
        //
        // 刻意**不做**「超过 N 分钟自动重建」：那会把用户刚搜出来的结果、
        // 滚到的位置一起清掉（重建的是整页，不是这一块）。手动换一批 + 重启
        // 两个出口，比"悄悄重置"更可预期。
        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(a, 16), UiKit.dp(a, 8), UiKit.dp(a, 8), UiKit.dp(a, 2))
        }
        head.addView(
            UiKit.text(a, "为你推荐", 15f, UiKit.cTitle(a), true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        val refresh = UiKit.text(a, "换一批", 13f, ContextCompat.getColor(a, R.color.accent_deep)).apply {
            setPadding(UiKit.dp(a, 10), UiKit.dp(a, 6), UiKit.dp(a, 10), UiKit.dp(a, 6))
            isClickable = true
        }
        Feedback.pressEffect(refresh)
        head.addView(refresh)
        box.addView(head)

        val feed = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(a, 16), 0, UiKit.dp(a, 16), 0)
        }
        box.addView(feed)

        fun load() {
            feed.tag = true   // 加载中：挡住重复点击（每个源站请求都不便宜）
            feed.removeAllViews()
            feed.addView(UiKit.text(a, "正在从书源加载推荐…", 12f, UiKit.cValue(a)).apply {
                setPadding(0, UiKit.dp(a, 8), 0, UiKit.dp(a, 8))
            })
            a.lifecycleScope.launch {
                val list = runCatching { loadRecommended(a) }.getOrNull().orEmpty()
                feed.tag = false
                if (a.isDestroyed || a.isFinishing) return@launch
                feed.removeAllViews()
                if (list.isEmpty()) {
                    feed.addView(UiKit.text(a, "暂时没有推荐（先确认有启用的书源）", 12f, UiKit.cValue(a)).apply {
                        setPadding(0, UiKit.dp(a, 8), 0, UiKit.dp(a, 8))
                    })
                } else {
                    for ((s, b) in list.take(10)) feed.addView(recommendCard(a, s, b))
                }
            }
        }

        refresh.setOnClickListener {
            if (feed.tag == true) return@setOnClickListener
            load()
        }
        load()
    }

    private suspend fun loadRecommended(a: LibraryActivity): List<Pair<ComicSource, Book>> =
        kotlinx.coroutines.coroutineScope {
            val allSrc = SourceStore.enabled(a)
            // 用户指定：优先用「拷贝」源（内容全）——排到最前，再按健康分补足
            val srcs = (allSrc.filter { it.name.contains("拷贝") } + allSrc.sortedByDescending { it.healthScore })
                .distinctBy { it.id }
                .take(16)
            if (srcs.isEmpty()) return@coroutineScope emptyList()
            val shelf = a.shelfTitles()
            val cached = ComicCache.list(a).map { it.title }.toHashSet()
            // 收藏位（删了缓存但保留的书）不重复推荐 —— 与书架/缓存同口径按标题过滤
            val ghostTitles = ShelfGhosts.all(a).values.map { it.title }.toHashSet()
            val gate = Semaphore(4)
            srcs.mapIndexed { idx, s ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        // 先搜索（每个源都有 searchUrl，比"只取 explore 第一个入口"可靠得多）；
                        // 搜不到再退回 explore 的第一个入口
                        var items = runCatching {
                            withTimeout(10_000) { SourceEngine.search(s, HOT_WORDS[idx % HOT_WORDS.size]) }
                        }.getOrNull().orEmpty()
                        if (items.isEmpty()) {
                            // 搜索为空 → 遍历该源的分类入口（跳过「排序」类：它们常需要参数/拉不到书），
                            // 取第一个能出书的分类。168漫画 这类"搜索坏、分类好"的源靠这条兜底。
                            val entries = runCatching { SourceEngine.exploreEntries(s) }.getOrDefault(emptyList())
                            val (cats, sorts) = entries.partition { !it.first.contains("排序") }
                            for (e in (cats + sorts).take(2)) {
                                val got = runCatching {
                                    withTimeout(10_000) { SourceEngine.explore(s, e.second, 1) }.items
                                }.getOrNull().orEmpty()
                                if (got.isNotEmpty()) {
                                    items = got
                                    break
                                }
                            }
                        }
                        // 3) 可用性校验只当**排序权重**（不剔除）：可用源的书排前，失效源排后，
                        // 避免 detail 超时/误判把可用源也一起清空。
                        val available = items.firstOrNull()?.let { b ->
                            runCatching {
                                withTimeout(10_000) { SourceEngine.detail(s, b).second.isNotEmpty() }
                            }.getOrDefault(false)
                        } ?: false
                        items.map { Triple(s, it, available) }
                    }
                }
            }.awaitAll().flatten()
                .filter { (_, b, _) ->
                    b.name.isNotBlank() && b.name !in shelf && b.name !in cached && b.name !in ghostTitles
                }
                .distinctBy { it.second.name }
                // 每个源最多 3 本：避免一个源的书霸满推荐位，强制多源混合
                .groupBy { it.first.id }
                .values
                .flatMap { list ->
                    // 拷贝源内容全 → 最多 6 本；其他源最多 3 本
                    val isCopy = list.first().first.name.contains("拷贝")
                    list.sortedByDescending { it.third }.take(if (isCopy) 6 else 3)
                }
                .sortedWith(
                    // 拷贝源的书优先，其次可用性，再热度/更新时间
                    compareByDescending<Triple<ComicSource, Book, Boolean>> { it.first.name.contains("拷贝") }
                        .thenByDescending { it.third }
                        .thenByDescending {
                            HotStats.hits(a, it.second.name) * 10.0 +
                                SourceResolver.parseTimeMs(it.second.updateTime) / 1e10
                        }
                )
                .map { it.first to it.second }
        }

    private fun recommendCard(a: LibraryActivity, s: ComicSource, b: Book): View {
        val card = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(a, 8), 0, UiKit.dp(a, 8))
            setOnClickListener { resolveAndOpen(a, s, b) }
        }
        // 封面兜底：推荐位的封面是异步抓的，源站挂了/图慢/没有 coverUrl 都会留空。
        // 真机上九个推荐位里有四个一直是一块空色（bg_cover_ph），像图挂了。
        // 做法是**两层叠**：底层永远是首字色块，上层 ImageView 不设底色，
        // 图到了就盖住它，图没到就露出首字 —— 不用等加载失败回调。
        val coverBox = FrameLayout(a)
        coverBox.addView(UiKit.text(
            a,
            b.name.trim().take(1).ifEmpty { "?" },
            18f,
            ContextCompat.getColor(a, R.color.accent_deep),
            true
        ).apply {
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = UiKit.dp(a, 8).toFloat()
                setColor(ContextCompat.getColor(a, R.color.accent_soft))
            }
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        val cover = ImageView(a).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            // 装饰封面：卡片标题/来源在旁边，TalkBack 不需要念它
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        coverBox.addView(cover, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        card.addView(coverBox, LinearLayout.LayoutParams(UiKit.dp(a, 52), UiKit.dp(a, 70)))
        val info = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(a, 10), 0, 0, 0)
        }
        info.addView(UiKit.text(a, b.name.ifEmpty { "（无标题）" }, 13f, UiKit.cTitle(a), true))
        val tags = b.kind.split(',', '，', '/', '|', ' ').filter { it.isNotBlank() }.take(3)
        if (tags.isNotEmpty()) {
            val tr = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            for (t in tags) tr.addView(UiKit.text(a, t, 11f, ContextCompat.getColor(a, R.color.accent_deep)).apply {
                setPadding(UiKit.dp(a, 5), UiKit.dp(a, 1), UiKit.dp(a, 5), UiKit.dp(a, 1))
                // 原来是写死的 #FFE8E0（日间 accent_soft）。夜间那是一条亮粉底，
                // 上面压 #9A908A 的灰字，几乎读不出来。
                setBackgroundColor(ContextCompat.getColor(a, R.color.accent_soft))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = UiKit.dp(a, 4) }
            })
            info.addView(tr)
        }
        if (b.introduce.isNotBlank()) {
            info.addView(UiKit.text(a, b.introduce.replace('\n', ' ').take(40), 11f, UiKit.cValue(a)).apply {
                setPadding(0, UiKit.dp(a, 2), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        info.addView(
            // 9sp 在 360dp 屏上基本读不出来（Material 的最小正文是 11sp），原来是全 App 最小的一处
            UiKit.text(a, "热度 ${HotStats.hits(a, b.name)} · ${b.updateTime.ifBlank { s.name }}", 11f, UiKit.cValue(a))
        )
        card.addView(info, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        if (b.coverUrl.isNotEmpty()) {
            a.lifecycleScope.launch {
                val bmp = OnlineCover.load(b.coverUrl)
                if (bmp != null && !a.isDestroyed) cover.setImageBitmap(bmp)
            }
        }
        return card
    }

    /** 点推荐书：优先用它的来源源打开（快、准），来源源失效再多源降级。 */
    private fun resolveAndOpen(a: LibraryActivity, from: ComicSource, b: Book) {
        val loading = Feedback.loading(a, "正在打开「${b.name}」…")
        a.lifecycleScope.launch {
            // 1) 来源源能搜到同名书 → 直接打开（推荐书本来就来自它，最可靠）
            // 推荐书本来就来自 from 源的列表，bookUrl 有效：直接用这本书校验章节，
            // 不要再拿书名去搜索（很多源 explore/详情能用、但 search 规则失效）。
            val selfOk = runCatching {
                withTimeout(10_000) { SourceEngine.detail(from, b).second.isNotEmpty() }
            }.getOrDefault(false)
            if (selfOk) {
                runCatching { loading.dismiss() }
                if (!a.isDestroyed && !a.isFinishing) openOnlineDetail(a, from, b)
                return@launch
            }
            // 2) 来源源搜不到/失效 → 只搜最健康的 12 个源做降级（159 全搜太慢）
            val cands = runCatching {
                SourceResolver.resolve(
                    a, b.name,
                    SourceStore.enabled(a).sortedByDescending { it.healthScore }.take(12)
                )
            }.getOrNull().orEmpty()
            runCatching { loading.dismiss() }
            if (a.isDestroyed || a.isFinishing) return@launch
            val best = cands.firstOrNull()
            if (best == null) {
                Feedback.warn(a, "没找到可用的书源", 20)
            } else {
                openOnlineDetail(a, best.source, best.book)
            }
        }
    }

    /**
     * 分类/标签胶囊的底。
     *
     * 选中态原来写死 `0xFF1A1A1A`（近黑）+ 纯白字：日间是一块跟暖橘主题不搭的黑，
     * 夜间底色 `bg_row` 是 #221E1A、跟 #1A1A1A 差不出 8 个色阶 —— 选没选中基本看不出来。
     * 现在跟合集胶囊、其它选中态统一成「accent 底 + on_accent 字」。
     * 未选中的描边也不能写死 #DDDDDD：那是日间灰，压在夜间 #171512 上是一条刺眼的白线。
     */
    private fun chipBg(a: LibraryActivity, on: Boolean) =
        android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = UiKit.dp(a, 14).toFloat()
            setColor(
                ContextCompat.getColor(a, if (on) R.color.accent else R.color.bg_row)
            )
            if (on) setStroke(0, Color.TRANSPARENT)
            else setStroke(UiKit.dp(a, 1), ContextCompat.getColor(a, R.color.hairline))
        }

    /** 单个来源卡片：多选时显示勾选框；否则显示启用开关 + 删除 */
    private fun sourceCard(a: LibraryActivity, s: RssSource, onChange: () -> Unit): View {
        val card = UiKit.card(a)
        val picked = a.selected.contains(s.url)
        card.alpha = when {
            a.selectMode -> if (picked) 1f else 0.65f
            s.enabled -> 1f
            else -> 0.45f
        }

        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (a.selectMode) {
            head.addView(android.widget.CheckBox(a).apply {
                isChecked = picked
                isClickable = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(a, 6) }
            })
        }
        head.addView(
            UiKit.text(a, s.name, 16f, UiKit.cTitle(a), true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (!a.selectMode) {
            // 锁定：防止批量删除时手滑删掉常用的源
            head.addView(ImageView(a).apply {
                setImageResource(if (s.locked) R.drawable.ic_lock else R.drawable.ic_lock_open)
                setColorFilter(
                    ContextCompat.getColor(a, if (s.locked) R.color.accent else R.color.text_value)
                )
                alpha = if (s.locked) 1f else 0.55f
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 20), UiKit.dp(a, 20))
                    .apply { marginEnd = UiKit.dp(a, 10) }
                // 图标按钮没有文字：状态还会变，描述也要跟着变
                contentDescription = if (s.locked) "解锁「${s.name}」" else "锁定「${s.name}」"
                setOnClickListener {
                    val now = Prefs.toggleLock(a, s.url)
                    a.flash(if (now) "已锁定「${s.name}」" else "已解锁「${s.name}」")
                    contentDescription = if (now) "解锁「${s.name}」" else "锁定「${s.name}」"
                    Feedback.bump(it)
                    onChange()
                }
            })
            head.addView(UiKit.tintSwitch(a, androidx.appcompat.widget.SwitchCompat(a).apply {
                isChecked = s.enabled
                setOnCheckedChangeListener { _, v ->
                    Prefs.toggleSource(a, s.url)
                    a.flash(if (v) "已启用「${s.name}」" else "已禁用「${s.name}」")
                    onChange()
                }
            }))
            head.addView(ImageView(a).apply {
                setImageResource(R.drawable.ic_delete)
                setColorFilter(ContextCompat.getColor(a, R.color.text_value))
                alpha = if (s.locked) 0.3f else 1f
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 20), UiKit.dp(a, 20))
                    .apply { marginStart = UiKit.dp(a, 12) }
                contentDescription = "删除订阅源「${s.name}」"
                setOnClickListener { confirmDelete(a, s, onChange) }
            })
        }
        card.addView(head)

        card.addView(UiKit.text(a, s.url, 11.5f, UiKit.cValue(a)).apply {
            setPadding(0, UiKit.dp(a, 6), 0, 0)
        })
        val tag = buildString {
            append(s.category)
            if (s.desc.isNotEmpty()) append(" · ").append(s.desc)
            if (!s.builtin) append("  [自定义]")
            if (!s.enabled) append("  [已禁用]")
            if (s.locked) append("  [已锁定]")
        }
        card.addView(UiKit.text(a, tag, 12f, UiKit.cValue(a)).apply {
            setPadding(0, UiKit.dp(a, 4), 0, 0)
        })

        // 底部两个小入口：筛选 / 搜索
        if (!a.selectMode) {
            val actions = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, UiKit.dp(a, 10), 0, 0)
            }
            actions.addView(smallBtn(a, "筛选", R.drawable.ic_filter) { showFilterDialog(a, s) })
            actions.addView(smallBtn(a, "搜索", R.drawable.ic_discover) {
                a.openFeed(s, FeedActivity.FILTER_ALL, focusSearch = true)
            })
            card.addView(actions)
        }

        card.isClickable = true
        card.setOnClickListener {
            if (a.selectMode) a.toggleSelect(s.url)
            else if (s.enabled) a.openFeed(s)
            else a.flash("「${s.name}」已禁用，先打开开关")
        }
        card.setOnLongClickListener {
            if (a.selectMode) a.exitSelect() else a.enterSelect(s.url)
            true
        }
        return card
    }

    private fun confirmDelete(a: LibraryActivity, s: RssSource, onChange: () -> Unit) {
        if (s.locked) {
            Feedback.warn(a, "「${s.name}」已锁定，先解锁再删", bottomMarginDp = 78)
            return
        }
        android.app.AlertDialog.Builder(a)
            .setTitle("删除来源")
            .setMessage("确定删除「${s.name}」吗？\n${s.url}")
            .setPositiveButton("删除") { _, _ ->
                if (Prefs.deleteSource(a, s.url)) {
                    a.toastOk("已删除「${s.name}」")
                    onChange()
                } else {
                    Feedback.warn(a, "「${s.name}」已锁定，没删", bottomMarginDp = 78)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 卡片底部的小圆角按钮 */
    private fun smallBtn(a: LibraryActivity, label: String, icon: Int, onClick: () -> Unit): View {
        val tv = TextView(a).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(ContextCompat.getColor(a, R.color.accent_deep))
            setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = UiKit.dp(a, 5)
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 6), UiKit.dp(a, 14), UiKit.dp(a, 6))
            background = chipBg(a, false)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiKit.dp(a, 8) }
        }
        tv.compoundDrawables.forEach { d ->
            d?.setTint(ContextCompat.getColor(a, R.color.accent_deep))
        }
        Feedback.pressEffect(tv)
        return tv
    }

    /** 单本来源的「筛选」：选好条件后带着条件打开文章列表 */
    private fun showFilterDialog(a: LibraryActivity, s: RssSource) {
        val items = arrayOf(
            "全部文章", "只看未读", "只看已读", "今天更新", "近 7 天更新"
        )
        android.app.AlertDialog.Builder(a)
            .setTitle("筛选「${s.name}」")
            .setItems(items) { _, which ->
                a.openFeed(s, which, focusSearch = false)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 添加订阅源对话框：名称 + RSS/Atom 地址 + 分类 */
    private fun showAddSourceDialog(a: LibraryActivity, onDone: () -> Unit) {
        val pad = UiKit.dp(a, 20)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, UiKit.dp(a, 8), pad, 0)
        }
        val etName = android.widget.EditText(a).apply { hint = "名称（例如：某某博客）"; setSingleLine() }
        val etUrl = android.widget.EditText(a).apply {
            hint = "RSS / Atom 地址（https://…）"
            setSingleLine()
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val etCat = android.widget.EditText(a).apply { hint = "分类（可留空，默认「自定义」）"; setSingleLine() }
        box.addView(etName); box.addView(etUrl); box.addView(etCat)

        val dlg = android.app.AlertDialog.Builder(a)
            .setTitle("添加订阅源")
            .setView(box)
            .setPositiveButton("添加", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = etName.text.toString().trim()
            var url = etUrl.text.toString().trim()
            val cat = etCat.text.toString().trim().ifEmpty { "自定义" }
            if (url.isEmpty()) { a.flash("请填写 RSS 地址"); return@setOnClickListener }
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
            // 公网 http 会被 network_security_config 拦掉，
            // 提前说清楚"换成 https"，别让用户对着"连不上"发懵。
            CleartextPolicy.hint(url)?.let { a.flash(it); return@setOnClickListener }
            val finalName = name.ifEmpty {
                runCatching { java.net.URI(url).host ?: url }.getOrDefault(url)
            }
            val ok = Prefs.addSource(a, RssSource(finalName, url, cat, "自定义添加"))
            if (ok) {
                a.flash("已添加「$finalName」")
                dlg.dismiss()
                onDone()
            } else {
                a.flash("这个地址已经存在了")
            }
        }
    }

    // ==================================================================
    // 缓存页
    // ==================================================================
    fun buildCache(a: LibraryActivity, box: LinearLayout) {
        box.removeAllViews()

        // 页头：理由同 buildSettings。
        box.addView(UiKit.pageHeader(a, "缓存"))

        // - ----- ---- 存储分域（R78 / A-10） ----- ----
        // 用户数据（漫画副本 / 小说 / 译文 / 备份）与可再生成缓存（封面 / 分享临时包 / 临时缓存）分域展示：
        // 配额只统计「漫画离线副本」；可再生成域各自带一键清理；其它域点一下只解释"为什么不在这清"。
        // 扫描在后台（filesDir + cacheDir 各顶层目录逐文件累计），回来后填充占位容器。
        box.addView(UiKit.groupTitle(a, "存储分域"))
        val domainHolder = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        box.addView(domainHolder)
        a.lifecycleScope.launch {
            val slices = StorageOverview.scan(a)
            if (a.isFinishing || a.isDestroyed || domainHolder.parent !== box) return@launch
            domainHolder.removeAllViews()
            val visibleSlices = slices.filter { it.bytes > 0 || it.files > 0 }
            for (s in visibleSlices) {
                val icon = when (s.zone) {
                    StorageDomains.Zone.COMIC_COPIES -> R.drawable.ic_shelf
                    StorageDomains.Zone.NOVELS -> R.drawable.ic_book
                    StorageDomains.Zone.TRANSLATIONS -> R.drawable.ic_swap
                    StorageDomains.Zone.COVERS -> R.drawable.ic_view
                    StorageDomains.Zone.TEMP -> R.drawable.ic_cache
                    else -> R.drawable.ic_archive
                }
                val sub = StorageDomains.subtitle(s)
                if (s.zone.cleanable) {
                    domainHolder.addView(UiKit.rowAction(a, icon, "${s.zone.title} · 可清理", sub) {
                        confirmClear(
                            a, "清空${s.zone.title}？",
                            "将删除 ${s.files} 项（${StorageDomains.human(s.bytes)}）可再生成缓存；\n" +
                                "不影响你的漫画离线副本、小说正文、译文与设置。",
                            "清空"
                        ) {
                            a.lifecycleScope.launch {
                                val freed = if (s.zone == StorageDomains.Zone.COVERS) {
                                    withContext(Dispatchers.IO) { runCatching { CoverLoader.clear(a) } }
                                    s.bytes
                                } else {
                                    StorageOverview.clearZone(a, s.zone)
                                }
                                if (a.isFinishing || a.isDestroyed) return@launch
                                buildCache(a, box)
                                a.flash("已清空${s.zone.title}，释放 ${StorageDomains.human(freed)}")
                            }
                        }
                    })
                } else {
                    domainHolder.addView(UiKit.rowAction(a, icon, s.zone.title, sub) {
                        // 非清理行：点一下说明这一域的边界（为什么不出现在自动清理里）
                        Feedback.info(a, s.zone.note, 26)
                    })
                }
            }
            // R126：存储分域标准行收进圆角卡（空列表不摆空卡），配额说明留卡片下方小字。
            UiKit.groupRowsInCards(domainHolder)
            if (visibleSlices.isNotEmpty()) domainHolder.setPadding(0, 0, 0, UiKit.dp(a, 6))
            domainHolder.addView(UiKit.text(a, StorageDomains.quotaNote(), 12f, UiKit.cValue(a)).apply {
                setPadding(UiKit.dp(a, 18), UiKit.dp(a, 4), UiKit.dp(a, 18), UiKit.dp(a, 6))
            })
        }

        // R80 / D-10：AI 章节总结缓存（独立目录 filesDir/summaries；独立计数、单独清空，不进离线配额也不与译文缓存混用）
        run {
            val st = com.dsh.comic.llm.ChapterSummary.cacheStats(a)
            box.addView(UiKit.rowAction(a, R.drawable.ic_translate, "AI 章节总结缓存",
                if (st.first == 0) "暂无缓存" else "${st.first} 篇 · ${StorageDomains.human(st.second)}") {
                if (st.first == 0) {
                    Feedback.info(a, "还没有生成过章节总结", 20)
                    return@rowAction
                }
                confirmClear(
                    a, "清空 AI 章节总结缓存？",
                    "将删除 ${st.first} 篇（${StorageDomains.human(st.second)}）已生成的章节总结；\n" +
                        "不影响译文缓存、漫画离线副本与小说正文，需要时可以重新生成。",
                    "清空"
                ) {
                    val n = com.dsh.comic.llm.ChapterSummary.clearCache(a)
                    buildCache(a, box)
                    a.flash("已清空 $n 篇 AI 章节总结缓存")
                }
            })
        }

        // - ----- ---- 漫画离线缓存 - ----- ----
        box.addView(UiKit.groupTitle(a, "漫画离线缓存"))
        // - ----- ---- 压缩离线副本（转 WebP，省空间） ----- -----
        // 为什么放在手机上做：弱机（4GB/Android 9）不支持 USB 调试，电脑压好也推不进去；
        // 而这些页本来就在手机上。判据与安全约定见 ComicCompress / ComicCompressor。
        run {
            val compressing = ComicCompressor.isRunning()
            // `ComicCompressor.scan` 会**逐页打开离线副本里的每个条目、读 16 字节头**
            // （`scan` → `forEachPage` → `readHead`），几百页 = 几百次磁盘随机读。
            // 原来在 `buildCache` 里同步调，而 `buildCache` 跑在主线程（设置页点「缓存」就调），
            // 大库上打开这一页会明显卡顿。改成：先建行、再后台扫描、回来后只刷新那一行的副标题。
            // `scan` 只在同一协程里写、UI 线程里读；用普通 var 即可
            // （原来是 @Volatile 局部变量 —— 注解不允许加在局部变量上，编译不过）。
            var scan: ComicCompressor.Scan? = null
            val row = UiKit.rowAction(a, R.drawable.ic_cache,
                if (compressing) "压缩离线副本（进行中）" else "压缩离线副本（转 WebP）",
                when {
                    compressing -> "点一下停止（已压的保留，下次继续）"
                    else -> "正在统计…"
                }) {
                    if (ComicCompressor.isRunning()) {
                        ComicCompressor.cancel()
                        a.flash("正在停止…（当前这页压完就停，已压的保留）")
                        return@rowAction
                    }
                    val s = scan ?: return@rowAction
                    if (s.compressiblePages == 0) {
                        Feedback.info(a, s.text(), 24)
                        return@rowAction
                    }
                    confirmClear(
                        a, "压缩离线副本？",
                        "将把 ${s.compressiblePages} 页重编码为 WebP（质量 ${ComicCompress.QUALITY}），" +
                            "预计省 ${fmt(s.estimatedSaving)}。\n\n" +
                            "· 只动喵阅自己的离线副本，原漫画文件都不受影响；\n" +
                            "· 动图（GIF）与已压过的页会跳过；转完更大的页保留原样；\n" +
                            "· 用的是原子替换，中途没电/退出也不会留下坏页；\n" +
                            "· 压完可以继续用 App，随时能停，下次接着压。",
                        "开始压缩"
                    ) {
                        val loading = Feedback.loading(a, "准备中…")
                        QueueScope.app.launch {
                            val rep = ComicCompressor.run(a) { done, total, saved ->
                                a.runOnUiThread {
                                    runCatching {
                                        // 用户可能已按返回键关掉 loading，
                                        // View 销毁后再 setText 会崩 / 泄漏 —— 先判存活。
                                        if (!a.isDestroyed && !a.isFinishing) {
                                            loading.setText("压缩中 $done / $total\n已省 ${fmt(saved)}")
                                        }
                                    }
                                }
                            }
                            a.runOnUiThread {
                                runCatching { loading.dismiss() }
                                if (!a.isDestroyed && !a.isFinishing) {
                                    buildCache(a, box)
                                    a.refreshShelf()
                                }
                                Feedback.ok(a, rep.text(), 24)
                            }
                        }
                    }
                }
            box.addView(row)
            // 统计放后台（见上面 ★）：回来后把那一行的副标题补上。
            if (!compressing) {
                QueueScope.app.launch {
                    val s = withContext(Dispatchers.IO) {
                        runCatching { ComicCompressor.scan(a) }.getOrNull()
                    }
                    scan = s
                    a.runOnUiThread {
                        if (a.isDestroyed || a.isFinishing) return@runOnUiThread
                        runCatching {
                            // 「正在统计…」那个副标题是第 3 个子 View（icon / title / value）
                            (row as? android.view.ViewGroup)?.getChildAt(2)
                                ?.let { it as? android.widget.TextView }
                                ?.text = s?.text() ?: "点一下开始"
                        }
                    }
                }
            }
        }
        // 【崩溃修复】这里原来有一行主线程 `ComicCache.repairZeroBytes(a)`。
        // 它对索引里每本 `bytes=0` 的条目做 walkTopDown 逐页 stat，而紧接着的
        // StorageAudit 后台对账又是 `@Synchronized` 占着同一把 ComicCache 对象锁
        // 遍历整库 —— 486 本 / 60 G 在鸿蒙 ANCO + bindfs 上会锁几分钟，
        // 主线程直接 ANR → 进程被杀（表现为「点缓存/设置就崩」）。
        // 现在页面**只用索引里的快照数字**，零目录遍历；自愈交给后台对账，
        // 且 StorageAudit 对大库整轮跳过，不会再碰磁盘。
        // 后台对账（A4）：`bytes` 是「写入时的快照」，压缩 / 离线预增强之后
        // 只要有一条路径漏了 `updateBytes` 回写，账就歪了 —— 而**非零但错**的账比 0 更难发现。
        // 同步算会卡（几十个目录 walkTopDown 在主线程），所以后台 + 10 分钟节流 + 大库跳过；
        // 只有真的改写了索引才重建这一页，并且保住滚动位置（别把用户弹回顶部）。
        StorageAudit.maybeRun(a) {
            if (a.isFinishing || a.isDestroyed) return@maybeRun
            val y = a.pageScrollY()
            buildCache(a, box)
            a.restorePageScrollY(y)
        }
        // 锁定态下所有缓存数字/清理动作都只看「可见副本」：私密书的数量与标题不出现在这里
        val visibleCopies = PrivateShelf.visibleEntries(a)
        val totalBytes = visibleCopies.sumOf { it.bytes }
        box.addView(UiKit.rowAction(a, R.drawable.ic_shelf, "清空全部离线副本",
            "${visibleCopies.size} 本 · ${fmt(visibleCopies.sumOf { it.bytes })}") {
            // ⚠ 这一行看起来像"信息行"，点一下却会把**全部离线副本**删掉。
            // 离线副本可能正是唯一能读的形态（源在网盘/授权被回收），必须确认。
            val cur = PrivateShelf.visibleEntries(a)
            val n = cur.size
            if (n == 0) {
                Feedback.info(a, "没有可清理的离线副本", 22)
                return@rowAction
            }
            val size = fmt(cur.sumOf { it.bytes })
            confirmClearCopies(a, n, size) {
                val freed = ComicCache.applyTrim(a, cur.map { it.id })
                buildCache(a, box)
                a.refreshShelf()
                a.flash("已清空漫画离线副本，释放 ${fmt(freed)}")
            }
        })
        // - ----- ---- 书架体检：文件丢失的副本（点开会失败的静默坏） ----- -----
        // 【崩溃修复】原来在页面构建时同步跑 `missingFiles`：486 本 =
        // 486 次 `exists`，鸿蒙 bindfs 上每次都是一次跨桥 stat；点进去的点击回调
        // 还要再跑一遍。现在改成「点一下才在后台查」，页面构建零磁盘遍历。
        box.addView(UiKit.rowAction(a, R.drawable.ic_warn, "书架体检（找打不开的书）",
            "点一下开始检查") {
            a.lifecycleScope.launch {
                val dlg = Feedback.loading(a, "正在检查离线副本…")
                val missing = withContext(Dispatchers.IO) {
                    runCatching { ComicCache.missingFiles(a) }.getOrDefault(emptyList())
                }
                dlg.dismiss()
                if (a.isFinishing || a.isDestroyed) return@launch
                if (missing.isEmpty()) {
                    Feedback.ok(a, "体检通过：所有离线副本都能打开", 22)
                    return@launch
                }
                val labels = missing.map { healthEntryLabel(it.title, it.pageCount) }.toTypedArray()
                android.app.AlertDialog.Builder(a)
                    .setTitle("发现 ${missing.size} 本打不开的书")
                    .setItems(labels, null)
                    .setNeutralButton("转为收藏（保留书架位）") { _, _ ->
                        // v0.13.466：走 removeFor 迁移 ShelfMeta key（与书架单本删副本同口径）
                        missing.forEach {
                            ShelfGhosts.keepFromEntry(a, it)
                            ComicCache.removeFor(a, ComicCache.toComic(a, it))
                        }
                        buildCache(a, box)
                        a.refreshShelf()
                        Feedback.ok(a, "已转为收藏位（进度与分组保留）", 22)
                    }
                    .setPositiveButton("直接移除") { _, _ ->
                        missing.forEach { ComicCache.removeFor(a, ComicCache.toComic(a, it)) }
                        buildCache(a, box)
                        a.refreshShelf()
                        Feedback.info(a, "已移除 ${missing.size} 条失效条目", 22)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        })
        // - ----- ---- 孤儿副本：磁盘上有、索引里没有 - ----- ----
        // 体检管的是反方向（索引有、文件没了）。这一向一直没人管：
        // 中断的导入/下载、旧版本残留（`index.json.bak_*`）会永久占着空间，
        // 既不算进上面的总数，「清空全部离线副本」也删不到。
        // 真机实测 3 项 3.2 MB，最早的一项从 10-09 躺到现在。
        // 有才显示：干净时不占一行位置（缓存页的行本来就多）。
        // 【崩溃修复】`orphans` 会对 filesDir 下每个目录做 sizeOf
        // （walkTopDown），原来同步跑在主线程。改成后台扫描 + 结果回填到占位容器；
        // 页面重建时 holder 会被 removeAllViews 摘掉，用 `parent === box` 判断是否作废。
        val orphanHolder = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        box.addView(orphanHolder)
        a.lifecycleScope.launch {
            val orphans = withContext(Dispatchers.IO) {
                runCatching { ComicCache.orphans(a) }.getOrDefault(emptyList())
            }
            if (a.isFinishing || a.isDestroyed || orphanHolder.parent !== box) return@launch
            if (orphans.isEmpty()) return@launch
            val orphanBytes = orphans.sumOf { it.bytes }
            orphanHolder.addView(UiKit.rowAction(a, R.drawable.ic_archive, "清理孤儿副本",
                "${orphans.size} 项 · ${fmt(orphanBytes)}") {
                a.lifecycleScope.launch {
                    val dlg = Feedback.loading(a, "正在扫描孤儿副本…")
                    val list = withContext(Dispatchers.IO) {
                        runCatching { ComicCache.orphans(a) }.getOrDefault(emptyList())
                    }
                    dlg.dismiss()
                    if (a.isFinishing || a.isDestroyed) return@launch
                    if (list.isEmpty()) {
                        Feedback.ok(a, "没有孤儿副本", 22)
                        return@launch
                    }
                    // 名字要截断：孤儿基本都是 32 位 hash，整串塞进对话框会折成三行。
                    val names = list.joinToString("\n") {
                        val n = if (it.name.length > 16) it.name.take(16) + "…" else it.name
                        "· $n（${fmt(it.bytes)}）"
                    }
                    confirmClear(
                        a, "清理 ${list.size} 项孤儿副本？",
                        "这些文件/目录在磁盘上，但书架里已经没有对应条目，谁也读不到：\n\n" +
                            names +
                            "\n\n合计 ${fmt(list.sumOf { it.bytes })}。删除不影响书架里的任何一本书。",
                        "清理"
                    ) {
                        a.lifecycleScope.launch {
                            val freed = withContext(Dispatchers.IO) {
                                runCatching { ComicCache.purgeOrphans(a, list) }.getOrDefault(0L)
                            }
                            if (a.isFinishing || a.isDestroyed) return@launch
                            buildCache(a, box)
                            a.flash("已清理 ${list.size} 项孤儿副本，释放 ${fmt(freed)}")
                        }
                    }
                }
            })
            // R126：孤儿行单独收进圆角卡并留上下呼吸间距，避免三张卡紧贴。
            orphanHolder.setPadding(0, UiKit.dp(a, 4), 0, UiKit.dp(a, 4))
            UiKit.groupRowsInCards(orphanHolder)
        }
        // - ----- ---- 已下载副本：逐本管理（可删单本） ----- -----
        // ★ 之前只有上面那条「清空全部」，用户没法删其中某一本。
        // 这里补逐本列表：书名 + 页数/大小 + 单个删除。删除只动这一本，
        // 不影响其它副本；私密书靠 visibleEntries 过滤（锁定态不露出）。
        // 按大小降序：来缓存页的核心诉求是腾空间，最占地方的书排最前（标占比）
        val cachedBooks = PrivateShelf.visibleEntries(a).sortedByDescending { it.bytes }
        if (cachedBooks.isNotEmpty()) {
            box.addView(UiKit.text(a, "已下载的漫画 · 点一下阅读，右侧可删单本", 12f, UiKit.cValue(a)).apply {
                setPadding(UiKit.dp(a, 18), UiKit.dp(a, 6), UiKit.dp(a, 18), UiKit.dp(a, 2))
            })
            val booksCard = UiKit.cardGroupContainer(a)
            box.addView(booksCard)
            for ((bookIdx, e) in cachedBooks.withIndex()) {
                val row = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(UiKit.dp(a, 18), UiKit.dp(a, 6), UiKit.dp(a, 12), UiKit.dp(a, 6))
                }
                // 这里原来是一个 34×46 的纯色 View（bg_cover_ph）—— 从来不放图，
                // 就是一块空占位。缓存页的核心用途是"腾空间"，不需要真封面，
                // 但需要一个视觉锚点把行分段，跟在线漫画的书源列表统一成首字头像。
                // **真封面**。
                // 原来只有一个"首字头像"（`bg_cover_ph` 那种纯色块），
                // 书多了根本分不清是哪本 —— 缓存页最常做的事是"认出这本书再决定删不删"，
                // 没有封面这一步就是瞎猜。这里叠一个 ImageView 在首字上，
                // 图加载出来就盖住占位；加载失败保留首字（不会变空白）。
                val thumbBox = FrameLayout(a).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        UiKit.dp(a, 40), UiKit.dp(a, 52)
                    ).apply { marginEnd = UiKit.dp(a, 12) }
                }
                thumbBox.addView(UiKit.text(
                    a,
                    e.title.trim().take(2).ifEmpty { "?" },
                    13f,
                    ContextCompat.getColor(a, R.color.accent_deep),
                    true
                ).apply {
                    gravity = Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = UiKit.dp(a, 9).toFloat()
                        setColor(ContextCompat.getColor(a, R.color.accent_soft))
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
                    )
                })
                val thumb = ImageView(a).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    // 装饰缩略图：行标题/章节数在旁边，别给 TalkBack 多念一个"未加标签的图片"
                    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                thumbBox.addView(thumb, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
                ))
                row.addView(thumbBox)
                val info = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                // 标题限两行：缓存里不少是「3963894-[Hoshoku Shoujo…] [Chinese] [Digital]」
                // 这种长文件名，不限的话一行能撑到四行，整页高度全被它带走
                info.addView(UiKit.text(a, e.title.ifEmpty { "（未命名）" }, 13f, UiKit.cTitle(a), true).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                // 占比：整数除法会把所有小于 1% 的都舍成 0 —— 真机实测 51 本 26MB 的库里
                // 九行全是「占 0%」，这个字段等于没有信息量。改成 <1%，用浮点算。
                val pctText = when {
                    totalBytes <= 0L -> ""
                    e.bytes <= 0L -> "占 0%"
                    else -> {
                        val p = e.bytes.toDouble() * 100.0 / totalBytes
                        "占 " + if (p < 1.0) "<1%" else "${p.toInt()}%"
                    }
                }
                info.addView(
                    UiKit.text(
                        a,
                        metaLine(e.pageCount, e.bytes, pctText),
                        11f, UiKit.cValue(a)
                    ).apply {
                        setPadding(0, UiKit.dp(a, 2), 0, 0)
                    }
                )
                // 补一行**阅读进度 + 最近阅读时间**。
                // 缓存页原来只有"多少页 / 多大"，是纯"腾空间"视角 ——
                // 本地导入的书在书架里和下载的分不清，这里看不出读没读过。
                // 进度键用 ComicCache.toComic.key（与书架、阅读器写入侧一致）。
                // 原来这里只为拿一个 key 就临时构造一次 Comic。
                // 现在「点一下直接读」也要这本书对象，留下复用 —— key / 封面 / 点击三处共用。
                val comicObj = runCatching { ComicCache.toComic(a, e) }.getOrNull()
                val comicKey = comicObj?.key ?: ""
                val readPage = runCatching { Prefs.lastPage(a, comicKey) }.getOrDefault(0)
                val openedTs = runCatching { Prefs.openedAt(a, comicKey) }.getOrDefault(0L)
                if (comicKey.isNotEmpty() && openedTs > 0L) {
                    val secs = (System.currentTimeMillis() - openedTs) / 1000
                    val ago = when {
                        secs < 60 -> "刚刚"
                        secs < 3600 -> "${secs / 60} 分钟前"
                        secs < 86400 -> "${secs / 3600} 小时前"
                        else -> "${secs / 86400} 天前"
                    }
                    info.addView(
                        UiKit.text(
                            a,
                            progressLine(readPage, e.pageCount, ago),
                            11f, UiKit.cValue(a)
                        ).apply {
                            setPadding(0, UiKit.dp(a, 2), 0, 0)
                        }
                    )
                }
                // 封面异步加载：走 CoverLoader 的磁盘缓存，第二次进缓存页就是内存命中。
                // 失败就保留首字占位，不弹错误（封面缺失不影响"删不删"的决策）。
                comicObj?.let { cc ->
                    a.lifecycleScope.launch {
                        val bmp = withContext(Dispatchers.IO) {
                            runCatching {
                                CoverLoader.load(a, cc, CoverLoader.GRID_COVER_SIZE)
                            }.getOrNull()
                        }
                        if (bmp != null) thumb.setImageBitmap(bmp)
                    }
                }
                row.addView(info)
                // 点一下直接读。
                // 这一行原来只有两个出口 —— 右侧垃圾桶（删）和长按（归入合集 / 删）——
                // 想读一本已经在本地的书，得退回书架去翻。缓存页恰恰是「本地到底有哪些书」
                // 最直观的地方，读不了的话它只是个腾空间的工具。
                // 走 `LibraryActivity.openReader` 这同一条路径：写 openedAt、带上
                // ReaderActivity 约定的三个 extra，与书架点击的语义完全一致
                // （阅读器自己按 Prefs.lastPage 续读，不需要在这里算页号）。
                if (comicObj != null) {
                    row.isClickable = true
                    runCatching {
                        val tv = android.util.TypedValue()
                        a.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                        row.background = ContextCompat.getDrawable(a, tv.resourceId)
                    }
                    row.setOnClickListener {
                        // 索引里有、文件没了（被系统清理或手动删）：直接进阅读器只会得到
                        // 一个打不开的书，不如当场说清楚。只在这一下 stat 一次，不进列表循环。
                        val f = comicObj.uri.path?.let { java.io.File(it) }
                        if (f != null && !f.exists()) {
                            Feedback.info(a, "这本书的离线副本已不在（可能被系统清理），可从书架重新缓存", 24)
                            return@setOnClickListener
                        }
                        a.openReader(comicObj)
                    }
                }
                // 删单本：图标按钮和长按菜单共用这一段，别写两份（删缓存的副作用
                // ——保留收藏位、刷新书架、提示释放量——任何一处漏掉都会显得"删了没反应"）
                val doDelete = {
                    confirmClear(
                        a, "删除「${e.title}」的缓存？",
                        "将删除这本的离线副本（${fmt(e.bytes)}）。\n\n" +
                            "原漫画文件不受影响，之后可重新「缓存到本地」。",
                        "删除"
                    ) {
                        ShelfGhosts.keepFromEntry(a, e)   // 收藏位：删缓存后书仍留书架
                        // v0.13.466：有 comicObj 时走 removeFor 迁移 ShelfMeta key（同书架单本删副本）
                        val ok = comicObj?.let { ComicCache.removeFor(a, it) } ?: ComicCache.remove(a, e.id)
                        buildCache(a, box)
                        a.refreshShelf()
                        a.flash(
                            if (ok) "已删除「${e.title}」，释放 ${fmt(e.bytes)}（书架保留收藏位）"
                            else "删除失败（可能已被清理）"
                        )
                    }
                    Unit
                }
                // 长按给「归入合集」。
                // 缓存页原来是死路一条（只能删），用户想给本地导入的书分类
                // 必须回书架长按 —— 而缓存页恰恰是他"看得见每一本"的地方。
                row.setOnLongClickListener {
                    val items = ArrayList<String>(2)
                    if (comicKey.isNotEmpty()) items += "归入合集…"
                    items += "删除这本的缓存"
                    android.app.AlertDialog.Builder(a)
                        .setTitle(e.title.ifEmpty { "（未命名）" })
                        .setItems(items.toTypedArray()) { _, which ->
                            if (items[which] == "归入合集…") {
                                a.assignCollection(setOf(comicKey))
                            } else {
                                doDelete()
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                    true
                }
                row.addView(ImageView(a).apply {
                    setImageResource(R.drawable.ic_delete)
                    setColorFilter(ContextCompat.getColor(a, R.color.text_value))
                    layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 20), UiKit.dp(a, 20)).apply {
                        marginStart = UiKit.dp(a, 10)
                    }
                    contentDescription = "删除这本的缓存"
                    setOnClickListener { doDelete() }
                })
                // R126：自定义逐本行同样收进一张圆角卡；封面真图裁 9dp 圆角对齐占位。
                UiKit.styleCardRow(row)
                UiKit.roundedOutline(thumb, UiKit.dp(a, MenuVisualSpec.CACHE_THUMB_RADIUS_DP).toFloat())
                booksCard.addView(row)
                if (SettingsVisualSpec.hasDividerAfter(bookIdx, cachedBooks.size)) {
                    UiKit.addCardDivider(booksCard, MenuVisualSpec.CACHE_BOOK_DIVIDER_INSET_DP)
                }
            }
            box.addView(UiKit.gap(a))
        }
        // - ----- ---- 离线缓存上限 - ----- ----
        val limitMb = Prefs.cacheLimitMb(a)
        // 上限与超限判定同样按可见副本算：锁定态下不把私密副本的占用算进来
        val usedBytes = PrivateShelf.visibleEntries(a).sumOf { it.bytes }
        val limitBytes = CacheLimit.limitBytes(limitMb)
        val over = CacheLimit.isOver(usedBytes, limitMb)
        box.addView(
            UiKit.rowValue(a, R.drawable.ic_cache, "离线缓存上限",
                if (limitMb <= 0) "不限制（点一下设置）" else "${fmt(limitBytes)}（点一下切换）") {
                val next = CacheLimit.nextMb(limitMb)
                Prefs.setCacheLimitMb(a, next)
                buildCache(a, box)
                a.flash(if (next <= 0) "已改为不限制" else "上限已设为 ${next} MB")
            })
        box.addView(
            UiKit.rowAction(a, R.drawable.ic_cache, "缓存存储位置",
                if (Prefs.cacheRootMode(a) == 1) "应用外置存储（点一下迁回私有）" else "应用私有存储（点一下迁到外置）") {
                val toExt = Prefs.cacheRootMode(a) != 1
                a.flash("正在迁移缓存，请稍候…")
                Thread {
                    val r = ComicCache.migrateRoot(a.applicationContext, toExt)
                    a.runOnUiThread {
                        if (r.ok) {
                            a.flash("缓存已迁到" + (if (toExt) "应用外置存储" else "应用私有存储"))
                            buildCache(a, box)
                        } else {
                            a.flash("迁移失败：" + r.error)
                        }
                    }
                }.start()
            })
        if (over) {
            val plan = CacheTrim.plan(
                ComicCache.trimItems(a, PrivateShelf.visibleEntries(a)), limitBytes, System.currentTimeMillis(), graceMs = 0
            )
            box.addView(
                UiKit.rowAction(a, R.drawable.ic_download, "清理超出的缓存",
                    "超出 ${fmt(usedBytes - limitBytes)} · 最久没打开的优先") {
                    if (plan.nothingToDo) {
                        Feedback.info(a, "没有可清理的副本（都在用）", 22)
                    } else {
                        confirmClear(
                            a, "清理超出的缓存？",
                            "将删除 ${plan.remove.size} 本最久没打开的离线副本，释放约 ${fmt(plan.removeBytes)}。\n\n" +
                                plan.remove.take(6).joinToString("\n") { "· ${it.title}" } +
                                (if (plan.remove.size > 6) "\n…还有 ${plan.remove.size - 6} 本" else "") +
                                "\n\n删除后这些书要重新「缓存到本地」才能离线阅读（原漫画文件不受影响）。",
                            "清理"
                        ) {
                            val freed = ComicCache.applyTrim(a, plan.remove.map { it.key })
                            buildCache(a, box)
                            a.refreshShelf()
                            a.flash("已释放 ${fmt(freed)}")
                        }
                    }
                })
        }
        box.addView(
            UiKit.rowSwitch(a, R.drawable.ic_cache, "超限时自动清理",
                Prefs.autoTrimCache(a)) { on ->
                Prefs.setAutoTrimCache(a, on)
                a.toastOk(
                    if (on) "超出上限时会自动清理最久没打开的副本（7 天内看过的绝不动）"
                    else "不再自动清理，超限只提示"
                )
            })
        a.emptyRow(
            box, "怎么离线看漫画",
            "书架里长按任意一本 → 「缓存到本地」，副本会存进应用私有目录。" +
                "之后就算原文件夹在网盘上、或系统回收了授权，也照样能打开阅读。"
        )

        // - ----- ---- 下载队列 - ----- ----
        // 原来这里还有一行 groupTitle「下载队列」，紧跟着的行标题
        // 也是「下载队列」—— 同一个词上下贴两遍，纯冗余。这一组只有一行，
        // 分组标题起不到分组作用，去掉后它归回上面的「漫画离线缓存」组
        // （下载队列本来就是离线副本的来源），层级反而更顺。
        box.addView(UiKit.gap(a))
        box.addView(UiKit.rowChevron(a, R.drawable.ic_download, "下载队列",
            queueBrief()) { a.showDownloadQueue() })

        // - ----- ---- 订阅缓存 - ----- ----
        box.addView(UiKit.gap(a))
        box.addView(UiKit.groupTitle(a, "订阅缓存"))
        box.addView(UiKit.rowAction(a, R.drawable.ic_discover, "订阅源文件",
            "${FeedRepository.cacheCount(a)} 个 · ${fmt(FeedRepository.cacheBytes(a))}") {
            val n = FeedRepository.cacheCount(a)
            confirmClear(a, "清空订阅源缓存？", "将删除 $n 个已缓存的订阅列表（${fmt(FeedRepository.cacheBytes(a))}）。\n\n断网时就看不到列表了，联网后会重新抓取。", "清空") {
                val freed = FeedRepository.clearCache(a)
                buildCache(a, box)
                a.flash("已清空订阅源缓存，释放 ${fmt(freed)}")
            }
        })
        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "文章正文",
            "${ArticleCache.count(a)} 篇 · ${fmt(ArticleCache.bytes(a))}") {
            val n = ArticleCache.count(a)
            confirmClear(a, "清空正文缓存？", "将删除 $n 篇已缓存的正文（${fmt(ArticleCache.bytes(a))}）。\n\n断网时就看不到这些文章了，联网后会重新抓取。", "清空") {
                val freed = ArticleCache.clear(a)
                buildCache(a, box)
                a.flash("已清空正文缓存，释放 ${fmt(freed)}")
            }
        })
        box.addView(UiKit.rowValue(a, R.drawable.ic_cache, "自动清理",
            CLEAN_LABELS.getOrElse(Prefs.autoClean(a)) { CLEAN_LABELS[2] }) {
            val n = (Prefs.autoClean(a).coerceIn(0, CLEAN_LABELS.size - 1) + 1) % CLEAN_LABELS.size
            Prefs.setAutoClean(a, n); buildCache(a, box)
        })

        // - ----- ---- 离线 - ----- ----
        box.addView(UiKit.gap(a))
        box.addView(UiKit.groupTitle(a, "离线"))
        box.addView(UiKit.rowAction(a, R.drawable.ic_download, "缓存全部订阅的正文",
            "${Prefs.enabledSources(a).size} 个源") {
            val n = Prefs.enabledSources(a).size
            confirmClear(
                a, "缓存全部正文？",
                "会从 $n 个启用的源抓取正文并存到本地，可能消耗较多流量与存储。\n\n建议在 Wi-Fi 下进行；过程中可以在「下载队列」里看进度。",
                "开始缓存"
            ) { a.cacheAllOffline() }
        })
        a.emptyRow(
            box, "离线怎么用",
            "订阅源文件（列表）与文章正文（内容）都在本地后，断网也能打开列表和阅读。" +
                "注意：缓存的是订阅源自己发布的内容；只有摘要的源，离线也只能看摘要。"
        )

        // - ----- ---- 图片缓存 - ----- ----
        box.addView(UiKit.gap(a))
        box.addView(UiKit.groupTitle(a, "图片缓存"))
        box.addView(UiKit.rowAction(a, R.drawable.ic_cache, "封面缓存",
            a.coverCacheSummary()) {
            confirmClear(a, "清空封面缓存？", a.coverCacheClearPrompt(), "清空") {
                CoverLoader.clear(a); buildCache(a, box); a.flash("封面缓存已清空")
            }
        })

        // - ----- ---- 阅读数据 - ----- ----
        box.addView(UiKit.gap(a))
        box.addView(UiKit.groupTitle(a, "阅读数据"))
        box.addView(UiKit.rowAction(a, R.drawable.ic_settings, "已记录进度",
            "${a.progressCount()} 本") {})
        box.addView(UiKit.rowAction(a, R.drawable.ic_settings, "清除全部阅读进度") {
            confirmClear(
                a, "清除全部阅读进度？",
                "将清掉 ${a.progressCount()} 本书的阅读位置。\n\n" +
                    "清除后这些书都会从第 1 页开始（漫画文件、合集与标签不受影响）。\n\n" +
                    "崩溃/失败诊断日志不受影响，可在调试区单独清除。",
                "清除"
            ) { Prefs.clearAllProgress(a) { key -> !PrivateShelf.isHidden(a, key) }; buildCache(a, box); a.refreshShelf(); a.flash("阅读进度已清除") }
        })

        // - ----- ---- 汇总 - ----- ----
        box.addView(UiKit.gap(a))
        box.addView(UiKit.groupTitle(a, "占用汇总"))
        val total = FeedRepository.cacheBytes(a) + ArticleCache.bytes(a) +
            CoverLoader.bytes(a) + PrivateShelf.visibleEntries(a).sumOf { it.bytes }
        a.emptyRow(
            box, "本地共占用 ${fmt(total)}",
            "漫画 ${fmt(PrivateShelf.visibleEntries(a).sumOf { it.bytes })} · 订阅源 ${fmt(FeedRepository.cacheBytes(a))} · " +
                "正文 ${fmt(ArticleCache.bytes(a))} · 封面 ${fmt(CoverLoader.bytes(a))} · " +
                "来源 ${Prefs.enabledSources(a).size}/${Prefs.sources(a).size} 个在用"
        )
        // R126：连续 baseRow 段统一收进圆角分组卡，说明卡与 groupTitle / gap 原位保留。
        UiKit.groupRowsInCards(box)
    }

    // ==================================================================
    private fun isDarkNow(a: LibraryActivity): Boolean {
        val mode = a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    // 纯格式化逻辑已抽到 [Fmt]（可单测）；这里保留同名转发，避免改动所有调用点。
    fun fmt(bytes: Long): String = Fmt.bytes(bytes)

    /**
     * 缓存条目「读到哪」一行文案（纯函数，便于单测）。
     *
     * 页数未知（pageCount <= 0）时不拼 `/0` 分母；进度百分比按已知页数折算并夹到
     * 0–100（陈旧进度可能比当前页数大，不能出现 125%），口径与继续阅读横幅一致。
     */
    internal fun progressLine(readPage: Int, pageCount: Int, ago: String): String {
        val pct = if (pageCount > 0) (readPage * 100 / pageCount).coerceIn(0, 100) else 0
        return if (readPage > 0) {
            val frac = if (pageCount > 0) "/$pageCount" else ""
            "读到 $readPage$frac 页（$pct%）· $ago"
        } else {
            "未读 · 打开过 $ago"
        }
    }

    /**
     * 缓存条目「多少页 · 多大」一行文案（纯函数，便于单测）。
     *
     * 页数未知（pageCount <= 0）时省略页段，只留体积与占比，避免显示「0 页」。
     */
    internal fun metaLine(pageCount: Int, bytes: Long, pctText: String): String {
        val parts = mutableListOf<String>()
        if (pageCount > 0) parts += "$pageCount 页"
        parts += fmt(bytes)
        if (pctText.isNotEmpty()) parts += pctText
        return parts.joinToString(" · ")
    }

    /**
     * 书架体检清单单条文案（纯函数，便于单测）。
     *
     * 页数未知（pageCount <= 0）时省略页段，只留书名，避免显示「0 页」；
     * 空白书名复用 [LibraryA11y.displayTitle] 兜底「未命名」，避免渲染成「「」」。
     */
    internal fun healthEntryLabel(title: String, pageCount: Int): String {
        val t = LibraryA11y.displayTitle(title)
        return if (pageCount > 0) "「$t」（$pageCount 页）" else "「$t」"
    }

    private fun dp(a: LibraryActivity, v: Int): Int = (v * a.resources.displayMetrics.density).toInt()

    /**
     * 清空/批量类操作的统一确认。
     *
     * 这些行在设置里看起来像"信息行"（右边显示计数与体积），点一下却会真删东西。
     * 凡是**不可一键恢复**或**代价较大**的动作（离线副本、批量下载）都必须先问一句。
     */
    private fun confirmClear(a: LibraryActivity, title: String, message: String, okLabel: String, onOk: () -> Unit) {
        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(okLabel) { _, _ -> onOk() }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 清空离线副本的确认 —— 全 App 最危险的一个动作，不能用普通 confirmClear。
     *
     * 普通弹窗只说了「会删掉 N 本、共 X GB」，用户按下按钮前脑子里只有"东西要没了"。
     * 这里改成两栏台账：左边写会删掉什么，右边写**会留下什么**（书架位、进度书签、原文件），
     * 并且把体积写在按钮上（「删除 1.24 GB」），让"删多少"和"删什么"在同一行里。
     */
    private fun confirmClearCopies(
        a: LibraryActivity,
        count: Int,
        size: String,
        onOk: () -> Unit,
    ) {
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 12), dp(a, 20), dp(a, 2))
        }
        box.addView(android.widget.TextView(a).apply {
            text = "共 $size。清空后这 $count 本就离线看不了了，要重新缓存一遍。"
            textSize = 13f
            setLineSpacing(dp(a, 3).toFloat(), 1f)
            setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
        })

        val ledger = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(a, R.color.bg_page))
            setPadding(dp(a, 14), dp(a, 12), dp(a, 12), dp(a, 12))
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(a, 14) }
        }
        // 一栏：表头 + 若干行。左红右常色，视觉上就是"代价 / 保留"
        fun column(header: String, headerColor: Int, lines: List<String>): LinearLayout {
            val col = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(android.widget.TextView(a).apply {
                text = header
                textSize = 11f
                setTextColor(headerColor)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, dp(a, 6))
            })
            lines.forEach { line ->
                col.addView(android.widget.TextView(a).apply {
                    text = line
                    textSize = 12f
                    setTextColor(androidx.core.content.ContextCompat.getColor(a, R.color.text_value))
                    setPadding(0, dp(a, 2), 0, 0)
                })
            }
            return col
        }
        val dangerColor = androidx.core.content.ContextCompat.getColor(a, R.color.danger)
        val normalColor = androidx.core.content.ContextCompat.getColor(a, R.color.text_title)
        ledger.addView(column("会删掉", dangerColor, listOf("$count 份离线副本", "共 $size", "封面缓存")))
        ledger.addView(column("会留下", normalColor, listOf("书架上的 $count 本", "阅读进度与书签", "你的原漫画文件")))
        box.addView(ledger)

        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("清空 $count 本离线副本？")
            .setView(box)
            // 按钮上写体积：用户按下去之前就知道要交出去多少
            .setPositiveButton("删除 $size") { _, _ -> onOk() }
            .setNegativeButton("取消", null)
            .show()
    }
    // ================= 跨设备进度同步（P2-⑯） =================

    /**
     * 同步设置与手动同步。
     *
     * 用「你自己网盘的 WebDAV」而不是我们做云：地址/账号/密码只存本机，
     * 多台设备各写自己那份 `progress-<设备>.json`，读的时候按最后阅读时间合并。
     */
    fun showSyncDialog(a: LibraryActivity) {
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(a, R.color.bg_page))
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 4), UiKit.dp(a, 12), UiKit.dp(a, 8))
        }
        val unreadable = Prefs.syncPassUnreadable(a)
        val secretSupported = SecretStore.supported
        val warnings = SyncFormVisualSpec.securityWarnings(unreadable, secretSupported)
        if (warnings.isNotEmpty()) {
            val dangerColor = ContextCompat.getColor(a, R.color.danger)
            val warnRadius = UiKit.dp(a, SyncFormVisualSpec.FIELD_CARD_RADIUS_DP).toFloat()
            val warnCard = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = warnRadius
                    setColor(ContextCompat.getColor(a, R.color.bg_row))
                    setStroke(UiKit.dp(a, 1), ContextCompat.getColor(a, R.color.warn))
                }
                UiKit.roundedOutline(this, warnRadius)
                setPadding(
                    UiKit.dp(a, SyncFormVisualSpec.CARD_PAD_H_DP), UiKit.dp(a, 10),
                    UiKit.dp(a, SyncFormVisualSpec.CARD_PAD_H_DP), UiKit.dp(a, 11),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiKit.dp(a, 10) }
            }
            val warnHeader = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            warnHeader.addView(ImageView(a).apply {
                setImageResource(R.drawable.ic_lock)
                setColorFilter(dangerColor)
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 16), UiKit.dp(a, 16)).apply {
                    marginEnd = UiKit.dp(a, 6)
                }
            })
            warnHeader.addView(UiKit.text(a, "安全提醒", 13f, dangerColor, true))
            warnCard.addView(warnHeader)
            warnings.forEachIndexed { index, item ->
                warnCard.addView(UiKit.text(a, item.title, 12.5f, dangerColor, true).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiKit.dp(a, if (index == 0) 7 else 8) }
                })
                warnCard.addView(UiKit.text(a, item.detail, 12f, UiKit.cValue(a)).apply {
                    setLineSpacing(0f, 1.15f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiKit.dp(a, 2) }
                })
            }
            root.addView(warnCard)
        }

        val formCard = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(a, R.drawable.bg_field_card)
            UiKit.roundedOutline(this, UiKit.dp(a, SyncFormVisualSpec.FIELD_CARD_RADIUS_DP).toFloat())
        }
        val editByKey = HashMap<String, EditText>()
        var passVisible = false
        SyncFormVisualSpec.fields().forEachIndexed { index, field ->
            if (index > 0) {
                formCard.addView(View(a).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(a, 1)
                    ).apply {
                        marginStart = UiKit.dp(a, SyncFormVisualSpec.CARD_PAD_H_DP)
                        marginEnd = UiKit.dp(a, SyncFormVisualSpec.CARD_PAD_H_DP)
                    }
                    setBackgroundColor(ContextCompat.getColor(a, R.color.hairline))
                })
            }
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    UiKit.dp(a, SyncFormVisualSpec.CARD_PAD_H_DP), UiKit.dp(a, SyncFormVisualSpec.FIELD_TOP_PAD_DP),
                    UiKit.dp(a, SyncFormVisualSpec.CARD_PAD_H_DP), UiKit.dp(a, SyncFormVisualSpec.FIELD_BOTTOM_PAD_DP),
                )
            }
            row.addView(UiKit.text(a, field.label, SyncFormVisualSpec.LABEL_SP, UiKit.cValue(a)))
            val inputLine = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val input = EditText(a).apply {
                hint = field.hint
                setText(
                    when (field.key) {
                        SyncFormVisualSpec.FIELD_URL -> Prefs.syncUrl(a)
                        SyncFormVisualSpec.FIELD_USER -> Prefs.syncUser(a)
                        SyncFormVisualSpec.FIELD_PASS -> Prefs.syncPass(a)
                        else -> Prefs.syncDir(a)
                    }
                )
                maxLines = 1
                background = null
                textSize = SyncFormVisualSpec.INPUT_SP
                setTextColor(UiKit.cTitle(a))
                setHintTextColor(UiKit.cValue(a))
                setPadding(0, UiKit.dp(a, 4), UiKit.dp(a, 4), UiKit.dp(a, 4))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            inputLine.addView(input)
            editByKey[field.key] = input
            if (field.isPassword) {
                val toggle = ImageView(a).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(UiKit.dp(a, 8), UiKit.dp(a, 8), UiKit.dp(a, 8), UiKit.dp(a, 8))
                    setColorFilter(UiKit.cValue(a))
                    layoutParams = LinearLayout.LayoutParams(
                        UiKit.dp(a, SyncFormVisualSpec.EYE_BUTTON_DP), UiKit.dp(a, SyncFormVisualSpec.EYE_BUTTON_DP)
                    )
                    isClickable = true
                    isFocusable = true
                }
                applySyncPassVisual(input, toggle, passVisible)
                toggle.setOnClickListener {
                    passVisible = !passVisible
                    applySyncPassVisual(input, toggle, passVisible)
                }
                inputLine.addView(toggle)
            }
            row.addView(inputLine)
            formCard.addView(row)
        }
        root.addView(formCard)

        // 「测试连接」沿用原行为：先保存当前填写配置再发起测试，明确提示避免误以为只测不落盘。
        root.addView(UiKit.text(a, "「测试连接」会先保存当前填写的配置再测试", 11.5f, UiKit.cValue(a)).apply {
            setPadding(UiKit.dp(a, 4), UiKit.dp(a, 6), 0, UiKit.dp(a, 2))
        })

        val notesCard = UiKit.cardGroupContainer(a, marginHDp = 0, bottomMarginDp = 0).apply {
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 10), UiKit.dp(a, 12), UiKit.dp(a, 10))
        }
        val notesHeader = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        notesHeader.addView(ImageView(a).apply {
            setImageResource(R.drawable.ic_lock)
            setColorFilter(UiKit.cValue(a))
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 14), UiKit.dp(a, 14)).apply {
                marginEnd = UiKit.dp(a, 5)
            }
        })
        notesHeader.addView(UiKit.text(a, "安全与使用说明", 12.5f, UiKit.cTitle(a), true))
        notesCard.addView(notesHeader)
        SyncFormVisualSpec.securityNotes(secretSupported).forEach { note ->
            val line = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiKit.dp(a, 6) }
            }
            line.addView(UiKit.text(a, "•", SyncFormVisualSpec.NOTE_SP, ContextCompat.getColor(a, R.color.accent_deep), true).apply {
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 12), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            line.addView(UiKit.text(a, "${note.title}：${note.detail}", SyncFormVisualSpec.NOTE_SP, UiKit.cValue(a)).apply {
                setLineSpacing(0f, 1.15f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            notesCard.addView(line)
        }

        val scroll = android.widget.ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        val url = editByKey.getValue(SyncFormVisualSpec.FIELD_URL)
        val user = editByKey.getValue(SyncFormVisualSpec.FIELD_USER)
        val pass = editByKey.getValue(SyncFormVisualSpec.FIELD_PASS)
        val dir = editByKey.getValue(SyncFormVisualSpec.FIELD_DIR)
        val dlg = androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("跨设备进度同步")
            .setView(scroll)
            // Builder 自带回调执行完会自动 dismiss；改在 show 后直接接管按钮监听以支持原位校验。
            .setPositiveButton("保存并同步", null)
            .setNeutralButton("测试连接", null)
            .setNegativeButton("关闭", null)
            .create()
        dlg.show()
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        url.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (url.error != null) url.error = null
            }
        })

        fun validateUrlField(): Boolean {
            val u = url.text.toString()
            val msg = SyncFormVisualSpec.urlError(
                u,
                WebDav.Config(u, "", "").validate(),
                CleartextPolicy.hint(u),
            )
            if (msg == null) return true
            url.error = msg
            Feedback.warn(a, msg, 30)
            return false
        }

        fun saveSyncForm() {
            val u = url.text.toString()
            Prefs.setSyncUrl(a, u)
            Prefs.setSyncUser(a, user.text.toString())
            Prefs.setSyncPass(a, pass.text.toString())
            Prefs.setSyncDir(a, dir.text.toString().ifBlank { SyncFormVisualSpec.DEFAULT_DIR })
        }

        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (validateUrlField()) {
                saveSyncForm()
                dlg.dismiss()
                runSync(a)
            }
        }
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (validateUrlField()) {
                saveSyncForm()
                testSync(a)
            }
        }
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(a, R.color.accent_deep))
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)
            ?.setTextColor(ContextCompat.getColor(a, R.color.accent_deep))
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
            ?.setTextColor(UiKit.cValue(a))
    }

    /** 切换密码显隐后恢复普通字体并把光标放回末尾，避免系统默认等宽/粗体与光标跳首。 */
    private fun applySyncPassVisual(pass: EditText, toggle: ImageView, visible: Boolean) {
        val state = SyncFormVisualSpec.passwordVisual(visible)
        pass.inputType = state.inputType
        pass.typeface = android.graphics.Typeface.DEFAULT
        pass.setSelection(pass.text?.length ?: 0)
        toggle.setImageResource(state.iconRes)
        toggle.contentDescription = state.contentDescription
    }

    private fun testSync(a: LibraryActivity) {
        val loader = Feedback.loading(a, "正在连接…")
        a.lifecycleScope.launch {
            val msg = SyncEngine.test(a)
            loader.dismiss()
            if (msg.startsWith("连接成功")) Feedback.ok(a, msg, 26) else Feedback.err(a, msg, 30)
        }
    }

    // ================= 在线书更新检查 =================

    /**
     * 「在线书更新」设置：一层式圆角卡片设置面板（开关、间隔胶囊、智能调度与名单预览同屏原位刷新）。
     *
     * 与追更页的区别：这里的书是**自动登记**的（你下载过章节的书），
     * 所以主体是"有哪些书在盯着"，而不是"加/减关注"。
     */
    fun showOnlineUpdateDialog(a: LibraryActivity) {
        //）：锁定态不把私密书的书名列进这个管理页
        val items = OnlineBooks.list(a).filter { !PrivateShelf.isHidden(a, it.key) }
        val now = System.currentTimeMillis()
        val hasFollow = Follow.list(a).any { !PrivateShelf.isHidden(a, it.key) }
        val pairs = items.map { it.title to UpdatePredictor.label(it.updateLog, now) }
        val preview = OnlineUpdatePanelSpec.previewRoster(
            pairs, items.size, OnlineUpdatePanelSpec.MAX_ROSTER_SHOW,
        )

        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.cPage(a))
            setPadding(UiKit.dp(a, 20), UiKit.dp(a, 4), UiKit.dp(a, 20), UiKit.dp(a, 12))
        }

        fun hairline(topMarginDp: Int = 0) = View(a).apply {
            setBackgroundColor(ContextCompat.getColor(a, R.color.hairline))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(a, 1)).apply {
                marginStart = UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP)
                topMargin = UiKit.dp(a, topMarginDp)
            }
        }

        val accentDeep = ContextCompat.getColor(a, R.color.accent_deep)

        // 1) 定期检查开关卡
        val mainCard = UiKit.cardGroupContainer(a, marginHDp = 0, bottomMarginDp = OnlineUpdatePanelSpec.CARD_GAP_DP)
        val mainRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
            )
        }
        val mainTexts = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        mainTexts.addView(UiKit.text(a, "在线书更新检查", 15f, UiKit.cTitle(a), true))
        val mainSub = UiKit.text(a, OnlineUpdatePanelSpec.regularSubtitle(Prefs.onlineUpdateEnabled(a)), 12.5f, UiKit.cValue(a)).apply {
            setLineSpacing(0f, 1.15f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = UiKit.dp(a, 4) }
        }
        mainTexts.addView(mainSub)
        mainRow.addView(mainTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(a, 10)
        })
        val mainSw = UiKit.tintSwitch(a, androidx.appcompat.widget.SwitchCompat(a).apply {
            isChecked = Prefs.onlineUpdateEnabled(a)
        })
        mainRow.addView(mainSw)
        mainCard.addView(mainRow)
        root.addView(mainCard)

        // 2) 检查设置圆角分组卡：检查间隔（4 枚胶囊）+ hairline + 智能调度
        val settingsCard = UiKit.cardGroupContainer(a, marginHDp = 0, bottomMarginDp = OnlineUpdatePanelSpec.CARD_GAP_DP)
        val intervalRow = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
            )
        }
        val intervalHead = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        intervalHead.addView(UiKit.text(a, "检查间隔", 15f, UiKit.cTitle(a), true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val intervalValue = UiKit.text(
            a,
            OnlineUpdatePanelSpec.intervalCurrentText(Prefs.onlineUpdateIntervalHours(a)),
            13.5f, accentDeep, true,
        )
        intervalHead.addView(intervalValue)
        intervalRow.addView(intervalHead)

        val chipsRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiKit.dp(a, 10)
            }
        }
        val chipViews = ArrayList<TextView>(OnlineUpdatePanelSpec.PRESET_INTERVALS.size)
        OnlineUpdatePanelSpec.PRESET_INTERVALS.forEachIndexed { idx, _ ->
            val tv = UiKit.text(a, "", 13f, UiKit.cValue(a)).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(UiKit.dp(a, 4), UiKit.dp(a, 8), UiKit.dp(a, 4), UiKit.dp(a, 8))
                isClickable = true
                isFocusable = true
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < OnlineUpdatePanelSpec.PRESET_INTERVALS.size - 1) marginEnd = UiKit.dp(a, 8)
            }
            chipsRow.addView(tv, lp)
            chipViews.add(tv)
        }
        intervalRow.addView(chipsRow)
        settingsCard.addView(intervalRow)
        settingsCard.addView(hairline())

        val smartRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
            )
        }
        val smartTexts = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        smartTexts.addView(UiKit.text(a, "智能调度", 15f, UiKit.cTitle(a), true))
        val smartSub = UiKit.text(a, OnlineUpdatePanelSpec.smartSubtitle(Prefs.onlineSmartUpdate(a)), 12.5f, UiKit.cValue(a)).apply {
            setLineSpacing(0f, 1.15f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = UiKit.dp(a, 4) }
        }
        smartTexts.addView(smartSub)
        smartRow.addView(smartTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(a, 10)
        })
        val smartSw = UiKit.tintSwitch(a, androidx.appcompat.widget.SwitchCompat(a).apply {
            isChecked = Prefs.onlineSmartUpdate(a)
        })
        smartRow.addView(smartSw)
        settingsCard.addView(smartRow)
        root.addView(settingsCard)

        // 3) 正在盯的名单圆角卡：书名 + 预测标签两列，行间 hairline，底部上次结果与手动追更提示
        val rosterCard = UiKit.cardGroupContainer(a, marginHDp = 0, bottomMarginDp = 0).apply {
            setPadding(
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
                UiKit.dp(a, OnlineUpdatePanelSpec.CARD_PADDING_DP), UiKit.dp(a, 12),
            )
        }
        val rosterHead = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rosterHead.addView(UiKit.text(a, "名单", 15f, UiKit.cTitle(a), true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val countPill = UiKit.text(a, preview.headerCountText, 12f, accentDeep, true).apply {
            maxLines = 1
            setPadding(UiKit.dp(a, 10), UiKit.dp(a, 3), UiKit.dp(a, 10), UiKit.dp(a, 3))
            val radius = UiKit.dp(a, OnlineUpdatePanelSpec.PILL_RADIUS_DP).toFloat()
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = radius
                setColor(ContextCompat.getColor(a, R.color.accent_soft))
            }
            UiKit.roundedOutline(this, radius)
        }
        rosterHead.addView(countPill)
        rosterCard.addView(rosterHead)

        if (preview.isEmpty) {
            rosterCard.addView(UiKit.text(a, preview.emptyHint ?: OnlineUpdatePanelSpec.EMPTY_ROSTER_HINT, 13f, UiKit.cValue(a)).apply {
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.25f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = UiKit.dp(a, 12)
                    bottomMargin = UiKit.dp(a, 4)
                }
            })
        } else {
            preview.rows.forEachIndexed { index, item ->
                val line = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = UiKit.dp(a, 40)
                    setPadding(0, UiKit.dp(a, 8), 0, UiKit.dp(a, 8))
                    if (index == 0) {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = UiKit.dp(a, 6) }
                    }
                }
                line.addView(UiKit.text(a, LibraryA11y.displayTitle(item.title), 14f, UiKit.cTitle(a)).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = UiKit.dp(a, 8)
                })
                if (!item.tag.isNullOrBlank()) {
                    line.addView(UiKit.text(a, item.tag, 12.5f, accentDeep).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                }
                rosterCard.addView(line)
                if (index < preview.rows.lastIndex) rosterCard.addView(hairline())
            }
            preview.remainingText?.let { more ->
                rosterCard.addView(UiKit.text(a, more, 12.5f, UiKit.cValue(a)).apply {
                    setPadding(0, UiKit.dp(a, 4), 0, 0)
                })
            }
        }

        val lastLine = OnlineUpdatePanelSpec.lastSummaryLine(Prefs.onlineLastSummary(a))
        val followLine = OnlineUpdatePanelSpec.followNoteLine(hasFollow)
        if (lastLine != null || followLine != null) {
            rosterCard.addView(hairline(10))
        }
        lastLine?.let { text ->
            rosterCard.addView(UiKit.text(a, text, 12f, UiKit.cValue(a)).apply {
                setLineSpacing(0f, 1.2f)
                setPadding(0, UiKit.dp(a, 8), 0, 0)
            })
        }
        followLine?.let { text ->
            rosterCard.addView(UiKit.text(a, text, 12f, UiKit.cValue(a)).apply {
                setLineSpacing(0f, 1.2f)
                setPadding(0, UiKit.dp(a, if (lastLine != null) 6 else 8), 0, 0)
            })
        }
        root.addView(rosterCard)

        // 原位刷新：关闭定期检查时设置卡淡化到 0.5f 并禁用交互
        fun renderChips() {
            val currentHours = Prefs.onlineUpdateIntervalHours(a)
            val models = OnlineUpdatePanelSpec.intervalChips(currentHours)
            val cValue = UiKit.cValue(a)
            chipViews.forEachIndexed { index, tv ->
                val m = models[index]
                tv.text = m.label
                tv.setTextColor(if (m.selected) accentDeep else cValue)
                tv.setTypeface(null, if (m.selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                tv.background = ContextCompat.getDrawable(a, if (m.selected) R.drawable.bg_chip_on else R.drawable.bg_chip)
            }
            intervalValue.text = OnlineUpdatePanelSpec.intervalCurrentText(currentHours)
        }

        fun applySettingsEnabled(enabled: Boolean) {
            val interactive = OnlineUpdatePanelSpec.settingsInteractive(enabled)
            settingsCard.alpha = OnlineUpdatePanelSpec.settingsAlpha(enabled)
            smartSw.isEnabled = interactive
            chipViews.forEach { it.isEnabled = interactive }
            renderChips()
        }

        mainSw.setOnCheckedChangeListener { _, on ->
            Prefs.setOnlineUpdateEnabled(a, on)
            OnlineUpdateWorker.reschedule(a)
            Feedback.ok(a, OnlineUpdatePanelSpec.regularToast(on), 20)
            mainSub.text = OnlineUpdatePanelSpec.regularSubtitle(on)
            applySettingsEnabled(on)
        }
        mainRow.setOnClickListener { mainSw.isChecked = !mainSw.isChecked }

        chipViews.forEachIndexed { index, tv ->
            tv.setOnClickListener {
                if (!OnlineUpdatePanelSpec.settingsInteractive(Prefs.onlineUpdateEnabled(a))) return@setOnClickListener
                val hours = OnlineUpdatePanelSpec.PRESET_INTERVALS[index]
                Prefs.setOnlineUpdateIntervalHours(a, hours)
                OnlineUpdateWorker.reschedule(a)
                Feedback.ok(a, OnlineUpdatePanelSpec.intervalToast(hours), 20)
                renderChips()
            }
        }

        smartSw.setOnCheckedChangeListener { _, on ->
            Prefs.setOnlineSmartUpdate(a, on)
            Feedback.ok(a, OnlineUpdatePanelSpec.smartToast(on), 22)
            smartSub.text = OnlineUpdatePanelSpec.smartSubtitle(on)
        }
        smartRow.setOnClickListener {
            if (smartSw.isEnabled) smartSw.isChecked = !smartSw.isChecked
        }

        applySettingsEnabled(Prefs.onlineUpdateEnabled(a))

        val scroll = android.widget.ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        val dlg = androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("在线书更新（${items.size} 部）")
            .setView(scroll)
            .setPositiveButton("立即检查", null)
            .setNegativeButton("关闭", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                checkOnlineNow(a)
            }
        }
        dlg.show()
        UiKit.padBottom(root, a)
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(accentDeep)
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
            ?.setTextColor(UiKit.cValue(a))
    }

    /**
     * 「追更日历」行右侧摘要：未来 7 天预计更新数 + 拖更数。
     */
    fun followCalendarBrief(ctx: android.content.Context): String {
        //）：摘要里的"多少部"同样不把私密书算进去
        val cal = UpdateCalendar.build(
            OnlineBooks.list(ctx).filter { !PrivateShelf.isHidden(ctx, it.key) },
            System.currentTimeMillis()
        )
        return when {
            cal.isEmpty && cal.unpredicted > 0 -> "暂无预测（${cal.unpredicted} 部记录不足）"
            cal.isEmpty -> "暂无在线书"
            else -> buildString {
                append("未来 7 天 ${cal.plannedCount} 部")
                if (cal.overdue.isNotEmpty()) append(" · 逾期 ${cal.overdue.size}")
            }
        }
    }

    /**
     * 追更日历（R132 卡片化视觉升级）：去 setMessage 文本墙，改为概览卡 + 按天分卡 + 逾期卡 + 底部浅提示。
     *
     * 数据全部来自 [UpdateCalendar]/[UpdatePredictor]，展示模型集中在 [FollowCalendarVisualSpec]，
     * 预测口径与私密书过滤逻辑保持不变；书籍行不绑详情跳转，避免跨页入口耦合与误触。
     */
    fun showFollowCalendar(a: LibraryActivity) {
        val now = System.currentTimeMillis()
        val tz = java.util.TimeZone.getDefault()
        //）：锁定态不把私密书的书名排进日历
        val cal = UpdateCalendar.build(
            OnlineBooks.list(a).filter { !PrivateShelf.isHidden(a, it.key) }, now, tz = tz
        )
        val model = FollowCalendarVisualSpec.build(cal, now, tz)

        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(a, R.color.bg_page))
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 4), UiKit.dp(a, 12), UiKit.dp(a, 8))
        }

        if (model.isEmptyState && model.empty != null) {
            val emptyState = model.empty
            val emptyCard = statsCardContainer(a, 0)
            emptyCard.addView(ImageView(a).apply {
                setImageResource(R.drawable.ic_schedule)
                setColorFilter(UiKit.cValue(a))
                alpha = 0.65f
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                contentDescription = null
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 40), UiKit.dp(a, 40)).apply {
                    topMargin = UiKit.dp(a, 10)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            })
            emptyCard.addView(UiKit.text(a, emptyState.title, 16f, UiKit.cTitle(a), true).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiKit.dp(a, 12) }
            })
            emptyCard.addView(UiKit.text(a, emptyState.guide, 13f, UiKit.cValue(a)).apply {
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.25f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiKit.dp(a, 8)
                    bottomMargin = UiKit.dp(a, 8)
                }
            })
            root.addView(emptyCard)
        } else {
            root.addView(buildFollowHeaderCard(a, model.header))
            model.daySections.forEach { section ->
                root.addView(buildFollowDayCard(a, section))
            }
            model.overdue?.let { section ->
                root.addView(buildFollowOverdueCard(a, section))
            }
            model.footer.unpredictedLabel?.let { hint ->
                root.addView(UiKit.text(a, hint, 12f, UiKit.cValue(a)).apply {
                    setLineSpacing(0f, 1.2f)
                    setPadding(UiKit.dp(a, 4), 0, UiKit.dp(a, 4), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiKit.dp(a, 2) }
                })
            }
        }
        root.addView(UiKit.text(a, model.footer.disclaimer, 11.5f, UiKit.cValue(a)).apply {
            alpha = 0.9f
            setLineSpacing(0f, 1.2f)
            setPadding(UiKit.dp(a, 4), 0, UiKit.dp(a, 4), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(a, if (model.isEmptyState) 10 else 8) }
        })

        val scroll = android.widget.ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        val dlg = androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle("追更日历 · 未来 7 天")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .create()
        dlg.show()
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(a, R.color.accent_deep))
    }

    private fun followTintAlpha(color: Int, alpha: Int): Int =
        android.graphics.Color.argb(
            alpha,
            android.graphics.Color.red(color),
            android.graphics.Color.green(color),
            android.graphics.Color.blue(color),
        )

    private fun followPillText(
        a: LibraryActivity,
        label: String,
        sizeSp: Float,
        textColor: Int,
        bold: Boolean,
        fillColor: Int? = null,
        strokeColor: Int? = null,
        useChipDrawable: Boolean = false,
        hPadDp: Int = 8,
        vPadDp: Int = 3,
    ): TextView = UiKit.text(a, label, sizeSp, textColor, bold).apply {
        maxLines = 1
        setPadding(UiKit.dp(a, hPadDp), UiKit.dp(a, vPadDp), UiKit.dp(a, hPadDp), UiKit.dp(a, vPadDp))
        if (useChipDrawable) {
            background = ContextCompat.getDrawable(a, R.drawable.bg_chip)
        } else {
            val radius = UiKit.dp(a, FollowCalendarVisualSpec.PILL_RADIUS_DP).toFloat()
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = radius
                if (fillColor != null) setColor(fillColor)
                if (strokeColor != null) setStroke(UiKit.dp(a, 1), strokeColor)
            }
            UiKit.roundedOutline(this, radius)
        }
    }

    private fun addFollowHairline(a: LibraryActivity, card: LinearLayout) {
        card.addView(View(a).apply {
            setBackgroundColor(ContextCompat.getColor(a, R.color.hairline))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(a, 1))
        })
    }

    private fun buildFollowHeaderCard(a: LibraryActivity, header: FollowCalendarVisualSpec.HeaderSummary): LinearLayout {
        val card = statsCardContainer(a, FollowCalendarVisualSpec.CARD_GAP_DP)
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(ImageView(a).apply {
            setImageResource(R.drawable.ic_schedule)
            setColorFilter(ContextCompat.getColor(a, R.color.accent_deep))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = null
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 22), UiKit.dp(a, 22)).apply {
                marginEnd = UiKit.dp(a, 9)
            }
        })
        row.addView(UiKit.text(a, header.title, 14.5f, UiKit.cTitle(a), true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(a, 8)
            }
        })
        header.overdueBadge?.let { badge ->
            val warnColor = ContextCompat.getColor(a, R.color.warn)
            row.addView(
                followPillText(
                    a, badge, 11f, warnColor, bold = true,
                    fillColor = followTintAlpha(warnColor, 38),
                    strokeColor = followTintAlpha(warnColor, 150),
                )
            )
        }
        card.addView(row)
        return card
    }

    private fun buildFollowDayCard(a: LibraryActivity, section: FollowCalendarVisualSpec.DaySection): LinearLayout {
        val card = statsCardContainer(a, FollowCalendarVisualSpec.CARD_GAP_DP)
        val accentDeep = ContextCompat.getColor(a, R.color.accent_deep)
        val header = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (section.highlightPill) {
            header.addView(
                followPillText(
                    a, section.dayLabel, 13f, accentDeep, bold = true,
                    fillColor = ContextCompat.getColor(a, R.color.accent_soft),
                    hPadDp = 9, vPadDp = 3,
                )
            )
        } else {
            header.addView(UiKit.text(a, section.dayLabel, 14.5f, if (section.isNearThreeDays) accentDeep else UiKit.cTitle(a), true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        header.addView(UiKit.text(a, section.countLabel, 12f, UiKit.cValue(a)).apply {
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(a, 8)
            }
        })
        card.addView(header)
        section.rows.forEachIndexed { index, row ->
            if (index > 0) addFollowHairline(a, card)
            card.addView(buildFollowBookRow(a, row))
        }
        return card
    }

    private fun buildFollowOverdueCard(a: LibraryActivity, section: FollowCalendarVisualSpec.OverdueSection): LinearLayout {
        val card = statsCardContainer(a, FollowCalendarVisualSpec.CARD_GAP_DP)
        val warnColor = ContextCompat.getColor(a, R.color.warn)
        val header = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(a).apply {
            setImageResource(R.drawable.ic_warn)
            setColorFilter(warnColor)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = null
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 16), UiKit.dp(a, 16)).apply {
                marginEnd = UiKit.dp(a, 6)
            }
        })
        header.addView(UiKit.text(a, section.title, 13.5f, warnColor, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(a, 6)
            }
        })
        header.addView(UiKit.text(a, section.countLabel, 11.5f, warnColor))
        card.addView(header)
        card.addView(UiKit.text(a, section.subtitle, 11.5f, UiKit.cValue(a)).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(a, 4) }
        })
        section.rows.forEachIndexed { index, row ->
            if (index > 0) addFollowHairline(a, card)
            card.addView(buildFollowBookRow(a, row))
        }
        section.moreLabel?.let { more ->
            card.addView(UiKit.text(a, more, 12f, UiKit.cValue(a)).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiKit.dp(a, 6) }
            })
        }
        return card
    }

    private fun buildFollowBookRow(a: LibraryActivity, row: FollowCalendarVisualSpec.EntryRow): LinearLayout =
        LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(a, 9), 0, UiKit.dp(a, 9))
            contentDescription = "${row.title}，${row.timeLabel}，${row.rhythmLabel}"
            addView(UiKit.text(a, row.title, 14f, UiKit.cTitle(a)).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.12f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = UiKit.dp(a, 8)
                }
            })
            val right = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            right.addView(UiKit.text(a, row.timeLabel, 11.5f, UiKit.cValue(a)).apply {
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(a, 6) }
            })
            right.addView(
                followPillText(a, row.rhythmLabel, 10.5f, UiKit.cValue(a), false, useChipDrawable = true, hPadDp = 7, vPadDp = 2)
            )
            addView(right)
        }

    /** 立即跑一次在线书更新检查（交给 WorkManager，不占当前页面）。 */
    private fun checkOnlineNow(a: LibraryActivity) {
        //）：锁定态的"登记了多少部"不把私密书算进去
        val n = OnlineBooks.list(a).count { !PrivateShelf.isHidden(a, it.key) }
        if (n == 0) {
            Feedback.info(a, "名单是空的：去「在线漫画」下载或打开一章就会自动登记", 26)
            return
        }
        a.ensureNotify()
        runCatching {
            val req = androidx.work.OneTimeWorkRequest.Builder(OnlineUpdateWorker::class.java).build()
            androidx.work.WorkManager.getInstance(a).enqueue(req)
        }
        Feedback.ok(a, "已在后台检查 $n 部，有新章会通知你", 24)
    }

    fun runSync(a: LibraryActivity) {
        if (!SyncEngine.configured(a)) {
            Feedback.info(a, "先填 WebDAV 地址和账号", 26)
            return
        }
        val loader = Feedback.loading(a, "正在同步进度…")
        a.lifecycleScope.launch {
            // 这里原来把「key → 标题」的逻辑内联写了一遍
            // （`key.substringAfterLast('/').substringBeforeLast('.')`），
            // 与 SyncEngine.titleResolver 重复 —— 正是第三轮 #1/#7 的 bug 模式
            // （同一个东西写两处，改一处漏一处）。现在统一走 titleResolver，
            // 它会**优先用刮削来的正式书名**，冲突弹窗里才认得出是哪本书。
            val r = SyncEngine.sync(a, SyncEngine.titleResolver(a))
            loader.dismiss()
            if (!r.ok) {
                Feedback.err(a, r.error, 30)
            } else {
                // 锁定态下不报条数：计数里含私密书（见 SyncEngine.Result.summaryLocked）
                Feedback.ok(a, if (PrivateShelfLock.isUnlocked()) r.summary() else r.summaryLocked(), 28)
                // ★ 冲突明细：以前同步是静默的，用户发现"进度被改了"却不知道是哪几本、变成多少页
                if (r.conflicts.isNotEmpty()) {
                    androidx.appcompat.app.AlertDialog.Builder(a)
                        .setTitle("有 ${r.conflicts.size} 本书两边读数不同")
                        .setMessage(
                            r.conflicts.take(12).joinToString("\n") { it.describe() } +
                                (if (r.conflicts.size > 12) "\n…还有 ${r.conflicts.size - 12} 本" else "") +
                                "\n\n规则：按「最后阅读时间」取新的那台；时间相同保留本机。"
                        )
                        .setPositiveButton("知道了", null)
                        .show()
                }
                a.refreshShelf()
            }
        }
    }
    // ================= 阅读统计 =================

    /** 缓存页「下载队列」右侧摘要 */
    fun queueBrief(): String {
        val c = DownloadQueue.counts()
        return Fmt.queueBrief(
            running = c[DownloadQueue.State.RUNNING.ordinal],
            queued = c[DownloadQueue.State.QUEUED.ordinal],
            failed = c[DownloadQueue.State.FAILED.ordinal]
        )
    }

    private fun dayKey(offsetDays: Int = 0): String = Fmt.dayKey(offsetDays)

    fun fmtDuration(seconds: Long): String = Fmt.duration(seconds)

    /** 设置页那一行右侧的摘要：今日阅读时长（漫画 / 小说分区）。 */
    fun statsBrief(a: android.content.Context): String {
        val day = dayKey()
        val today = Prefs.readingSeconds(a, day)
        val pages = Prefs.pagesRead(a, day)
        val nSec = Prefs.novelReadingSeconds(a, day)
        val nChars = Prefs.novelChars(a, day)
        if (today <= 0 && pages <= 0 && nSec <= 0 && nChars <= 0) return "今天还没读"
        val parts = ArrayList<String>(2)
        if (today > 0 || pages > 0) parts.add("漫画 ${fmtDuration(today)} · $pages 页")
        if (nSec > 0 || nChars > 0) parts.add("小说 ${fmtDuration(nSec)} · ${fmtChars(nChars)}")
        return "今天 " + parts.joinToString(" · ")
    }

    /** 字数展示：不足 1 万显示原值，过万折算为「x.x 万字」。 */
    fun fmtChars(n: Int): String =
        if (n >= 10000) String.format(java.util.Locale.US, "%.1f 万字", n / 10000.0) else "$n 字"

    /**
     * 阅读统计对话框（R130 视觉升级）：概览三指标卡 + 漫画/小说分组卡 + 最近 7 天横向比例条卡。
     * 「清零统计」不再直接执行，先弹二次确认 AlertDialog，确认后清零并关闭统计弹窗。
     */
    fun showStatsDialog(a: LibraryActivity) {
        val today = dayKey()
        val todaySec = Prefs.readingSeconds(a, today)
        val todayPages = Prefs.pagesRead(a, today)
        val todayNSec = Prefs.novelReadingSeconds(a, today)
        val todayNChars = Prefs.novelChars(a, today)
        var weekSec = 0L
        var weekPages = 0
        var weekNSec = 0L
        var weekNChars = 0
        val days = ArrayList<StatsDialogVisualSpec.DayStat>(7)
        for (i in 0 until 7) {
            val key = dayKey(-i)
            val s = Prefs.readingSeconds(a, key)
            val p = Prefs.pagesRead(a, key)
            val ns = Prefs.novelReadingSeconds(a, key)
            val nc = Prefs.novelChars(a, key)
            weekSec += s
            weekPages += p
            weekNSec += ns
            weekNChars += nc
            days.add(StatsDialogVisualSpec.DayStat(StatsDialogVisualSpec.dayLabel(i), s, ns))
        }
        val totalSec = Prefs.totalReadingSeconds(a)
        val totalPages = Prefs.totalPagesRead(a)
        val totalNSec = Prefs.totalNovelReadingSeconds(a)
        val totalNChars = Prefs.totalNovelChars(a)

        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(a, R.color.bg_page))
            setPadding(UiKit.dp(a, 12), UiKit.dp(a, 4), UiKit.dp(a, 12), UiKit.dp(a, 8))
        }

        // 1) 顶部概览卡：横向 3 枚 accent_soft 圆角指标块（数值 accent_deep 加粗 + 小字标签）
        val overviewCard = statsCardContainer(a, StatsDialogVisualSpec.CARD_GAP_DP)
        overviewCard.addView(UiKit.text(a, "今日概览", 12.5f, UiKit.cValue(a)))
        val metricRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(a, 8) }
        }
        StatsDialogVisualSpec.overviewMetrics(todaySec, todayPages, totalPages).forEachIndexed { index, metric ->
            val radiusPx = UiKit.dp(a, StatsDialogVisualSpec.METRIC_TILE_RADIUS_DP).toFloat()
            val tile = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = UiKit.dp(a, 76)
                setPadding(UiKit.dp(a, 6), UiKit.dp(a, 10), UiKit.dp(a, 6), UiKit.dp(a, 10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = radiusPx
                    setColor(ContextCompat.getColor(a, R.color.accent_soft))
                }
                UiKit.roundedOutline(this, radiusPx)
                alpha = if (metric.value == "0" || metric.value == "0分") 0.78f else 1f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = if (index == 0) 0 else UiKit.dp(a, 4)
                    rightMargin = if (index == 2) 0 else UiKit.dp(a, 4)
                }
            }
            tile.addView(UiKit.text(a, metric.value, 18f, ContextCompat.getColor(a, R.color.accent_deep), true).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            tile.addView(UiKit.text(a, metric.label, 11.5f, UiKit.cValue(a)).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiKit.dp(a, 4) }
            })
            metricRow.addView(tile)
        }
        overviewCard.addView(metricRow)
        root.addView(overviewCard)

        // 2) 漫画 / 小说分组卡：全 0 分组收起明细行，只留一句淡化提示
        addStatsGroupCard(
            a, root, "漫画", "页数 / 时长", false,
            StatsDialogVisualSpec.comicGroupRows(todaySec, todayPages, weekSec, weekPages, totalSec, totalPages),
            StatsDialogVisualSpec.isGroupAllZero(todaySec, todayPages.toLong(), weekSec, weekPages.toLong(), totalSec, totalPages.toLong()),
        )
        addStatsGroupCard(
            a, root, "小说", "字数 / 时长", true,
            StatsDialogVisualSpec.novelGroupRows(todayNSec, todayNChars, weekNSec, weekNChars, totalNSec, totalNChars),
            StatsDialogVisualSpec.isGroupAllZero(todayNSec, todayNChars.toLong(), weekNSec, weekNChars.toLong(), totalNSec, totalNChars.toLong()),
        )

        // 3) 最近 7 天比例条卡：普通 View 色条宽度比例（weight = ratio / 1-ratio）+ 右侧短文本
        val recentCard = statsCardContainer(a, 0)
        val recentHeader = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recentHeader.addView(UiKit.text(a, "最近 7 天", 15f, UiKit.cTitle(a), true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        listOf("漫画" to R.color.accent, "小说" to R.color.info).forEachIndexed { idx, (label, colorRes) ->
            val legend = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = if (idx == 0) 0 else UiKit.dp(a, 10) }
            }
            legend.addView(View(a).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = UiKit.dp(a, 2).toFloat()
                    setColor(ContextCompat.getColor(a, colorRes))
                }
                UiKit.roundedOutline(this, UiKit.dp(a, 2).toFloat())
                layoutParams = LinearLayout.LayoutParams(UiKit.dp(a, 8), UiKit.dp(a, 8)).apply {
                    marginEnd = UiKit.dp(a, 4)
                }
            })
            legend.addView(UiKit.text(a, label, 11.5f, UiKit.cValue(a)))
            recentHeader.addView(legend)
        }
        recentCard.addView(recentHeader)

        if (!StatsDialogVisualSpec.hasAnyDayData(days)) {
            recentCard.addView(UiKit.text(a, StatsDialogVisualSpec.RECENT_EMPTY_TEXT, 12.5f, UiKit.cValue(a)).apply {
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.2f)
                setPadding(0, UiKit.dp(a, 14), 0, UiKit.dp(a, 10))
            })
        } else {
            StatsDialogVisualSpec.dayBarItems(days).forEachIndexed { index, item ->
                val dayBox = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    contentDescription = "${item.label}：${item.summary}"
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiKit.dp(a, if (index == 0) 10 else 11) }
                }
                val line = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                line.addView(UiKit.text(
                    a, item.label, 12.5f,
                    ContextCompat.getColor(a, if (index == 0) R.color.accent_deep else R.color.text_value),
                    index == 0,
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    maxLines = 1
                })
                line.addView(UiKit.text(a, item.summary, 12f, UiKit.cValue(a), false).apply {
                    setTextColor(if (item.isEmpty) UiKit.cValue(a) else UiKit.cTitle(a))
                    if (item.isEmpty) alpha = 0.8f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = UiKit.dp(a, 8) }
                })
                dayBox.addView(line)
                addStatsBarTrack(a, dayBox, item.comicRatio, R.color.accent, 4)
                addStatsBarTrack(a, dayBox, item.novelRatio, R.color.info, 3)
                recentCard.addView(dayBox)
            }
        }
        root.addView(recentCard)

        val scroll = android.widget.ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        val dialog = android.app.AlertDialog.Builder(a)
            .setTitle("阅读统计")
            .setView(scroll)
            .setNeutralButton("清零统计", null)
            .setPositiveButton("知道了", null)
            .show()
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.apply {
            setTextColor(ContextCompat.getColor(a, R.color.danger))
            setOnClickListener {
                if (a.isFinishing || a.isDestroyed) return@setOnClickListener
                android.app.AlertDialog.Builder(a)
                    .setTitle("清零阅读统计？")
                    .setMessage("将清空本地阅读时长与页数统计（含小说阅读字数与时长），清零后不可恢复。确定继续吗？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认清零") { _, _ ->
                        if (!a.isFinishing && !a.isDestroyed) {
                            clearStats(a)
                            dialog.dismiss()
                        }
                    }
                    .show()
            }
        }
    }

    private fun statsCardContainer(a: LibraryActivity, bottomGapDp: Int): LinearLayout =
        UiKit.cardGroupContainer(a, marginHDp = 0, bottomMarginDp = bottomGapDp).apply {
            setPadding(
                UiKit.dp(a, StatsDialogVisualSpec.CARD_PAD_DP), UiKit.dp(a, StatsDialogVisualSpec.CARD_PAD_DP),
                UiKit.dp(a, StatsDialogVisualSpec.CARD_PAD_DP), UiKit.dp(a, StatsDialogVisualSpec.CARD_PAD_DP),
            )
        }

    private fun addStatsGroupCard(
        a: LibraryActivity,
        root: LinearLayout,
        title: String,
        unitHint: String,
        isNovel: Boolean,
        rows: List<StatsDialogVisualSpec.GroupRow>,
        empty: Boolean,
    ) {
        val card = statsCardContainer(a, StatsDialogVisualSpec.CARD_GAP_DP)
        val dot = View(a).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = UiKit.dp(a, 2).toFloat()
                setColor(ContextCompat.getColor(a, if (isNovel) R.color.info else R.color.accent))
            }
            UiKit.roundedOutline(this, UiKit.dp(a, 2).toFloat())
            if (empty) alpha = StatsDialogVisualSpec.EMPTY_GROUP_ALPHA
        }
        val header = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(dot, LinearLayout.LayoutParams(UiKit.dp(a, 4), UiKit.dp(a, 14)).apply {
            marginEnd = UiKit.dp(a, 8)
        })
        header.addView(UiKit.text(a, title, 15f, UiKit.cTitle(a), true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(UiKit.text(a, unitHint, 11.5f, UiKit.cValue(a)))
        card.addView(header)

        if (empty) {
            card.addView(UiKit.text(a, StatsDialogVisualSpec.emptyGroupHint(isNovel), 12.5f, UiKit.cValue(a)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiKit.dp(a, 8) }
            })
        } else {
            rows.forEachIndexed { index, rowModel ->
                val row = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = UiKit.dp(a, 40)
                    setPadding(0, UiKit.dp(a, 6), 0, UiKit.dp(a, 6))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = if (index == 0) UiKit.dp(a, 4) else 0 }
                }
                row.addView(UiKit.text(a, rowModel.label, 14f, UiKit.cValue(a)).apply {
                    maxLines = 1
                })
                row.addView(UiKit.text(a, rowModel.value, 14f, UiKit.cTitle(a), index == rows.lastIndex).apply {
                    gravity = Gravity.END
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = UiKit.dp(a, 12)
                    }
                })
                card.addView(row)
                if (index < rows.lastIndex) {
                    card.addView(View(a).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(a, 1)
                        )
                        setBackgroundColor(ContextCompat.getColor(a, R.color.divider))
                    })
                }
            }
        }
        root.addView(card)
    }

    /** 单条横向比例色条：用 LinearLayout weight（ratio 与 1-ratio 之和恒为 1）保证宽度比例精确、无匿名子类。 */
    private fun addStatsBarTrack(
        a: LibraryActivity,
        parent: LinearLayout,
        ratio: Float,
        colorRes: Int,
        topMarginDp: Int,
    ) {
        val r = ratio.coerceIn(0f, 1f)
        val trackRadius = UiKit.dp(a, StatsDialogVisualSpec.BAR_TRACK_RADIUS_DP).toFloat()
        val track = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = trackRadius
                setColor(ContextCompat.getColor(a, R.color.sheet_sel))
            }
            UiKit.roundedOutline(this, trackRadius)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(a, 6)
            ).apply { topMargin = UiKit.dp(a, topMarginDp) }
        }
        track.addView(View(a).apply {
            setBackgroundColor(ContextCompat.getColor(a, colorRes))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, r)
        })
        track.addView(View(a).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f - r)
        })
        parent.addView(track)
    }

    private fun clearStats(a: LibraryActivity) {
        val sp = a.getSharedPreferences("comic_reader", android.content.Context.MODE_PRIVATE)
        val edit = sp.edit()
        sp.all.keys.filter { it.startsWith("stat_") }
            .forEach { edit.remove(it) }
        edit.apply()
        Feedback.ok(a, "阅读统计已清零", 20)
    }
}
