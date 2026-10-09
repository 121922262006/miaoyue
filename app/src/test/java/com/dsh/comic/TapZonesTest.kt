package com.dsh.comic

import com.dsh.comic.TapZones.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 点击翻页区的动作映射。
 *
 * 这组测试是**为了锁住一个真实犯过的错**：重构时把左右两侧的动作写反了
 * （左→右阅读时，左侧本该「上一页」却成了「下一页」），真机上要按一下看页码才发现。
 * 所以这里把 6 种预设 × 两种阅读方向 × 反转 的矩阵都钉住。
 */
class TapZonesTest {

    private fun act(zone: Int, rtl: Boolean, fx: Float, fy: Float = 0.5f) =
        TapZones.resolve(zone, rtl, fx, fy)

    // ---------- 默认：左中右三分区 ----------

    @Test
    fun defaultLtrRightIsNext() {
        assertEquals("左→右阅读：右侧=下一页", Action.NEXT, act(Prefs.TAP_ZONE_DEFAULT, false, 0.9f))
        assertEquals("左→右阅读：左侧=上一页", Action.PREV, act(Prefs.TAP_ZONE_DEFAULT, false, 0.1f))
        assertEquals("中间弹工具栏", Action.MENU, act(Prefs.TAP_ZONE_DEFAULT, false, 0.5f))
    }

    @Test
    fun defaultRtlLeftIsNext() {
        assertEquals("右→左阅读：左侧=下一页", Action.NEXT, act(Prefs.TAP_ZONE_DEFAULT, true, 0.1f))
        assertEquals("右→左阅读：右侧=上一页", Action.PREV, act(Prefs.TAP_ZONE_DEFAULT, true, 0.9f))
        assertEquals(Action.MENU, act(Prefs.TAP_ZONE_DEFAULT, true, 0.5f))
    }

    @Test
    fun defaultBoundariesAreStable() {
        // 1/3 与 2/3 的边界：刚好在线上算中间（不翻页），避免边缘抖动导致误翻
        assertEquals(Action.PREV, act(Prefs.TAP_ZONE_DEFAULT, false, 0.333f))
        assertEquals(Action.MENU, act(Prefs.TAP_ZONE_DEFAULT, false, 0.334f))
        assertEquals(Action.MENU, act(Prefs.TAP_ZONE_DEFAULT, false, 0.666f))
        assertEquals(Action.NEXT, act(Prefs.TAP_ZONE_DEFAULT, false, 0.667f))
    }

    // ---------- L 形：只有下半屏翻页 ----------

    @Test
    fun lShapeOnlyBottomQuarterTurnsPages() {
        assertEquals("上半屏出工具栏", Action.MENU, act(Prefs.TAP_ZONE_L, false, 0.1f, 0.3f))
        assertEquals("下半屏左侧翻页", Action.PREV, act(Prefs.TAP_ZONE_L, false, 0.1f, 0.9f))
        assertEquals("下半屏右侧翻页", Action.NEXT, act(Prefs.TAP_ZONE_L, false, 0.9f, 0.9f))
        assertEquals("刚好 0.75 仍算上半屏（防误触）", Action.MENU, act(Prefs.TAP_ZONE_L, false, 0.9f, 0.75f))
        assertEquals(Action.NEXT, act(Prefs.TAP_ZONE_L, false, 0.9f, 0.751f))
    }

    // ---------- Kindle 式 / 仅边缘 ----------

    @Test
    fun kindleUsesOuterFifteenPercent() {
        assertEquals(Action.PREV, act(Prefs.TAP_ZONE_KINDLE, false, 0.14f))
        assertEquals(Action.MENU, act(Prefs.TAP_ZONE_KINDLE, false, 0.16f))
        assertEquals(Action.NEXT, act(Prefs.TAP_ZONE_KINDLE, false, 0.86f))
        assertEquals(Action.MENU, act(Prefs.TAP_ZONE_KINDLE, false, 0.84f))
    }

    @Test
    fun edgeZoneNeverOpensMenu() {
        assertEquals(Action.PREV, act(Prefs.TAP_ZONE_EDGE, false, 0.05f))
        assertEquals(Action.NEXT, act(Prefs.TAP_ZONE_EDGE, false, 0.95f))
        assertEquals("中间什么都不做（纯阅读预设）", Action.NONE, act(Prefs.TAP_ZONE_EDGE, false, 0.5f))
        assertEquals(Action.NONE, act(Prefs.TAP_ZONE_EDGE, false, 0.2f))
    }

    // ---------- 左右各半 / 关闭 ----------

    @Test
    fun halfZoneSplitsScreenInTwo() {
        assertEquals(Action.PREV, act(Prefs.TAP_ZONE_HALF, false, 0.49f))
        assertEquals(Action.NEXT, act(Prefs.TAP_ZONE_HALF, false, 0.51f))
        assertEquals("右→左时反过来", Action.NEXT, act(Prefs.TAP_ZONE_HALF, true, 0.49f))
    }

    @Test
    fun offZoneDoesNothing() {
        assertEquals(Action.NONE, act(Prefs.TAP_ZONE_OFF, false, 0.05f))
        assertEquals(Action.NONE, act(Prefs.TAP_ZONE_OFF, false, 0.5f))
        assertEquals(Action.NONE, act(Prefs.TAP_ZONE_OFF, false, 0.95f))
    }

    // ---------- 反转 ----------

    @Test
    fun horizontalInvertSwapsSides() {
        val noInv = TapZones.resolveRaw(Prefs.TAP_ZONE_DEFAULT, false, false, false, 0.9f, 0.5f)
        val inv = TapZones.resolveRaw(Prefs.TAP_ZONE_DEFAULT, true, false, false, 0.9f, 0.5f)
        assertEquals(Action.NEXT, noInv)
        assertEquals("左右反转后，右侧变成上一页", Action.PREV, inv)
    }

    @Test
    fun verticalInvertMovesTheLShapeBand() {
        val normal = TapZones.resolveRaw(Prefs.TAP_ZONE_L, false, false, false, 0.9f, 0.1f)
        val inv = TapZones.resolveRaw(Prefs.TAP_ZONE_L, false, true, false, 0.9f, 0.1f)
        assertEquals("正常：顶部是工具栏", Action.MENU, normal)
        assertEquals("上下反转后：顶部变成翻页区", Action.NEXT, inv)
    }

    @Test
    fun unknownZoneFallsBackToDefault() {
        assertEquals(Action.NEXT, act(99, false, 0.9f))
    }
}
