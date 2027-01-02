package com.dsh.comic

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

/**
 * 卡片式列表构件：白底行 + 左侧图标 + 标题 + 右侧（值 / 开关 / 箭头），
 * 组与组之间用浅灰间隔条分开。
 *
 * ⚠️ 颜色一律从资源取（`values/colors.xml` + `values-night/colors.xml`），
 * 否则暗黑模式下文字会看不见。
 */
object UiKit {

    fun cTitle(ctx: Context) = ContextCompat.getColor(ctx, R.color.text_title)
    fun cValue(ctx: Context) = ContextCompat.getColor(ctx, R.color.text_value)
    fun cPage(ctx: Context) = ContextCompat.getColor(ctx, R.color.bg_page)
    fun cRow(ctx: Context) = ContextCompat.getColor(ctx, R.color.bg_row)
    fun cIcon(ctx: Context) = ContextCompat.getColor(ctx, R.color.icon_tint)

    /**
     * 菜单/对话框内容的底部避让：边到边（沉浸）窗口下，AlertDialog 的最后
     * 一两项会被手势条盖住、又滚不到（长按菜单实测）。在 show 之后对
     * 内容视图补一次 navigationBars 高度的底 padding。
     *
     * （真机 P0）：`show` 返回时对话框还没走第一次布局，
     * `view.rootWindowInsets` 是 **null**；而
     * `WindowInsetsCompat.toWindowInsetsCompat(null)` 内部是
     * `Preconditions.checkNotNull` → **直接 NPE**。
     * 表现：**长按书架上任何一本书 100% 崩**（栈：padBottom ← showBookMenu ←
     * LibraryAdapter.onLongClick）。三处调用点（书架长按菜单、已保存搜索、
     * 阅读器目录菜单）全踩同一个坑。
     *
     * 修法：insets 还取不到就等第一次布局完成再补，补一次即摘监听。
     * 不能简单 `?: return` —— 那样对话框底部仍然会被手势条盖住。
     */
    fun padBottom(view: View?, ctx: Context) {
        view ?: return
        if (view.rootWindowInsets != null) {
            applyPadBottom(view, ctx)
            return
        }
        val vto = view.viewTreeObserver ?: return
        vto.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                view.viewTreeObserver.removeOnGlobalLayoutListener(this)
                applyPadBottom(view, ctx)
            }
        })
    }

    /** [padBottom] 的实际动作；insets 仍取不到时安静返回（视图已脱离窗口）。 */
    private fun applyPadBottom(view: View, ctx: Context) {
        val raw = view.rootWindowInsets ?: return
        val insets = androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(raw)
        val bottom = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
        view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom + bottom + dp(ctx, 10))
    }

    fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    /**
     * 低内存设备判定（R8 弱机自适应）。
     *
     * 用的是系统的 `ActivityManager.isLowRamDevice`——这正是 LMK 会不会盯上我们的
     * 同一个信号，别自己拿 `totalMem` 阈值重新发明一套。取不到服务时按 false（普通机）。
     */
    fun isLowRam(ctx: Context): Boolean = runCatching {
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice
    }.getOrDefault(false)

    /** 组之间的浅灰间隔（默认 12dp，UI P1 / v0.13.462：原 10dp 不在 spacing token 档位上） */
    fun gap(ctx: Context, heightDp: Int = 12): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, heightDp)
        )
        setBackgroundColor(cPage(ctx))
    }

    /** 组标题（小灰字） */
    /**
     * 组标题（小灰字）。
     *
     * 原来 12sp 常规体，日间 #9C9490 / 夜间 #9A908A，
     * 日夜都要凑近看才认得出这是分组。提到 13sp + 加粗 + 字距 0.04，
     * 跟正文行标题（16sp 常规）拉开层级、跟 [pageHeader]（20sp 加粗）也不混淆。
     *
     * UI P1（v0.13.462）：颜色从 `text_value`（日间 #9C9490 在 #FAF7F3 上约 2.7:1，
     * 达不到 13sp 正文 4.5:1）改用 `text_title`；层级靠字号 + 加粗 + 字距区分，
     * 不再靠「灰到看不清」。
     */
    fun groupTitle(ctx: Context, text: String): View = TextView(ctx).apply {
        this.text = text
        setTextColor(cTitle(ctx))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, Typeface.BOLD)
        letterSpacing = 0.04f
        setPadding(dp(ctx, 18), dp(ctx, 14), dp(ctx, 18), dp(ctx, 6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    /**
     * 页面标题（真机）。
     *
     * ## 为什么需要
     * 设置页和缓存页原来一进来第一行就是 12sp 灰字的 [groupTitle]（「阅读偏好」）
     * **紧贴状态栏** —— 页面没有视觉起点，分组标题和页面名混在同一层级，
     * 用户看不出"这是设置页的顶"。
     *
     * ## 与 groupTitle 的分工（两层，别混用）
     * - `pageHeader` = 「你在哪个页面」，20sp 加粗 + title 色，整页只放一个
     * - `groupTitle` = 「下面这几行属于哪一组」，12sp + value 色，可重复
     *
     * ## 为什么底色用 bg_page 而不是 bg_row
     * 它不是一行可点的设置，底色跟页面一致才不会看着像「一行没有图标和箭头的怪设置」。
     *
     * ## 调用点
     * `Pages.buildSettings` / `buildCache` 开头。别的页面若也要页头请统一走这里，
     * 别自己拼 TextView —— 字号/间距不一致比没有页头更难看。
     */
    fun pageHeader(ctx: Context, text: String, sub: String? = null): View =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cPage(ctx))
            // 顶部 18dp：离状态栏留出呼吸；底部 8dp 紧接第一个分组标题
            setPadding(dp(ctx, 18), dp(ctx, 18), dp(ctx, 18), dp(ctx, 8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(ctx).apply {
                this.text = text
                setTextColor(cTitle(ctx))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, Typeface.BOLD)
            })
            if (!sub.isNullOrEmpty()) {
                addView(TextView(ctx).apply {
                    this.text = sub
                    setTextColor(cValue(ctx))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(0, dp(ctx, 3), 0, 0)
                })
            }
        }

    /**
     * 一行设置的底。
     *
     * 原来是写死 `dp(56)` 高。右侧 value 一长（「默认测试 Token（建议换成自己的）」
     * 「清掉某本书的色板，下次上色重建」），标题列 weight=1 被挤到只剩几个字宽，
     * 于是「翻译 API Token」竖着折成三行、整行被撑破 —— 夜间真机截图里很明显。
     * 改成「不低于 56dp」：单行时高度与以前完全一致，长文案才有地方折。
     */
    private fun baseRow(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(ctx, 18), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        // 单行行高下限 56dp（token `row_height`）；带副标题的行在 [rowSwitchSub] 里抬到 64dp
        minimumHeight = ctx.resources.getDimensionPixelSize(R.dimen.row_height)
        isClickable = true
        setTag(R.id.tag_uikit_base_row, BASE_ROW_MARK)
        val tv = TypedValue()
        ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        // 原来这里直接挂 selectableItemBackground（涟漪），
        // 行本体是**透明的**，铺在 bg_page 上 —— 日间 #FAF7F3 上根本看不出行边界
        // （夜间碰巧能看出，是因为 bg_row 与 bg_page 差了一档）。
        // 本文件头注释写的「白底行 + 浅灰间隔条」在实现里从没存在过。
        // 现在改用三层卡片底：实底 bg_row + 行底 1dp divider + 涟漪在最上（见 bg_row_card.xml）。
        // 组与组之间仍由 [gap]（bg_page 色的间隔条）负责，天然分开。
        background = runCatching { ContextCompat.getDrawable(ctx, R.drawable.bg_row_card) }
            .getOrNull() ?: ColorDrawable(cRow(ctx))
    }

    private fun icon(ctx: Context, res: Int): ImageView = ImageView(ctx).apply {
        setImageResource(res)
        setColorFilter(cIcon(ctx))
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 22), dp(ctx, 22))
        // 无障碍：行前导图标是装饰 —— 行的可读内容在 title/value 里，
        // TalkBack 聚焦图标只会念出"未加标签的图片"，纯噪音。
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * 行标题：单行、可省略。
     *
     * 标题是「这一行是什么」，必须一眼读完 —— 宁可末尾省略号，也不能竖着折成三行。
     * 折行的代价在真机上很难看：行高被撑破，跟上下行错位。
     */
    private fun title(ctx: Context, text: String, weight: Float = 1f): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(cTitle(ctx))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        // weight > 0：横向行里占满剩余宽度（常规用法）
        // weight = 0：塞进垂直列里（带副标题的行），此时不能要 weight，否则列宽会塌成 0
        layoutParams = if (weight > 0f) {
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
                .apply { marginStart = dp(ctx, 16) }
        } else {
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    /**
     * 右侧当前值：最多两行，且不超过半屏宽。
     *
     * 不给上限的话，value 会按 wrap_content 一路吃满，把标题挤到没有宽度。
     */
    private fun value(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(cValue(ctx))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.END
        val w = ctx.resources.displayMetrics.widthPixels
        maxWidth = (w * 0.5f).toInt()
    }

    private fun chevron(ctx: Context): ImageView = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_chevron)
        setColorFilter(cValue(ctx))
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)).apply { marginStart = dp(ctx, 6) }
        // 装饰性箭头：行本身已带 contentDescription，别再让 TalkBack 念「未加标签的图片」。
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * 把开关染成项目色板（真机）。
     *
     * ## 为什么需要
     * `SwitchCompat` 不设 tint 时用的是 Material 默认派生色，跟这套暖色板对不上。
     * 夜间实测**关态滑块是纯白圆点**，压在暖炭黑底上比珊瑚橘强调色还刺眼。
     *
     * ## 为什么用 selector 而不是固定色
     * 开关状态是**动态**的：整行点击会 `sw.isChecked = !sw.isChecked`，
     * 写死一个色值会让开/关两态同色。`res/color/switch_thumb.xml` +
     * `switch_track.xml` 各自是 ColorStateList，日夜两套色板都在资源里，
     * 这里不硬编码（见本文件头「颜色一律从资源取」的约束）。
     *
     * ## 调用点（全项目 7 处裸 SwitchCompat，别漏）
     * `UiKit.rowSwitch` / `rowSwitchSub`、`Pages.kt` 三处内联开关、
     * `ReaderSettings.kt` 阅读器设置、`OnlineActivity.kt` 书源列表行。
     * 新增开关请一律走这里，否则新开关又会变回白圆点。
     */
    fun tintSwitch(ctx: Context, sw: SwitchCompat): SwitchCompat = sw.apply {
        thumbTintList = ContextCompat.getColorStateList(ctx, R.color.switch_thumb)
        trackTintList = ContextCompat.getColorStateList(ctx, R.color.switch_track)
    }

    /** 带开关的行；点击整行或开关都能切换 */
    fun rowSwitch(ctx: Context, iconRes: Int, text: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = baseRow(ctx)
        row.addView(icon(ctx, iconRes))
        row.addView(title(ctx, text))
        val sw = tintSwitch(ctx, SwitchCompat(ctx).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        row.addView(sw)
        row.setOnClickListener { sw.isChecked = !sw.isChecked }
        return row
    }

    /**
     * 带副标题的开关行。
     *
     * 返回 `(整行, 副标题 TextView)` —— 调用方拿副标题去更新动态文案（进度、状态）。
     *
     * ## 为什么不复用 [rowValue] 的右侧 value
     * `value` 的 `maxWidth` 是半屏、`maxLines=2`，而进度文案是
     * 「正在处理 12/200 页，已存 9 页（还有 3 本排队）」这种长度 ——
     * 塞右侧会把标题挤成省略号。副标题占的是标题列，宽度够、还能折两行。
     */
    fun rowSwitchSub(
        ctx: Context,
        iconRes: Int,
        text: String,
        sub: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
    ): Pair<View, TextView> {
        val row = baseRow(ctx)
        // 带副标题的行：下限抬到 64dp（token `row_height_sub`，UI P1 / v0.13.462）
        row.minimumHeight = ctx.resources.getDimensionPixelSize(R.dimen.row_height_sub)
        row.addView(icon(ctx, iconRes))
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(ctx, 16) }
        }
        col.addView(title(ctx, text, weight = 0f))
        val subTv = TextView(ctx).apply {
            this.text = sub
            setTextColor(cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(ctx, 2), 0, 0)
        }
        col.addView(subTv)
        row.addView(col)
        val sw = tintSwitch(ctx, SwitchCompat(ctx).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        row.addView(sw)
        row.setOnClickListener { sw.isChecked = !sw.isChecked }
        return row to subTv
    }

    /** 右侧显示当前值，可点击 */
    fun rowValue(ctx: Context, iconRes: Int, text: String, value: String, onClick: () -> Unit): View {
        val row = baseRow(ctx)
        row.addView(icon(ctx, iconRes))
        row.addView(title(ctx, text))
        row.addView(value(ctx, value))
        row.contentDescription = LibraryA11y.rowDescription(text, value)
        row.setOnClickListener { onClick() }
        return row
    }

    /** 右侧带箭头，进入子页 */
    fun rowChevron(ctx: Context, iconRes: Int, text: String, value: String? = null, onClick: () -> Unit): View =
        rowChevronPair(ctx, iconRes, text, value, onClick).first

    /**
     * 同 [rowChevron]，但把右侧 value 那个 `TextView` 一起返回。
     *
     * 给「值要后台算出来」的行用（目录遍历、逐本 stat 这类）：先摆一个「计算中…」，
     * 算完再回填。**不能**在主线程算 —— 设置页每次切页都会重建，
     * 把几千次 `stat` 压在 `onCreate`/`switchTab` 的路径上就是肉眼可见的顿。
     */
    fun rowChevronPair(
        ctx: Context,
        iconRes: Int,
        text: String,
        value: String? = null,
        onClick: () -> Unit,
    ): Pair<View, TextView> {
        val row = baseRow(ctx)
        row.addView(icon(ctx, iconRes))
        row.addView(title(ctx, text))
        val v = value(ctx, value.orEmpty())
        // 保持原行为：没有值就**不加**这个 TextView（空串虽不占宽，但会多一个子 View）
        if (!value.isNullOrEmpty()) row.addView(v)
        row.addView(chevron(ctx))
        row.contentDescription = LibraryA11y.rowDescription(text, value)
        row.setOnClickListener { onClick() }
        return row to v
    }

    /** 纯动作行（无箭头无开关） */
    fun rowAction(ctx: Context, iconRes: Int, text: String, value: String? = null, onClick: () -> Unit): View =
        rowActionPair(ctx, iconRes, text, value, onClick).first

    /** 同 [rowAction]，但把右侧 value 那个 `TextView` 一起返回（理由见 [rowChevronPair]）。 */
    /**
     * 带图标的动作行，返回 `(整行, 右侧副标题)`。
     *
     * 返回类型从 `Pair<View, TextView>` 收窄成 `Pair<LinearLayout, TextView>`。
     * 原因：调用方（云端配置列表的就地刷新）要 `getChildAt(0/1)` 去改图标和标题，
     * 而 `View` 上没有 `getChildAt` —— 上一版就是在这里编译不过（写完没编译过）。
     * [baseRow] 本来就返回 `LinearLayout`，收窄类型对其它调用方无影响。
     */
    fun rowActionPair(
        ctx: Context,
        iconRes: Int,
        text: String,
        value: String? = null,
        onClick: () -> Unit,
    ): Pair<LinearLayout, TextView> {
        val row = baseRow(ctx)
        row.addView(icon(ctx, iconRes))
        row.addView(title(ctx, text))
        val v = value(ctx, value.orEmpty())
        if (!value.isNullOrEmpty()) row.addView(v)
        row.contentDescription = LibraryA11y.rowDescription(text, value)
        row.setOnClickListener { onClick() }
        return row to v
    }

    /**
     * 信息卡（来源卡片 / 搜索结果卡 / RSS 源卡 / 空态信息卡）。
     *
     * R122：原来是 `setBackgroundColor(cRow(ctx))` 直角白块 —— 铺在日间暖米白 bg_page(#FAF7F3)
     * 上没有圆角也没有轮廓线，夜间同样生硬。改用 `bg_card_round`（`radius_card` 16dp 圆角 +
     * `bg_card` 底 + `hairline` 1dp 细描边），日夜都能看出完整卡片边界；拿不到 drawable 时退回原实底。
     */
    fun card(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = runCatching { ContextCompat.getDrawable(ctx, R.drawable.bg_card_round) }
            .getOrNull() ?: ColorDrawable(cRow(ctx))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = dp(ctx, 12); rightMargin = dp(ctx, 12)
            topMargin = dp(ctx, 8); bottomMargin = dp(ctx, 8)
        }
        setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
    }

    private val BASE_ROW_MARK = Any()

    /** 行内涟漪背景（组卡内行用）：只留按压涟漪，实底交给外层 `bg_card_round` 卡片。 */
    private fun rowRippleBackground(ctx: Context): android.graphics.drawable.Drawable? {
        val tv = TypedValue()
        return if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) {
            runCatching { ContextCompat.getDrawable(ctx, tv.resourceId) }.getOrNull()
        } else {
            null
        }
    }

    /**
     * R125：设置 / 选项分组用的圆角容器（`bg_card_round` 16dp 圆角细描边 + 圆角轮廓裁剪）。
     *
     * 子行溢出部分会被 `clipToOutline` 裁进圆角里，首末行带色底也不会顶破卡片圆角；
     * 普通 LinearLayout + 外部轮廓监听，不匿名子类化任何 Android View（规避 lint AppCompatCustomView）。
     */
    fun cardGroupContainer(
        ctx: Context,
        marginHDp: Int = SettingsVisualSpec.GROUP_CARD_MARGIN_H_DP,
        bottomMarginDp: Int = 0,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = runCatching { ContextCompat.getDrawable(ctx, R.drawable.bg_card_round) }
            .getOrNull() ?: ColorDrawable(cRow(ctx))
        roundedOutline(this, ctx.resources.getDimension(R.dimen.radius_card))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = dp(ctx, marginHDp.coerceAtLeast(0))
            rightMargin = dp(ctx, marginHDp.coerceAtLeast(0))
            bottomMargin = dp(ctx, bottomMarginDp.coerceAtLeast(0))
        }
    }

    /** 把已有行改造成圆角分组内的行：透明涟漪底、上下左右外边距清零（行高 minimumHeight 不变）。 */
    fun styleCardRow(row: View) {
        val ctx = row.context
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        row.background = rowRippleBackground(ctx) ?: ColorDrawable(cRow(ctx))
    }

    /** 往圆角分组容器追加一条 1dp `divider` 分隔线（默认左缩进对齐标题文字起点、右缩进对齐行右内边距）。 */
    fun addCardDivider(
        card: LinearLayout,
        marginStartDp: Int = SettingsVisualSpec.dividerInsetStartDp(),
    ) {
        val ctx = card.context
        card.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, SettingsVisualSpec.GROUP_DIVIDER_H_DP)
            ).apply {
                marginStart = dp(ctx, marginStartDp.coerceAtLeast(0))
                marginEnd = dp(ctx, SettingsVisualSpec.GROUP_DIVIDER_MARGIN_END_DP)
            }
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.divider))
        })
    }

    /**
     * R125 设置页分组收口：把 `box` 直接子级里连续的 `baseRow` 行段各自包进一个圆角卡。
     *
     * - 组标题 `groupTitle`、组间 `gap`、页头 `pageHeader` 等非行元素原样留在原位：
     *   组间仍走原「gap + 标题上留白」大层级，不破坏既有间距契约；
     * - 只处理顶层行：调用后行被移进卡片子容器，再调一次没有顶层标记行会直接返回（幂等）；
     * - `box.removeAllViews()` 整页重建路径不受影响（每次重建会重新构建行再调本函数）。
     */
    fun groupRowsInCards(box: LinearLayout) {
        val children = (0 until box.childCount).map { box.getChildAt(it) }
        val kinds = children.map {
            if (it.getTag(R.id.tag_uikit_base_row) === BASE_ROW_MARK) SettingsVisualSpec.KIND_ROW
            else SettingsVisualSpec.KIND_OTHER
        }
        val runs = SettingsVisualSpec.groupRuns(kinds)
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
                val card = cardGroupContainer(box.context)
                val count = run.count()
                for (r in run) {
                    val row = children[r]
                    styleCardRow(row)
                    card.addView(row)
                    if (SettingsVisualSpec.hasDividerAfter(r - run.first, count)) {
                        addCardDivider(card)
                    }
                }
                box.addView(card)
                i = run.last + 1
            }
        }
    }

    /** 弹窗选项数据：标签、可选左侧图标与选中态（选中项显示浅珊瑚底 + 行尾 ✓）。 */
    data class OptionRowData(val label: String, val iconRes: Int = 0, val selected: Boolean = false)

    /**
     * R126：弹窗选项列表（替代裸 `setItems`），外层带 `ScrollView` 防长列表顶出屏幕。
     *
     * 内部一张 `bg_card_round` 16dp 圆角卡（`cardGroupContainer`，圆角轮廓裁剪），
     * 每行 ≥48dp、图标 + 15.5sp 标签；选中行 `accent_soft` 底 + `accent_deep` 加粗 + ✓，
     * 相邻未选中行之间画缩进 1dp 分隔线（选中色带上下不画线）。点击回调拿到原下标，
     * 由调用方决定先 dismiss 还是先执行动作；底部手势条避让由调用方 show 后调 [padBottom]。
     * 全部用普通 LinearLayout/TextView/ImageView，不匿名子类化 Android View。
     */
    fun optionCardView(
        ctx: Context,
        options: List<OptionRowData>,
        onSelect: (Int) -> Unit,
    ): View {
        val card = cardGroupContainer(ctx, marginHDp = 0, bottomMarginDp = 0)
        val accentSoft = ContextCompat.getColor(ctx, R.color.accent_soft)
        val accentDeep = ContextCompat.getColor(ctx, R.color.accent_deep)
        options.forEachIndexed { index, opt ->
            val selected = opt.selected
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ctx, MenuVisualSpec.MENU_OPTION_MIN_H_DP)
                setPadding(
                    dp(ctx, MenuVisualSpec.MENU_OPTION_H_PAD_DP),
                    dp(ctx, MenuVisualSpec.MENU_OPTION_V_PAD_DP),
                    dp(ctx, MenuVisualSpec.MENU_OPTION_H_PAD_DP),
                    dp(ctx, MenuVisualSpec.MENU_OPTION_V_PAD_DP),
                )
            }
            styleCardRow(row)
            if (selected) row.setBackgroundColor(accentSoft)
            row.isSelected = selected
            row.contentDescription = MenuVisualSpec.optionContentDescription(opt.label, selected)
            if (opt.iconRes != 0) {
                row.addView(ImageView(ctx).apply {
                    setImageResource(opt.iconRes)
                    setColorFilter(if (selected) accentDeep else cIcon(ctx))
                    layoutParams = LinearLayout.LayoutParams(
                        dp(ctx, MenuVisualSpec.MENU_ICON_DP), dp(ctx, MenuVisualSpec.MENU_ICON_DP)
                    ).apply { marginEnd = dp(ctx, MenuVisualSpec.MENU_ICON_MARGIN_END_DP) }
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            }
            row.addView(TextView(ctx).apply {
                text = opt.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, MenuVisualSpec.MENU_TEXT_SP)
                setTextColor(if (selected) accentDeep else cTitle(ctx))
                if (selected) setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            if (selected) {
                row.addView(TextView(ctx).apply {
                    text = "✓"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, MenuVisualSpec.MENU_CHECK_SP)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(accentDeep)
                    setPadding(dp(ctx, 8), 0, 0, 0)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            }
            row.setOnClickListener { onSelect(index) }
            Feedback.pressEffect(row)
            card.addView(row)
            if (SettingsVisualSpec.hasDividerAfter(index, options.size) &&
                MenuVisualSpec.showOptionDivider(selected, options[index + 1].selected)
            ) {
                addCardDivider(
                    card,
                    MenuVisualSpec.optionDividerInsetStartDp(opt.iconRes != 0),
                )
            }
        }
        val padded = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(ctx, MenuVisualSpec.MENU_CARD_H_PAD_DP), 0,
                dp(ctx, MenuVisualSpec.MENU_CARD_H_PAD_DP), dp(ctx, MenuVisualSpec.MENU_CARD_BOTTOM_PAD_DP),
            )
            addView(card)
        }
        return android.widget.ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            addView(padded)
        }
    }

    fun text(ctx: Context, s: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    /**
     * 空状态 / 错误状态卡片：大圆形图标 + 标题 + 说明 + 可选主按钮。
     * 用在「还没有内容」「加载失败」这类地方，比空荡荡一片更能告诉用户下一步做什么。
     *
     * UI P1（v0.13.462）两处收口：
     * 1. `moreText`：说明超过 2 行时收口（maxLines=2 + 省略号），多余的收进
     *    「了解更多」展开区（再点收起）。空书架原来把「支持格式 + 模型清单 + 云端配置」
     *    三句全堆在首屏，13sp 灰字一大段。
     * 2. 次级动作：原来是无底无边的 14sp 文字链接，可点区域只有一行字高；
     *    改成描边按钮（MaterialButton outlined，高 48dp = `touch_min`）。
     */
    fun stateCard(
        ctx: Context,
        iconRes: Int,
        title: String,
        desc: String,
        actionText: String? = null,
        actionIcon: Int = 0,
        // 2026-12-19：可选的次级动作（如空书架上的「看示例漫画」），放在主按钮下方。
        // v0.13.458：上下留白可调。空书架卡片带翻译说明会变高，竖屏会被底栏挤掉次级按钮；
        // 保留默认 44dp 不改其它空态。
        verticalPaddingDp: Int = 44,
        secondaryText: String? = null,
        onSecondary: (() -> Unit)? = null,
        // v0.13.462（UI P1）：说明超出 2 行的部分，点击「了解更多」展开。默认 null = 不折叠。
        moreText: String? = null,
        // ⚠⚠ onAction 必须保持在**最后一个参数** ⚠⚠
        // 全仓 12 处调用（书架 NOT_FOUND / FAILED / FILTERED、发现流、在线书源、网络来源…）
        // 用「6 个位置参数 + 尾随 lambda」传主按钮回调，Kotlin 的尾随 lambda 永远绑到最后一个
        // 形参。ff98f98 把 secondaryText / onSecondary 追加到 onAction 后面，结果所有尾随
        // lambda 静默改绑到 onSecondary —— secondaryText 是 null，按钮整块不渲染、回调永不触发：
        // 空态主按钮从 2026-12-19 起一直没出现过（v0.13.462 编译期发现并修复，
        // 回归测试见 UiKitStateCardTest.trailingLambdaBindsToOnAction）。
        onAction: (() -> Unit)? = null,
    ): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(ctx, 30), dp(ctx, verticalPaddingDp), dp(ctx, 30), dp(ctx, verticalPaddingDp))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val circle = FrameLayout(ctx).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(ContextCompat.getColor(ctx, R.color.accent_soft))
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 76), dp(ctx, 76))
        }
        circle.addView(ImageView(ctx).apply {
            setImageResource(iconRes)
            setColorFilter(ContextCompat.getColor(ctx, R.color.accent))
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 34), dp(ctx, 34))
                .apply { gravity = Gravity.CENTER }
            // 装饰图标：标题/说明紧跟在后，别让 TalkBack 多念一个"未加标签的图片"
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        wrap.addView(circle)

        wrap.addView(text(ctx, title, 17f, cTitle(ctx), true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(ctx, 18), 0, 0)
        })
        val collapsible = !moreText.isNullOrEmpty()
        val descTv = text(ctx, desc, 13f, cValue(ctx)).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(ctx, 5).toFloat(), 1f)
            setPadding(dp(ctx, 8), dp(ctx, 9), dp(ctx, 8), 0)
            if (collapsible) {
                maxLines = DESC_COLLAPSED_LINES
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
        }
        wrap.addView(descTv)
        if (collapsible) {
            var expanded = false
            val toggle = text(ctx, MORE_TEXT, 14f, ContextCompat.getColor(ctx, R.color.accent), true).apply {
                gravity = Gravity.CENTER
                // 触控目标 ≥ 48dp（原来纯文字链接只有一行字高）
                minimumHeight = dp(ctx, 48)
                setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0)
                setOnClickListener {
                    expanded = !expanded
                    descTv.text = if (expanded) desc + "\n" + moreText else desc
                    descTv.maxLines = if (expanded) Int.MAX_VALUE else DESC_COLLAPSED_LINES
                    descTv.ellipsize = if (expanded) null else android.text.TextUtils.TruncateAt.END
                    text = if (expanded) LESS_TEXT else MORE_TEXT
                }
            }
            Feedback.pressEffect(toggle)
            wrap.addView(toggle)
        }

        if (!actionText.isNullOrEmpty() && onAction != null) {
            val btn = com.google.android.material.button.MaterialButton(ctx).apply {
                text = actionText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(ctx, 26), 0, dp(ctx, 26), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(ctx, 46)
                ).apply { topMargin = dp(ctx, 24) }
                if (actionIcon != 0) {
                    setIconResource(actionIcon)
                    iconTint = android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.on_accent)
                    )
                    iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
                    iconPadding = dp(ctx, 8)
                }
                setOnClickListener { onAction() }
            }
            Feedback.pressEffect(btn)
            wrap.addView(btn)
        }
        if (!secondaryText.isNullOrEmpty() && onSecondary != null) {
            // 描边按钮（UI P1 / v0.13.462）：原来是纯文字链接，可点区域只有文字行高。
            val btn = com.google.android.material.button.MaterialButton(
                ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = secondaryText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(ctx, 24), 0, dp(ctx, 24), 0)
                setTextColor(ContextCompat.getColor(ctx, R.color.accent))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(ctx, 48)
                ).apply { topMargin = dp(ctx, 12) }
                setOnClickListener { onSecondary() }
            }
            Feedback.pressEffect(btn)
            wrap.addView(btn)
        }
        return wrap
    }

    /** 空态说明折叠时的行数上限（见 [stateCard] 的 moreText）。 */
    const val DESC_COLLAPSED_LINES = 2

    /** 「了解更多」展开按钮文案 */
    const val MORE_TEXT = "了解更多"

    /** 展开后的收起按钮文案 */
    const val LESS_TEXT = "收起"

    /**
     * 给图片/小封面视图裁出圆角（ViewOutlineProvider + clipToOutline，minSdk 24 原生支持，
     * 不引第三方圆角图库）。圆角 px 值建议取 `R.dimen.radius_cover` 等设计 token。
     */
    fun roundedOutline(v: View, radiusPx: Float) {
        v.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        v.clipToOutline = true
    }

    /** 给任意可点控件加「按下缩小」反馈 */
    fun pressable(v: View): View {
        Feedback.pressEffect(v)
        return v
    }
}
