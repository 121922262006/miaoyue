package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 超分纯逻辑层单测（P2-⑱）。
 *
 * 这一层刻意不碰 Android 框架：档位映射、锐化参数、以及**"什么时候值得超分"**的判定
 * 都是纯函数，能在这里钉死边界。真正画到屏幕上的 shader 由模拟器实测覆盖
 * （见 HANDOFF「已做：画质增强」）。
 */
class SuperResTest {

    // ---------- 档位映射 ----------

    @Test
    fun levelConstants_areStable() {
        assertEquals(0, SuperRes.LEVEL_OFF)
        assertEquals(1, SuperRes.LEVEL_SHARPEN)
        assertEquals(2, SuperRes.LEVEL_ENHANCE)
        assertEquals(3, SuperRes.LEVEL_GPU)
    }

    @Test
    fun labels_matchLevelsCount() {
        // 设置面板用 LABELS[档位] 显示当前值，数量必须对得上，否则越界闪退
        assertEquals(SuperRes.LEVELS.size, SuperRes.LABELS.size)
        assertEquals(4, SuperRes.LABELS.size)
    }

    @Test
    fun labelOf_outOfRange_fallsBackToOff() {
        assertEquals("关", SuperRes.labelOf(SuperRes.LEVEL_OFF))
        assertEquals("锐化（省电）", SuperRes.labelOf(SuperRes.LEVEL_SHARPEN))
        assertEquals("增强（更清晰）", SuperRes.labelOf(SuperRes.LEVEL_ENHANCE))
        assertEquals("AI 超分（GPU·最清晰）", SuperRes.labelOf(SuperRes.LEVEL_GPU))
        // 越界（老数据/脏数据）不能让设置页崩
        assertEquals("关", SuperRes.labelOf(-1))
        assertEquals("关", SuperRes.labelOf(99))
    }

    // ---------- GPU（AI 超分）档 ----------

    @Test
    fun isGpuLevel_onlyForGpuTier() {
        assertTrue(SuperRes.isGpuLevel(SuperRes.LEVEL_GPU))
        assertFalse(SuperRes.isGpuLevel(SuperRes.LEVEL_ENHANCE))
        assertFalse(SuperRes.isGpuLevel(SuperRes.LEVEL_OFF))
    }

    @Test
    fun gpuTier_needsHigherGainThanCpuTiers() {
        // Anime4K 是固定 2x 放大器：倍率 1.0 时跑一趟纯属浪费
        assertTrue(
            "GPU 档的最小倍率应高于 CPU 档",
            SuperRes.minGainFor(SuperRes.LEVEL_GPU) > SuperRes.minGainFor(SuperRes.LEVEL_ENHANCE)
        )
        assertEquals(1.5f, SuperRes.minGainFor(SuperRes.LEVEL_GPU), 0.001f)
    }

    @Test
    fun gpuTier_notTriggeredAtGainOne() {
        // 这是 GPU 档与 CPU 档的关键差别：gain=1.0 时 CPU 档会跑，GPU 档不该跑
        assertTrue(SuperRes.shouldApplyForScale(1f, SuperRes.LEVEL_ENHANCE))
        assertFalse(SuperRes.shouldApplyForScale(1f, SuperRes.LEVEL_GPU))
    }

    @Test
    fun gpuTier_triggeredWhenReallyUpscaling() {
        assertTrue(SuperRes.shouldApplyForScale(1.6f, SuperRes.LEVEL_GPU))
        assertTrue(SuperRes.shouldApplyForScale(3.2f, SuperRes.LEVEL_GPU))
    }

    @Test
    fun gpuTier_hasNoCpuSharpenParams() {
        // GPU 档的放大交给 CNN，不该再叠一层 CPU 锐化
        assertEquals(0f, SuperRes.sharpenStrength(SuperRes.LEVEL_GPU), 0.0001f)
        assertEquals(0, SuperRes.sampleRadius(SuperRes.LEVEL_GPU))
        assertEquals(0, SuperRes.haloSlack(SuperRes.LEVEL_GPU))
        assertFalse(SuperRes.edgeAdaptive(SuperRes.LEVEL_GPU))
    }

    @Test
    fun defaultLevel_isOff() {
        // 默认必须是关：超分会耗电，不能默认给所有人开
        assertEquals(SuperRes.LEVEL_OFF, SuperRes.DEFAULT_LEVEL)
    }

    // ---------- 锐化参数 ----------

    @Test
    fun sharpenStrength_offIsZero() {
        // 关档不能有任何锐化，否则"关"就是假的
        assertEquals(0f, SuperRes.sharpenStrength(SuperRes.LEVEL_OFF), 0.0001f)
    }

    @Test
    fun sharpenStrength_enhanceIsStrongerThanSharpen() {
        val s = SuperRes.sharpenStrength(SuperRes.LEVEL_SHARPEN)
        val e = SuperRes.sharpenStrength(SuperRes.LEVEL_ENHANCE)
        assertTrue("锐化档强度应 > 0", s > 0f)
        assertTrue("增强档强度应更大", e > s)
    }

    @Test
    fun edgeAdaptive_onlyEnhance() {
        assertFalse(SuperRes.edgeAdaptive(SuperRes.LEVEL_OFF))
        assertFalse(SuperRes.edgeAdaptive(SuperRes.LEVEL_SHARPEN))
        assertTrue(SuperRes.edgeAdaptive(SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun sampleRadius_offIsZero_andEnhanceLarger() {
        assertEquals(0, SuperRes.sampleRadius(SuperRes.LEVEL_OFF))
        assertEquals(1, SuperRes.sampleRadius(SuperRes.LEVEL_SHARPEN))
        assertEquals(2, SuperRes.sampleRadius(SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun haloSlack_offIsZero_andBounded() {
        // 关档不该有余量（本来就不处理）
        assertEquals(0, SuperRes.haloSlack(SuperRes.LEVEL_OFF))
        // 余量必须为正：为 0 = 夹在邻域极值内 = 硬边线条画完全无法锐化（第一版的坑）
        assertTrue(SuperRes.haloSlack(SuperRes.LEVEL_SHARPEN) > 0)
        assertTrue(SuperRes.haloSlack(SuperRes.LEVEL_ENHANCE) > 0)
        // 但也不能太大，否则白边/黑边肉眼可见
        assertTrue(SuperRes.haloSlack(SuperRes.LEVEL_SHARPEN) <= 64)
        assertTrue(SuperRes.haloSlack(SuperRes.LEVEL_ENHANCE) <= 64)
    }

    // ---------- ★ shouldApply 边界 ----------

    @Test
    fun shouldApply_offLevel_neverApplies() {
        // 关档：哪怕正在大幅放大也不做
        assertFalse(SuperRes.shouldApply(100, 100, 2000, 2000, SuperRes.LEVEL_OFF))
    }

    @Test
    fun shouldApply_zoomedIn_applies() {
        // 800 宽的图放到 1600 宽（gain=2）→ 该做
        assertTrue(SuperRes.shouldApply(800, 600, 1600, 1200, SuperRes.LEVEL_SHARPEN))
    }

    @Test
    fun shouldApply_clearlyDownscaled_doesNotApply() {
        // 4000 宽的图缩到 1000 显示（gain=0.25）→ 不做（缩小时锐化只会显脏）
        assertFalse(SuperRes.shouldApply(4000, 3000, 1000, 750, SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun shouldApply_atOneToOne_applies() {
        // 正好 1:1（gain=1.0 ≥ 0.95）→ 做
        assertTrue(SuperRes.shouldApply(1000, 1000, 1000, 1000, SuperRes.LEVEL_SHARPEN))
    }

    @Test
    fun shouldApply_usesMinAxis() {
        // 适宽场景：横向放大 (2000/800=2.5)，纵向缩小 (400/1200=0.33) →
        // 取较小者 0.33 < 0.95 → 不做。避免"纵向明明在缩小却按放大处理"。
        assertFalse(SuperRes.shouldApply(800, 1200, 2000, 400, SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun shouldApply_justBelowThreshold_doesNotApply() {
        // gain 略低于 0.95（940/1000）→ 不做
        assertFalse(SuperRes.shouldApply(1000, 1000, 940, 940, SuperRes.LEVEL_SHARPEN))
    }

    @Test
    fun shouldApply_justAtThreshold_applies() {
        // gain = 950/1000 = 0.95，边界包含 → 做
        assertTrue(SuperRes.shouldApply(1000, 1000, 950, 950, SuperRes.LEVEL_SHARPEN))
    }

    @Test
    fun shouldApply_degenerateSizes_neverApplies() {
        // 尺寸未就绪（0）时不能崩、也不能误判为"要超分"
        assertFalse(SuperRes.shouldApply(0, 0, 100, 100, SuperRes.LEVEL_ENHANCE))
        assertFalse(SuperRes.shouldApply(100, 100, 0, 0, SuperRes.LEVEL_ENHANCE))
        assertFalse(SuperRes.shouldApply(-5, 100, 100, 100, SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun shouldApply_minGainConstant_isSane() {
        // 阈值必须在 (0,1]：>1 会漏掉 1:1 的情况，<=0 会连缩小都做
        assertTrue(SuperRes.MIN_GAIN > 0f)
        assertTrue(SuperRes.MIN_GAIN <= 1f)
    }

    // ---------- shouldApplyForScale（阅读器实际用的入口）----------

    @Test
    fun shouldApplyForScale_offLevel_neverApplies() {
        assertFalse(SuperRes.shouldApplyForScale(4f, SuperRes.LEVEL_OFF))
    }

    @Test
    fun shouldApplyForScale_zoomedIn_applies() {
        assertTrue(SuperRes.shouldApplyForScale(2.5f, SuperRes.LEVEL_SHARPEN))
    }

    @Test
    fun shouldApplyForScale_belowOne_doesNotApply() {
        assertFalse(SuperRes.shouldApplyForScale(0.5f, SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun shouldApplyForScale_exactlyMinGain_applies() {
        assertTrue(SuperRes.shouldApplyForScale(SuperRes.MIN_GAIN, SuperRes.LEVEL_SHARPEN))
    }

    @Test
    fun shouldApplyForScale_degenerateInput_neverApplies() {
        // 倍率还没算出来（0 / NaN / Inf / 负数）时不能误判为"要超分"
        assertFalse(SuperRes.shouldApplyForScale(0f, SuperRes.LEVEL_ENHANCE))
        assertFalse(SuperRes.shouldApplyForScale(-1f, SuperRes.LEVEL_ENHANCE))
        assertFalse(SuperRes.shouldApplyForScale(Float.NaN, SuperRes.LEVEL_ENHANCE))
        assertFalse(SuperRes.shouldApplyForScale(Float.POSITIVE_INFINITY, SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun shouldApply_and_shouldApplyForScale_agreeOnPlainCase() {
        // 两轴同倍率（无切段）时，两个入口的结论必须一致
        val viaDims = SuperRes.shouldApply(1000, 1000, 2000, 2000, SuperRes.LEVEL_SHARPEN)
        val viaScale = SuperRes.shouldApplyForScale(2f, SuperRes.LEVEL_SHARPEN)
        assertEquals(viaDims, viaScale)
        assertTrue(viaDims)
    }

    // ---------- maxPixels（★ 第一版在这里踩过坑）----------

    @Test
    fun maxPixels_coversCommonScanPage() {
        // 回归测试：2000×3000（600 万像素）是常见扫描页降采样后的实际尺寸。
        // 第一版硬编码上限 4,000,000，导致这种页被整体跳过、功能形同虚设。
        val bigHeap = 512L * 1024 * 1024
        assertTrue(
            "512MB 堆下必须能覆盖 2000x3000（600万像素）",
            SuperRes.maxPixels(bigHeap) >= 6_000_000
        )
    }

    @Test
    fun maxPixels_smallHeapIsConservative() {
        // 小内存机（128MB 堆）应给出明显更小的上限，避免 OOM
        val small = SuperRes.maxPixels(128L * 1024 * 1024)
        val big = SuperRes.maxPixels(1024L * 1024 * 1024)
        assertTrue("小堆上限应更小：$small vs $big", small < big)
        assertTrue("小堆上限也不该低到不可用", small >= 1_000_000)
    }

    @Test
    fun maxPixels_isBounded() {
        // 上下界都要有：既不能小到没用，也不能大到撑爆堆
        assertTrue(SuperRes.maxPixels(1L) >= 1_000_000)
        assertTrue(SuperRes.maxPixels(Long.MAX_VALUE) <= 8_000_000)
    }

    @Test
    fun maxPixels_monotonicInHeap() {
        // 堆越大，允许的像素数不该反而变小
        val a = SuperRes.maxPixels(256L * 1024 * 1024)
        val b = SuperRes.maxPixels(512L * 1024 * 1024)
        assertTrue(b >= a)
    }

    // ---------- gpuTextureBudget（决定 M/S 选档）----------

    @Test
    fun gpuTextureBudget_isBounded() {
        // 小内存机不能拿到大预算（显存爆掉是整进程一起崩），大内存机也别贪
        assertTrue(SuperRes.gpuTextureBudget(1L) >= 24L * 1024 * 1024)
        assertTrue(SuperRes.gpuTextureBudget(Long.MAX_VALUE) <= 96L * 1024 * 1024)
    }

    @Test
    fun gpuTextureBudget_monotonicInHeap() {
        val small = SuperRes.gpuTextureBudget(256L * 1024 * 1024)
        val big = SuperRes.gpuTextureBudget(512L * 1024 * 1024)
        assertTrue("堆越大预算不该变小：$small vs $big", big >= small)
    }

    @Test
    fun gpuTextureBudget_fitsSDenseButMaybeNotM() {
        // 64 MB 预算下：S 档（≈28 B/px）能跑 2 M 像素的页，M 档（≈68 B/px）跑不动
        val budget = SuperRes.gpuTextureBudget(512L * 1024 * 1024)
        assertTrue("预算应在 64 MB 量级：$budget", budget >= 48L * 1024 * 1024)
        assertTrue("2M 像素的 S 档应装得下", 2_000_000L * 28 <= budget)
    }

    // ---------- gpuWantsAnotherRound（真机验证时抓到的浪费）----------

    @Test
    fun gpuRound_stopsOnceTargetIsReached() {
        assertFalse(SuperRes.gpuWantsAnotherRound(2f, 2f, 100, 100, 8_000_000))
        assertFalse(SuperRes.gpuWantsAnotherRound(4f, 2.29f, 100, 100, 8_000_000))
    }

    @Test
    fun gpuRound_continuesWhenBelowTargetAndItFits() {
        assertTrue(SuperRes.gpuWantsAnotherRound(1f, 3.2f, 400, 600, 8_000_000))
    }

    @Test
    fun gpuRound_stopsBeforeExceedingThePixelCap() {
        // 下一轮输出 = 4 × w × h
        assertTrue("正好卡在上限应允许", SuperRes.gpuWantsAnotherRound(1f, 3.2f, 1000, 1000, 4_000_000))
        assertFalse("差一个像素也不该跑", SuperRes.gpuWantsAnotherRound(1f, 3.2f, 1000, 1000, 3_999_999))
    }

    @Test
    fun gpuRound_keepsUsableResultOnTallStripPage() {
        // ★ 回归：560×2000 的条漫页（gain 2.29，像素上限 800 万）。
        //   第一轮 2×（448 万像素）该跑；第二轮 4× 会到 1790 万 → 必须在跑之前就收手，
        //   把已经算好的 2× 结果留着（旧写法是跑完才发现超限 → 把两轮一起丢掉、回落 CPU）。
        //   注意第二轮传的是**当前的 2× 位图尺寸**（1120×4000），不是源尺寸。
        val cap = 8_000_000
        assertTrue("第一轮该跑", SuperRes.gpuWantsAnotherRound(1f, 2.2857f, 560, 2000, cap))
        assertFalse("第二轮要在跑之前拦住", SuperRes.gpuWantsAnotherRound(2f, 2.2857f, 1120, 4000, cap))
    }

    @Test
    fun gpuRound_degenerateInputs_doNotRun() {
        assertFalse(SuperRes.gpuWantsAnotherRound(1f, 3.2f, 0, 100, 8_000_000))
        assertFalse(SuperRes.gpuWantsAnotherRound(1f, 3.2f, 100, -1, 8_000_000))
        assertFalse(SuperRes.gpuWantsAnotherRound(1f, 3.2f, 100, 100, 0))
    }

    // ---------- ★ SuperResGate：提交门状态机（回归测试）----------

    @Test
    fun gate_initiallyAllowsSubmit() {
        val g = SuperResGate()
        assertTrue(g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, hasResult = false))
    }

    @Test
    fun gate_offLevel_neverSubmits() {
        val g = SuperResGate()
        assertFalse(g.canSubmit(SuperRes.LEVEL_OFF, 4f, hasResult = false))
    }

    @Test
    fun gate_gainTooLow_neverSubmits() {
        val g = SuperResGate()
        assertFalse(g.canSubmit(SuperRes.LEVEL_ENHANCE, 0.4f, hasResult = false))
    }

    @Test
    fun gate_hasResult_neverSubmits() {
        val g = SuperResGate()
        assertFalse(g.canSubmit(SuperRes.LEVEL_ENHANCE, 4f, hasResult = true))
    }

    @Test
    fun gate_whilePending_doesNotSubmitTwice() {
        val g = SuperResGate()
        g.markSubmitted()
        assertFalse("正在算时不该再提交", g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, false))
    }

    /**
     * ★ 这条是那个 bug 的回归测试。
     *
     * 场景：位图超过像素上限 → 后台算完但**没有结果**（返回原图）。
     * 修复前只有「正在算」一个标志位，于是 `pending` 回到 false 后，
     * **每次重绘都会重新提交**一次（实测在设备上看到重复的「提交增强」+「跳过增强」日志）。
     */
    @Test
    fun gate_afterUnsuccessfulAttempt_doesNotSubmitAgain() {
        val g = SuperResGate()
        assertTrue(g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, hasResult = false))

        g.markSubmitted()
        // 后台算完：档位没变，但结果是"跳过"（enhanced 仍为 null）
        g.markFinished(sameLevel = true)

        assertFalse(
            "算完但没结果后，重绘不该再重复提交",
            g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, hasResult = false)
        )
    }

    @Test
    fun gate_afterSuccessfulAttempt_doesNotSubmitAgain() {
        val g = SuperResGate()
        g.markSubmitted()
        g.markFinished(sameLevel = true)
        // 有结果时 hasResult=true 也会挡住；两者都不该提交
        assertFalse(g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, hasResult = true))
        assertFalse(g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, hasResult = false))
    }

    @Test
    fun gate_reset_allowsRetry() {
        // 换页 / 改档会调 reset()，之后必须能重新提交
        val g = SuperResGate()
        g.markSubmitted()
        g.markFinished(sameLevel = true)
        assertFalse(g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, false))

        g.reset()
        assertTrue("reset 后应允许重新尝试", g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, false))
    }

    @Test
    fun gate_levelChangedDuringRun_doesNotBlockNewLevel() {
        // 档位在计算期间变了：这次结果作废（sameLevel=false），
        // 因此**不能**记「已尝试」，否则新档位会被永久挡住
        val g = SuperResGate()
        g.markSubmitted()
        g.markFinished(sameLevel = false)

        assertFalse("正在算的标志要清掉", g.pending)
        assertFalse("档位变了就不该记「已尝试」", g.attempted)
        assertTrue("新档位应当能重新提交", g.canSubmit(SuperRes.LEVEL_SHARPEN, 1f, false))
    }

    @Test
    fun gate_resetClearsPendingToo() {
        // 换页时若旧任务还在跑，reset 必须把 pending 也清掉，
        // 否则新页会因为"上一个任务还在算"而被永久挡住
        val g = SuperResGate()
        g.markSubmitted()
        g.reset()
        assertFalse(g.pending)
        assertTrue(g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, false))
    }

    // ---------- allowRetry（倍率变化后重算）----------

    @Test
    fun gate_allowRetry_permitsAnotherAttempt() {
        val g = SuperResGate()
        g.markSubmitted()
        g.markFinished(sameLevel = true)     // 算完了，记「已尝试」
        assertFalse(g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, false))

        g.allowRetry()                        // 用户放大到别的倍率了
        assertTrue("允许重试后应能再提交", g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, false))
    }

    @Test
    fun gate_allowRetry_doesNotClearPending() {
        // ★ 关键：任务还在跑时 allowRetry 不能清 pending，
        //   否则会在旧任务未完成时又提交一个（捏合过程中每帧都会调到这里）
        val g = SuperResGate()
        g.markSubmitted()
        g.allowRetry()
        assertTrue("任务进行中，pending 不该被清掉", g.pending)
        assertFalse("任务进行中不该再提交", g.canSubmit(SuperRes.LEVEL_ENHANCE, 1f, false))
    }

    // ---------- upscaleFor（先放大再锐化的倍率）----------

    @Test
    fun upscaleFor_gainAtMostOne_doesNotUpscale() {
        // 没有放大就不需要重采样（放大 1.0x 时两种顺序完全等价）
        assertEquals(1f, SuperRes.upscaleFor(1000, 1500, 1f, 8_000_000), 0.001f)
        assertEquals(1f, SuperRes.upscaleFor(1000, 1500, 0.5f, 8_000_000), 0.001f)
    }

    @Test
    fun upscaleFor_tinyGain_isIgnored() {
        // 只放大 2% 以内就别折腾了：重采样开销大于收益
        assertEquals(1f, SuperRes.upscaleFor(1000, 1500, 1.01f, 8_000_000), 0.001f)
    }

    @Test
    fun upscaleFor_normalGain_isHonored() {
        val k = SuperRes.upscaleFor(1000, 1500, 1.6f, 8_000_000)
        assertEquals(1.6f, k, 0.001f)
    }

    @Test
    fun upscaleFor_isCappedByMemory() {
        // 2000x3000 = 600 万像素；上限 800 万 → k ≤ sqrt(8/6) ≈ 1.15
        val k = SuperRes.upscaleFor(2000, 3000, 4f, 8_000_000)
        assertTrue("应被内存上限压住，实际 $k", k < 1.2f)
        // 且放大后的像素数不能超上限
        assertTrue(2000L * 3000 * k * k <= 8_000_000L + 1)
    }

    @Test
    fun upscaleFor_isCappedByMaxUpscale() {
        // 源图很小、内存也够，但倍率不该无限大
        val k = SuperRes.upscaleFor(100, 100, 20f, 8_000_000)
        assertEquals(SuperRes.MAX_UPSCALE, k, 0.001f)
    }

    @Test
    fun upscaleFor_sourceAlreadyOverCap_doesNotUpscale() {
        // 源图本身就超过上限：不该放大（1f 让上层走"就地锐化"的兜底路径）
        assertEquals(1f, SuperRes.upscaleFor(4000, 4000, 3f, 8_000_000), 0.001f)
    }

    @Test
    fun upscaleFor_degenerateInputs() {
        assertEquals(1f, SuperRes.upscaleFor(0, 100, 2f, 8_000_000), 0.001f)
        assertEquals(1f, SuperRes.upscaleFor(100, 0, 2f, 8_000_000), 0.001f)
        assertEquals(1f, SuperRes.upscaleFor(100, 100, Float.NaN, 8_000_000), 0.001f)
        assertEquals(1f, SuperRes.upscaleFor(100, 100, 2f, 0), 0.001f)
    }
}
