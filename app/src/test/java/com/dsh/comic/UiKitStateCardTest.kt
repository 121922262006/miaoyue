package com.dsh.comic

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * UI P1（v0.13.462）公共构件回归（Robolectric）：
 *
 * - [UiKit.stateCard]：说明折叠 2 行 +「了解更多 / 收起」展开；次级动作改描边按钮（48dp 触控）；
 * - 设置行高 token：单行 56dp / 带副标题 64dp；组间距默认 12dp；
 * - 分组标题改用 `text_title` 色（日间 13sp 灰字对比度不足 4.5:1）。
 *
 * 不启 Activity，直接构造视图断言结构；真机视觉走查见迭代记录。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class UiKitStateCardTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        // MaterialButton 要求 Material 主题：ApplicationProvider 拿到的 context 不带 Theme.Comic，
        // 这里显式套一层主题包装（生产环境由 Activity 的 Theme.Comic 提供）。
        ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(), R.style.Theme_Comic
        )
    }

    private fun all(v: View): List<View> {
        val out = ArrayList<View>()
        fun walk(x: View) {
            out.add(x)
            if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i))
        }
        walk(v)
        return out
    }

    private fun texts(v: View): List<TextView> = all(v).filterIsInstance<TextView>()

    // ================= 空态：说明折叠 + 展开 =================

    @Test
    fun moreTextCollapsesDescAndToggles() {
        val card = UiKit.stateCard(
            ctx, R.drawable.ic_add_folder, "还没有漫画", "短说明", moreText = "展开后的长说明"
        )
        val desc = texts(card).first { it.text.toString() == "短说明" }
        assertEquals("折叠时最多 2 行", UiKit.DESC_COLLAPSED_LINES, desc.maxLines)
        assertEquals(TextUtils.TruncateAt.END, desc.ellipsize)

        val toggle = texts(card).first { it.text.toString() == UiKit.MORE_TEXT }
        toggle.performClick()
        assertEquals("展开后拼接长说明", "短说明\n展开后的长说明", desc.text.toString())
        assertTrue("展开后不再限制行数", desc.maxLines > UiKit.DESC_COLLAPSED_LINES)
        assertNull("展开后不省略", desc.ellipsize)
        assertEquals(UiKit.LESS_TEXT, toggle.text.toString())

        toggle.performClick()
        assertEquals("收起后回到短说明", "短说明", desc.text.toString())
        assertEquals(UiKit.DESC_COLLAPSED_LINES, desc.maxLines)
        assertEquals(UiKit.MORE_TEXT, toggle.text.toString())
    }

    @Test
    fun withoutMoreTextDescIsNotClamped() {
        val card = UiKit.stateCard(ctx, R.drawable.ic_add_folder, "标题", "说明文字")
        val desc = texts(card).first { it.text.toString() == "说明文字" }
        assertTrue("没有 moreText 时不折叠", desc.maxLines > UiKit.DESC_COLLAPSED_LINES)
        assertTrue(
            "不应出现「了解更多」",
            texts(card).none { it.text.toString() == UiKit.MORE_TEXT }
        )
    }

    @Test
    fun moreToggleMeetsTouchMinimum() {
        val card = UiKit.stateCard(
            ctx, R.drawable.ic_add_folder, "标题", "短", moreText = "长"
        )
        val toggle = texts(card).first { it.text.toString() == UiKit.MORE_TEXT }
        assertTrue(
            "「了解更多」触控高度应 ≥ 48dp",
            toggle.minimumHeight >= UiKit.dp(ctx, 48)
        )
    }

    // ================= 空态：次级动作改描边按钮 =================

    @Test
    fun secondaryActionIsOutlinedButtonWithTouchHeight() {
        var clicked = false
        val card = UiKit.stateCard(
            ctx, R.drawable.ic_add_folder, "还没有漫画", "短说明",
            secondaryText = "看示例漫画",
            onSecondary = { clicked = true },
        )
        val btn = all(card).filterIsInstance<MaterialButton>()
            .firstOrNull { it.text.toString() == "看示例漫画" }
        assertTrue("次级动作应为 MaterialButton（不再是纯文字 TextView）", btn != null)
        assertEquals("触控高度 48dp", UiKit.dp(ctx, 48), btn!!.layoutParams.height)
        btn.performClick()
        assertTrue(clicked)
    }

    @Test
    fun primaryActionKeepsItsHeight() {
        val card = UiKit.stateCard(
            ctx, R.drawable.ic_add_folder, "还没有漫画", "短说明",
            actionText = "选择漫画文件夹", actionIcon = R.drawable.ic_add_folder,
            onAction = {},
        )
        val btn = all(card).filterIsInstance<MaterialButton>()
            .firstOrNull { it.text.toString() == "选择漫画文件夹" }
        assertTrue(btn != null)
        assertEquals("主按钮保持 46dp 高度", UiKit.dp(ctx, 46), btn!!.layoutParams.height)
    }

    /**
     * 回归：全仓 12 处调用用「6 个位置参数 + 尾随 lambda」传 onAction。
     * ff98f98 把 secondaryText / onSecondary 追加在 onAction 后面后，尾随 lambda 被静默
     * 改绑到 onSecondary（null 的 secondaryText）→ 主按钮整块不渲染。这条把参数顺序钉死。
     */
    @Test
    fun trailingLambdaBindsToOnAction() {
        var clicked = false
        val card = UiKit.stateCard(
            ctx, R.drawable.ic_add_folder, "还没有漫画", "说明", "选择漫画文件夹", R.drawable.ic_add_folder
        ) { clicked = true }
        val btn = all(card).filterIsInstance<MaterialButton>()
            .firstOrNull { it.text.toString() == "选择漫画文件夹" }
        assertTrue("尾随 lambda 必须绑到 onAction，主按钮要渲染出来", btn != null)
        btn!!.performClick()
        assertTrue("点击主按钮应触发 onAction", clicked)
    }

    // ================= 设置行高 / 组间距 / 分组标题 =================

    @Test
    fun singleLineRowUsesRowHeightToken() {
        val row = UiKit.rowSwitch(ctx, R.drawable.ic_settings, "开关行", false) {}
        assertEquals(UiKit.dp(ctx, 56), row.minimumHeight)
    }

    @Test
    fun subtitleRowUsesSubHeightToken() {
        val (row, sub) = UiKit.rowSwitchSub(
            ctx, R.drawable.ic_settings, "带副标题的行", "副标题说明", false
        ) {}
        assertEquals("带副标题行抬到 64dp", UiKit.dp(ctx, 64), row.minimumHeight)
        assertEquals("副标题说明", sub.text.toString())
    }

    @Test
    fun gapDefaultsToTwelveDp() {
        val g = UiKit.gap(ctx)
        assertEquals(UiKit.dp(ctx, 12), g.layoutParams.height)
        // 显式传值仍生效（聊天/弹窗里有 gap(a, 6) 的旧调用）
        assertEquals(UiKit.dp(ctx, 6), UiKit.gap(ctx, 6).layoutParams.height)
    }

    @Test
    fun groupTitleUsesTitleColorForContrast() {
        val t = UiKit.groupTitle(ctx, "外观") as TextView
        assertEquals("分组标题改用 text_title 色", UiKit.cTitle(ctx), t.currentTextColor)
        assertEquals(0.04f, t.letterSpacing, 0.0001f)
        val expectPx = 13f * ctx.resources.displayMetrics.scaledDensity
        assertEquals(expectPx, t.textSize, 0.5f)
    }

    @Test
    fun groupRowsInCardsWrapsRunsWithDividersAndIsIdempotent() {
        val box = android.widget.LinearLayout(ctx).apply { orientation = android.widget.LinearLayout.VERTICAL }
        box.addView(UiKit.groupTitle(ctx, "组一"))
        box.addView(UiKit.rowSwitch(ctx, R.drawable.ic_settings, "行一", false) {})
        box.addView(UiKit.rowSwitch(ctx, R.drawable.ic_settings, "行二", true) {})
        box.addView(UiKit.gap(ctx))
        box.addView(UiKit.groupTitle(ctx, "组二"))
        box.addView(UiKit.rowValue(ctx, R.drawable.ic_settings, "行三", "值") {})
        box.addView(UiKit.rowSwitch(ctx, R.drawable.ic_settings, "行四", false) {})

        UiKit.groupRowsInCards(box)
        // 顶层 = 标题、卡1、gap、标题、卡2（5 个子 View），不再是 7 个裸行平铺
        assertEquals(5, box.childCount)
        val card1 = box.getChildAt(1) as android.view.ViewGroup
        val card2 = box.getChildAt(4) as android.view.ViewGroup
        // 卡1：2 行 + 1 条 divider；卡2：2 行 + 1 条 divider，末行后无尾巴线
        assertEquals(3, card1.childCount)
        assertEquals(3, card2.childCount)
        assertTrue(card1.clipToOutline && card2.clipToOutline)
        assertEquals(UiKit.dp(ctx, 56), card1.getChildAt(0).minimumHeight)

        UiKit.groupRowsInCards(box)
        assertEquals("二次调用幂等，不再二次嵌套", 5, box.childCount)
        assertEquals(3, (box.getChildAt(1) as android.view.ViewGroup).childCount)
    }
    @Test
    fun optionCardViewBuildsRoundedCardSuppressesSelectedDividersAndDispatchesIndex() {
        val opts = listOf(
            UiKit.OptionRowData("继续阅读", R.drawable.ic_play),
            UiKit.OptionRowData("当前合集", R.drawable.ic_folder, selected = true),
            UiKit.OptionRowData("其他合集", R.drawable.ic_folder),
        )
        var clicked = -1
        val view = UiKit.optionCardView(ctx, opts) { clicked = it }
        assertTrue("长列表外包 ScrollView 防截断", view is android.widget.ScrollView)
        val card = ((view as android.widget.ScrollView).getChildAt(0) as android.widget.LinearLayout).getChildAt(0) as android.widget.LinearLayout
        assertTrue(card.clipToOutline)
        // 3 行 + 仅第 2→3 行之间无分隔线（第 1→2 因下一行选中也不画）：共 3 个子 View
        assertEquals(3, card.childCount)
        val row0 = card.getChildAt(0)
        val row1 = card.getChildAt(1)
        assertTrue(row1.isSelected)
        assertEquals("当前合集，已选中", row1.contentDescription)
        assertEquals(ctx.resources.getDimensionPixelSize(R.dimen.touch_min), row0.minimumHeight)
        row0.performClick()
        assertEquals(0, clicked)
        row1.performClick()
        assertEquals(1, clicked)
    }
}
