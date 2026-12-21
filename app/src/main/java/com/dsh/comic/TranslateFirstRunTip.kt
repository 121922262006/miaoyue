package com.dsh.comic

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.content.ContextCompat

/**
 * 「翻译在哪」一次性非侵入提示（v0.13.458）。
 *
 * 与 [ReaderOnboarding]（首次进阅读器选阅读习惯，整屏遮罩）错开：这里**不遮罩、
 * 不拦点击**，只在阅读器底部浮一张可关闭的小卡片，告诉用户顶栏的翻译按钮、
 * 本地模型下载与云端 LLM 配置在哪。只出现一次，点「知道了」或条数关闭后记入
 * [Prefs.translateTipSeen]。
 *
 * 触发顺序：首次进阅读器先让位给阅读习惯引导（[Prefs.readerOnboarded] 还没置位
 * 时直接跳过，不叠两个引导）；习惯引导之后的下一次进阅读器再出现。
 * 本机 OCR 不可用（顶栏翻译按钮隐藏）时也不提示，但直接记为已看过，免得反复判断。
 */
object TranslateFirstRunTip {

    /** 测试用：判断此时是否应该展示（不含 View 逻辑） */
    fun shouldShow(seen: Boolean, readerOnboarded: Boolean, ocrAvailable: Boolean): Boolean =
        !seen && readerOnboarded && ocrAvailable

    fun maybeShow(activity: Activity) {
        val seen = Prefs.translateTipSeen(activity)
        val onboarded = Prefs.readerOnboarded(activity)
        val ocr = MangaOcr.available()
        if (seen) return
        if (!onboarded) return          // 先让位给阅读习惯引导，下一次再提示
        if (!ocr) {                     // 没有翻译按钮就不提示，记已看过
            Prefs.setTranslateTipSeen(activity, true)
            return
        }
        if (!shouldShow(seen, onboarded, ocr)) return

        val ctx = activity
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(ctx, R.color.bg_card))
                cornerRadius = UiKit.dp(ctx, 14).toFloat()
            }
            elevation = UiKit.dp(ctx, 6).toFloat()
            setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 8))
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(UiKit.text(ctx, FirstUseCopy.TRANSLATE_TIP_TITLE, 15f, UiKit.cTitle(ctx), true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val root = FrameLayout(ctx)
        val dismiss = {
            Prefs.setTranslateTipSeen(ctx, true)
            (root.parent as? ViewGroup)?.removeView(root)
        }
        head.addView(UiKit.text(ctx, FirstUseCopy.TRANSLATE_TIP_CLOSE, 13f,
            ContextCompat.getColor(ctx, R.color.accent_deep)).apply {
            setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 4))
            isClickable = true
            setOnClickListener { dismiss() }
        })
        card.addView(head)
        card.addView(UiKit.text(ctx, FirstUseCopy.translateTipBody(), 12.5f, UiKit.cValue(ctx)).apply {
            setLineSpacing(UiKit.dp(ctx, 2).toFloat(), 1f)
            setPadding(0, UiKit.dp(ctx, 4), 0, 0)
        })

        root.addView(card, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        // 不铺满、不可点击：卡片以外区域照常操作，不打断阅读。
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            leftMargin = UiKit.dp(ctx, 12)
            rightMargin = UiKit.dp(ctx, 12)
            bottomMargin = UiKit.dp(ctx, 88)
        }
        activity.addContentView(root, lp)
    }
}