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
        box.addView(rowChoice(ctx, "纵切", sliceLabel(ctx), arrayOf(
            "不切割", "切 2 段", "切 3 段", "切 4 段"
        )) { idx ->
            Prefs.setSliceCount(ctx, idx)
            notify()
        })
        box.addView(rowSwitch(ctx, "宽页拆分（双页扫描图横拆）", Prefs.wideSplit(ctx)) { v ->
            Prefs.setWideSplit(ctx, v); notify()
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
        box.addView(rowSwitch(ctx, "自动裁边（白边/黑边）", Prefs.cropBorders(ctx)) { v ->
            Prefs.setCropBorders(ctx, v); notify()
        })
        // 自动滚动速度（0=关闭）：条漫用它"躺着看"；点阅读器底部的「自动」开始/暂停
        box.addView(rowChoice(ctx, "自动滚动速度", AutoScroll.labelOf(Prefs.autoScrollLevel(ctx)), AutoScroll.LABELS) { idx ->
            Prefs.setAutoScrollLevel(ctx, idx); notify()
        })
        // 条漫自动识别：识别到长条内容就切「连续滚动 + 适应宽度」，只对没被用户调过的书生效
        box.addView(rowSwitch(ctx, "自动识别条漫（长条内容）", Prefs.autoWebtoon(ctx)) { v ->
            Prefs.setAutoWebtoon(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "音量键翻页", Prefs.volKeyPage(ctx)) { v ->
            Prefs.setVolKeyPage(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "左缘滑动调亮度", Prefs.slideBrightness(ctx)) { v ->
            Prefs.setSlideBrightness(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "显示状态栏", Prefs.showStatusBar(ctx)) { v ->
            Prefs.setShowStatusBar(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "显示指示栏", Prefs.showIndicator(ctx)) { v ->
            Prefs.setShowIndicator(ctx, v); notify()
        })
        box.addView(rowSwitch(ctx, "暗色阅读背景", Prefs.darkMode(ctx) == 1) { v ->
            Prefs.setDarkMode(ctx, if (v) 1 else 0); notify()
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
    )

    fun tapZoneLabel(ctx: Activity) = TAP_ZONES.getOrElse(Prefs.tapZone(ctx)) { TAP_ZONES[0] }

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

    private val FIT = arrayOf("整页", "适宽", "适高", "原始")
    fun fitLabel(ctx: Activity) = FIT.getOrElse(Prefs.fitMode(ctx)) { "整页" }

    private val SLICE = arrayOf("不切割", "切 2 段", "切 3 段", "切 4 段")
    fun sliceLabel(ctx: Activity) = SLICE.getOrElse(Prefs.sliceCount(ctx)) { "不切割" }

    private val RES = arrayOf("省流量", "默认", "高清", "原图")
    fun resLabel(ctx: Activity) = RES.getOrElse(Prefs.resolution(ctx)) { "默认" }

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
