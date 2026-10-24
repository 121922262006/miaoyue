package com.dsh.comic

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 「按读者习惯」的一键预设。
 *
 * 为什么是这几档：阅读方式基本由「内容类型 + 屏幕设备」决定（调研 docs/research/04
 * 的高频诉求就是"每次都要手动切"），而完整设置页有 30 来项——新用户面对的是
 * 选择过载。这里把**决定阅读手感的核心项**打包成 4 个习惯档，一键写好：
 *
 * - [MANGA_RTL] 日漫 · 右开翻页：单页扫描、从右往左、整页适配；
 * - [WEBTOON] 条漫 · 上下滚动：连续滚动 + 适宽 + 页间贴合（无黑幕），自动识别条漫；
 * - [COMIC_LTR] 国漫/美漫 · 左开翻页：单页扫描、从左往右；
 * - [EINK] 墨水屏 · 电纸书：灰度渲染、定期全刷、省流量解码（不动阅读模式，
 *   模式习惯由用户另外选）。
 *
 * 刻意**不含**个人硬件习惯（点击分区/音量键/亮度滑动）——那是"操作偏好"，
 * 不该被"内容习惯"预设悄悄改掉。
 *
 * 写入层跟随当前的「作用范围」开关（`Prefs.setX` 的统一语义）：本书覆盖开着
 * 就写进这本书，否则写全局 —— 与设置页其他行完全一致，不另造一套口径。
 */
object ReaderPresets {

    const val MANGA_RTL = 0
    const val WEBTOON = 1
    const val COMIC_LTR = 2
    const val EINK = 3

    val TITLES = arrayOf(
        "日漫 · 右开翻页",
        "条漫 · 上下滚动",
        "国漫 / 美漫 · 左开翻页",
        "墨水屏 · 电纸书",
    )

    val DESCS = arrayOf(
        "左右翻页、从右往左、整页适配 —— 日漫单页扫描的常规习惯",
        "上下连续滚动、适宽 + 页间贴合（不留黑幕）、自动识别条漫",
        "左右翻页、从左往右、整页适配",
        "灰度渲染、每 3 页全刷、省流量解码（不改阅读模式）",
    )

    /** 应用预设 [id]（取值范围见上）。 */
    fun apply(ctx: Context, id: Int) {
        when (id) {
            MANGA_RTL -> {
                Prefs.setContinuous(ctx, false)
                Prefs.setDualPage(ctx, false)
                Prefs.setDirMode(ctx, 2)
                Prefs.setRtl(ctx, true)
                Prefs.setFitMode(ctx, 0)   // 整页
            }
            WEBTOON -> {
                Prefs.setContinuous(ctx, true)
                Prefs.setDualPage(ctx, false)
                Prefs.setFitMode(ctx, 1)   // 适宽
                Prefs.setSeamlessScroll(ctx, true)
                Prefs.setAutoWebtoon(ctx, true)
                Prefs.setLongStripPadDp(ctx, 8)
            }
            COMIC_LTR -> {
                Prefs.setContinuous(ctx, false)
                Prefs.setDualPage(ctx, false)
                Prefs.setDirMode(ctx, 1)
                Prefs.setRtl(ctx, false)
                Prefs.setFitMode(ctx, 0)
            }
            EINK -> {
                Prefs.setEinkRefresh(ctx, 2)          // 每 3 页全刷
                Prefs.setEinkGray(ctx, true)
                Prefs.setResolution(ctx, 0)           // 省流量
                Prefs.setSuperResLevel(ctx, SuperRes.LEVEL_OFF)
                Prefs.setDimLevel(ctx, 0)
                Prefs.setKeepScreenOn(ctx, false)
            }
        }
    }

    /**
     * 当前设置与哪一档预设**完全一致**（返回该档 id；都不一致返回 -1）。
     *
     * 给设置页的「当前」角标用：用户改了任意一项就该摘掉角标，否则"预设"
     * 会退化成"摆设"，用户不知道自己现在用的到底是不是预设。
     *
     * 优先级：内容习惯档（日漫/条漫/国漫）先判；都不匹配再看墨水屏。
     * 墨水屏预设不动阅读模式，所以"条漫 + 墨水屏参数"是合法组合 —— 此时
     * 算条漫命中（内容习惯优先于设备档），墨水屏那档不显示角标。
     */
    fun matching(ctx: Context): Int {
        val modeId = when {
            !Prefs.continuous(ctx) && !Prefs.dualPage(ctx) &&
                Prefs.dirMode(ctx) == 2 && Prefs.rtl(ctx) && Prefs.fitMode(ctx) == 0 -> MANGA_RTL
            !Prefs.continuous(ctx) && !Prefs.dualPage(ctx) &&
                Prefs.dirMode(ctx) == 1 && !Prefs.rtl(ctx) && Prefs.fitMode(ctx) == 0 -> COMIC_LTR
            Prefs.continuous(ctx) && !Prefs.dualPage(ctx) && Prefs.fitMode(ctx) == 1 &&
                Prefs.seamlessScroll(ctx) && Prefs.autoWebtoon(ctx) &&
                Prefs.longStripPadDp(ctx) == 8 -> WEBTOON
            else -> -1
        }
        if (modeId >= 0) return modeId
        val einkMatch = Prefs.einkRefresh(ctx) == 2 && Prefs.einkGray(ctx) &&
            Prefs.resolution(ctx) == 0 && Prefs.superResLevel(ctx) == SuperRes.LEVEL_OFF &&
            Prefs.dimLevel(ctx) == 0 && !Prefs.keepScreenOn(ctx)
        return if (einkMatch) EINK else -1
    }

    /**
     * 预设行（引导与设置页共用的同一套视觉）：标题 + 说明，右侧可挂角标
     * （设置页传「当前」，引导传 null）。整行可点、带按压涟漪。
     */
    fun rowView(ctx: Activity, id: Int, badge: String?, onPick: () -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            val tv = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            background = ContextCompat.getDrawable(ctx, tv.resourceId)
            setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 10), UiKit.dp(ctx, 12), UiKit.dp(ctx, 10))
            setOnClickListener { onPick() }
        }
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(ctx).apply {
            text = TITLES[id]
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
        })
        textCol.addView(TextView(ctx).apply {
            text = DESCS[id]
            setTextColor(UiKit.cValue(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, UiKit.dp(ctx, 2), 0, 0)
        })
        row.addView(textCol)
        if (!badge.isNullOrEmpty()) {
            row.addView(TextView(ctx).apply {
                text = badge
                setTextColor(ContextCompat.getColor(ctx, R.color.accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(ContextCompat.getColor(ctx, R.color.accent_soft))
                    cornerRadius = UiKit.dp(ctx, 10).toFloat()
                }
                setPadding(UiKit.dp(ctx, 8), UiKit.dp(ctx, 2), UiKit.dp(ctx, 8), UiKit.dp(ctx, 2))
            })
        }
        return row
    }
}
