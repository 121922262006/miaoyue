package com.dsh.comic

/**
 * 画质增强（超分）—— **纯逻辑层**，与 Android 框架无关，可 JVM 单测。
 *
 * ## 为什么要有这一层
 * 阅读器放大一幅分辨率不足的图时（如 800px 宽的网图放大到 2000px 屏宽），
 * 系统默认的 bilinear 会让线条**发虚、边缘起锯齿**。超分要解决的正是"放大糊"。
 *
 * ## 两档（对应 P2-⑱ 的"都做"）
 * | 档 | 名字 | 做法 | 依赖 | 耗电 |
 * |---|---|---|---|---|
 * | [LEVEL_OFF] | 关 | 原样双线性，不做任何处理 | 无 | 无 |
 * | [LEVEL_SHARPEN] | 锐化 | GPU 上做「unsharp mask」实时光锐化，放大时边缘变清晰 | 无（用 BitmapShader + Paint） | 低 |
 * | [LEVEL_ENHANCE] | 增强 | Anime4K 风格的**边缘自适应放大**（GPU 后处理） | 无 native、纯 GLSL/RenderScript 思路 | 中 |
 *
 * ## 关键设计：只在"真的在放大"时才做
 * 超分不是免费的：对**已经在降采样显示**的页面做锐化，既不提升观感又白耗电。
 * 所以 [shouldApply] 会先算「显示倍率」——只有当画面被放得**比原图还大**（放大率 > 1）
 * 或接近原始分辨率时，才值得上锐化。这条判定是纯函数，单独测。
 *
 * ## 为什么不引 ncnn
 * 早期实测明确记过"自研 App 引入 ncnn 成本过高 → 不做"。
 * 那说的是 RealSR/waifu2x 那种**神经网络**超分（要打包几十 MB 的 native `.so` + JNI + 推理队列，
 * 耗电明显、机型兼容坑多）。这里的「增强」档刻意走 **GPU 后处理**路线（Anime4K 的思想：
 * 边缘检测 + 自适应锐化 + 抗锯齿），效果对漫画线条已经足够，且**零 native 依赖**，
 * APK 不膨胀、不挑机型。
 */
object SuperRes {

    /** 档位：关（默认）。 */
    const val LEVEL_OFF = 0

    /** 档位：锐化（GPU 实时 unsharp mask，开销低）。 */
    const val LEVEL_SHARPEN = 1

    /** 档位：增强（GPU 边缘自适应放大，Anime4K 风格；开销中等）。 */
    const val LEVEL_ENHANCE = 2

    /**
     * 档位：**AI 超分（GPU）** —— 跑 Anime4K 的动漫专用 CNN（18 KB / 37 KB 着色器）。
     *
     * 与前三档的本质区别：前三档都是**锐化**（只拉强已有边缘对比），
     * 这一档是**真的重建**（CNN 会"猜"出丢失的细节）。
     * 实测同一张漫画线稿 2× 放大：本档 26.57 dB，比双线性高 4.3 dB，
     * 也反超 8 MB 的通用 transformer（24.96 dB）—— 详见早期评测记录。
     *
     * **档内还有两档 CNN**（加入 M 档，见 [Anime4kUpscaler]）：
     * `M` 27.84 dB（更清晰，但稠密层要同时吃 7 张中间纹理）与 `S` 26.57 dB（省显存）。
     * 按 [gpuTextureBudget] 自动选：装得下就 M，装不下退 S。用户不必、也无法选错。
     *
     * 代价：需要 GPU（GLES 3.0 + 可渲染的 RGBA16F）；不可用时自动回落到 [LEVEL_ENHANCE]。
     */
    const val LEVEL_GPU = 3

    /** 设置面板与 Prefs 共用的档位数与默认值。 */
    val LEVELS = intArrayOf(LEVEL_OFF, LEVEL_SHARPEN, LEVEL_ENHANCE, LEVEL_GPU)

    /**
     * 默认档位：**锐化**（从「关」改，A2）。
     *
     * 原来是关，实测这是"超分感觉不明显"的直接原因之一：
     * 新用户/重装后等于没有这个功能。锐化档门槛 0.95（见 [MIN_GAIN]）几乎总触发、
     * GPU unsharp mask 开销低，至少"有感"。愿意折腾的人仍然可以手动调档。
     */
    const val DEFAULT_LEVEL = LEVEL_SHARPEN

    /** 文案（设置面板选项行）。顺序与 [LEVELS] 一一对应。 */
    val LABELS = arrayOf("关", "锐化（省电）", "增强（更清晰）", "AI 超分（GPU·最清晰）")

    /** 档位 → 文案；越界回落到「关」。 */
    fun labelOf(level: Int): String = LABELS.getOrElse(level) { LABELS[LEVEL_OFF] }

    /** 是不是走 GPU 的 AI 超分档。 */
    fun isGpuLevel(level: Int): Boolean = level == LEVEL_GPU

    /**
     * 各档触发超分所需的**最小显示倍率**。
     *
     * [LEVEL_GPU] 默认用 [GPU_MIN_GAIN_DEFAULT]（1.2）而不是 1.5：Anime4K 的 CNN 是
     * **固定 2× 放大器**，但 1.5 这个门槛实测把"中度放大"（0.9~1.35）
     * 整档页面挡在 AI 档之外——用户的原话是"开了没感觉"。1.2 救回那一档，
     * 且 1.2× 放大跑一轮 2× 仍然划算。用户还可在设置里选 1.0（最灵敏）~1.5（最省电）。
     *
     * @param gpuMinGain 仅对 [LEVEL_GPU] 生效；会被 [clampGpuMinGain] 夹到合法区间
     */
    fun minGainFor(level: Int, gpuMinGain: Float = GPU_MIN_GAIN_DEFAULT): Float =
        if (level == LEVEL_GPU) clampGpuMinGain(gpuMinGain) else MIN_GAIN

    /** AI 档最小触发倍率的默认值（A4：1.5 → 1.2，可调）。 */
    const val GPU_MIN_GAIN_DEFAULT = 1.2f

    /** AI 档最小触发倍率的取值范围（设置面板三个选项：1.0 / 1.2 / 1.5）。 */
    const val GPU_MIN_GAIN_MIN = 1.0f
    const val GPU_MIN_GAIN_MAX = 1.5f

    /** 夹到合法区间：低于 1.0 会给"正在缩小的页面"做无用放大，高于 1.5 等于没改。 */
    fun clampGpuMinGain(v: Float): Float {
        if (!v.isFinite()) return GPU_MIN_GAIN_DEFAULT
        return v.coerceIn(GPU_MIN_GAIN_MIN, GPU_MIN_GAIN_MAX)
    }

    // ---- R53 / C-05：锐化强度（0~100%，5% 步进） ----

    /** 锐化强度百分比下界（0% = 不锐化，等效关闭锐化）。 */
    const val SHARPEN_PCT_MIN = 0

    /** 锐化强度百分比上界（100% = 既有基准强度，不放大 halo 护栏之外的副作用）。 */
    const val SHARPEN_PCT_MAX = 100

    /** 锐化强度步进（5% 一档，共 21 档）。 */
    const val SHARPEN_PCT_STEP = 5

    /** 锐化强度默认值（100% = 历史行为）。 */
    const val SHARPEN_PCT_DEFAULT = 100

    /**
     * 锐化强度规范化：夹到 [SHARPEN_PCT_MIN]..[SHARPEN_PCT_MAX]，按 [SHARPEN_PCT_STEP] 四舍五入。
     * 纯函数：存 Prefs / 缓存键 / 滑杆都走它，保证「52 与 50 是同一档」。
     */
    fun normalizeSharpenPct(pct: Int): Int {
        val c = pct.coerceIn(SHARPEN_PCT_MIN, SHARPEN_PCT_MAX)
        val step = SHARPEN_PCT_STEP
        return ((c + step / 2) / step) * step
    }

    /** 强度百分比 → 0f..1f 系数（0% = 0f，100% = 1f）。 */
    fun sharpenIntensity(pct: Int): Float = normalizeSharpenPct(pct) / 100f

    /**
     * 锐化强度（0f = 不锐化）。值越大边缘越"硬"，但也越容易起白边（halo）。
     * 增强档用更大的强度，因为它同时做了抗锯齿来压 halo。
     *
     * R53 / C-05：[sharpenPct]（0~100%，5% 步进）线性缩放基准强度；
     * 默认 [SHARPEN_PCT_DEFAULT] = 100% 与历史系数完全一致。关档 / AI 超分档恒 0
     * （AI 档是 CNN 重建，不做 USM；GPU 不可用回落 CPU 增强档时按增强档系数 × 强度）。
     */
    fun sharpenStrength(level: Int, sharpenPct: Int = SHARPEN_PCT_DEFAULT): Float {
        val base = when (level) {
            LEVEL_SHARPEN -> 0.45f
            LEVEL_ENHANCE -> 0.70f
            else -> 0f
        }
        if (base <= 0f) return 0f
        return base * sharpenIntensity(sharpenPct)
    }

    /**
     * 是否做"边缘自适应"（Anime4K 式）；只有增强档开。
     * 打开后 shader 会先估一行/列的梯度，只对**确实是边缘**的像素加锐，平面区域保持平滑，
     * 这样既锐又不放大噪点。
     */
    fun edgeAdaptive(level: Int): Boolean = level == LEVEL_ENHANCE

    /**
     * 采样半径（像素）：锐化时参考多远邻域的对比。
     * 半径为 1（3×3）足够压线条糊感，又比 5×5 省一半采样；增强档给 2 让粗线条也受益。
     */
    fun sampleRadius(level: Int): Int = when (level) {
        LEVEL_SHARPEN -> 1
        LEVEL_ENHANCE -> 2
        else -> 0
    }

    /**
     * 光晕余量：结果允许**超出邻域极值**多少（每个通道）。
     *
     * ★ 这是本功能最关键的一个参数，第一版写错过，记录在此：
     *
     * 最初把结果直接夹在「邻域 min~max」之间，想以此杜绝光晕。实测发现这等于**把锐化废掉**——
     * 漫画是硬边线条画，阶跃边缘上"暗侧像素"本身就是邻域最小值，
     * 夹在 min 之上意味着它**永远无法变暗**；亮侧同理无法变亮。
     * 单测 `stepEdge_*_increasesContrast` 当场挂了，才暴露出来。
     *
     * 正确做法：允许超出极值，但**只允许超出有限的一点点**（本余量）。
     * 于是阶跃边缘能正常变锐（暗侧压暗、亮侧提亮），而白边/黑边被限制在
     * 至多 [haloSlack] 个色阶，肉眼几乎看不出。
     */
    fun haloSlack(level: Int): Int = when (level) {
        LEVEL_SHARPEN -> 24
        LEVEL_ENHANCE -> 32
        else -> 0
    }

    /**
     * ★ 核心判定：这一页在「当前显示倍率」下值不值得超分。
     *
     * @param bitmapW / @param bitmapH 解码后位图的像素尺寸
     * @param viewW / @param viewH 控件的像素尺寸（这一页实际占的屏幕区域）
     * @param level 当前档位（关 → 恒 false）
     * @return true 表示"画面正在被放大（或接近 1:1），上锐化有收益"
     *
     * 规则：
     * - 档位为关 → 永不启用（省电优先）。
     * - 画面被**缩小**显示（显示倍率 < [MIN_GAIN]）→ 不做：缩小时 bilinear 已经平滑，
     * 再锐化只会让缩小后的图看着脏，纯耗电。
     * - 画面被放大或接近 1:1（倍率 ≥ [MIN_GAIN]）→ 做。
     *
     * 倍率取**两个轴的较小者**：漫画页常是"适应宽度"，横向放大但纵向缩小，
     * 用较小者能避免"纵向明明是缩小状态却按放大处理"。取较小者偏保守，宁可不做也不白耗。
     *
     * @param gpuMinGain AI 档触发阈值（可调，见 [GPU_MIN_GAIN_DEFAULT]）；其余档忽略
     */
    fun shouldApply(
        bitmapW: Int, bitmapH: Int,
        viewW: Int, viewH: Int,
        level: Int,
        gpuMinGain: Float = GPU_MIN_GAIN_DEFAULT
    ): Boolean {
        if (level == LEVEL_OFF) return false
        if (bitmapW <= 0 || bitmapH <= 0 || viewW <= 0 || viewH <= 0) return false
        val gainX = viewW.toFloat() / bitmapW
        val gainY = viewH.toFloat() / bitmapH
        val gain = minOf(gainX, gainY)
        return shouldApplyForScale(gain, level, gpuMinGain)
    }

    /**
     * 同上，但直接给**显示倍率**。阅读器里这个值就是绘制矩阵的缩放系数
     * （屏幕像素 / 位图像素），它对「宽页拆分」「纵切」等场景天然正确 ——
     * 那些场景里控件尺寸和位图尺寸的比值并不能代表真实的放大倍率
     * （例如宽页拆分时控件是全屏宽，但画面只画了半张图）。
     *
     * @param gain 显示倍率；非有限值或 ≤0 一律视为"不适用"
     * @param gpuMinGain AI 档触发阈值（可调）；其余档忽略
     */
    fun shouldApplyForScale(
        gain: Float, level: Int,
        gpuMinGain: Float = GPU_MIN_GAIN_DEFAULT
    ): Boolean {
        if (level == LEVEL_OFF) return false
        if (!gain.isFinite() || gain <= 0f) return false
        return gain >= minGainFor(level, gpuMinGain)
    }

    /**
     * 触发超分的最小显示倍率。0.95 而不是 1.0：贴合"接近 1:1 时也略锐一下"，
     * 又不会把明显缩小的页面卷进来。
     */
    const val MIN_GAIN = 0.95f

    /**
     * 可增强的**最大像素数**（按堆预算推算；纯函数、可单测）。
     *
     * ★ 这个上限写错过一次，记下来：
     * 第一版硬编码 4,000,000，结果实测**一次都没跑起来** ——
     * 因为 `PageLoader` 对 8000×12000 的扫描页按屏幕预算降采样后，
     * 解出来的位图是 **2000×3000 = 600 万像素**，直接撞上限被跳过。
     * （当时是靠"设备上 super-res 线程存在、但前后截图逐像素完全相同"定位到的。）
     *
     * 正确的算法是**跟着解码预算走**，而不是拍一个数字：
     * - 增强期间同时活着的是「输入像素数组 px」+「输出像素数组 outPx」，各 4 B/px；
     * - px 在创建结果位图**之前**就被置空（见 [SuperResRenderer.enhance]），
     * 所以位图与 px 不叠加；
     * - 源位图的内存由解码预算（[DecodeSizing.budget]）另行保证。
     * 于是取「解码预算 ÷ 8」——**增强的开销不超过"解码这一页"本身**，这是安全且自然的边界。
     *
     * @return 像素数上限。64 MB 预算 → 800 万像素（覆盖 2000×3000 这类常见扫描页）；
     * 24 MB 的小内存机 → 300 万像素（宁可少增强，不可 OOM）
     */
    fun maxPixels(heapMaxBytes: Long): Int {
        val budget = DecodeSizing.budget(heapMaxBytes)
        return (budget / 8).coerceIn(1_000_000, 8_000_000)
    }

    /**
     * GPU 超分的**中间纹理预算**（字节）—— 用来决定这一页用 M 档还是 S 档（见 [Anime4kPlan.pick]）。
     *
     * ## 为什么是"堆上限 ÷ 8"而不是直接测显存
     * Android 上没有可用的"我还能再要多少显存"接口：纹理是 GPU/ION 内存，
     * 与 Java 堆不是一回事（堆里全是空的，照样能把驱动 OOM 掉）。
     * 可用的只有机型档位（堆上限 192 / 256 / 512 MB…），所以拿它当**代理**，
     * 再夹到 24~96 MB —— 小内存机保守，大内存机也别贪。
     *
     * ## 为什么宁可保守（装不下就退 S）
     * M 对 S 只值 **+1.27 dB**，肉眼几乎看不出来；而显存爆掉是**整个阅读器一起崩**。
     * 收益小、代价大 → 阈值往安全一侧取。
     *
     * 参考量级（**峰值**字节 ≈ 每源像素，实测由 [Anime4kPlan] 算出来）：S 档 ≈ 28 B/px
     * （原图 + 一张 float 中间层 + 2× 的 RGBA8 输出），M 档 ≈ 68 B/px（稠密层要 7 张 float 同时活着）。
     * 于是 64 MB 预算下：S 能跑到 ~2.3 M 像素的源页，M 只跑到 ~0.94 M 像素 —— 这正是想要的分工。
     */
    fun gpuTextureBudget(heapMaxBytes: Long): Long {
        val b = heapMaxBytes / 8
        return b.coerceIn(24L * 1024 * 1024, 96L * 1024 * 1024)
    }

    /**
     * GPU 路径还要不要再跑一轮 2×？（纯逻辑，可单测 —— 见 [SuperResRenderer.enhanceGpu]）
     *
     * 两条都要满足才继续：
     * 1. **还没到目标倍率**（[MAX_UPSCALE] 封顶）：`scale < target`；
     * 2. **这一轮跑完不会超像素上限**：输出会变成 `4 × w × h`，不能超 [maxPixels]。
     *
     * ★ 条件 2 是"**先算再跑**"而不是"跑完再检查"。原来的写法跑完才发现超限，就把
     * 已经算好的前几轮结果**一起丢掉**、回落到 CPU —— 实测在一张 560×2000 的条漫页上
     * 白白扔掉了一个可用的 S 档 2× 结果（详见 [SuperResRenderer.enhanceGpu] 的注释）。
     */
    fun gpuWantsAnotherRound(
        scale: Float, target: Float, w: Int, h: Int, maxPixels: Int,
    ): Boolean {
        if (w <= 0 || h <= 0 || maxPixels <= 0) return false
        if (!(scale < target)) return false
        return w.toLong() * h.toLong() * 4 <= maxPixels
    }

    /**
     * 「先放大再锐化」允许的最大放大倍率。
     * 再大收益递减，而内存与 CPU 是按倍率的**平方**涨的。
     */
    const val MAX_UPSCALE = 4f

    /**
     * 决定这次增强要把图放大到几倍。
     *
     * ## 为什么要放大
     * 0.12.0 的实现是在**解码后的低清位图**上锐化，再交给 Canvas 放大 ——
     * 锐化出来的高频又被放大过程抹掉一截。实测：
     *
     * | 放大倍率 | 先锐化→放大 | 放大→锐化 | 增益 |
     * |---|---|---|---|
     * | 1.00× | 22.08 | 22.08 | 0% |
     * | 1.25× | 11.56 | 13.70 | +18.5% |
     * | 2.00× | 7.89 | 9.94 | +26.0% |
     * | 3.00× | 5.95 | 7.11 | +19.6% |
     *
     * 注意 1.00× 时两者**完全等价** —— 所以只在"真的在放大"时才有必要多花这份算力。
     *
     * ## 为什么不能"只把锐化半径/强度按倍率放大"来糊弄
     * 也实测过，两条捷径都**更差**：半径按倍率放大会让 PSNR 与边缘能量一起下降；
     * 强度按倍率放大 PSNR 从 20.50 掉到 19.04、噪声放大从 54% 涨到 85%。
     * 所以只能老老实实重采样。
     *
     * @param gain 当前显示倍率（屏幕像素 / 位图像素）
     * @param maxPixels **输出**像素上限（放大后的像素数不能超它，否则内存按平方爆炸）
     * @return 放大倍率；1f 表示不需要放大（直接就地锐化）
     */
    fun upscaleFor(srcW: Int, srcH: Int, gain: Float, maxPixels: Int): Float {
        if (srcW <= 0 || srcH <= 0 || maxPixels <= 0) return 1f
        if (!gain.isFinite() || gain <= 1f) return 1f
        val srcPixels = srcW.toLong() * srcH.toLong()
        if (srcPixels <= 0L) return 1f
        // 输出像素 = srcPixels * k² ≤ maxPixels → k ≤ sqrt(maxPixels / srcPixels)
        val capByMemory = kotlin.math.sqrt(maxPixels.toDouble() / srcPixels).toFloat()
        val k = minOf(gain, capByMemory, MAX_UPSCALE)
        // 只放大 2% 以内就别折腾了（重采样开销大于收益）
        return if (k <= 1.02f) 1f else k
    }

    // ================= A1：增强状态反馈 =================
    //
    // 起因：用户无法知道「这一页到底有没有超分、为什么没有」——
    //）在这里又踩了一遍。
    // 所以判定/结果都落成一个可展示的状态对象。纯数据 + 纯文案函数，可单测。

    /**
     * 一页的增强状态。
     *
     * @param level 用户选的档位（关 = 用户没开）
     * @param gain 判定时的显示倍率
     * @param appliedLevel 实际生效的档位；[LEVEL_OFF] = 这一页没有增强
     * @param scale 增强图相对源图的放大倍率（1f = 同尺寸）
     * @param gpuFallback 选了 AI 档但本机跑不了，回落到 CPU 增强档
     * @param threshold 触发门槛（用于解释"为什么没触发"）
     */
    data class EnhanceStatus(
        val level: Int,
        val gain: Float,
        val appliedLevel: Int,
        val scale: Float,
        val gpuFallback: Boolean = false,
        val threshold: Float = 0f,
    ) {
        /** 这一页是否真的被增强了。 */
        val applied: Boolean get() = appliedLevel != LEVEL_OFF
    }

    /** 「没触发」状态：告诉用户差在哪。 */
    fun notTriggered(level: Int, gain: Float, gpuMinGain: Float = GPU_MIN_GAIN_DEFAULT) =
        EnhanceStatus(
            level = level, gain = gain, appliedLevel = LEVEL_OFF, scale = 1f,
            threshold = minGainFor(level, gpuMinGain)
        )

    /** 「增强了」状态。 */
    fun applied(
        level: Int, appliedLevel: Int, scale: Float, gain: Float, gpuFallback: Boolean = false,
    ) = EnhanceStatus(
        level = level, gain = gain, appliedLevel = appliedLevel, scale = scale,
        gpuFallback = gpuFallback, threshold = minGainFor(level)
    )

    /**
     * 状态的用户可见文案（设置页/阅读器 toast 用）。
     * 诚实优先：没触发就说清差多少，回落就说清回落了，不糊弄。
     */
    fun describe(s: EnhanceStatus): String = when {
        s.level == LEVEL_OFF -> "画质增强：关"
        !s.applied -> "未触发：显示 %.2f×，未达门槛 %.2f×".format(s.gain, s.threshold)
        s.gpuFallback -> "AI 超分不可用，已回退增强档"
        s.appliedLevel == LEVEL_GPU -> "AI 超分 ×%.1f".format(s.scale)
        s.appliedLevel == LEVEL_ENHANCE ->
            if (s.scale > 1.02f) "增强 ×%.1f".format(s.scale) else "已增强（原尺寸）"
        s.appliedLevel == LEVEL_SHARPEN ->
            if (s.scale > 1.02f) "锐化 ×%.1f".format(s.scale) else "已锐化（原尺寸）"
        else -> "未增强"
    }

    // ================= A3：只增强看得见的区域 =================
    //
    // 起因：`upscaleFor` 按**整图**横向倍率放大，但捏到 3× 时
    // 屏幕只看得见图的一小块 —— 2/3 的算力与显存花在看不见的区域
    // （实测 400×600 → 1600×2400，峰值显存 62.3 MB）。
    // 做法：渲染前把源图**裁到可见矩形**再放大。纯判据在这里，可单测。

    /** 可见面积占整图低于这个百分比才值得裁（80% = "基本都看得见"）。 */
    const val CROP_TRIGGER_PCT = 80

    /** 裁剪后任一边小于这个像素数不裁：裁太小则 CNN 固定开销占比过高。 */
    const val CROP_MIN_SIDE = 96

    /**
     * 这一页该不该"只增强可见区域"。
     *
     * @param visW / visH 当前视口对应的源图像素尺寸（见 `ZoomImageView.visibleSrcRect`）
     * @return true = 先裁后增强能省
     */
    fun cropForVisible(srcW: Int, srcH: Int, visW: Int, visH: Int): Boolean {
        if (srcW <= 0 || srcH <= 0 || visW <= 0 || visH <= 0) return false
        // 可见比源图还大（数据异常/裁切口径不一致）→ 不裁，走整图老路
        if (visW > srcW || visH > srcH) return false
        val srcPx = srcW.toLong() * srcH.toLong()
        val visPx = visW.toLong() * visH.toLong()
        if (visPx * 100 >= srcPx * CROP_TRIGGER_PCT) return false
        return visW >= CROP_MIN_SIDE && visH >= CROP_MIN_SIDE
    }

    // ================= B1：增强结果缓存 =================
    //
    // 起因：翻回去要**重算**一遍超分，白烧算力/显存。
    // 做法：按「内容 key + 档位 + 倍率分桶」把算好的增强图缓存住。
    // 键的构造是纯函数（下），缓存的 LRU 与所有权在 [SuperResCache] / ZoomImageView。

    /**
     * 倍率分桶粒度：0.05 一档。
     *
     * 为什么不直接用精确倍率：捏合时 curScale 每帧都在变，精确键等于**永不命中**。
     * 0.05 以内的倍率差对"先放大再锐化"的结果没有肉眼差异，却能让命中率高很多。
     */
    const val CACHE_GAIN_STEP = 0.05f

    /** 倍率 → 分桶编号（纯函数；非法倍率归到 0 桶）。 */
    fun cacheGainBucket(gain: Float): Int {
        if (!gain.isFinite() || gain <= 0f) return 0
        return kotlin.math.round(gain / CACHE_GAIN_STEP).toInt()
    }

    /**
     * 缓存键：`内容key|档位|倍率分桶`。
     *
     * [contentKey] 由宿主给（`PageAdapter` 用「阅读会话命名空间 # 页号」构造），
     * 保证不同书、不同页互不串味；同一页即使被重新解码（得到新的 Bitmap 对象）也能命中。
     */
    fun cacheKey(
        contentKey: String,
        level: Int,
        gain: Float,
        sharpenPct: Int = SHARPEN_PCT_DEFAULT,
    ): String =
        "$contentKey|$level|${cacheGainBucket(gain)}|${normalizeSharpenPct(sharpenPct)}"
}

/**
 * 画质增强的「提交门」—— 纯逻辑，可 JVM 单测。
 *
 * ## 为什么单独抽出来
 * 「现在该不该提交一次后台增强」是段小状态机（正在算 / 算过但没结果 / 换页改档要复位），
 * 留在 `ZoomImageView` 里**没法单测**，而它恰好写漏过一次：
 * 最初只用「正在算」一个标志位，挡不住「**算完了但没结果**」的情况 ——
 * 位图超过像素上限被跳过时，`enhanced` 仍是 null、「正在算」也回到 false，
 * 于是每次重绘都会**重新提交一次**任务（白白刷执行器队列与日志）。
 * 抽出来之后这条路径有了确定性的回归测试。
 *
 * 用法：
 * ```
 * if (gate.canSubmit(level, gain, hasResult, gpuMinGain)) {
 * gate.markSubmitted
 * ...异步算...
 * post { gate.markFinished(sameLevel = 档位没变) }
 * }
 * // 换页 / 改档时：gate.reset
 * ```
 */
class SuperResGate {

    /** 后台任务正在跑。 */
    var pending: Boolean = false
        private set

    /**
     * 当前这一对「位图 + 档位」已经**尝试过**了（无论成功与否），不该重复提交。
     * 只有 [reset]（换页 / 改档）才清掉。
     */
    var attempted: Boolean = false
        private set

    /**
     * 现在能不能提交一次增强任务。
     *
     * @param hasResult 已经算好增强图了（不必再算）
     * @param gain 当前显示倍率（见 [SuperRes.shouldApplyForScale]）
     * @param gpuMinGain AI 档触发阈值（可调，见 [SuperRes.GPU_MIN_GAIN_DEFAULT]）
     */
    fun canSubmit(level: Int, gain: Float, hasResult: Boolean, gpuMinGain: Float = SuperRes.GPU_MIN_GAIN_DEFAULT): Boolean =
        !hasResult && !pending && !attempted && SuperRes.shouldApplyForScale(gain, level, gpuMinGain)

    /** 已提交，进入「正在算」。 */
    fun markSubmitted() {
        pending = true
    }

    /**
     * 后台任务结束（结果采用与否都算结束）。
     *
     * @param sameLevel 期间档位没变。**只有没变时才记「已尝试」** ——
     * 变了说明这次结果是给旧档位算的、已作废，新档位还得重新试。
     */
    fun markFinished(sameLevel: Boolean) {
        pending = false
        if (sameLevel) attempted = true
    }

    /** 换页 / 改档 / 视图回收：复位，允许对新位图或新档位重新尝试。 */
    fun reset() {
        pending = false
        attempted = false
    }

    /**
     * 允许对**同一个位图**再试一次。
     *
     * 用途：显示倍率变化太大时（比如用户从 1× 捏到 3×），原来那张"按 1× 锐化"的图
     * 频率已经不对了，得按新倍率重算。但**不能**用 [reset] —— 那会连 `pending` 一起清掉，
     * 可能在旧任务还在跑时又提交一个。
     */
    fun allowRetry() {
        if (!pending) attempted = false
    }
}
