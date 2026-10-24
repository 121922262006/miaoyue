package com.dsh.comic

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 「阅读习惯引导」：首次进入阅读器时弹**一次**，让用户按习惯选一套预设
 * （[ReaderPresets]），一键配好整套阅读方式 —— 解决"设置页再清爽，
 * 新用户也未必想逐项翻"的选择过载。
 *
 * 与书架首启引导（`LibraryActivity.showOnboarding`，管"怎么把漫画弄进来"）
 * 是两回事，标志位分开存（[Prefs.readerOnboarded]）。
 *
 * 交互约定：
 * - 点任意习惯 → 应用预设 → 收起 → 宿主回调重读设置并给出反馈（即时生效）；
 * - 点「先跳过」或点遮罩 → 什么都不改，但**同样记为已完成** —— 引导只出现一次，
 *   别反复打扰；想改习惯随时去 阅读设置 主页的「一键预设」。
 */
object ReaderOnboarding {

    /**
     * [activity] 首次进阅读器时调用；[onApplied] 在用户选了某个习惯后回调，
     * 参数是**预设名**（宿主用于重读设置 + 反馈文案）。跳过不回调。
     */
    fun maybeShow(activity: Activity, onApplied: (String) -> Unit) {
        if (Prefs.readerOnboarded(activity)) return

        val ctx = activity
        val root = FrameLayout(ctx).apply {
            setBackgroundColor(Color.parseColor("#99000000"))
            isClickable = true
        }

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(ctx, R.color.bg_row))
                cornerRadii = floatArrayOf(
                    UiKit.dp(ctx, 18).toFloat(), UiKit.dp(ctx, 18).toFloat(),
                    UiKit.dp(ctx, 18).toFloat(), UiKit.dp(ctx, 18).toFloat(),
                    0f, 0f, 0f, 0f,
                )
            }
            setPadding(UiKit.dp(ctx, 18), UiKit.dp(ctx, 16), UiKit.dp(ctx, 18), UiKit.dp(ctx, 10))
        }

        panel.addView(TextView(ctx).apply {
            text = "你平时怎么看漫画？"
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
        })
        panel.addView(TextView(ctx).apply {
            text = "选一个最接近的习惯，一键配好整套阅读方式；之后随时能在「阅读设置 → 一键预设」里换。"
            setTextColor(UiKit.cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 6))
        })

        val dismiss = {
            Prefs.setReaderOnboarded(ctx, true)
            (root.parent as? ViewGroup)?.removeView(root)
        }

        for (id in ReaderPresets.TITLES.indices) {
            panel.addView(ReaderPresets.rowView(ctx, id, null) {
                ReaderPresets.apply(ctx, id)
                dismiss()
                onApplied(ReaderPresets.TITLES[id])
            })
        }

        panel.addView(TextView(ctx).apply {
            text = "先跳过，进阅读设置再挑"
            setTextColor(ContextCompat.getColor(ctx, R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(ctx, 10), 0, UiKit.dp(ctx, 8))
            isClickable = true
            val tv = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            background = ContextCompat.getDrawable(ctx, tv.resourceId)
            setOnClickListener { dismiss() }
        })

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM }
        root.addView(panel, lp)
        root.setOnClickListener { dismiss() }   // 点遮罩 = 跳过（不再打扰）
        panel.setOnClickListener { /* 吞掉点击，不穿透到遮罩 */ }

        activity.addContentView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }
}
