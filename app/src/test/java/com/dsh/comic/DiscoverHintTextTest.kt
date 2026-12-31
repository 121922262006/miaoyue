package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R66：发现页无书源引导文案必须指向设置页实际直接入口「在线漫画（书源）」。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiscoverHintTextTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun noSourceHintPointsToActualSettingsEntry() {
        val hint = ctx.getString(R.string.discover_no_sources_hint)
        assertTrue(hint.contains("设置 → 在线漫画（书源）"))
        assertFalse(hint.contains("更多"))
        assertTrue(hint.contains("还没有书源"))
    }

    @Test
    fun disabledSourceHintPointsToActualSettingsEntry() {
        val hint = ctx.getString(R.string.discover_sources_disabled_hint)
        assertTrue(hint.contains("设置 → 在线漫画（书源）"))
        assertFalse(hint.contains("更多"))
        assertTrue(hint.contains("禁用"))
    }
}
