package com.dsh.comic

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 阅读设置的**行构件 + 取值文案**层，渲染在 [ReaderPrefsActivity]（独立页面）里。
 *
 * 两级结构（用户反馈"三十来项平铺还是乱"）：主页只列**四个分类入口** +
 * 「作用范围」开关，点进分类才看到具体行。行构件与取值文案全部集中在这里，
 * 避免同一批设置项两处各写一遍；翻译不在此列 —— 那是阅读器工具栏
 * 「翻译本页 / 长按 = 整章翻译」的入口，与阅读行为设置无关。
 *
 * 生效模型：页面里每项改动立即落 Prefs（跨进程重启也生效），同时由页面置
 * 「有变更」标记；阅读器 onResume 消费标记后统一重新应用（见 ReaderPrefsActivity）。
 *
 * 单独/全局：常见做法是「单独（只影响这一本）/ 全局（所有书）」两个 tab。
 * 喵阅的书架是共享偏好为主，实现上「全局」写 Prefs、「单独」写本书记忆表
 * （见 PerBookPrefs）。主页的「作用范围」开关决定写入哪一层。
 */
object ReaderSettings {

    // ---- 模式取值 ----
    const val MODE_PAGE = 0        // 左右翻页（分页）
    const val MODE_VSCROLL = 1     // 纵向连续
    const val MODE_HSCROLL = 2     // 横向连续

    // ---- 分类（两级设置页：主页只列分类，每类一页） ----
    const val CAT_MODE = 0         // 阅读模式与方向
    const val CAT_PICTURE = 1      // 画面与画质
    const val CAT_GESTURE = 2      // 操作与手势
    const val CAT_SCREEN = 3       // 屏幕与系统

    val CATEGORY_TITLES = arrayOf("阅读模式与方向", "画面与画质", "操作与手势", "屏幕与系统")

    fun categoryIcon(cat: Int): Int = when (cat) {
        CAT_MODE -> R.drawable.ic_book
        CAT_PICTURE -> R.drawable.ic_view
        CAT_GESTURE -> R.drawable.ic_check_all
        else -> R.drawable.ic_settings
    }

    /**
     * 分类入口的摘要：主页不点进去就能看到关键取值。
     * 挑的是"最常被改、最能代表该分类状态"的两三项，别塞长句。
     */
    fun categorySummary(ctx: Activity, cat: Int): String = when (cat) {
        CAT_MODE -> "${modeLabel(ctx)} · ${dirLabel(ctx)}"
        CAT_PICTURE -> "${fitLabel(ctx)} · ${resLabel(ctx)}"
        CAT_GESTURE -> tapZoneLabel(ctx)
        else -> "${OrientationLock.label(Prefs.readerOrientation(ctx))} · 调光${dimLabel(ctx)}"
    }

    /**
     * 主页「作用范围」块：本书覆盖开关 + 一句随状态变化的说明。
     *
     * 单独拎出来放主页而不是塞进某个分类：它改变的是**下面所有分类的写入层**
     * （开 = 写 bk_<key>_*，关 = 写全局），放分类里会被误解成"某一类"的设置。
     */
    fun scopeBlock(ctx: Activity, rerender: () -> Unit): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(sectionHeader(ctx, "作用范围"))
        col.addView(rowSwitch(ctx, "本书单独设置（只影响这一本）", Prefs.bookOverrideOn(ctx)) { v ->
            Prefs.setBookOverride(ctx, v)
            rerender()
        })
        // R82 / C-14：可选「首次进书即快照基线」开关（默认关，不改变既有跟随全局的行为）
        col.addView(rowSwitch(ctx, "首次进书自动快照全局设置", Prefs.baselineOnOpen(ctx)) { v ->
            Prefs.setBaselineOnOpen(ctx, v)
            rerender()
        })
        col.addView(TextView(ctx).apply {
            text = if (Prefs.baselineOnOpen(ctx)) {
                "开启：每本书第一次打开时固化当时的全局阅读设置，之后改全局不会回溯影响已快照的书；「恢复默认阅读设置」后重新快照"
            } else {
                "关闭（默认）：所有书跟随全局，可随时手动开启「本书单独设置」"
            }
            setTextColor(UiKit.cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(ctx, 18), 0, dp(ctx, 18), dp(ctx, 6))
        })
        col.addView(TextView(ctx).apply {
            text = if (Prefs.bookOverrideOn(ctx)) {
                "现在改任何设置，都只记在当前这本书上"
            } else {
                "现在改任何设置，对所有书生效（单独调过的书除外）"
            }
            setTextColor(UiKit.cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(ctx, 18), 0, dp(ctx, 18), dp(ctx, 10))
        })
        // R129：两个连续开关行包成一张圆角分组卡；说明小字不带行标记，原样留在卡外下方。
        wrapMarkedRowsInCards(ctx, col)
        return col
    }

    /**
     * 渲染一个分类的全部设置行（ReaderPrefsActivity 的子页内容区）。
     *
     * @param onChanged 任一项变化后回调（页面据此置"有变更"标记）
     * @param rerender 改完任意一项后重绘（值标签要跟着变，不然用户以为没生效）
     */
    internal fun fillCategory(
        ctx: Activity, box: LinearLayout, cat: Int,
        onChanged: () -> Unit, rerender: () -> Unit,
    ) {
        val notify: () -> Unit = { onChanged(); rerender() }
        fun grp(title: String) = box.addView(sectionHeader(ctx, title))

        when (cat) {
            // - ----- ---- 阅读模式与方向 - ----- ----
            CAT_MODE -> {
                grp("模式")
                box.addView(rowChoice(ctx, "阅读模式", modeLabel(ctx), arrayOf(
                    "左右翻页", "纵向连续", "横向连续"
                )) { idx ->
                    Prefs.setContinuous(ctx, idx != MODE_PAGE)
                    // 横向连续 = 连续 + 双页并排（R77 / C-06：布局维度同时落到 pageLayout 并保持旧 dual 同步）
                    Prefs.setDualPage(ctx, idx == MODE_HSCROLL)
                    Prefs.setPageLayout(ctx, if (idx == MODE_HSCROLL) PageLayout.DOUBLE else PageLayout.SINGLE)
                    notify()
                })
                box.addView(rowChoice(ctx, "翻页方向", dirLabel(ctx), arrayOf(
                    "系统默认", "左 → 右", "右 → 左"
                )) { idx ->
                    Prefs.setDirMode(ctx, idx)
                    Prefs.setRtl(ctx, idx == 2)   // 兼容旧字段
                    notify()
                })
                grp("连续滚动")
                // 页间贴合：连续滚动时所有页都按宽度撑高、页页首尾相接（消除页与页之间的黑幕）。
                // 默认开 —— 4 格漫画这类"高宽比不到 2.2"的页，不开就会在页与页之间露出一大段底色。
                box.addView(rowSwitch(ctx, "页间贴合（连续滚动不留黑幕）", Prefs.seamlessScroll(ctx)) { v ->
                    Prefs.setSeamlessScroll(ctx, v); notify()
                })
                // 条漫自动识别：识别到长条内容就切「连续滚动 + 适应宽度」，只对没被用户调过的书生效
                box.addView(rowSwitch(ctx, "自动识别条漫（长条内容）", Prefs.autoWebtoon(ctx)) { v ->
                    Prefs.setAutoWebtoon(ctx, v); notify()
                })
                // 长条两侧留白：连续滚动时左右各留一点，贴边阅读太累
                box.addView(rowChoice(ctx, "长条两侧留白", longStripPadLabel(ctx), LONGSTRIP_PAD_LABELS) { idx ->
                    Prefs.setLongStripPadDp(ctx, LONGSTRIP_PAD_DP[idx])
                    notify()
                })
                // 自动滚动速度（0=关闭）：条漫用它"躺着看"；点阅读器底部的「自动」开始/暂停
                box.addView(rowChoice(ctx, "自动滚动速度", AutoScroll.labelOf(Prefs.autoScrollLevel(ctx)), AutoScroll.LABELS) { idx ->
                    Prefs.setAutoScrollLevel(ctx, idx); notify()
                })
                // R93：自动滚动到章末后自动进入下一章（长条连续阅读少打断）
                box.addView(rowSwitch(ctx, "自动滚动到章末后进入下一章", Prefs.autoScrollNextChapter(ctx)) { v ->
                    Prefs.setAutoScrollNextChapter(ctx, v); notify()
                })
                // R104：分页模式定时自动翻页间隔（参考 Tachiyomi 系阅读器定时翻页；默认关，在阅读器长按菜单开关）
                box.addView(rowChoice(ctx, "自动翻页间隔（左右翻页）", AutoPageTurn.labelOf(Prefs.autoPageTurnLevel(ctx)), AutoPageTurn.LABELS) { idx ->
                    Prefs.setAutoPageTurnLevel(ctx, idx); notify()
                })
                box.addView(TextView(ctx).apply {
                    text = "在阅读器长按页面菜单里开启/关闭，到本章最后一页自动停止（连续滚动请用上方的自动滚动）"
                    setTextColor(UiKit.cValue(ctx))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(ctx, 18), 0, dp(ctx, 18), dp(ctx, 8))
                })
                grp("双页")
                // R77 / C-06：布局维度与阅读模式解耦（单页 / 双页并排 / 自动按屏宽），随本书覆盖生效
                box.addView(rowChoice(ctx, "双页布局", PageLayout.label(Prefs.pageLayout(ctx)), PageLayout.LABELS) { idx ->
                    Prefs.setPageLayout(ctx, idx)
                    // 旧 dual 布尔同步（预设匹配 / 快捷循环仍读它）；AUTO 时以新键为准
                    Prefs.setDualPage(ctx, idx == PageLayout.DOUBLE)
                    notify()
                })
                box.addView(TextView(ctx).apply {
                    val layout = Prefs.pageLayout(ctx)
                    val widthDp = ctx.resources.configuration.screenWidthDp
                    val dual = PageLayout.dualInMode(layout, Prefs.continuous(ctx), widthDp)
                    text = PageLayout.hint(layout, Prefs.continuous(ctx)) +
                        "（当前屏宽 ${widthDp}dp → ${if (dual) "并排两页" else "单页"}）"
                    setTextColor(UiKit.cValue(ctx))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(ctx, 18), 0, dp(ctx, 18), dp(ctx, 8))
                })
                box.addView(rowSwitch(ctx, "双页时封面独占一页", Prefs.dualCoverAlone(ctx)) { v ->
                    Prefs.setDualCoverAlone(ctx, v); notify()
                })
                // 双页交换左右：扫描顺序与阅读方向相反时对调每对的两页；
                // 只影响一屏内的摆放，不改翻页方向（那是「翻页方向」开关的事）
                box.addView(rowSwitch(ctx, "双页时交换左右", Prefs.dualSwap(ctx)) { v ->
                    Prefs.setDualSwap(ctx, v); notify()
                })
            }

            // - ----- ---- 画面与画质 - ----- ----
            CAT_PICTURE -> {
                grp("缩放与裁切")
                box.addView(rowChoice(ctx, "默认适配", fitLabel(ctx), arrayOf(
                    "整页", "适宽", "适高", "原始"
                )) { idx ->
                    Prefs.setFitMode(ctx, idx)
                    notify()
                })
                // 适宽"不裁内容"：页面比屏幕细长时，宽度撑满会把顶部/底部的对话框裁出屏幕。
                // 默认开 = 自动退为完整显示，不用手动拖动也能看全（用户明确要求）。
                box.addView(rowSwitch(ctx, "适宽不裁内容（超出时完整显示）", Prefs.fitWidthNoCrop(ctx)) { v ->
                    Prefs.setFitWidthNoCrop(ctx, v); notify()
                })
                box.addView(rowChoice(ctx, "纵切", sliceLabel(ctx), arrayOf(
                    "不切割", "切 2 段", "切 3 段", "切 4 段"
                )) { idx ->
                    Prefs.setSliceCount(ctx, idx)
                    notify()
                })
                box.addView(rowSwitch(ctx, "宽页拆分（双页扫描图横拆）", Prefs.wideSplit(ctx)) { v ->
                    Prefs.setWideSplit(ctx, v); notify()
                })
                // 宽图自动放大 + 起始位置对齐阅读起点（见 WideZoom 的类注释）。
                // 两者配合才是完整体验：只放大不对齐 → 停在两页接缝上，每次还要自己拖。
                box.addView(rowSwitch(ctx, "宽图自动放大（高度撑满，左右拖动看）", Prefs.autoZoomWide(ctx)) { v ->
                    Prefs.setAutoZoomWide(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "放大从阅读起点开始（而非居中）", Prefs.zoomStartEdge(ctx)) { v ->
                    Prefs.setZoomStartEdge(ctx, v); notify()
                })
                // R76 / C-11 翻页保持缩放：放大后翻页沿用倍率与大致焦点；关掉每页回适配（老行为）。
                box.addView(rowSwitch(ctx, "翻页保持缩放（放大后翻页沿用倍率）", Prefs.keepZoomOnPaging(ctx)) { v ->
                    Prefs.setKeepZoomOnPaging(ctx, v); notify()
                })
                // R87：双击缩放倍率（参考 tachiyomiJ2K / Mihon 档位设置）
                box.addView(rowChoice(ctx, "双击缩放倍率", ZoomTaps.label(Prefs.doubleTapZoomPct(ctx)), arrayOf(
                    "1.5×", "2.0×", "2.5×", "3.0×"
                )) { idx ->
                    Prefs.setDoubleTapZoomPct(ctx, ZoomTaps.STEPS[idx]); notify()
                })
                // R90：翻页淡入动画（参考 tachiyomiJ2K 章节切换过渡）
                box.addView(rowSwitch(ctx, "翻页淡入动画（左右翻页）", Prefs.readerPageFade(ctx)) { v ->
                    Prefs.setReaderPageFade(ctx, v); notify()
                })
                // R91：页码显示百分比（参考 Mihon / tachiyomiJ2K 阅读百分比）
                box.addView(rowSwitch(ctx, "页码显示百分比", Prefs.readerPagePercent(ctx)) { v ->
                    Prefs.setReaderPagePercent(ctx, v); notify()
                })
                // R92：翻页震动反馈（参考 TachiyomiSY / Yokai 阅读器开关清单）
                box.addView(rowSwitch(ctx, "翻页震动反馈（轻触感）", Prefs.readerPageHaptic(ctx)) { v ->
                    Prefs.setReaderPageHaptic(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "自动裁边（白边/黑边）", Prefs.cropBorders(ctx)) { v ->
                    Prefs.setCropBorders(ctx, v); notify()
                })
                grp("清晰度与加载")
                box.addView(rowChoice(ctx, "分辨率", resLabel(ctx), arrayOf(
                    "省流量", "默认", "高清", "原图（不降采样）"
                )) { idx ->
                    Prefs.setResolution(ctx, idx)
                    notify()
                })
                // 画质增强（超分）：修「放大发虚」。只在画面被放得比原图还大时才真正跑（见 SuperRes）
                box.addView(rowChoice(ctx, "画质增强（超分）", superResLabel(ctx), SuperRes.LABELS) { idx ->
                    Prefs.setSuperResLevel(ctx, SuperRes.LEVELS[idx])
                    notify()
                })
                // AI 档触发倍率（A4）：1.5 会把"中度放大"整档页面挡在 AI 档外。
                // 默认 1.2；选了 1.0 最灵敏（也更耗电），1.5 最省电。
                box.addView(rowChoice(
                    ctx, "AI 超分触发倍率", gpuMinGainLabel(ctx), GPU_MIN_GAIN_LABELS
                ) { idx ->
                    Prefs.setGpuMinGainTenths(ctx, GPU_MIN_GAIN_TENTHS[idx])
                    notify()
                })
                // R53 / C-05：锐化强度（0~100%，5% 步进）—— 与档位分键（reader_sharpen_pct）；
                // 0% = 不锐化（省电，直接不跑 USM）；100% = 历史基准强度
                val pctLabels = Array(SuperRes.SHARPEN_PCT_MAX / SuperRes.SHARPEN_PCT_STEP + 1) { i ->
                    val pct = i * SuperRes.SHARPEN_PCT_STEP
                    if (pct == SuperRes.SHARPEN_PCT_DEFAULT) "$pct%（默认）" else "$pct%"
                }
                box.addView(rowSlider(
                    ctx, "锐化强度（0% = 不锐化）", pctLabels,
                    Prefs.sharpenPct(ctx) / SuperRes.SHARPEN_PCT_STEP,
                ) { idx ->
                    Prefs.setSharpenPct(ctx, SuperRes.normalizeSharpenPct(idx * SuperRes.SHARPEN_PCT_STEP))
                    notify()
                })
                // 「预载 N 页」开关已下线：阅读器邻页预取由 PageAdapter 内部跨度控制，
                // 不消费 reader_preload_pages 键（兼容旧值见 Prefs.preloadPages 的注释）。
                // R70 / C-13：图片加载（在线源取图 / 下载）—— 重试次数与请求超时可调；
                // 「预载页数」仍不下线重开。改完就地同步进 RetryPolicy 并重建 HTTP 客户端。
                grp("图片加载（在线源）")
                box.addView(rowChoice(
                    ctx, "下载失败重试次数", imageRetryLabel(ctx), IMAGE_RETRY_LABELS
                ) { idx ->
                    Prefs.setImageRetries(ctx, IMAGE_RETRY_VALUES[idx])
                    SourceEngine.applyImageTuning(ctx)
                    notify()
                })
                box.addView(rowChoice(
                    ctx, "请求超时", imageTimeoutLabel(ctx), IMAGE_TIMEOUT_LABELS
                ) { idx ->
                    Prefs.setImageTimeoutSec(ctx, IMAGE_TIMEOUT_VALUES[idx])
                    SourceEngine.applyImageTuning(ctx)
                    notify()
                })
            }

            // - ----- ---- 操作与手势 - ----- ----
            CAT_GESTURE -> {
                grp("点击翻页")
                box.addView(rowChoice(ctx, "点击翻页区", tapZoneLabel(ctx), TAP_ZONES) { idx ->
                    Prefs.setTapZone(ctx, idx); notify()
                })
                box.addView(rowSwitch(ctx, "点击区左右反转", Prefs.tapInvertH(ctx)) { v ->
                    Prefs.setTapInvertH(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "点击区上下反转", Prefs.tapInvertV(ctx)) { v ->
                    Prefs.setTapInvertV(ctx, v); notify()
                })
                grp("按键与滑动")
                box.addView(rowSwitch(ctx, "音量键翻页", Prefs.volKeyPage(ctx)) { v ->
                    Prefs.setVolKeyPage(ctx, v); notify()
                })
                // 到章末时音量键顺势跳上/下一章（依据 venera#250：按键不易误触，跨章最顺手）
                box.addView(rowSwitch(ctx, "音量键到章末跳章", Prefs.volKeyChapter(ctx)) { v ->
                    Prefs.setVolKeyChapter(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "左缘滑动调亮度", Prefs.slideBrightness(ctx)) { v ->
                    Prefs.setSlideBrightness(ctx, v); notify()
                })
            }

            // - ----- ---- 屏幕与系统 - ----- ----
            else -> {
                grp("方向与工具栏")
                // 屏幕方向锁定：躺着/侧卧看时别让手机跟着重力乱翻（只锁本阅读页，不动系统旋转）
                box.addView(rowChoice(
                    ctx, "屏幕方向",
                    OrientationLock.label(Prefs.readerOrientation(ctx)), ORIENTS
                ) { idx ->
                    Prefs.setReaderOrientation(ctx, idx); notify()
                })
                // 菜单自动收起（残余「菜单隐藏灵敏度」）：工具栏显示后 N 秒自动隐藏，0=不自动收
                box.addView(rowChoice(
                    ctx, "菜单自动收起",
                    MENU_HIDE_LABELS[menuHideIndex(ctx)], MENU_HIDE_LABELS
                ) { idx ->
                    Prefs.setMenuAutoHideSec(ctx, MENU_HIDE_VALUES[idx]); notify()
                })
                grp("显示")
                box.addView(rowSwitch(ctx, "显示状态栏", Prefs.showStatusBar(ctx)) { v ->
                    Prefs.setShowStatusBar(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "显示指示栏", Prefs.showIndicator(ctx)) { v ->
                    Prefs.setShowIndicator(ctx, v); notify()
                })
                grp("阅读信息浮层（沉浸阅读时屏幕一角常驻）")
                box.addView(rowSwitch(ctx, "阅读信息浮层", Prefs.readerInfoEnabled(ctx)) { v ->
                    Prefs.setReaderInfoEnabled(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "浮层显示时钟", Prefs.readerInfoClock(ctx)) { v ->
                    Prefs.setReaderInfoClock(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "浮层显示电量", Prefs.readerInfoBattery(ctx)) { v ->
                    Prefs.setReaderInfoBattery(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "浮层显示章节名", Prefs.readerInfoChapter(ctx)) { v ->
                    Prefs.setReaderInfoChapter(ctx, v); notify()
                })
                box.addView(rowSwitch(ctx, "浮层显示页码", Prefs.readerInfoPage(ctx)) { v ->
                    Prefs.setReaderInfoPage(ctx, v); notify()
                })
                box.addView(rowChoice(
                    ctx, "浮层位置", ReaderInfoSettings.cornerLabel(Prefs.readerInfoCorner(ctx)),
                    ReaderInfoSettings.CORNER_NAMES
                ) { idx -> Prefs.setReaderInfoCorner(ctx, idx); notify() })
                box.addView(rowChoice(
                    ctx, "浮层字号", ReaderInfoSettings.fontLabel(Prefs.readerInfoFontSp(ctx)), INFO_FONTS
                ) { idx ->
                    Prefs.setReaderInfoFontSp(ctx, ReaderInfoSettings.FONT_CHOICES[idx]); notify()
                })
                box.addView(rowChoice(
                    ctx, "浮层描边", ReaderInfoSettings.strokeLabel(Prefs.readerInfoStrokeDp(ctx)), INFO_STROKES
                ) { idx ->
                    Prefs.setReaderInfoStrokeDp(ctx, ReaderInfoSettings.STROKE_CHOICES[idx]); notify()
                })
                box.addView(rowChoice(
                    ctx, "浮层颜色", ReaderInfoSettings.colorLabel(Prefs.readerInfoColor(ctx)),
                    ReaderInfoSettings.COLOR_NAMES
                ) { idx -> Prefs.setReaderInfoColor(ctx, idx); notify() })
                box.addView(rowChoice(
                    ctx, "浮层边距", ReaderInfoSettings.marginLabel(Prefs.readerInfoMarginDp(ctx)), INFO_MARGINS
                ) { idx ->
                    Prefs.setReaderInfoMarginDp(ctx, ReaderInfoSettings.MARGIN_CHOICES[idx]); notify()
                })
                // 原来是 rowSwitch —— 开关只有开/关，**丢掉「跟随系统」(-1) 态**：
                // 读端 `darkMode(ctx) == 1` 在 -1 时显示为「关」，用户一拨就写成 0（强制浅色），
                // 静默把「跟随系统」改掉了；而且这里普遍不调 setDefaultNightMode，界面也不立刻变。
                // 改用三态值行（与 设置页「暗黑模式」同一套语义）：
                // -1 = 跟随系统 / 0 = 关 / 1 = 开，并同步 AppCompatDelegate 让主题立刻生效。
                box.addView(rowChoice(
                    ctx, "暗色阅读背景",
                    DARK_MODE_LABELS.getOrElse(Prefs.darkMode(ctx) + 1) { DARK_MODE_LABELS[0] },
                    DARK_MODE_LABELS,
                ) { idx ->
                    val v = idx - 1                       // 0→-1 跟随系统 / 1→0 关 / 2→1 开
                    Prefs.setDarkMode(ctx, v)
                    androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                        when (v) {
                            1 -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                            0 -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                            else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        }
                    )
                    notify()
                })
                box.addView(rowChoice(ctx, "夜间调光", dimLabel(ctx), DIMS) { idx ->
                    Prefs.setDimLevel(ctx, idx); notify()
                })
                // 屏幕常亮：原来写死常亮、没有开关；默认开保持既有行为
                box.addView(rowSwitch(ctx, "阅读时保持屏幕常亮", Prefs.keepScreenOn(ctx)) { v ->
                    Prefs.setKeepScreenOn(ctx, v); notify()
                })
                grp("墨水屏")
                box.addView(rowChoice(ctx, "墨水屏刷新", einkLabel(ctx), EINKS) { idx ->
                    Prefs.setEinkRefresh(ctx, idx); notify()
                })
                box.addView(rowSwitch(ctx, "墨水屏单色（灰度渲染）", Prefs.einkGray(ctx)) { v ->
                    Prefs.setEinkGray(ctx, v); notify()
                })
            }
        }

        // R129：连续 rowChoice / rowSwitch / rowSlider 各自成组包圆角卡；
        // 小节标题、说明小字与下方占位 View 均未打行标记，原样留在卡片外。
        wrapMarkedRowsInCards(ctx, box)
        box.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 18))
        })
    }

    // ================= 取值映射 =================

    /** 点击翻页区预设（与 ReaderActivity.onPageTap 的 when 分支一一对应）。 */
    private val TAP_ZONES = arrayOf(
        "默认（左中右三分区）",
        "L 形（下半屏翻页）",
        "Kindle 式（外侧 15%）",
        "仅边缘（12%，中间不弹栏）",
        "左右各半",
        "关闭",
        "上下半区（下半屏下一页）",
    )

    fun tapZoneLabel(ctx: Activity) = TAP_ZONES.getOrElse(Prefs.tapZone(ctx)) { TAP_ZONES[0] }

    // R81 / C-12：阅读信息浮层可选项文案（取值与 ReaderInfoSettings 的档位一一对应）
    private val INFO_FONTS = ReaderInfoSettings.FONT_CHOICES.map { "${it}sp" }.toTypedArray()
    private val INFO_STROKES = ReaderInfoSettings.STROKE_CHOICES.map { if (it == 0) "无" else "${it}dp" }.toTypedArray()
    private val INFO_MARGINS = ReaderInfoSettings.MARGIN_CHOICES.map { "${it}dp" }.toTypedArray()

    /** 屏幕方向选项（索引即 [OrientationLock] 的取值）。 */
    private val ORIENTS = arrayOf(
        OrientationLock.label(OrientationLock.FOLLOW),
        OrientationLock.label(OrientationLock.PORTRAIT),
        OrientationLock.label(OrientationLock.LANDSCAPE),
    )

    /** 夜间调光：只压 App 画面，不动系统亮度。internal：阅读器的调节浮层要按档数建滑杆。 */
    internal val DIMS = arrayOf("关", "20%", "35%", "50%", "65%", "80%")

    fun dimLabel(ctx: Activity) = DIMS.getOrElse(Prefs.dimLevel(ctx)) { DIMS[0] }

    /** 墨水屏刷新：每 N 页做一次全屏黑白闪，清掉电纸书残影。 */
    private val EINKS = arrayOf("关", "每 1 页", "每 3 页", "每 5 页", "每 10 页")

    fun einkLabel(ctx: Activity) = EINKS.getOrElse(Prefs.einkRefresh(ctx)) { EINKS[0] }

    fun modeLabel(ctx: Activity): String = when {
        !Prefs.continuous(ctx) -> "左右翻页"
        // R77 / C-06：并排由「页面布局（单页 / 双页 / 自动）」决定，旧 dual 布尔只在未设新键时兜底
        PageLayout.dualInMode(
            Prefs.pageLayout(ctx), true, ctx.resources.configuration.screenWidthDp
        ) -> "横向连续"
        else -> "纵向连续"
    }

    fun dirLabel(ctx: Activity): String = when (Prefs.dirMode(ctx)) {
        1 -> "左 → 右"
        2 -> "右 → 左"
        else -> if (Prefs.rtl(ctx)) "右 → 左" else "系统默认"
    }

    internal val FIT = arrayOf("整页", "适宽", "适高", "原始")
    fun fitLabel(ctx: Activity) = FIT.getOrElse(Prefs.fitMode(ctx)) { "整页" }

    internal val SLICE = arrayOf("不切割", "切 2 段", "切 3 段", "切 4 段")
    fun sliceLabel(ctx: Activity) = SLICE.getOrElse(Prefs.sliceCount(ctx)) { "不切割" }

    internal val RES = arrayOf("省流量", "默认", "高清", "原图")
    fun resLabel(ctx: Activity) = RES.getOrElse(Prefs.resolution(ctx)) { "默认" }

    /** R70 / C-13：图片下载重试次数（额外重试，不含首次）。0 = 不重试；默认 2（总计 3 次尝试）。 */
    private val IMAGE_RETRY_VALUES = intArrayOf(0, 1, 2, 3, 4)
    private val IMAGE_RETRY_LABELS = arrayOf("不重试", "1 次", "2 次（默认）", "3 次", "4 次")

    fun imageRetryLabel(ctx: Activity): String {
        val cur = Prefs.imageRetries(ctx)
        val i = IMAGE_RETRY_VALUES.indexOf(cur)
        return if (i >= 0) IMAGE_RETRY_LABELS[i] else "$cur 次"
    }

    /** R70 / C-13：图片请求超时（基准秒数：连接 = 基准，读取 = 2×，整通 = 4×）。默认 15 秒 = 旧口径 15s/30s/60s。 */
    private val IMAGE_TIMEOUT_VALUES = intArrayOf(5, 10, 15, 20, 30, 60)
    private val IMAGE_TIMEOUT_LABELS = arrayOf("5 秒", "10 秒", "15 秒（默认）", "20 秒", "30 秒", "60 秒")

    fun imageTimeoutLabel(ctx: Activity): String {
        val cur = Prefs.imageTimeoutSec(ctx)
        val i = IMAGE_TIMEOUT_VALUES.indexOf(cur)
        return if (i >= 0) IMAGE_TIMEOUT_LABELS[i] else "$cur 秒"
    }

    /**
     * 暗黑模式三态文案（与 设置页 `Pages.DARK_LABELS` 同一套）。
     * 下标 = `Prefs.darkMode` 的值 + 1（-1 跟随系统 / 0 关 / 1 开）。
     */
    internal val DARK_MODE_LABELS = arrayOf("跟随系统", "关", "开")

    /**
     * 超分档位的当前值文案。
     *
     * 选了 GPU 档但本机不支持时要说清楚 —— 否则用户会以为"开了没效果"。
     * 用**非阻塞**的 [Anime4kGl.isSupportedCached]：UI 线程不能去等 GL 初始化。
     * 返回 null（还没探测过）时按"可用"显示，别误导。
     */
    fun superResLabel(ctx: Activity): String {
        val lv = Prefs.superResLevel(ctx)
        val base = SuperRes.labelOf(lv)
        return if (SuperRes.isGpuLevel(lv) && Anime4kGl.isSupportedCached() == false) {
            "$base（本机不可用，自动用增强）"
        } else base
    }

    /** AI 档触发倍率选项（十分之一整数 ↔ 文案，与 Prefs.setGpuMinGainTenths 对应）。 */
    private val GPU_MIN_GAIN_TENTHS = intArrayOf(10, 12, 15)
    private val GPU_MIN_GAIN_LABELS = arrayOf("1.0×（最灵敏）", "1.2×（默认）", "1.5×（最省电）")

    fun gpuMinGainLabel(ctx: Activity): String {
        val cur = Prefs.gpuMinGainTenths(ctx)
        val i = GPU_MIN_GAIN_TENTHS.indexOf(cur)
        return if (i >= 0) GPU_MIN_GAIN_LABELS[i] else "%.1f×".format(cur / 10f)
    }

    /** 长条两侧留白档位（dp ↔ 文案，与 Prefs.setLongStripPadDp 对应）。 */
    private val LONGSTRIP_PAD_DP = intArrayOf(0, 8, 16, 24)
    private val LONGSTRIP_PAD_LABELS = arrayOf("不留", "8 dp", "16 dp", "24 dp")

    fun longStripPadLabel(ctx: Activity): String {
        val cur = Prefs.longStripPadDp(ctx)
        val i = LONGSTRIP_PAD_DP.indexOf(cur)
        return if (i >= 0) LONGSTRIP_PAD_LABELS[i] else "$cur dp"
    }

    /** 菜单自动收起档位（秒 ↔ 文案）；0 = 不自动收（保持旧行为）。 */
    private val MENU_HIDE_VALUES = intArrayOf(0, 2, 4, 8)
    private val MENU_HIDE_LABELS = arrayOf("不自动收", "2 秒", "4 秒", "8 秒")

    private fun menuHideIndex(ctx: Activity): Int =
        MENU_HIDE_VALUES.indexOf(Prefs.menuAutoHideSec(ctx)).coerceAtLeast(0)

    // ================= 构件 =================

    private fun sectionHeader(ctx: Activity, text: String): View = TextView(ctx).apply {
        this.text = text
        setTextColor(UiKit.cValue(ctx))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(
            dp(ctx, ReaderVisualSpec.SECTION_HEADER_H_PAD_DP), dp(ctx, 12),
            dp(ctx, ReaderVisualSpec.SECTION_HEADER_H_PAD_DP), dp(ctx, 6)
        )
    }

    /** 行标记：只给 rowChoice / rowSwitch / rowSlider 根 View 打，说明小字 / 标题 / 占位 View 不打。 */
    private fun View.markSettingRow(): View = apply { setTag(R.id.reader_row_item_tag, true) }

    /** 独立使用时的实底 + 涟漪行底；包进圆角组卡后由 [UiKit.styleCardRow] 换成纯涟漪底让卡底透出。 */
    private fun rowItemBackground(ctx: Activity): android.graphics.drawable.Drawable {
        val tv = TypedValue()
        val ripple = if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) {
            runCatching { ContextCompat.getDrawable(ctx, tv.resourceId) }.getOrNull()
        } else {
            null
        }
        return if (ripple != null) {
            android.graphics.drawable.LayerDrawable(arrayOf(ColorDrawable(UiKit.cRow(ctx)), ripple))
        } else {
            ColorDrawable(UiKit.cRow(ctx))
        }
    }

    /**
     * R129：把 [box] 直接子级里连续打了 `reader_row_item_tag` 的设置行段包进 `bg_card_round` 圆角卡。
     *
     * 分组边界完全交给纯函数 [ReaderVisualSpec.groupRuns]：遇 `sectionHeader`、说明小字
     * TextView、尾部占位 View 等任何非标记 View 就结束当前分组，说明文字与设置行绝不混进同一张卡。
     * 卡内行间补左缩进 18dp 的 1dp `divider` 细线，末行不画线；圆角卡 `clipToOutline` 裁剪、下方留 8dp 间距。
     */
    private fun wrapMarkedRowsInCards(ctx: Activity, box: LinearLayout) {
        val children = (0 until box.childCount).map { box.getChildAt(it) }
        val flags = children.map { it.getTag(R.id.reader_row_item_tag) == true }
        val runs = ReaderVisualSpec.groupRuns(flags)
        if (runs.isEmpty()) return
        val runByStart = runs.associateBy { it.first }
        box.removeAllViews()
        var i = 0
        while (i < children.size) {
            val run = runByStart[i]
            if (run == null) {
                box.addView(children[i])
                i++
            } else {
                val card = UiKit.cardGroupContainer(
                    ctx,
                    marginHDp = ReaderVisualSpec.GROUP_CARD_MARGIN_H_DP,
                    bottomMarginDp = ReaderVisualSpec.GROUP_CARD_BOTTOM_MARGIN_DP,
                )
                val count = run.count()
                for (r in run) {
                    val row = children[r]
                    UiKit.styleCardRow(row)
                    card.addView(row)
                    if (ReaderVisualSpec.hasDividerAfter(r - run.first, count)) {
                        UiKit.addCardDivider(card, marginStartDp = ReaderVisualSpec.GROUP_DIVIDER_MARGIN_START_DP)
                    }
                }
                box.addView(card)
                i = run.last + 1
            }
        }
    }

    /** 「标题 —— 当前值」行，点击弹出单选列表 */
    private fun rowChoice(
        ctx: Activity, title: String, curValue: String,
        options: Array<String>, onPick: (Int) -> Unit
    ): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, ReaderVisualSpec.ROW_MIN_H_DP)
            setPadding(dp(ctx, 18), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            isClickable = true
            background = rowItemBackground(ctx)
            markSettingRow()
            setOnClickListener {
                val cur = options.indexOf(curValue).coerceAtLeast(0)
                android.app.AlertDialog.Builder(ctx)
                    .setTitle(title)
                    .setSingleChoiceItems(options, cur) { d, which ->
                        d.dismiss()
                        onPick(which)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        row.contentDescription = LibraryA11y.rowDescription(title, curValue)
        row.addView(TextView(ctx).apply {
            text = title
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(ctx).apply {
            text = curValue
            setTextColor(UiKit.cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.END
            maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.42f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(ctx, ReaderVisualSpec.ROW_VALUE_MARGIN_START_DP) }
        })
        return row
    }

    /**
     * R53 / C-05：滑杆行（0..labels.size-1 离散档）。拖动即回调 [onChange]（值标签同步刷新），
     * 松手不改写别的状态 —— 设置页由调用方落 Prefs 并置脏标记。
     */
    private fun rowSlider(
        ctx: Activity, title: String, labels: Array<String>, progress: Int, onChange: (Int) -> Unit
    ): View {
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
            background = rowItemBackground(ctx)
            markSettingRow()
        }
        val valueTv = TextView(ctx).apply {
            text = labels.getOrElse(progress) { labels.first() }
            setTextColor(UiKit.cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(ctx, ReaderVisualSpec.ROW_VALUE_MARGIN_START_DP) }
        }
        col.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(ctx).apply {
                text = title
                setTextColor(UiKit.cTitle(ctx))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(valueTv)
        })
        val sb = android.widget.SeekBar(ctx).apply {
            max = labels.size - 1
            this.progress = progress.coerceIn(0, labels.size - 1)
        }
        sb.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: android.widget.SeekBar?, v: Int, fromUser: Boolean) {
                valueTv.text = labels.getOrElse(v) { labels.first() }
                if (fromUser) onChange(v)
            }
            override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(s: android.widget.SeekBar?) {}
        })
        col.addView(sb)
        return col
    }

    /** 开关行；点整行或开关都能切 */
    private fun rowSwitch(ctx: Activity, title: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, ReaderVisualSpec.ROW_MIN_H_DP)
            setPadding(dp(ctx, 18), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            isClickable = true
            background = rowItemBackground(ctx)
            markSettingRow()
        }
        row.addView(TextView(ctx).apply {
            text = title
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val sw = UiKit.tintSwitch(ctx, androidx.appcompat.widget.SwitchCompat(ctx).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        row.addView(sw)
        row.setOnClickListener { sw.isChecked = !sw.isChecked }
        return row
    }

    private fun dp(ctx: Activity, v: Int): Int = UiKit.dp(ctx, v)
}
