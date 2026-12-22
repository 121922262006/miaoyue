package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型选择弹窗（v0.13.460 UI 专项 P0）的展示纯逻辑单测。
 *
 * 覆盖：模型条目 → 状态判定 / 徽标文案 / 语义色阶 / 尺寸列文本 / 无障碍描述，
 * 以及模型名长文本截断与空白兜底。这些函数不依赖 Context / Android 控件，
 * 断言具体文案与枚举取值，不写「不抛异常」式空测试。
 */
class LlmModelRowFormatTest {

    // ---- 状态判定 + 徽标文案 + 语义色阶 ----

    @Test
    fun `已下载且当前加载的就是它 → 已就绪 · ok 色阶`() {
        val status = Pages.LlmModelRow.statusOf(
            downloaded = true, readyFor = true, downloading = false,
            failed = false, hasPartial = false, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.READY, status)
        assertEquals("已就绪", Pages.LlmModelRow.badgeText(status))
        assertEquals(Pages.LlmBadgeTone.OK, Pages.LlmModelRow.badgeTone(status))
    }

    @Test
    fun `已下载但未加载 → 已下载 · info 色阶`() {
        val status = Pages.LlmModelRow.statusOf(
            downloaded = true, readyFor = false, downloading = false,
            failed = false, hasPartial = false, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.DOWNLOADED, status)
        assertEquals("已下载", Pages.LlmModelRow.badgeText(status))
        assertEquals(Pages.LlmBadgeTone.INFO, Pages.LlmModelRow.badgeTone(status))
    }

    @Test
    fun `下载进行中 → 下载中 · info 色阶`() {
        val status = Pages.LlmModelRow.statusOf(
            downloaded = false, readyFor = false, downloading = true,
            failed = false, hasPartial = false, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.DOWNLOADING, status)
        assertEquals("下载中", Pages.LlmModelRow.badgeText(status))
        assertEquals(Pages.LlmBadgeTone.INFO, Pages.LlmModelRow.badgeTone(status))
    }

    @Test
    fun `下载失败 → 下载失败 · err 色阶`() {
        val status = Pages.LlmModelRow.statusOf(
            downloaded = false, readyFor = false, downloading = false,
            failed = true, hasPartial = false, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.FAILED, status)
        assertEquals("下载失败", Pages.LlmModelRow.badgeText(status))
        assertEquals(Pages.LlmBadgeTone.ERR, Pages.LlmModelRow.badgeTone(status))
    }

    @Test
    fun `有 part 残留 → 已中断 · err 色阶`() {
        val status = Pages.LlmModelRow.statusOf(
            downloaded = false, readyFor = false, downloading = false,
            failed = false, hasPartial = true, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.PAUSED, status)
        assertEquals("已中断", Pages.LlmModelRow.badgeText(status))
        assertEquals(Pages.LlmBadgeTone.ERR, Pages.LlmModelRow.badgeTone(status))
    }

    @Test
    fun `无公开直链 → 需导入 · warn 色阶`() {
        val status = Pages.LlmModelRow.statusOf(
            downloaded = false, readyFor = false, downloading = false,
            failed = false, hasPartial = false, hasUrl = false,
        )
        assertEquals(Pages.LlmModelStatus.NO_LINK, status)
        assertEquals("需导入", Pages.LlmModelRow.badgeText(status))
        assertEquals(Pages.LlmBadgeTone.WARN, Pages.LlmModelRow.badgeTone(status))
    }

    @Test
    fun `普通未下载 → 未下载 · neutral 色阶`() {
        val status = Pages.LlmModelRow.statusOf(
            downloaded = false, readyFor = false, downloading = false,
            failed = false, hasPartial = false, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.NOT_DOWNLOADED, status)
        assertEquals("未下载", Pages.LlmModelRow.badgeText(status))
        assertEquals(Pages.LlmBadgeTone.NEUTRAL, Pages.LlmModelRow.badgeTone(status))
    }

    @Test
    fun `未知状态兜底文案与 neutral 色阶`() {
        assertEquals("未知", Pages.LlmModelRow.badgeText(Pages.LlmModelStatus.UNKNOWN))
        assertEquals(Pages.LlmBadgeTone.NEUTRAL, Pages.LlmModelRow.badgeTone(Pages.LlmModelStatus.UNKNOWN))
    }

    @Test
    fun `状态优先级：下载中压过失败，失败压过已就绪`() {
        // 下载中优先：即便文件已在本地，也先报「下载中」
        val downloading = Pages.LlmModelRow.statusOf(
            downloaded = true, readyFor = true, downloading = true,
            failed = true, hasPartial = true, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.DOWNLOADING, downloading)

        // 失败优先于已就绪：加载失败不能冒充「已就绪」
        val failed = Pages.LlmModelRow.statusOf(
            downloaded = true, readyFor = true, downloading = false,
            failed = true, hasPartial = false, hasUrl = true,
        )
        assertEquals(Pages.LlmModelStatus.FAILED, failed)
    }

    // ---- 尺寸列文本 ----

    @Test
    fun `有直链的尺寸列按十进制 GB 格式化`() {
        assertEquals("1.1 GB", Pages.LlmModelRow.sizeText(true, 1_117_320_736L))
        assertEquals("5.0 GB", Pages.LlmModelRow.sizeText(true, 5_027_783_488L))
    }

    @Test
    fun `无直链不挂体积，尺寸列为无直链`() {
        assertEquals("无直链", Pages.LlmModelRow.sizeText(false, 1_117_320_704L))
    }

    // ---- 模型名截断 / 兜底 ----

    @Test
    fun `未超长的模型名原样保留`() {
        val name = "Qwen2.5 1.5B (Q4) · 手机推荐"
        assertEquals(name, Pages.LlmModelRow.truncateName(name))
    }

    @Test
    fun `超长模型名截断到上限并加省略号`() {
        val long = "x".repeat(Pages.LlmModelRow.NAME_MAX_CHARS + 1)
        val out = Pages.LlmModelRow.truncateName(long)
        assertEquals(Pages.LlmModelRow.NAME_MAX_CHARS + 1, out.length)
        assertEquals("…", out.takeLast(1))
        assertEquals("x".repeat(Pages.LlmModelRow.NAME_MAX_CHARS), out.dropLast(1))
    }

    @Test
    fun `刚好等于上限的模型名不加省略号`() {
        val exact = "y".repeat(Pages.LlmModelRow.NAME_MAX_CHARS)
        assertEquals(exact, Pages.LlmModelRow.truncateName(exact))
    }

    @Test
    fun `空白模型名兜底为未命名并去除首尾空格`() {
        assertEquals("未命名", Pages.LlmModelRow.truncateName(""))
        assertEquals("未命名", Pages.LlmModelRow.truncateName("   "))
        assertEquals("x", Pages.LlmModelRow.truncateName("  x "))
    }

    // ---- 无障碍描述 ----

    @Test
    fun `选中行描述包含已选中`() {
        val desc = Pages.LlmModelRow.describe(
            "Qwen2.5 1.5B (Q4)", "已就绪", "1.1 GB", selected = true,
        )
        assertEquals("Qwen2.5 1.5B (Q4)，已就绪，1.1 GB，已选中", desc)
        assertTrue(desc.contains("已选中"))
    }

    @Test
    fun `未选中行描述包含未选中`() {
        val desc = Pages.LlmModelRow.describe(
            "Sakura 1.5B (Q4)", "需导入", "无直链", selected = false,
        )
        assertEquals("Sakura 1.5B (Q4)，需导入，无直链，未选中", desc)
        assertTrue(desc.contains("未选中"))
    }
}
