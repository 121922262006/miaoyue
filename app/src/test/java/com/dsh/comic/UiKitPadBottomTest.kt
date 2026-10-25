package com.dsh.comic

import android.content.Context
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [UiKit.padBottom] 的回归测试。
 *
 * ★ 现场（2026-10-25 真机 P0）：**长按书架上任何一本书 100% 崩**。
 *   栈：
 *   ```
 *   NullPointerException
 *     at androidx.core.util.Preconditions.checkNotNull
 *     at androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat
 *     at com.dsh.comic.UiKit.padBottom(UiKit.kt:38)
 *     at com.dsh.comic.LibraryActivity.showBookMenu(LibraryActivity.kt:1735)
 *     at com.dsh.comic.LibraryAdapter.onLongClick
 *   ```
 *   原因：`AlertDialog.show()` 返回时对话框还没走第一次布局，
 *   `view.rootWindowInsets` 是 null，而 `toWindowInsetsCompat(null)` 是
 *   `@NonNull` + `Preconditions.checkNotNull` → 抛。
 *
 * 为什么用 Robolectric：这个 bug 只在「视图存在但没挂窗口」这一瞬间发生，
 * 纯 JVM 测不到，真机又只能靠手点。Robolectric 里视图天然没有 insets，
 * 正好是那个瞬间的状态。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiKitPadBottomTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    /**
     * 核心回归：没有 rootWindowInsets 时**不能崩**。
     * 修复前这条会抛 NullPointerException。
     */
    @Test
    fun padBottomSurvivesMissingRootWindowInsets() {
        val v = TextView(ctx)
        UiKit.padBottom(v, ctx)   // 不抛就算过
    }

    /** 传 null 视图（调用方漏判）也不能崩 —— 原实现第一行有 `?: return`，别回退掉 */
    @Test
    fun padBottomAcceptsNullView() {
        UiKit.padBottom(null, ctx)
    }

    /**
     * 拿不到 insets 时**不要**擅自改 padding。
     * 否则会叠出一个凭空多出来的底部空白（用户看到的是"菜单下面空一大块"）。
     */
    @Test
    fun padBottomLeavesPaddingAloneWhenInsetsUnavailable() {
        val v = TextView(ctx)
        v.setPadding(10, 20, 30, 40)
        UiKit.padBottom(v, ctx)
        assertEquals(10, v.paddingLeft)
        assertEquals(20, v.paddingTop)
        assertEquals(30, v.paddingRight)
        assertEquals("取不到导航栏高度时不该动底 padding", 40, v.paddingBottom)
    }

    /** 视图已经在布局里（有父容器、测过量过）也不能崩 */
    @Test
    fun padBottomSurvivesInsideLaidOutParent() {
        val parent = FrameLayout(ctx)
        val v = TextView(ctx)
        parent.addView(v)
        parent.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
        )
        parent.layout(0, 0, 600, 800)
        UiKit.padBottom(v, ctx)
    }
}
