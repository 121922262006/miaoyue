package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染图规划器单测（纯逻辑）。
 *
 * 拿**真实的** S / M 着色器来规划 —— 这是「M 档能不能接上」的正面证据：
 * 稠密层的 7 个输入必须各自解析到正确的名字与尺寸，峰值显存必须算得出来。
 */
class Anime4kPlanTest {

    private fun passes(name: String): List<Anime4kShader.Pass> =
        Anime4kShader.parse(
            javaClass.classLoader!!.getResourceAsStream("anime4k/$name")!!
                .bufferedReader().use { it.readText() }
        )

    private val s = { passes("Anime4K_Upscale_CNN_x2_S.glsl") }
    private val m = { passes("a4k_up_m.glsl") }

    // ---------- S 档（直线网络）----------

    @Test
    fun planS_isALine() {
        val p = Anime4kPlan.plan(s(), 8, 8)!!
        assertEquals(5, p.passCount)
        assertEquals(16, p.outW)
        assertEquals(16, p.outH)
        // 每一步只有一个输入（除了最后的 Depth-to-Space 要"上一张 + 原图"）
        assertEquals(listOf("MAIN"), p.steps[0].inputs.map { it.name })
        assertEquals(listOf("MAIN", "conv2d_last_tf"), p.steps.last().inputs.map { it.name })
    }

    @Test
    fun planS_sourceTextureIsCountedFromTheStart() {
        val src = Anime4kPlan.plan(s(), 8, 8)!!
        // 原图 8x8 RGBA8 = 256 字节，一开头就该在账上
        assertTrue("峰值至少要有原图：${src.peakBytes}", src.peakBytes >= 8L * 8 * Anime4kPlan.BYTES_RGBA)
    }

    // ---------- M 档（稠密连接）----------

    @Test
    fun planM_hasNineSteps() {
        val p = Anime4kPlan.plan(m(), 8, 8)!!
        assertEquals(9, p.passCount)
        assertEquals(16, p.outW)
        assertEquals(16, p.outH)
    }

    @Test
    fun planM_denseStepResolvesSevenDistinctTextures() {
        // ★ 这就是"ping-pong 必须换掉"的原因：7 个输入是 7 张不同的纹理，不是"上一张"
        val p = Anime4kPlan.plan(m(), 8, 8)!!
        val dense = p.steps[7]
        assertEquals(7, dense.inputs.size)
        assertEquals(
            listOf(
                "conv2d_tf", "conv2d_1_tf", "conv2d_2_tf", "conv2d_3_tf",
                "conv2d_4_tf", "conv2d_5_tf", "conv2d_6_tf"
            ),
            dense.inputs.map { it.name }
        )
        assertEquals("稠密层不该改变分辨率", 8, dense.outW)
        assertTrue("7 张输入都应是源页尺寸（8x8）", dense.inputs.all { it.w == 8 && it.h == 8 })
    }

    @Test
    fun planM_intermediateLayersAreFloat_butOutputIsNot() {
        val p = Anime4kPlan.plan(m(), 8, 8)!!
        assertTrue("中间层必须有符号（CReLU 要 relu(-x)）", p.steps.dropLast(1).all { it.floatOut })
        assertFalse("最后一步要能回读，用 RGBA8", p.steps.last().floatOut)
    }

    @Test
    fun planM_releasesTheSevenTexturesAfterDenseLayer() {
        val p = Anime4kPlan.plan(m(), 8, 8)!!
        assertEquals(
            "稠密层之后应释放它读过的 7 张（没有更晚的读者了）",
            listOf(
                "conv2d_tf", "conv2d_1_tf", "conv2d_2_tf", "conv2d_3_tf",
                "conv2d_4_tf", "conv2d_5_tf", "conv2d_6_tf"
            ),
            p.steps[7].release
        )
        // 最后一步之后：原图与 conv2d_last_tf 都没人再读了
        assertEquals(listOf("MAIN", "conv2d_last_tf"), p.steps[8].release)
    }

    @Test
    fun planM_denseStepKeepsHoldingTheChain() {
        // 前 7 步是一条链，谁都不能提前释放（稠密层还要回头读它们）
        val p = Anime4kPlan.plan(m(), 8, 8)!!
        for (i in 0..6) {
            assertEquals("第 ${i + 1} 步不该释放任何纹理：${p.steps[i].release}", emptyList<String>(), p.steps[i].release)
        }
    }

    @Test
    fun planM_peakIsHigherThanS() {
        // M 稠密层峰值要同时活着 7 张 float 纹理 —— 这就是它挑机型的原因，也是选档的依据
        val pm = Anime4kPlan.plan(m(), 64, 64)!!
        val ps = Anime4kPlan.plan(s(), 64, 64)!!
        assertTrue("M 峰值 ${pm.peakBytes} 应高于 S ${ps.peakBytes}", pm.peakBytes > ps.peakBytes)
    }

    @Test
    fun planM_peakMatchesHandComputedValue_atEightByEight() {
        // 8x8 源：conv 中间层 512 B/张（8B/px），输出 16x16 RGBA8 = 1024 B
        // 峰值出现在稠密层：原图 256 + 7 张 conv 各 512 + 稠密层输出 512 = 4352
        val p = Anime4kPlan.plan(m(), 8, 8)!!
        assertEquals(4352L, p.peakBytes)
    }

    // ---------- 选档（入参是**有效峰值**：整页装不下时用分块后的峰值）----------

    @Test
    fun pick_startsFromTheFirstCandidateWhenItFits() {
        assertEquals(0, Anime4kPlan.pick(listOf("M" to 1000L, "S" to 500L), Long.MAX_VALUE))
    }

    @Test
    fun pick_startsFromSmallerTierWhenBudgetIsTight() {
        assertEquals(1, Anime4kPlan.pick(listOf("M" to 1000L, "S" to 500L), 700L))
    }

    @Test
    fun pick_keepsRunningTheCheapestTierEvenWithoutBudget() {
        // 加 M 档之前 S 档就一直这么跑着；预算再紧也不该把它关掉（否则是"上了新档反而变差"）
        assertEquals(1, Anime4kPlan.pick(listOf("M" to 1000L, "S" to 500L), 0L))
    }

    @Test
    fun pick_emptyCandidates_isNull() {
        assertNull(Anime4kPlan.pick(emptyList(), 1L))
    }

    // ---------- effectivePeak（选档看的是"分块后"，不是整页）----------

    @Test
    fun effectivePeak_usesWholePageWhenItFits() {
        val whole = Anime4kPlan.plan(m(), 64, 64)!!
        val cap = whole.peakBytes * 2
        assertEquals(whole.peakBytes, Anime4kPlan.effectivePeak(whole, null, cap))
    }

    @Test
    fun effectivePeak_fallsBackToBandPeakWhenWholePageDoesNotFit() {
        // ★ 回归：大页面里 M 档整页峰值必然超预算，但**分块后**装得下 ——
        //   选档必须认这个，否则分块就白做了（M 永远不会被考虑）
        val w = 64
        val h = 2048
        val whole = Anime4kPlan.plan(m(), w, h)!!
        val cap = Anime4kPlan.plan(m(), w, 256)!!.peakBytes
        val tiling = Anime4kPlan.tiling(m(), w, h, cap)!!
        assertTrue("整页确实装不下", whole.peakBytes > cap)
        assertEquals(tiling.bandPeakBytes, Anime4kPlan.effectivePeak(whole, tiling, cap))
    }

    @Test
    fun effectivePeak_isMaxWhenNeitherFits() {
        val whole = Anime4kPlan.plan(m(), 64, 64)!!
        assertEquals(Long.MAX_VALUE, Anime4kPlan.effectivePeak(whole, null, 1L))
    }

    @Test
    fun effectivePeak_letsTailPageStillPickTheBetterTier() {
        // 端到端形状：大页面 + 分块 → 起始档仍是 M（而不是退到 S）
        val w = 64
        val h = 2048
        val cap = Anime4kPlan.plan(m(), w, 256)!!.peakBytes
        val wholeM = Anime4kPlan.plan(m(), w, h)!!
        val tilingM = Anime4kPlan.tiling(m(), w, h, cap)!!
        val wholeS = Anime4kPlan.plan(s(), w, h)!!
        val tilingS = Anime4kPlan.tiling(s(), w, h, cap)
        val peaks = listOf(
            "M" to Anime4kPlan.effectivePeak(wholeM, tilingM, cap),
            "S" to Anime4kPlan.effectivePeak(wholeS, tilingS, cap),
        )
        assertEquals("分块后 M 装得下就该从 M 开始", 0, Anime4kPlan.pick(peaks, cap))
    }

    // ---------- 分块（大页面）----------

    @Test
    fun tiling_isNotNeededWhenWholePageFits() {
        // 整页就装得下 → 返回 null（调用方照旧整页渲染）
        val whole = Anime4kPlan.plan(s(), 64, 64)!!
        assertNull(Anime4kPlan.tiling(s(), 64, 64, whole.peakBytes))
        assertNull(Anime4kPlan.tiling(s(), 64, 64, whole.peakBytes * 4))
    }

    @Test
    fun tiling_splitsTallPageIntoBandsWithinBudget() {
        // 64×2048 的条漫页：整页装不下，按"一条 256 行"的预算切
        val w = 64
        val h = 2048
        val cap = Anime4kPlan.plan(m(), w, 256)!!.peakBytes
        val t = Anime4kPlan.tiling(m(), w, h, cap)!!
        assertTrue("应该切成多条：${t.bands.size}", t.bands.size > 1)
        assertTrue("每条峰值（${t.bandPeakBytes}）应在上限（$cap）内", t.bandPeakBytes <= cap)
    }

    @Test
    fun tiling_bandsCoverEveryRowExactlyOnce() {
        val w = 64
        val h = 1000
        val cap = Anime4kPlan.plan(m(), w, 200)!!.peakBytes
        val t = Anime4kPlan.tiling(m(), w, h, cap)!!
        assertEquals("第一条要从 0 开始", 0, t.bands.first().y0)
        assertEquals("最后一条要盖到末尾", h, t.bands.last().y1)
        for (i in 0 until t.bands.size - 1) {
            assertEquals("第 $i 条与下一条之间不能有缝/重叠", t.bands[i].y1, t.bands[i + 1].y0)
            assertTrue("每条至少要有一行有效输出", t.bands[i].y1 > t.bands[i].y0)
        }
    }

    @Test
    fun tiling_haloIsClampedAtImageEdges() {
        val w = 64
        val h = 900
        val cap = Anime4kPlan.plan(m(), w, 200)!!.peakBytes
        val t = Anime4kPlan.tiling(m(), w, h, cap)!!
        assertEquals("第一条的纹理要从 0 开始（上边没有 halo）", 0, t.bands.first().texY0)
        assertEquals("最后一条的纹理要到末尾（下边没有 halo）", h, t.bands.last().texY1)
        for (b in t.bands) {
            assertTrue("纹理区间要包住有效区间", b.texY0 <= b.y0 && b.texY1 >= b.y1)
            assertTrue("halo 不该超过 ${Anime4kPlan.HALO}", b.y0 - b.texY0 <= Anime4kPlan.HALO)
            assertTrue("halo 不该超过 ${Anime4kPlan.HALO}", b.texY1 - b.y1 <= Anime4kPlan.HALO)
        }
    }

    @Test
    fun tiling_haloCoversReceptiveField() {
        // M 档是 7 层 3×3 卷积 → 感受野半径 7；halo 必须 ≥ 它，否则块边界会出现接缝
        assertTrue("halo 要盖住感受野：${Anime4kPlan.HALO}", Anime4kPlan.HALO >= 7)
    }

    @Test
    fun tiling_differsFromWholePageByBandsOnly() {
        // 分块规划的峰值应当明显低于整页（否则分块没意义）
        val w = 64
        val h = 2048
        val whole = Anime4kPlan.plan(m(), w, h)!!
        val cap = Anime4kPlan.plan(m(), w, 256)!!.peakBytes
        val t = Anime4kPlan.tiling(m(), w, h, cap)!!
        assertTrue("分块峰值 ${t.bandPeakBytes} 应远低于整页 ${whole.peakBytes}", t.bandPeakBytes < whole.peakBytes / 2)
    }

    @Test
    fun tiling_returnsNullWhenEvenTheSmallestBandDoesNotFit() {
        // 页太宽：哪怕只切 1 行，峰值也超预算 → 分块救不了（调用方回落）
        val w = 4096
        val h = 4096
        assertNull(Anime4kPlan.tiling(m(), w, h, 1024L))
    }

    @Test
    fun tiling_degenerateInputs_returnNull() {
        val cap = Anime4kPlan.plan(s(), 64, 64)!!.peakBytes
        assertNull(Anime4kPlan.tiling(emptyList(), 64, 64, cap))
        assertNull(Anime4kPlan.tiling(s(), 0, 64, cap))
        assertNull(Anime4kPlan.tiling(s(), 64, 0, cap))
    }

    // ---------- 健壮性 ----------

    @Test
    fun plan_degenerateInputs_returnsNull() {
        assertNull(Anime4kPlan.plan(emptyList(), 8, 8))
        assertNull(Anime4kPlan.plan(s(), 0, 8))
        assertNull(Anime4kPlan.plan(s(), 8, -1))
    }

    @Test
    fun plan_unknownBind_returnsNull() {
        // 手工造一个"读了没人产出的名字"的 pass 列表 —— 规划不出来就该老实返回 null（上层回落）
        val bad = """
            //!DESC broken
            //!HOOK MAIN
            //!BIND nonexistent_texture
            vec4 hook() {
                return vec4(1.0);
            }
        """.trimIndent()
        val parsed = Anime4kShader.parse(bad)
        assertEquals(1, parsed.size)
        assertNull(Anime4kPlan.plan(parsed, 8, 8))
    }

    @Test
    fun plan_missingSaveName_getsSyntheticName() {
        val one = """
            //!DESC unnamed
            //!HOOK MAIN
            //!BIND MAIN
            //!WIDTH MAIN.w 2 *
            vec4 hook() {
                return MAIN_texOff(vec2(0.0));
            }
        """.trimIndent()
        val p = Anime4kPlan.plan(Anime4kShader.parse(one), 8, 8)!!
        assertEquals(1, p.passCount)
        assertEquals(16, p.outW)
        assertNotNull(p.steps[0].outName)
        assertTrue("没写 //!SAVE 时给个合成名字", p.steps[0].outName.startsWith("out"))
    }

    @Test
    fun plan_missingWidthDirective_fallsBackToFirstInputSize() {
        val one = """
            //!DESC no-width
            //!HOOK MAIN
            //!BIND MAIN
            vec4 hook() {
                return MAIN_texOff(vec2(0.0));
            }
        """.trimIndent()
        assertEquals("没有 //!WIDTH 时 widthRef 为空", "", Anime4kShader.parse(one)[0].widthRef)
        val p = Anime4kPlan.plan(Anime4kShader.parse(one), 8, 4)!!
        assertEquals(8, p.outW)
        assertEquals(4, p.outH)
        assertEquals(1f, Anime4kShader.parse(one)[0].scale, 0f)
    }
}
