package com.dsh.comic

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * 阅读器里那几个**内部对话框**的构建冒烟测试。
 *
 * ## 为什么要有这一组
 * `交接-20261030-软件介绍与下一步可选.md` 的 C1 写着：
 * 「目录 / 书签 / 跳页那几个 `AlertDialog` 从没手点过（今天的 P0 就是这类）」。
 * 而 2026-10-25 的 P0（长按书架必崩）恰好就死在这类代码上 ——
 * `AlertDialog.show()` 刚返回时视图还没挂窗口，`rootWindowInsets` 是 null。
 *
 * 这些对话框的共同点：**只在特定手势下才出现**，截图审计永远覆盖不到。
 * 所以这里用反射直接调它们，只验证一件事：**搭得出来、不崩**。
 * 抓不到"长得难看"，但这一页唯一的致命问题就是崩。
 *
 * ## 为什么不 `click` 而是反射
 * 它们全是 `private fun`，触发路径要先开书 → 翻页 → 长按/点底栏。在 Robolectric 里
 * 开书走的是 `Dispatchers.IO` 的协程，等它完成只能轮询，测试会变得又慢又飘。
 * 反射直接调目标方法，把不确定性挡在外面 —— 这些方法本身**不依赖会话是否已打开**
 * （目录来自 Intent 的 `ch_json`，书签/跳页只用到页数）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class ReaderDialogsSmokeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 手工 PNG 头：`ImageSize` 只读前 24 字节，不需要真编码器（同 ComicSessionSizeWarmTest） */
    private fun pngBytes(w: Int, h: Int): ByteArray {
        val b = ByteArray(33)
        b[0] = 0x89.toByte(); b[1] = 0x50; b[2] = 0x4E; b[3] = 0x47
        b[4] = 0x0D; b[5] = 0x0A; b[6] = 0x1A; b[7] = 0x0A
        b[8] = 0; b[9] = 0; b[10] = 0; b[11] = 13
        b[12] = 0x49; b[13] = 0x48; b[14] = 0x44; b[15] = 0x52
        fun put32(off: Int, v: Int) { for (i in 0..3) b[off + i] = (v ushr ((3 - i) * 8)).toByte() }
        put32(16, w); put32(20, h)
        b[24] = 8; b[25] = 2
        return b
    }

    /** 起一个带 n 章目录的阅读器（目录从 Intent 来，不需要真的联网） */
    private fun launch(n: Int = 3): ReaderActivity {
        val dir = tmp.newFolder("book")
        File(dir, "001.png").writeBytes(pngBytes(800, 1200))

        val chs = JSONArray()
        for (i in 1..n) {
            chs.put(JSONObject().put("t", "第 $i 话").put("u", "https://example.invalid/ch/$i"))
        }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(ctx, ReaderActivity::class.java).apply {
            putExtra(ReaderActivity.EXTRA_URI, Uri.fromFile(dir).toString())
            putExtra(ReaderActivity.EXTRA_TITLE, "对话框冒烟")
            putExtra(ReaderActivity.EXTRA_KIND, Comic.Kind.FOLDER.name)
            putExtra(ReaderActivity.EXTRA_CH_JSON, chs.toString())
            putExtra(ReaderActivity.EXTRA_CH_INDEX, 1)
            // 不传 ch_source_id：src 为 null 时走"本地书"分支，
            // 目录面板不出现缓存 chip（那条路已有 ChapterListModelTest 覆盖）
        }
        val a = Robolectric.buildActivity(ReaderActivity::class.java, intent).setup().get()
        idle()
        return a
    }

    private fun idle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    /** 按名字 + 参数个数精确找 private 方法（避免同名重载抓错） */
    private fun call(target: Any, name: String, vararg args: Any?) {
        val m = target.javaClass.declaredMethods.firstOrNull {
            it.name == name && it.parameterTypes.size == args.size
        } ?: error("找不到方法 $name/${args.size}")
        m.isAccessible = true
        m.invoke(target, *args)
        idle()
    }

    @Test
    fun readerStarts() {
        val a = launch()
        assertNotNull(a)
        assertFalse("有合法漫画目录时不该立刻结束", a.isFinishing)
    }

    /** 章节目录面板：3 话的自定义 Dialog（内部是 RecyclerView + 搜索框 + chip + 方向按钮） */
    @Test
    fun chapterListDialogBuilds() {
        call(launch(), "showChapterList")
    }

    /** 多章目录：128 话是真实连载的常见量级，列表高度会被封顶到 55% 屏高 */
    @Test
    fun chapterListDialogHandlesLongCatalog() {
        call(launch(n = 128), "showChapterList")
    }

    /** 跳页框 */
    @Test
    fun jumpToPageDialogBuilds() {
        call(launch(), "askJumpToPage", 5)
    }

    /** 页级书签：没有书签时走 Feedback（不弹框）；有书签时弹列表 */
    @Test
    fun pageBookmarksDialogBuildsBothWhenEmptyAndWhenFilled() {
        val a = launch()
        call(a, "showPageBookmarks", "no-such-book", 5)

        // 塞两个书签再弹一次
        PageBookmarks.add(a, "smoke-book", 0)
        PageBookmarks.add(a, "smoke-book", 2)
        call(a, "showPageBookmarks", "smoke-book", 5)
    }

    /** 阅读调节面板（字号 / 自动滚动速度 / 夜间调光，三个 SeekBar） */
    @Test
    fun tunePanelBuilds() {
        call(launch(), "showTunePanel")
    }

    /**
     * 译文对照面板 —— 2026-10-30 改过配色（原来写死白色，日间模式白字压浅底看不见）。
     * 这里只保证它能搭出来；**颜色对不对必须真机看**。
     */
    @Test
    fun translationDialogBuilds() {
        val pairs = listOf("おはよう" to "早上好", "どこへ行くの" to "", "佐藤さん" to "佐藤老弟")
        call(launch(), "buildTranslationDialog", pairs, emptyList<Any>(), listOf("凡歌"), null)
    }

    /** 重复页报告 */
    @Test
    fun duplicateReportDialogBuilds() {
        val groups = listOf(
            PageDedup.Group(keep = 0, dups = listOf(PageDedup.Dup(index = 1, distance = 0, adjacent = true))),
            PageDedup.Group(
                keep = 5,
                dups = listOf(
                    PageDedup.Dup(index = 6, distance = 2, adjacent = true),
                    PageDedup.Dup(index = 9, distance = 3, adjacent = false),
                )
            ),
        )
        call(launch(), "showDuplicateReport", groups)
    }

    // ------------------------------------------------------------------
    //  AI 上色预览（2026-10-31）
    //
    //  只测"两个出口的对话框能建出来" —— 真正的推理在 JVM 上跑不了
    //  （ORT 是 Android ABI 的 native 库，`System.loadLibrary` 在测试 JVM 上必然失败），
    //  那部分只能真机验证。但"点了没反应"最常见的形态恰恰是**对话框构建时崩**
    //  （布局参数 / 位图 / 主题色），这两条守住它。
    // ------------------------------------------------------------------

    /** 跳过分支：彩页 / 空白页 / 模型加载失败都要能弹出来说明原因。 */
    @Test
    fun colorizeSkipDialogBuilds() {
        call(launch(), "showColorizeSkip", "这页已经是彩色的（彩度 50 ≥ 10），不需要上色")
    }

    /** 成功分支：标题带耗时、视图固定高度（不限高会把按钮顶出屏幕）。 */
    @Test
    fun colorizeResultDialogBuilds() {
        val bmp = Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888)
        call(launch(), "showColorizeResult", bmp, 4300L, false)
    }

    /**
     * 成功分支 + "彩度落在模糊区"的提醒（0.13.47 新增的那一段文案）。
     *
     * 单独一条：多出来的一大段文字会把 `.setMessage()` 撑高，配上固定高度的
     * 图片视图，在窄屏上有把按钮顶出屏幕的风险 —— 那正是这个冒烟测试要守的东西。
     */
    @Test
    fun colorizeResultDialogBuildsWithUnsureNote() {
        val bmp = Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888)
        call(launch(), "showColorizeResult", bmp, 12300L, true)
    }

    /** 章节缓存体积：正数分级走 [Fmt.bytes]，未知体积（<= 0）回落到「已缓存」。 */
    @Test
    fun cachedSizeLabelDelegatesToFmtAndKeepsCachedFallback() {
        assertEquals("1.5 MB", ReaderActivity.cachedSizeLabel(1024L * 1024 * 3 / 2))
        assertEquals("2 KB", ReaderActivity.cachedSizeLabel(2048))
        assertEquals("1 B", ReaderActivity.cachedSizeLabel(1))
        assertEquals("已缓存", ReaderActivity.cachedSizeLabel(0))
        assertEquals("已缓存", ReaderActivity.cachedSizeLabel(-5))
    }
}
