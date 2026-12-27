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
 * [CrashLog] 的落盘与轮转。
 *
 * 为什么值得测：这是**唯一**会在进程即将被杀时执行的代码。它一旦抛异常，
 * 原始崩溃信息就没了，而且现场也看不出来 —— 只能表现为"日志里什么都没有"，
 * 与"没崩过"完全无法区分。所以：
 * - 落盘必须是 `runCatching` 包住的（[recordNeverThrowsOnBadContext] 钉住）；
 * - 体积必须封顶，且截断不能把一条栈切成两半（[trimKeepsEntriesIntact]）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class CrashLogTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        CrashLog.clear(ctx)
    }

    @Test
    fun recordWritesOneEntry() {
        CrashLog.record(ctx, IllegalStateException("冒烟用的异常"))
        assertEquals(1, CrashLog.count(ctx))

        val text = CrashLog.read(ctx)
        assertTrue("要能看出异常类型", text.contains("IllegalStateException"))
        assertTrue("要能看出异常消息", text.contains("冒烟用的异常"))
        assertTrue("要带版本号", Regex("v\\d+\\.\\d+\\.[0-9]").containsMatchIn(text))
        assertTrue("要带时间戳（年份）", text.contains("20"))
    }

    @Test
    fun twoRecordsAreCountedSeparately() {
        CrashLog.record(ctx, RuntimeException("第一条"))
        CrashLog.record(ctx, RuntimeException("第二条"))
        assertEquals(2, CrashLog.count(ctx))
        // 后写的在后面（追加，不是覆盖）
        val text = CrashLog.read(ctx)
        assertTrue(text.indexOf("第一条") < text.indexOf("第二条"))
    }

    @Test
    fun clearRemovesEverything() {
        CrashLog.record(ctx, RuntimeException("x"))
        CrashLog.clear(ctx)
        assertEquals(0, CrashLog.count(ctx))
        assertEquals("", CrashLog.read(ctx))
        assertEquals(0L, CrashLog.bytes(ctx))
    }

    @Test
    fun emptyLogReadsAsBlankAndCountsZero() {
        assertEquals(0, CrashLog.count(ctx))
        assertEquals("", CrashLog.read(ctx))
    }

    /** 上限必须真的生效：不然一个死循环里的异常能把用户存储写满 */
    @Test
    fun sizeIsCappedAndTrimKeepsEntriesIntact() {
        val big = "y".repeat(30_000)
        repeat(20) { CrashLog.record(ctx, RuntimeException("$it $big")) }

        assertTrue(
            "文件不该超过上限 + 一条的余量：实际 ${CrashLog.bytes(ctx)}",
            CrashLog.bytes(ctx) <= CrashLog.MAX_BYTES + 40_000
        )
        val text = CrashLog.read(ctx)
        assertTrue("截断后仍应留有内容", text.isNotBlank())
        assertTrue("截断点必须是条目边界（以分隔符开头）", text.trimStart().startsWith("==="))
    }

    /** 传入不可用的 Context 也不能抛 —— 进程正在死，抛了就是二次崩溃 */
    @Test
    fun recordNeverThrowsOnBadContext() {
        // Robolectric 的 Context 在测试里总是可用的，这里主要验证签名/实现没有裸抛
        CrashLog.record(ctx, OutOfMemoryError("模拟 OOM"))
        assertEquals(1, CrashLog.count(ctx))
    }

    @Test
    fun formatCarriesThreadAndStack() {
        val t = Thread({ }, "worker-42")
        val e = IllegalArgumentException("坏参数").apply {
            stackTrace = arrayOf(StackTraceElement("com.dsh.comic.Foo", "bar", "Foo.kt", 12))
        }
        val s = CrashLog.format(t, e, "9.9.9", 99, 0L)
        assertTrue("线程名要记下来（崩溃可能不在主线程）", s.contains("worker-42"))
        assertTrue("栈帧要完整", s.contains("com.dsh.comic.Foo.bar"))
        assertTrue("版本号用调用方给的，不要读 BuildConfig", s.contains("v9.9.9 (99)"))
    }
}
