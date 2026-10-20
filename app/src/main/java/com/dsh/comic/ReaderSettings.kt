package com.dsh.comic

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 阅读器设置面板（仿皮皮猫那套底部抽屉）。
 *
 * 用法：`ReaderSettings.show(activity) { changed -> ... }`
 * 面板从底部弹入，点空白/点「完成」关闭；任何一个开关发生变化都会回调 changed()，
 * 由宿主（ReaderActivity）重新读取 Prefs 并应用。
 *
 * 单独/全局：皮皮猫那套是「单独（只影响这一本）/ 全局（所有书）」两个 tab。
 * 喵阅的书架是共享偏好为主，实现上「全局」写 Prefs、「单独」写本书记忆表
 * （见 PerBookPrefs），切换 tab 时重绘面板。当前默认落在「全局」。
 */
object ReaderSettings {

    // ---- 模式取值 ----
    const val MODE_PAGE = 0        // 左右翻页（分页）
    const val MODE_VSCROLL = 1     // 纵向连续
    const val MODE_HSCROLL = 2     // 横向连续

    /** 打开设置抽屉。changed 在任一设置变化后调用（用于即时应用） */
    fun show(activity: Activity, onChanged: (() -> Unit)? = null) {
        val root = FrameLayout(activity)
        root.setBackgroundColor(Color.parseColor("#99000000"))
        root.isClickable = true
        root.setOnClickListener { (root.parent as? ViewGroup)?.removeView(root) }

        val sheet = buildSheet(activity, onChanged) {
            (root.parent as? ViewGroup)?.removeView(root)
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM }
        root.addView(sheet, lp)
        sheet.setOnClickListener { /* 吞掉点击，不穿透到遮罩 */ }

        activity.addContentView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun buildSheet(activity: Activity, onChanged: (() -> Unit)?, close: () -> Unit): View {
        val ctx = activity
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = topRounded(ContextCompat.getColor(ctx, R.color.bg_row), ctx)
        }

        // ---- 顶部：标题 + 完成 ----
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 18), dp(ctx, 14), dp(ctx, 12), dp(ctx, 8))
        }
        head.addView(TextView(ctx).apply {
            text = "阅读设置"
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(TextView(ctx).apply {
            text = "完成"
            setTextColor(ContextCompat.getColor(ctx, R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
            isClickable = true
            setOnClickListener { close() }
        })
        col.addView(head)

        // ---- 内容（可滚，项目多时也装得下）----
        val scroll = ScrollView(ctx)
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            // 最多占屏幕 62%，保证在「阅读中」弹出时仍能看到上面的页面
            (ctx.resources.displayMetrics.heightPixels * 0.62f).toInt()
        ))

        fun rerender() {
            box.removeAllViews()
            fill(ctx, box, onChanged) { rerender() }
        }
        rerender()

        return col
    }

    // ================= 面板内容 =================

    /**
     * @param rerender 改完任意一项后重绘面板（值标签要跟着变，不然用户以为没生效）
     */
    private fun fill(ctx: Activity, box: LinearLayout, onChanged: (() -> Unit)?, rerender: () -> Unit) {
        val notify: () -> Unit = { onChanged?.invoke(); rerender() }

        // ---------- 模式 ----------
        box.addView(sectionHeader(ctx, "模式"))
        box.addView(rowChoice(ctx, "阅读模式", modeLabel(ctx), arrayOf(
            "左右翻页", "纵向连续", "横向连续"
        )) { idx ->
            Prefs.setContinuous(ctx, idx != MODE_PAGE)
            // 横向连续 = 连续 + 双页并排
            Prefs.setDualPage(ctx, idx == MODE_HSCROLL)
            notify()
        })

        // ---------- 方向 ----------
        box.addView(sectionHeader(ctx, "方向"))
        box.addView(rowChoice(ctx, "翻页方向", dirLabel(ctx), arrayOf(
            "系统默认", "左 → 右", "右 → 左"
        )) { idx ->
            Prefs.setDirMode(ctx, idx)
            Prefs.setRtl(ctx, idx == 2)   // 兼容旧字段
            notify()
        })

        // ---------- 画面 ----------
        box.addView(sectionHeader(ctx, "画面"))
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
        // P1-10：宽图自动放大 + 起始位置对齐阅读起点（见 WideZoom 的类注释）。
        // 两者配合才是完整体验：只放大不对齐 → 停在两页接缝上，每次还要自己拖。
        box.addView(rowSwitch(ctx, "宽图自动放大（高度撑满，左右拖动看）", Prefs.autoZoomWide(ctx)) { v ->
            Prefs.setAutoZoomWide(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "放大从阅读起点开始（而非居中）", Prefs.zoomStartEdge(ctx)) { v ->
            Prefs.setZoomStartEdge(ctx, v); notify()
        })
        box.addView(rowChoice(ctx, "预载", preloadLabel(ctx), arrayOf(
            "关", "预加载 1 页", "预加载 3 页", "预加载 5 页", "预加载 10 页"
        )) { idx ->
            Prefs.setPreloadPages(ctx, PRELOADS[idx])
            notify()
        })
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
        // AI 档触发倍率（A4）：1.5 会把"中度放大"整档页面挡在 AI 档外（09 文档 §1.2①）。
        // 默认 1.2；选了 1.0 最灵敏（也更耗电），1.5 最省电。
        box.addView(rowChoice(
            ctx, "AI 超分触发倍率", gpuMinGainLabel(ctx), GPU_MIN_GAIN_LABELS
        ) { idx ->
            Prefs.setGpuMinGainTenths(ctx, GPU_MIN_GAIN_TENTHS[idx])
            notify()
        })

        // ---------- 本书覆盖 ----------
        box.addView(sectionHeader(ctx, "作用范围"))
        box.addView(rowSwitch(ctx, "本书单独设置（覆盖全局）", Prefs.bookOverrideOn(ctx)) { v ->
            Prefs.setBookOverride(ctx, v); notify()
        })

        // ---------- 开关 ----------
        box.addView(sectionHeader(ctx, "开关"))
        box.addView(rowChoice(ctx, "点击翻页区", tapZoneLabel(ctx), TAP_ZONES) { idx ->
            Prefs.setTapZone(ctx, idx); notify()
        })
        box.addView(rowSwitch(ctx, "点击区左右反转", Prefs.tapInvertH(ctx)) { v ->
            Prefs.setTapInvertH(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "点击区上下反转", Prefs.tapInvertV(ctx)) { v ->
            Prefs.setTapInvertV(ctx, v); notify()
        })
        // 菜单自动收起（P0-7 残余「菜单隐藏灵敏度」）：工具栏显示后 N 秒自动隐藏，0=不自动收
        box.addView(rowChoice(
            ctx, "菜单自动收起",
            MENU_HIDE_LABELS[menuHideIndex(ctx)], MENU_HIDE_LABELS
        ) { idx ->
            Prefs.setMenuAutoHideSec(ctx, MENU_HIDE_VALUES[idx]); notify()
        })
        // 屏幕方向锁定：躺着/侧卧看时别让手机跟着重力乱翻（只锁本阅读页，不动系统旋转）
        box.addView(rowChoice(
            ctx, "屏幕方向",
            OrientationLock.label(Prefs.readerOrientation(ctx)), ORIENTS
        ) { idx ->
            Prefs.setReaderOrientation(ctx, idx); notify()
        })
        box.addView(rowChoice(ctx, "夜间调光", dimLabel(ctx), DIMS) { idx ->
            Prefs.setDimLevel(ctx, idx); notify()
        })
        box.addView(rowChoice(ctx, "墨水屏刷新", einkLabel(ctx), EINKS) { idx ->
            Prefs.setEinkRefresh(ctx, idx); notify()
        })
        box.addView(rowSwitch(ctx, "墨水屏单色（灰度渲染）", Prefs.einkGray(ctx)) { v ->
            Prefs.setEinkGray(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "双页时封面独占一页", Prefs.dualCoverAlone(ctx)) { v ->
            Prefs.setDualCoverAlone(ctx, v); notify()
        })
        // 双页交换左右（P0-2）：扫描顺序与阅读方向相反时对调每对的两页；
        // 只影响一屏内的摆放，不改翻页方向（那是「阅读方向」开关的事）
        box.addView(rowSwitch(ctx, "双页时交换左右", Prefs.dualSwap(ctx)) { v ->
            Prefs.setDualSwap(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "自动裁边（白边/黑边）", Prefs.cropBorders(ctx)) { v ->
            Prefs.setCropBorders(ctx, v); notify()
        })
        // 自动滚动速度（0=关闭）：条漫用它"躺着看"；点阅读器底部的「自动」开始/暂停
        box.addView(rowChoice(ctx, "自动滚动速度", AutoScroll.labelOf(Prefs.autoScrollLevel(ctx)), AutoScroll.LABELS) { idx ->
            Prefs.setAutoScrollLevel(ctx, idx); notify()
        })
        // 页间贴合：连续滚动时所有页都按宽度撑高、页页首尾相接（消除页与页之间的黑幕）。
        // 默认开 —— 4 格漫画这类"高宽比不到 2.2"的页，不开就会在页与页之间露出一大段底色。
        box.addView(rowSwitch(ctx, "页间贴合（连续滚动不留黑幕）", Prefs.seamlessScroll(ctx)) { v ->
            Prefs.setSeamlessScroll(ctx, v); notify()
        })
        // 条漫自动识别：识别到长条内容就切「连续滚动 + 适应宽度」，只对没被用户调过的书生效
        box.addView(rowSwitch(ctx, "自动识别条漫（长条内容）", Prefs.autoWebtoon(ctx)) { v ->
            Prefs.setAutoWebtoon(ctx, v); notify()
        })
        // 长条两侧留白（P0-7③）：连续滚动时左右各留一点，贴边阅读太累
        box.addView(rowChoice(ctx, "长条两侧留白", longStripPadLabel(ctx), LONGSTRIP_PAD_LABELS) { idx ->
            Prefs.setLongStripPadDp(ctx, LONGSTRIP_PAD_DP[idx])
            notify()
        })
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
        // 屏幕常亮（P0-7①）：原来写死常亮、没有开关；默认开保持既有行为
        box.addView(rowSwitch(ctx, "阅读时保持屏幕常亮", Prefs.keepScreenOn(ctx)) { v ->
            Prefs.setKeepScreenOn(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "显示状态栏", Prefs.showStatusBar(ctx)) { v ->
            Prefs.setShowStatusBar(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "显示指示栏", Prefs.showIndicator(ctx)) { v ->
            Prefs.setShowIndicator(ctx, v); notify()
        })
        // ★ 2026-10-11：原来是 rowSwitch —— 开关只有开/关，**丢掉「跟随系统」(-1) 态**：
        //   读端 `darkMode(ctx) == 1` 在 -1 时显示为「关」，用户一拨就写成 0（强制浅色），
        //   静默把「跟随系统」改掉了；而且这里普遍不调 setDefaultNightMode，界面也不立刻变。
        //   改用三态值行（与 设置页「暗黑模式」同一套语义）：
        //   -1 = 跟随系统 / 0 = 关 / 1 = 开，并同步 AppCompatDelegate 让主题立刻生效。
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

        box.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 18))
        })
    }

    // ================= 取值映射 =================

    private val PRELOADS = intArrayOf(0, 1, 3, 5, 10)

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

    /** 屏幕方向选项（索引即 [OrientationLock] 的取值）。 */
    private val ORIENTS = arrayOf(
        OrientationLock.label(OrientationLock.FOLLOW),
        OrientationLock.label(OrientationLock.PORTRAIT),
        OrientationLock.label(OrientationLock.LANDSCAPE),
    )

    /** 夜间调光：只压 App 画面，不动系统亮度。 */
    private val DIMS = arrayOf("关", "20%", "35%", "50%", "65%", "80%")

    fun dimLabel(ctx: Activity) = DIMS.getOrElse(Prefs.dimLevel(ctx)) { DIMS[0] }

    /** 墨水屏刷新：每 N 页做一次全屏黑白闪，清掉电纸书残影。 */
    private val EINKS = arrayOf("关", "每 1 页", "每 3 页", "每 5 页", "每 10 页")

    fun einkLabel(ctx: Activity) = EINKS.getOrElse(Prefs.einkRefresh(ctx)) { EINKS[0] }

    fun modeLabel(ctx: Activity): String = when {
        !Prefs.continuous(ctx) -> "左右翻页"
        Prefs.dualPage(ctx) -> "横向连续"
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

    fun preloadLabel(ctx: Activity): String {
        val p = Prefs.preloadPages(ctx)
        return if (p <= 0) "关" else "预加载 $p 页"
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(ctx, 18), dp(ctx, 14), dp(ctx, 18), dp(ctx, 4))
    }

    /** 「标题 —— 当前值 >」行，点击弹出单选列表 */
    private fun rowChoice(
        ctx: Activity, title: String, curValue: String,
        options: Array<String>, onPick: (Int) -> Unit
    ): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 18), 0, dp(ctx, 14), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52))
            isClickable = true
            val tv = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            background = ContextCompat.getDrawable(ctx, tv.resourceId)
                ?: ColorDrawable(UiKit.cRow(ctx))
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
        row.addView(TextView(ctx).apply {
            text = title
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(ctx).apply {
            text = curValue
            setTextColor(UiKit.cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        return row
    }

    /** 开关行；点整行或开关都能切 */
    private fun rowSwitch(ctx: Activity, title: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 18), 0, dp(ctx, 14), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52))
            isClickable = true
            val tv = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            background = ContextCompat.getDrawable(ctx, tv.resourceId)
                ?: ColorDrawable(UiKit.cRow(ctx))
        }
        row.addView(TextView(ctx).apply {
            text = title
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val sw = androidx.appcompat.widget.SwitchCompat(ctx).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        }
        row.addView(sw)
        row.setOnClickListener { sw.isChecked = !sw.isChecked }
        return row
    }

    private fun topRounded(color: Int, ctx: Activity): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadii = floatArrayOf(
            dp(ctx, 18).toFloat(), dp(ctx, 18).toFloat(),
            dp(ctx, 18).toFloat(), dp(ctx, 18).toFloat(),
            0f, 0f, 0f, 0f
        )
    }

    private fun dp(ctx: Activity, v: Int): Int = UiKit.dp(ctx, v)
}
