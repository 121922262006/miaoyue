package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R67：常用书源统计（Robolectric）——计数累加、置顶/隐藏、清空统计不丢手动设置。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CommonSourceStoreTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        CommonSourceStore.resetAll(ctx)
    }

    @Test
    fun hitAccumulatesWeights() {
        CommonSourceStore.hit(ctx, "src_a", 2)
        CommonSourceStore.hit(ctx, "src_a", 1)
        CommonSourceStore.hit(ctx, "src_b")
        assertEquals(3, CommonSourceStore.usage(ctx, "src_a"))
        assertEquals(1, CommonSourceStore.usage(ctx, "src_b"))
        assertEquals(mapOf("src_a" to 3, "src_b" to 1), CommonSourceStore.usageMap(ctx))
    }

    @Test
    fun blankIdOrNonPositiveWeightIgnored() {
        CommonSourceStore.hit(ctx, "", 5)
        CommonSourceStore.hit(ctx, "src_a", 0)
        CommonSourceStore.hit(ctx, "src_a", -3)
        assertTrue(CommonSourceStore.usageMap(ctx).isEmpty())
        assertEquals(0, CommonSourceStore.usage(ctx, ""))
    }

    @Test
    fun pinAndHideAreIndependentOfUsage() {
        CommonSourceStore.setPinned(ctx, "src_a", true)
        CommonSourceStore.setHidden(ctx, "src_b", true)
        assertEquals(setOf("src_a"), CommonSourceStore.pinned(ctx))
        assertEquals(setOf("src_b"), CommonSourceStore.hidden(ctx))
        assertTrue(CommonSourceStore.usageMap(ctx).isEmpty())

        CommonSourceStore.setPinned(ctx, "src_a", false)
        assertTrue(CommonSourceStore.pinned(ctx).isEmpty())
        CommonSourceStore.setHidden(ctx, "src_b", false)
        assertTrue(CommonSourceStore.hidden(ctx).isEmpty())
    }

    @Test
    fun pinBlankIdIgnored() {
        CommonSourceStore.setPinned(ctx, "", true)
        CommonSourceStore.setHidden(ctx, "  ", true)
        assertTrue(CommonSourceStore.pinned(ctx).isEmpty())
        assertTrue(CommonSourceStore.hidden(ctx).isEmpty())
    }

    @Test
    fun clearUsageKeepsPinnedAndHidden() {
        CommonSourceStore.hit(ctx, "src_a", 4)
        CommonSourceStore.setPinned(ctx, "src_a", true)
        CommonSourceStore.setHidden(ctx, "src_b", true)
        CommonSourceStore.clearUsage(ctx)
        assertTrue(CommonSourceStore.usageMap(ctx).isEmpty())
        assertEquals(0, CommonSourceStore.usage(ctx, "src_a"))
        assertTrue(CommonSourceStore.pinned(ctx).contains("src_a"))
        assertTrue(CommonSourceStore.hidden(ctx).contains("src_b"))
    }

    @Test
    fun resetAllClearsEverything() {
        CommonSourceStore.hit(ctx, "src_a", 4)
        CommonSourceStore.setPinned(ctx, "src_a", true)
        CommonSourceStore.setHidden(ctx, "src_b", true)
        CommonSourceStore.resetAll(ctx)
        assertTrue(CommonSourceStore.usageMap(ctx).isEmpty())
        assertTrue(CommonSourceStore.pinned(ctx).isEmpty())
        assertTrue(CommonSourceStore.hidden(ctx).isEmpty())
        assertFalse(CommonSourceStore.pinned(ctx).contains("src_a"))
    }
}
