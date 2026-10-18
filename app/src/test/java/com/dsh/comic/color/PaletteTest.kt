package com.dsh.comic.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 调色板纯算法测试（纯 JVM，无 Robolectric —— [Palette] 不依赖 Android）。
 *
 * ★ 为什么钉死这些用例：「跨页颜色一致」是这个功能的第一需求，
 *   聚类不确定/吸附失手，症状和术语表那个 bug 一样 —— 单页看不出来，
 *   翻到后面才发现「同一个人换了两套头发色」。必须在算法层用测试钉死。
 */
class PaletteTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        0xFF000000.toInt() or (r shl 16) or (g shl 8) or b

    private fun rOf(c: Int) = (c shr 16) and 0xFF
    private fun gOf(c: Int) = (c shr 8) and 0xFF
    private fun bOf(c: Int) = c and 0xFF

    /** 每通道最大差（测试里的「接近」判据）。 */
    private fun channelDiff(a: Int, b: Int): Int =
        max(abs(rOf(a) - rOf(b)), max(abs(gOf(a) - gOf(b)), abs(bOf(a) - bOf(b))))

    // ---------- cluster ----------

    @Test
    fun `三种颜色聚成三个主色且接近输入`() {
        val red = rgb(214, 69, 65)
        val green = rgb(88, 178, 66)
        val blue = rgb(52, 120, 216)
        val pixels = IntArray(300) { when (it / 100) { 0 -> red; 1 -> green; else -> blue } }
        val got = Palette.cluster(pixels, 3)
        assertEquals("三个分离色块应聚出 3 个主色", 3, got.size)
        val refs = listOf(red, green, blue)
        for (c in got) {
            val best = refs.minOf { channelDiff(it, c) }
            assertTrue("主色 $c 应接近某个输入色（差 $best）", best < 8)
        }
    }

    @Test
    fun `单一颜色输入时只返回一个主色`() {
        val c = rgb(250, 240, 230)
        val pixels = IntArray(500) { c }
        val got = Palette.cluster(pixels, k = 10)
        assertEquals("不足 k 时返回实际数量", 1, got.size)
        assertEquals("不能返回重复色", 1, got.distinct().size)
        assertEquals("全同像素的中心就是它本身", c, got[0])
    }

    @Test
    fun `同一输入两次聚类结果完全一致`() {
        // 4 种颜色循环 400 次：k=8 > 实际色数，专门考察「加中心加到没得加就停」的确定性
        val refs = listOf(rgb(214, 69, 65), rgb(88, 178, 66), rgb(52, 120, 216), rgb(240, 200, 80))
        val pixels = IntArray(400) { refs[it % refs.size] }
        val a = Palette.cluster(pixels, 8)
        val b = Palette.cluster(pixels, 8)
        assertEquals("同一输入必须得到同一调色板，否则用户会觉得功能不稳定", a, b)
        assertEquals(refs.toSet(), a.toSet())
    }

    // ---------- snap ----------

    @Test
    fun `strength 为 0 时原色不动`() {
        val color = rgb(10, 250, 10)
        val palette = listOf(rgb(214, 69, 65), rgb(88, 178, 66), rgb(52, 120, 216))
        assertEquals(color, Palette.snap(color, palette, 0f))
    }

    @Test
    fun `strength 为 1 时完全替换为最近主色`() {
        val color = rgb(10, 250, 10)                       // 偏绿，最近的是 green
        val palette = listOf(rgb(214, 69, 65), rgb(88, 178, 66), rgb(52, 120, 216))
        assertEquals(rgb(88, 178, 66), Palette.snap(color, palette, 1f))
    }

    @Test
    fun `strength 取中间值时结果落在原色与最近主色之间`() {
        val color = rgb(250, 10, 10)
        val near = rgb(200, 60, 60)
        val got = Palette.snap(color, listOf(near), 0.5f)
        for (ch in 0..2) {
            val ca = arrayOf(rOf(color), gOf(color), bOf(color))[ch]
            val cb = arrayOf(rOf(near), gOf(near), bOf(near))[ch]
            val v = arrayOf(rOf(got), gOf(got), bOf(got))[ch]
            val lo = min(ca, cb) - 1                       // ±1 容忍取整误差
            val hi = max(ca, cb) + 1
            assertTrue("通道 $ch 的 $v 应在 [$lo, $hi] 内", v in lo..hi)
        }
    }

    @Test
    fun `空调色板时 snap 不崩且返回原色`() {
        val color = rgb(120, 30, 200)
        assertEquals(color, Palette.snap(color, emptyList(), 0.7f))
    }
}
