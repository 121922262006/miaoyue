package com.dsh.comic

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * R81 / C-12：阅读信息浮层视图（纯展示，不拦截触摸）。
 *
 * 一个竖向 LinearLayout：每分钟条目一个 TextView，等宽粗体 + 阴影描边，
 * 颜色 / 字号 / 描边按 [ReaderInfoConfig] 应用。加到阅读页的 FrameLayout 内容根上，
 * 位置由调用方通过 FrameLayout.LayoutParams 的 gravity + margin 控制。
 */
class ReaderInfoOverlayView(context: Context) : LinearLayout(context) {

    init {
        orientation = VERTICAL
        gravity = Gravity.START
        isClickable = false
        isFocusable = false
        isLongClickable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        // 叠在漫画页上：不能吃触摸事件，也不能把下面的点按区挡住
        setOnTouchListener { _, _ -> false }
    }

    /**
     * 绑定配置与文案：按行重建 TextView，并应用字号 / 颜色 / 描边。
     *
     * @param lineSpacingDp 行间距（dp）
     */
    fun bind(
        cfg: ReaderInfoConfig,
        lines: List<String>,
        density: Float,
        lineSpacingDp: Float = 2f,
    ) {
        val c = cfg.normalized()
        removeAllViews()
        if (lines.isEmpty()) return
        val color = c.colorArgb()
        val strokePx = c.strokeDp * density
        val outline = ReaderInfoSettings.outlineColor(color)
        val gapPx = (lineSpacingDp * density).toInt().coerceAtLeast(0)
        for (i in lines.indices) {
            val tv = TextView(context).apply {
                text = lines[i]
                setTextColor(color)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, c.fontSizeSp.toFloat())
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                isClickable = false
                isFocusable = false
                gravity = Gravity.START
                if (strokePx > 0f) {
                    setShadowLayer(strokePx, 0f, 0f, outline)
                } else {
                    setShadowLayer(0f, 0f, 0f, 0)
                }
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = if (i == 0) 0 else gapPx
                }
            }
            addView(tv)
        }
    }
}
