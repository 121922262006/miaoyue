package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R79 / 清单 B-07：元数据节流配置键（[Prefs.metaThrottleConcurrency] / [Prefs.metaThrottleIntervalMs]）的 Robolectric 测试：
 * 默认值、越界钳制、持久化、即时同步到 [Scraper.throttle]、备份核对清单登记。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MetaThrottlePrefsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun defaultsMatchSchedulerDefaults() {
        assertEquals(MetaThrottle.DEFAULT_CONCURRENCY, Prefs.metaThrottleConcurrency(ctx))
        assertEquals(MetaThrottle.DEFAULT_INTERVAL_MS, Prefs.metaThrottleIntervalMs(ctx))
    }

    @Test
    fun settersClampAndPersist() {
        Prefs.setMetaThrottleConcurrency(ctx, 99)
        Prefs.setMetaThrottleIntervalMs(ctx, 99_999L)
        assertEquals(MetaThrottle.MAX_CONCURRENCY, Prefs.metaThrottleConcurrency(ctx))
        assertEquals(MetaThrottle.MAX_INTERVAL_MS, Prefs.metaThrottleIntervalMs(ctx))

        Prefs.setMetaThrottleConcurrency(ctx, 0)
        Prefs.setMetaThrottleIntervalMs(ctx, -10L)
        assertEquals(MetaThrottle.MIN_CONCURRENCY, Prefs.metaThrottleConcurrency(ctx))
        assertEquals(MetaThrottle.MIN_INTERVAL_MS, Prefs.metaThrottleIntervalMs(ctx))

        Prefs.setMetaThrottleConcurrency(ctx, 3)
        Prefs.setMetaThrottleIntervalMs(ctx, 1500L)
        assertEquals(3, Prefs.metaThrottleConcurrency(ctx))
        assertEquals(1500L, Prefs.metaThrottleIntervalMs(ctx))
    }

    @Test
    fun settersSyncSchedulerImmediately() {
        Prefs.setMetaThrottleConcurrency(ctx, 3)
        Prefs.setMetaThrottleIntervalMs(ctx, 1500L)
        assertEquals(3, Scraper.throttle.currentConcurrency())
        assertEquals(1500L, Scraper.throttle.currentIntervalMs())

        Prefs.setMetaThrottleConcurrency(ctx, 1)
        Prefs.setMetaThrottleIntervalMs(ctx, 0L)
        assertEquals(1, Scraper.throttle.currentConcurrency())
        assertEquals(0L, Scraper.throttle.currentIntervalMs())
    }

    @Test
    fun bothKeysAreRegisteredInBackupChecklist() {
        assertTrue("meta_throttle_concurrency" in Backup.ALL_GLOBAL_PREFS_KEYS)
        assertTrue("meta_throttle_interval_ms" in Backup.ALL_GLOBAL_PREFS_KEYS)
    }
}
