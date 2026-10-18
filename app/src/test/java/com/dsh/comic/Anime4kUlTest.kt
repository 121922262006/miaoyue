package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UL 档单测（2026-10-18 加入，取代 M 成为首档）。
 *
 * UL 是 Anime4K v4.x 的「大」档，与 v3.2 的 M/S 有两处结构差异，正是这里要钉住的：
 * - 层数多（25 层卷积）；末层**不再是 Depth-to-Space**，而是卷积直接渲染到 2× 网格；
 * - 末层以 `return result + MAIN_tex(MAIN_pos)` **把残差加回原图**，所以它必须 BIND `MAIN`。
 *
 * 只钉"随包发布的那个文件能被解析、且能规划出一张整页的 2× 输出图"；
 * 真正的编译/执行只能在设备上跑（见 [Anime4kGl]）。
 */
class Anime4kUlTest {

    private fun ul(): String =
        javaClass.classLoader!!.getResourceAsStream("anime4k/Anime4K_Upscale_CNN_x2_UL.glsl")!!
            .bufferedReader().use { it.readText() }

    private fun passes() = Anime4kShader.parse(ul())

    @Test
    fun parses_manyPasses() {
        val p = passes()
        assertTrue("UL 应解析出多层的 pass，实得 ${p.size}", p.size >= 20)
    }

    @Test
    fun onlyLastPass_upscalesTo2x() {
        val p = passes()
        assertEquals("末层卷积应直接渲染到 2× 网格", 2f, p.last().scale)
        assertEquals("除末层外都应保持分辨率", 1f, p[p.size - 2].scale)
    }

    @Test
    fun lastPass_bindsMain_forResidual() {
        val p = passes()
        assertTrue("末层要把残差加回原图，必须 BIND MAIN：${p.last().binds}", p.last().binds.contains("MAIN"))
    }

    @Test
    fun plans_wholePageAt2x() {
        val p = Anime4kPlan.plan(passes(), 1280, 1707)
        assertNotNull("UL 应能规划出一张整页的渲染图", p)
        assertEquals("输出宽应为源宽 2×", 2560, p!!.outW)
        assertEquals("输出高应为源高 2×", 3414, p.outH)
        assertTrue("应记录 pass 数：${p.passCount}", p.passCount >= 20)
    }
}
