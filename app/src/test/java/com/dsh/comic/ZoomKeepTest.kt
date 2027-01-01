package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R76 / C-11 翻页保持缩放（[ZoomKeep]）的纯 JVM 测试：
 * 只算「倍率 + 归一化焦点」的导出与还原，不碰 Android Matrix / View。
 */
class ZoomKeepTest {

    @Test
    fun notZoomedProducesNullSnapshot() {
        // 适配矩阵本身（ratio = 1.0）与刚过阈值的 1.01 都不算放大
        val fit = ZoomKeep.snapshot(1.0f, 0f, 150f, 1.0f, 1000, 1500, 1080, 1920)
        assertNull("适配态不该导出快照", fit)
        val near = ZoomKeep.snapshot(1.01f, 0f, 150f, 1.0f, 1000, 1500, 1080, 1920)
        assertNull("1.01 倍视为未放大", near)
    }

    @Test
    fun centeredDoubleZoomKeepsCenterFocus() {
        // 整页适配：src 1000x1500 → view 1080x1920，fitScale 1.08，居中 dy=150
        // 以视口中心再放大 2 倍：scale = 2.16，tx = 540 - 2*540 = -540，ty = 960 - 2*810 - 150 = -810?
        // 直接用矩阵公式构造：源点 (500,750) 落屏心 (540,960)
        val scale = 2.16f
        val tx = 540f - scale * 500f
        val ty = 960f - scale * 750f
        val s = ZoomKeep.snapshot(scale, tx, ty, 1.08f, 1000, 1500, 1080, 1920)
        assertNotNull(s)
        assertEquals(2.0f, s!!.ratio, 1e-3f)
        assertEquals(0.5f, s.fx, 1e-3f)
        assertEquals(0.5f, s.fy, 1e-3f)
    }

    @Test
    fun pannedFocusReflectsViewportCenter() {
        // 放大 4 倍后往右下角拖：视口中心落在源图的 (750, 1125) → fx=0.75, fy=0.75
        val scale = 4f
        val srcX = 750f
        val srcY = 1125f
        val tx = 540f - scale * srcX
        val ty = 960f - scale * srcY
        val s = ZoomKeep.snapshot(scale, tx, ty, 1f, 1000, 1500, 1080, 1920)
        assertNotNull(s)
        assertEquals(4f, s!!.ratio, 1e-3f)
        assertEquals(0.75f, s.fx, 1e-3f)
        assertEquals(0.75f, s.fy, 1e-3f)
    }

    @Test
    fun focusClampedWhenViewCenterOutsideSource() {
        // 拖过头（clamp 给了 25% 余量）：视口中心可能已经在图外 → 归一化坐标钳到 0..1
        val s1 = ZoomKeep.snapshot(2f, 5000f, 5000f, 1f, 1000, 1500, 1080, 1920)
        assertNotNull(s1)
        assertEquals(0f, s1!!.fx, 0f)
        assertEquals(0f, s1.fy, 0f)
        val s2 = ZoomKeep.snapshot(2f, -5000f, -5000f, 1f, 1000, 1500, 1080, 1920)
        assertNotNull(s2)
        assertEquals(1f, s2!!.fx, 0f)
        assertEquals(1f, s2.fy, 0f)
    }

    @Test
    fun ratioCappedAtMaxRatioCap() {
        val s = ZoomKeep.snapshot(100f, 0f, 0f, 1f, 1000, 1500, 1080, 1920)
        assertNotNull(s)
        assertEquals(ZoomKeep.MAX_RATIO_CAP, s!!.ratio, 1e-4f)
    }

    @Test
    fun invalidInputsProduceNullSnapshot() {
        assertNull(ZoomKeep.snapshot(2f, 0f, 0f, 1f, 0, 1500, 1080, 1920))
        assertNull(ZoomKeep.snapshot(2f, 0f, 0f, 1f, 1000, 1500, 0, 1920))
        assertNull(ZoomKeep.snapshot(Float.NaN, 0f, 0f, 1f, 1000, 1500, 1080, 1920))
        assertNull(ZoomKeep.snapshot(2f, 0f, 0f, 0f, 1000, 1500, 1080, 1920))
        assertNull(ZoomKeep.snapshot(2f, Float.POSITIVE_INFINITY, 0f, 1f, 1000, 1500, 1080, 1920))
    }

    @Test
    fun restoreRatioHonoursSnapshotAndPageMaxScale() {
        val snap = ZoomKeep.Snap(2.5f, 0.5f, 0.5f)
        // 本页适配缩放 1.0、最大 6 倍 → 2.5 原样可用
        assertEquals(2.5f, ZoomKeep.restoreRatio(snap, 1.0f, 6f), 1e-4f)
        // 本页适配缩放已经 3.0（适高放大），最大 6 倍 → 最多再放 2 倍
        assertEquals(2.0f, ZoomKeep.restoreRatio(snap, 3.0f, 6f), 1e-4f)
        // 本页适配缩放就顶到最大（cap=1）→ 受限后低于阈值，不可还原
        assertEquals(0f, ZoomKeep.restoreRatio(snap, 6.0f, 6f), 0f)
        assertEquals(0f, ZoomKeep.restoreRatio(snap, 0f, 6f), 0f)
        assertEquals(0f, ZoomKeep.restoreRatio(ZoomKeep.Snap(1.0f, 0.5f, 0.5f), 1f, 6f), 0f)
    }

    @Test
    fun restoreCentersFocusOnDifferentSizedPage() {
        // 快照：2 倍、焦点 (0.25, 0.75)
        val snap = ZoomKeep.Snap(2f, 0.25f, 0.75f)
        // 下一页是另一张图：800x2000，视图 1080x1920，整页适配 s = min(1.35, 0.96) = 0.96，
        // 横向居中 fitTx = (1080 - 800*0.96)/2 = 156，纵向 fitTy = 0
        val fitScale = 0.96f
        val fitTx = 156f
        val fitTy = 0f
        val m = ZoomKeep.restoreMatrix(snap, fitScale, fitTx, fitTy, 6f, 800, 2000, 1080, 1920)
        assertNotNull(m)
        val r = m!![0]
        assertEquals(2f, r, 1e-3f)
        // 还原后：源图焦点（0.25*800, 0.75*2000）经 fit → 放大 r → 平移，必须落在视口中心
        val ax = fitScale * 0.25f * 800f + fitTx
        val ay = fitScale * 0.75f * 2000f + fitTy
        assertEquals(1080f / 2f, r * ax + m[1], 1e-2f)
        assertEquals(1920f / 2f, r * ay + m[2], 1e-2f)
    }

    @Test
    fun restoreMatrixCappedByMaxScale() {
        val snap = ZoomKeep.Snap(4f, 0.5f, 0.5f)
        // fitScale 3、max 6 → r 被压到 2，而不是 4
        val m = ZoomKeep.restoreMatrix(snap, 3f, 0f, 0f, 6f, 100, 100, 600, 900)
        assertNotNull(m)
        assertEquals(2f, m!![0], 1e-4f)
        // 实际矩阵缩放 = fitScale * r = 6（不超过 maxScale）
        assertTrue(3f * m[0] <= 6f + 1e-3f)
    }

    @Test
    fun restoreMatrixRejectsInvalidInputs() {
        val snap = ZoomKeep.Snap(2f, 0.5f, 0.5f)
        assertNull(ZoomKeep.restoreMatrix(snap, 1f, 0f, 0f, 6f, 0, 100, 600, 900))
        assertNull(ZoomKeep.restoreMatrix(snap, 1f, 0f, 0f, 6f, 100, 100, 0, 900))
        assertNull(ZoomKeep.restoreMatrix(snap, 0f, 0f, 0f, 6f, 100, 100, 600, 900))
        assertNull(ZoomKeep.restoreMatrix(snap, 1f, Float.NaN, 0f, 6f, 100, 100, 600, 900))
        // 受限后连阈值都不到 → 不可还原
        assertNull(ZoomKeep.restoreMatrix(snap, 6f, 0f, 0f, 6f, 100, 100, 600, 900))
    }

    @Test
    fun describeHandlesNullAndValues() {
        assertEquals("适配", ZoomKeep.describe(null))
        val d = ZoomKeep.describe(ZoomKeep.Snap(2.5f, 0.5f, 0.25f))
        assertTrue(d.contains("2.50x"))
        assertTrue(d.contains("0.500"))
        assertTrue(d.contains("0.250"))
    }
}
