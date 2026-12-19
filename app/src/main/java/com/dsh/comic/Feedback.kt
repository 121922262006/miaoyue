package com.dsh.comic

import android.animation.ObjectAnimator
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 统一反馈层：底部提示条 + 全屏加载遮罩。
 *
 * 相比裸 Toast：
 * - 有图标与语义色（成功绿 / 失败红 / 警告黄 / 信息蓝），一眼能分辨结果
 * - 有进场/退场动画，不打断操作
 * - 加载遮罩能挡住误触，并显示「正在做什么」，避免用户重复点击
 */
object Feedback {

    enum class Kind { OK, ERR, WARN, INFO }

    private const val TAG_BAR = "feedback_bar"
    private const val TAG_LOADING = "feedback_loading"

    private fun root(a: Activity): ViewGroup? =
        a.findViewById<ViewGroup>(android.R.id.content)

    private fun dp(a: Activity, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), a.resources.displayMetrics).toInt()

    private fun colorOf(a: Activity, kind: Kind): Int = ContextCompat.getColor(
        a, when (kind) {
            Kind.OK -> R.color.ok
            Kind.ERR -> R.color.err
            Kind.WARN -> R.color.warn
            Kind.INFO -> R.color.info
        }
    )

    private fun iconOf(kind: Kind): Int = when (kind) {
        Kind.OK -> R.drawable.ic_ok
        Kind.ERR -> R.drawable.ic_warn
        Kind.WARN -> R.drawable.ic_warn
        Kind.INFO -> R.drawable.ic_info
    }

    fun ok(a: Activity, msg: String, bottomMarginDp: Int = 24) = show(a, msg, Kind.OK, bottomMarginDp)
    fun err(a: Activity, msg: String, bottomMarginDp: Int = 24) = show(a, msg, Kind.ERR, bottomMarginDp)
    fun warn(a: Activity, msg: String, bottomMarginDp: Int = 24) = show(a, msg, Kind.WARN, bottomMarginDp)
    fun info(a: Activity, msg: String, bottomMarginDp: Int = 24, onClick: (() -> Unit)? = null) =
        show(a, msg, Kind.INFO, bottomMarginDp, onClick)

    /**
     * 底部提示条。
     * @param bottomMarginDp 距底部距离；有底部导航的页面传大一点，免得盖住导航
     * @param onClick 可点提示（如「有新版本，点此查看」）：点条本身触发并立即收起；
     *   给了回调时停留时间从 2.2s 放宽到 5s，否则用户还没反应过来就没了。
     */
    fun show(
        a: Activity,
        msg: String,
        kind: Kind = Kind.INFO,
        bottomMarginDp: Int = 24,
        onClick: (() -> Unit)? = null,
    ) {
        val host = root(a) ?: return
        host.findViewWithTag<View>(TAG_BAR)?.let { host.removeView(it) }

        val bar = LinearLayout(a).apply {
            tag = TAG_BAR
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(a, 16), dp(a, 12), dp(a, 20), dp(a, 12))
            background = GradientDrawable().apply {
                cornerRadius = dp(a, 16).toFloat()
                setColor(colorOf(a, kind))
            }
            elevation = dp(a, 6).toFloat()
        }
        bar.addView(ImageView(a).apply {
            setImageResource(iconOf(kind))
            setColorFilter(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(a, 20), dp(a, 20)).apply { marginEnd = dp(a, 10) }
            // 装饰图标：消息文本就在旁边，别给 TalkBack 多念一个"未加标签的图片"
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        bar.addView(TextView(a).apply {
            text = msg
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 3
        })

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            leftMargin = dp(a, 16); rightMargin = dp(a, 16)
            bottomMargin = dp(a, bottomMarginDp)
        }
        host.addView(bar, lp)
        bar.startAnimation(AnimationUtils.loadAnimation(a, R.anim.toast_in))

        if (onClick != null) {
            bar.isClickable = true
            bar.setOnClickListener {
                if (bar.parent === host) host.removeView(bar)
                onClick()
            }
        }
        bar.postDelayed({
            if (bar.parent === host) {
                bar.startAnimation(AnimationUtils.loadAnimation(a, R.anim.toast_out))
                bar.postDelayed({ if (bar.parent === host) host.removeView(bar) }, 220)
            }
        }, if (onClick != null) 5000L else 2200L)
    }

    // ================= 加载遮罩 =================

    class Loading internal constructor(
        private val a: Activity, private val overlay: View, private val label: TextView
    ) {
        fun setText(msg: String) { label.text = msg }
        fun dismiss() {
            if (overlay.parent == null) return
            overlay.animate().alpha(0f).setDuration(160).withEndAction {
                (overlay.parent as? ViewGroup)?.removeView(overlay)
            }.start()
        }
    }

    /** 全屏加载遮罩：挡住误触 + 说明正在做什么 */
    fun loading(a: Activity, msg: String = "处理中…"): Loading {
        root(a)?.findViewWithTag<View>(TAG_LOADING)?.let { (it.parent as? ViewGroup)?.removeView(it) }

        val host = root(a) ?: return Loading(a, View(a), TextView(a))
        val overlay = FrameLayout(a).apply {
            tag = TAG_LOADING
            setBackgroundColor(0x66000000)
            isClickable = true          // 吃掉点击，防止重复触发
            isFocusable = true
        }
        val card = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(a, 26), dp(a, 22), dp(a, 26), dp(a, 22))
            background = GradientDrawable().apply {
                cornerRadius = dp(a, 18).toFloat()
                setColor(ContextCompat.getColor(a, R.color.bg_row))
            }
            elevation = dp(a, 8).toFloat()
        }
        card.addView(ProgressBar(a).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(a, R.color.accent)
            )
        })
        val label = TextView(a).apply {
            text = msg
            setTextColor(ContextCompat.getColor(a, R.color.text_title))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(a, 12), 0, 0)
        }
        card.addView(label)

        overlay.addView(card, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER })

        host.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(180).start()
        return Loading(a, overlay, label)
    }

    // ================= 小动画工具 =================

    /** 收起软键盘（清空搜索框后顺手收掉，别让它挡着书架） */
    fun hideKeyboard(a: Activity) {
        runCatching {
            val imm = a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            val v = a.currentFocus ?: return@runCatching
            imm.hideSoftInputFromWindow(v.windowToken, 0)
            v.clearFocus()
        }
    }

    /**
     * 按压缩放反馈：手指按下缩到 0.97，抬起弹回。
     *
     * **幂等**。这个方法在三个 RecyclerView 的 `onBindViewHolder` 里被
     * 逐格调用（`LibraryAdapter` / `FeedActivity` / `RemoteActivity`），而它内部是
     * `setOnTouchListener { ... }` —— 每次 bind 都 new 一个 lambda 再塞进去，
     * 效果却完全一样（滚动时纯属制造垃圾，一屏 6 格 × 每帧若干次重绑）。
     * 用 `setTag(id, sentinel)` 记住"装过了"，第二次直接返回。
     *
     * ⚠ 用 `setTag(int, Object)` 而不是 `setTag(Object)`：后者会和业务自己用的
     * `view.tag` 撞车（`LibraryAdapter` 就把 `comic.key` 存在 `cover.tag` 上）。
     */
    fun pressEffect(v: View) {
        if (v.getTag(R.id.tag_press_effect) != null) return
        v.setTag(R.id.tag_press_effect, PRESS_INSTALLED)
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN ->
                    view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
    }

    /** "已经装过按压反馈"的标记（共享同一个实例，避免每次 `setTag(true)` 装箱） */
    private val PRESS_INSTALLED = Any()

    /** 页签切换的横向位移量（dp）：短到看不出是"滑动"，但方向能读出来。 */
    const val TAB_SLIDE_DP = 14

    /**
     * 内容切换：淡入 + 轻微位移。
     *
     * [slideX] 是**带符号**的横向入场位移：
     * - 页签切换传 [TAB_SLIDE_DP] / [-TAB_SLIDE_DP]（往右切从右侧进、往左切从左侧进）；
     * - 列表项入场传 0（默认）—— 纵向列表横向动会跟滚动方向打架。
     *
     * 改：原来是 `fromRight: Boolean`，只有 true 才横移、false 一律 0，
     * 于是「往左切」没有位移、「往右切」有，不对称。改成带符号的 dp 值之后两个方向
     * 都能表达，默认值 0 仍然保住列表项不横滑。
     *
     * [liftY] 纵向入场位移（页签 6dp / 列表项 10dp）。
     */
    fun swapIn(v: View, slideX: Int = 0, liftY: Int = 10) {
        v.animate().cancel()
        v.alpha = 0f
        v.translationY = dp2(v, liftY)
        v.translationX = dp2(v, slideX)
        v.animate().alpha(1f).translationX(0f).translationY(0f).setDuration(220).start()
    }

    /** 强调一下某个控件（比如刚被点中的图标） */
    fun bump(v: View) {
        ObjectAnimator.ofFloat(v, "scaleX", 1f, 1.18f, 1f).setDuration(220).start()
        ObjectAnimator.ofFloat(v, "scaleY", 1f, 1.18f, 1f).setDuration(220).start()
    }

    private fun dp2(v: View, d: Int): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, d.toFloat(), v.resources.displayMetrics)
}
