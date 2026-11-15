package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.dsh.comic.color.PaletteStore
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections

/**
 * 「AI 上色」增强后端 —— 把黑白漫画页上色。
 *
 * ## 模型
 * `manga-colorization-v2`（`Nyora-Manga/manga-colorization-v2-onnx`，MIT，
 * 上游 `qweasdd/manga-colorization-v2`）。随包放在 `assets/models/manga-colorize-fp16.onnx`（61 MB）。
 *
 * 效果边界已在 `docs/design/AI上色效果验证-20261018.md` 验证过，**这里必须遵守那两条硬结论**：
 *  1. 它是"自动上色滤镜"，**不是色彩还原** —— 有彩色真值的样本上，色差比"干脆留灰"的基线还大。
 *     所以对外只能承诺"看着像上了色"，不能承诺还原原作配色。
 *  2. **已经彩色的页必须跳过**：模型会在原本有彩色的页上**二次上色**（实测源彩度 20~29 的
 *     条漫被显著改色，饱和比 >1）。因此 [enhance] 先过彩度闸（[gateOf]）：
 *     确定彩页直接返回 null（= 跳过这一页）；**拿不准**的页由调用方按
 *     [EnhanceRequest.userAsked] 决定 —— 批量预增强跳过、用户主动预览才动手。
 *
 * ## 为什么 id 是 `color`
 * 后端 id 会**编进离线结果的落盘路径**（见 [OfflineEnhance.levelDir]），
 * 改它等于让设备上已落盘的上色结果失效；只用小写字母/数字。
 *
 * ## 预处理口径（与 `tools/colorize_eval.py` 严格对齐，别擅自改）
 * 输入 `[1,5,H,W]` float32：ch0 = 灰度 0..1；ch1-3 = 色彩提示 `((c-0.5)/0.5)`；ch4 = 提示掩码。
 * 无提示时 ch1-4 全 0。H/W 必须是 **32 的倍数**。
 * 输出 `[1,3,H,W]` float32 RGB 0..1 → HWC → clip → 拉回原尺寸。
 *
 * 差一个归一化或转置，结果会变成"彩噪声"或"整页偏紫"，而措辞上完全看不出是预处理错了 ——
 * 这类 bug 只能靠"与 Python 端口径逐行对齐"提前避免。
 */
object ColorizeBackend : EnhanceBackend {

    override val id: String = "color"

    /** 上色后端改色 —— 出书自检（BookQc）对它生效，超标即不落盘。 */
    override val changesColor: Boolean get() = true

    // 0.13.51：`PALETTE_K` / `PALETTE_STRENGTH`（k-means 吸附的两个参数）删掉了 ——
    // 吸附路线实测无效（redmean 距离 227 被门限全挡、最近邻改不了色相），
    // 换成 `HueRef` 的彩页色相校准。`Palette` / `PaletteStore.applyTo` 作为
    // 通用工具保留（有单测），但上色管线不再调用。

    /**
     * 模型（assets 路径 → 私有目录文件名）。
     *
     * ★ 试过量化，没成：这模型是 fp16 图，内有残留 fp16 算子（`Slice` 一路没被转），
     *   `quantize_dynamic` 直接报 `DynamicQuantizeLinear` 不接受 fp16；
     *   强转 fp32 又会撞上"节点输出类型与下游期望不符"（图内部还有 Cast 对不上）。
     *   → 不为此改模型结构，性能改从别处拿（见 [CAP] 与 [MIN_CONTENT_STD]）。
     */
    private val CANDIDATES = listOf(
        "models/manga-colorize-fp16.onnx" to "manga-colorize-fp16.onnx",
    )

    /** 小于这个字节数就认为没拷成功（模型本体 61 MB）。 */
    private const val MODEL_MIN_BYTES = 1_000_000L

    /**
     * 推理长边上限。
     *
     * Python 端用 768（`colorize_eval.py --cap`），桌面 CPU 要 3.4~5.1 s/页。
     * 手机上必须再压一层：这是**性能条款** —— 耗时随像素数线性增长，
     * 640→512 就是 0.64× 的像素、约 35% 的时间，而肉眼差别很小（上色是"填色块"，
     * 不是还原细节）。512 也刚好是 32 的倍数，免得再对齐一次。
     */
    private const val CAP = 512

    /**
     * 彩度闸的两个门限（源平均彩度，取值 0~255）。
     *
     * ## 为什么是**两个**数，而不是一个阈值
     *
     * 2026-11-01 在 PC 上把 15 张页（8 张真扫描 + 7 张本机 ComfyUI 生成，含粉彩）
     * 按 [chromaOf] 的同一套算法量了一遍，**叠加夜间暖色滤镜**（白底 (255,246,215)）：
     *
     * | 页 | 彩度 | 该不该上色 |
     * |---|---|---|
     * | 真扫描黑白页 × 5（hr_03/04/05/07/08） | 0.55 ~ 0.69 | 该 |
     * | 生成的黑白页 × 3（bw_city/face/hatch） | 1.09 ~ 1.72 | 该 |
     * | `hr_06` 黑白页 + 少量彩色小字 | **6.99** | 该（但也可以不） |
     * | 黄字警告页 × 2（hr_01/02） | 4.72 / 4.78 | 不该 |
     * | 粉彩整页 `pastel_room` | **12.08** | 不该 |
     * | 普通彩页 × 3 | 24.2 / 45.1 / 47.2 | 不该 |
     *
     * 黑白页最高 1.72、彩页最低 4.72，**单阈值只要落在 (1.72, 4.72) 就能分开它们**。
     * 但 `hr_06`（黑白页里夹着几句红/绿小字）落在 6.99 —— 它和粉彩页在**任何**
     * 单页彩度统计量上都分不开：一页"90% 黑白 + 10% 彩字"和一页"整页极淡粉彩"，
     * 平均彩度就是会重合。这是信息本身不够，不是算法没调好。
     *
     * 所以做成三态，把"拿不准"显式表达出来，由调用方决定怎么取舍：
     * - `< GATE_MONO`（3.0）→ 确定黑白，直接上色；
     * - `> GATE_COLORED`（10.0）→ 确定彩页，直接跳过；
     * - 中间 → **模糊区**：`EnhanceRequest.userAsked` 为 true（用户在阅读器里
     *   主动点「AI 上色预览」）就照做，批量预增强则保守跳过。
     *
     * 取舍理由：**两个方向的错误代价不对称**。
     * 把彩页当黑白页上色 = 用户的彩漫被 AI 涂花，不可逆地难看；
     * 把黑白页当彩页跳过 = 少上一页，页面还是原样，损失小得多。
     * 所以模糊区默认偏向"跳过"，只在用户明确要求时才动手。
     *
     * ## 历史（留档，说明为什么曾定成 30）
     *
     * 旧值 30 是在**灰世界归一**下定的：那时黑白页量出 16~21、彩页量出 38+。
     * 换成白点归一后整条刻度都变了（黑白页 0.55~1.72），30 这个数**已经失效** ——
     * 它会让 6 张彩页里的 4 张（9.5 / 9.6 / 21.0 / 4.3）照旧被送去上色。
     * 换归一化方式时**必须重新标定阈值**，这次就是漏了这一步。
     *
     * ## 3 和 10 怎么来的（真机实测，0.13.47）
     *
     * 上面那张表是 PC 上量的。真机（Huawei JLN-AL00）实测三个点：
     *
     * | 页 | 真机彩度 | 判定 |
     * |---|---|---|
     * | `bw_hatch`（密集排线黑白页） | **1.22** | MONO |
     * | `pastel_room`（粉彩） | **7.13** | UNSURE |
     * | `col_school`（普通彩页） | **49.56** | COLORED |
     *
     * `3` 正好是前两个数的**几何中值**（√(1.22×7.13) = 2.95），
     * 也就是说黑白侧和彩色侧的余量在**比例上对称**（各 2.46 倍）。
     * `10` 取在 `pastel_room`(7.13) 与普通彩页(49.6) 之间，靠近前者 —— 宁可把
     * 边界页归进"确定彩页"，也不要让它落进模糊区被预览重画。
     *
     * ⚠ 真机的数**比 PC 小**（粉彩 7.13 vs 12.08），原因是 `PageLoader.applyCrop`
     * 会先裁白边：同一个算法在同一张页上，裁掉的区域不同，结果能从 7.01 变到 12.07。
     * 这不是 bug，但说明**这个判据对"测哪一块"敏感**，所以阈值两侧都留了余量。
     */
    private const val GATE_MONO = 3f

    /** 见 [GATE_MONO]。 */
    private const val GATE_COLORED = 10f

    /** 白点归一取最亮百分之几的像素当"纸的白"（见 [chromaOf]）。 */
    private const val WHITE_POINT_PCT = 3

    /**
     * 白参考的平均亮度低于这个值就认为"这页没有纸"（全黑页、极暗页），不做归一。
     *
     * 归一化是**除法**：参考色越暗，除数越小，噪声被放大得越厉害。
     * 这类页本来会被 [MIN_CONTENT_STD] 挡掉，这里只是别让它在挡掉之前算出离谱的彩度。
     */
    private const val WHITE_POINT_MIN_LUM = 40f

    /** 彩度判定用的缩略图宽（见 [chromaOf]：面积平均才能抵掉解码色度噪声）。 */
    private const val CHROMA_THUMB_W = 64

    /**
     * 跳过"没内容"的页：灰度标准差低于这个值（0~1 口径）就认为整页近乎单色。
     *
     * 0.03 ≈ 8/255。真实漫画页的标准差普遍在 0.15 以上，
     * 而白页/纯色页接近 0 —— 阈值留得很宽，误杀风险低，省下的是实打实的推理时间。
     */
    private const val MIN_CONTENT_STD = 0.03f

    /**
     * 暗部抑制的上下界（亮度 0~1 口径）。见 [composeKeepLuma] 的注释。
     *
     * `k = smoothstep(0.06, 0.35, Y/255)`：
     *  - `Y < 15`（0.06×255）→ k=0，**完全不加色度**，黑线保持纯黑；
     *  - `Y > 89`（0.35×255）→ k=1，全额加色，中间调与亮部的颜色一点不少。
     *
     * 为什么必须有这一段：YCbCr 重组里 `R = Y + 1.402·Cr`，Y 再小色度也照加，
     * 双线性放大渗到黑线上的色度会把线染成暗红/发紫。实测（8 张真黑白页，
     * "Y<70 的像素上的平均彩度"）：只保亮度是 9.7~13.9，加了抑制是 2.4~5.4。
     *
     * 两个数都是**看着调的**，不是算出来的 —— 但它们的作用是二值式的
     * （黑线要么干净要么不干净），对取值不敏感：0.06/0.35 与 0.10/0.45
     * 在 8 张页上肉眼无差别（黑线彩度 3.7 vs 1.6）。
     */
    private const val GUARD_LO = 0.06f
    private const val GUARD_HI = 0.35f

    /**
     * 纸白保护的下界（亮度 0..1 口径）。`k_paper = 1 - smoothstep(0.95, 1.0, y)`。
     *
     * 见 [com.dsh.comic.color.ChromaFilter.chromaScale] 的注释：0.95 是
     * 「施加保护后的残余彩度」与「真值彩度」之差（gap）的**内部极小值**
     * （gap = +0.0003），两侧都单调变差，所以它不是拍出来的。
     *
     * 为什么要它：模型会给对话框、白纸、衬衫涂一层奶黄/淡粉 —— 真实上色里纸就是白的。
     * PC 实测 `bw_face` 上「脸上的黄晕」完全消失，指标 `paper`（Y>235 像素的平均彩度）
     * 从 0.050 降到 0.015（3.3 倍）。
     */
    private const val PAPER_LO = 0.95f

    /**
     * 亮度 → 色度抑制系数，预计算成 256 项查表。
     *
     * 每页要算 100 万~200 万像素，逐像素做一次除法 + smoothstep 太浪费；
     * 亮度本来就是 0~255 的整数，查表结果完全等价（只差 `toInt()` 的截断）。
     */
    private val GUARD = FloatArray(256) { i ->
        val t = ((i / 255f - GUARD_LO) / (GUARD_HI - GUARD_LO)).coerceIn(0f, 1f)
        t * t * (3f - 2f * t)                       // smoothstep
    }

    /** 亮度（0~255）→ 色度抑制系数（0~1）。暴露给单测：钉住两端与单调性。 */
    internal fun chromaGuard(lum: Int): Float = GUARD[lum.coerceIn(0, 255)]

    /**
     * 亮度（0~255）→ **纸白保护**系数（0..1）：`1 − smoothstep(0.95, 1.0, y)`。
     *
     * ★ 2026-11-01 起从 [CHROMA_K] 里**拆出来**：纯白页上「纸」和「皮肤」亮度相同，
     *   这一维分不开，要靠 [com.dsh.comic.color.PaperMask] 的空间信息在逐像素时覆盖。
     *   不启用掩膜的页（真扫描页、绝大多数真实漫画）仍然直接用这张表。
     */
    private val PAPER_K = FloatArray(256) { i ->
        val y = i / 255f
        val tp = ((y - PAPER_LO) / (1f - PAPER_LO)).coerceIn(0f, 1f)
        1f - tp * tp * (3f - 2f * tp)
    }

    /**
     * 亮度（0~255）→ **最终**的色度缩放系数：暗部抑制 × 纸白保护。
     *
     * 两个因子都只依赖亮度，所以合成一张 256 项查表 —— 每页 100~200 万像素，
     * 逐像素做两次 smoothstep（约 10 次浮点运算）纯属浪费。
     *
     * 不变量（`ColorizeComposeTest` 钉着）：`chromaScale(255) == 0`
     * （纯白完全不染色）、`chromaScale(0) == 0`（纯黑完全不染色）、
     * 中灰为 1（中间调全额染色）。
     *
     * ★ 纯白页启用 [com.dsh.comic.color.PaperMask] 时，主循环**不再**用这张表，
     *   而是拆成 `GUARD[lum] × paperK` 逐像素组合。
     */
    private val CHROMA_K = FloatArray(256) { GUARD[it] * PAPER_K[it] }

    internal fun chromaScale(lum: Int): Float = CHROMA_K[lum.coerceIn(0, 255)]

    /**
     * 局部对比度（0..255）→ 线条去色的额外抑制系数。
     *
     * 见 [com.dsh.comic.color.ChromaFilter.lineScale]：`detail` 是
     * 「局部亮度均值 − 该像素亮度」，正数表示比邻域暗（= 线稿）。
     */
    private val LINE_K = FloatArray(256) {
        com.dsh.comic.color.ChromaFilter.lineScale(it.toFloat())
    }

    /**
     * 一个 ARGB 像素的亮度（0..255 的**浮点**）。
     *
     * `composeKeepLuma` 里算 `detail`（局部均值 − 本像素亮度）与重组 YCbCr 都走它，
     * **必须是同一份公式**：两边各写一遍，将来改系数时只改一处，`detail` 会悄悄偏 1~2 级。
     * 不用 `toInt()` 截断：`detail` 的两个操作数都要同一口径，否则截断误差会变成系统性偏移。
     */
    private fun lumOf(c: Int): Float =
        0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) +
            0.114f * (c and 0xFF)

    /**
     * 彩度闸的判定结果。见 [GATE_MONO] 的注释：三态而不是布尔，是因为
     * 「黑白页夹着几句彩色小字」和「整页极淡粉彩」在单页统计量上**本来就分不开**。
     */
    enum class ColorGate {
        /** 确定是黑白页 —— 上色。 */
        MONO,

        /** 拿不准（`GATE_MONO ~ GATE_COLORED`）—— 由调用方按"用户是否主动要求"取舍。 */
        UNSURE,

        /** 确定是彩页 —— 跳过，重画只会更糟。 */
        COLORED,
    }

    /** 平均彩度 → 三态判定。纯函数，单测直接钉边界。 */
    internal fun gateOf(chroma: Float): ColorGate = when {
        chroma >= GATE_COLORED -> ColorGate.COLORED
        chroma >= GATE_MONO -> ColorGate.UNSURE
        else -> ColorGate.MONO
    }

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var env: OrtEnvironment? = null

    @Volatile
    private var loadFailed = false

    /**
     * 上一次 [enhance] 为什么没出结果；null = 上一次是成功的。
     *
     * ## 为什么需要它
     * [EnhanceBackend.enhance] 的契约是"返回 null = 这次没算成，调用方跳过这一页"，
     * 对离线任务足够了 —— 它只要跳过。但 **当场预览**必须区分原因：
     * 「这页已经是彩色的」和「模型加载失败」是两件事，前者是正常跳过、后者是真坏了。
     * 不给原因的话，用户点了没反应，只能理解为"功能不能用"。
     *
     * ## 局限（已知且接受）
     * 这是 object 上的单值，多个 Worker 并发跑不同书时会互相覆盖。
     * 但离线任务只在充电时跑，预览时几乎不可能撞上；即使撞上，错的也只是提示文案，
     * 不影响任何实际结果。
     */
    @Volatile
    var lastSkipReason: String? = null
        private set

    /**
     * 上一次 [enhance] 是不是"明知拿不准还是照做了"（彩度落在 [ColorGate.UNSURE]，
     * 但因为 [EnhanceRequest.userAsked] 为 true 所以继续）。
     *
     * 预览端拿它给结果对话框加一句提醒 —— 否则用户会以为这页本来就是黑的，
     * 而实际可能是模型把一页淡彩重画了一遍。批量预增强不会走到这里（模糊区直接跳过）。
     */
    @Volatile
    var lastChromaUnsure: Boolean = false
        private set

    /** 记下跳过原因并返回 null —— 统一出口，免得某个分支忘了赋值。 */
    private fun skip(reason: String): EnhanceOutput? {
        lastSkipReason = reason
        android.util.Log.i("Colorize", "跳过：$reason")
        return null
    }

    /** ORT 会话（进程内复用；初始化几百毫秒，不能每页重建）。 */
    @Synchronized
    private fun session(ctx: Context): OrtSession? {
        session?.let { return it }
        if (loadFailed) return null
        val t0 = android.os.SystemClock.elapsedRealtime()
        var epDesc = "CPU"
        val s = runCatching {
            val f = modelFile(ctx)
            val e = OrtEnvironment.getEnvironment()
            env = e
            if (USE_XNNPACK) {
                // 先试 XNNPACK EP（ARM 优化内核，固定形状 CNN 通常快一截）。
                // ★ 失败必须退回默认 CPU EP：XNNPACK 对个别算子/驱动不可用时，
                //   一个 EP 不能把整个上色功能打死 —— 退回后性能与旧版完全一致。
                val x = runCatching { e.createSession(f.absolutePath, options(xnnpack = true)) }
                if (x.isSuccess) {
                    epDesc = "XNNPACK"
                } else {
                    android.util.Log.w(
                        "Colorize",
                        "XNNPACK 建会话失败，退回默认 CPU EP：${x.exceptionOrNull()?.message}"
                    )
                    epDesc = "CPU（XNNPACK 回退）"
                }
                x.getOrElse { e.createSession(f.absolutePath, options(xnnpack = false)) }
            } else {
                e.createSession(f.absolutePath, options(xnnpack = false))
            }
        }.getOrNull()
        if (s == null) {
            loadFailed = true
            android.util.Log.w("Colorize", "ORT 会话创建失败，AI 上色不可用")
        } else {
            session = s
            android.util.Log.i(
                "Colorize", "ORT 会话就绪：$epDesc，建会话 ${android.os.SystemClock.elapsedRealtime() - t0}ms"
            )
        }
        return s
    }

    /**
     * 建会话的参数。
     *
     * 线程数：**按核数取，钳到 4**（与 `LlamaCppTranslator` 同一口径）。
     *
     * ★ 2026-11-01 改：原来写死 2，注释写着「再多也不会更快」—— 那条从来没测过，
     *   而且**是错的**。真机实测（Huawei JLN-AL00 / Kirin 960 / 512x352 / 同一页同一构建）：
     *
     *   | 线程 | 推理耗时 |
     *   |---|---|
     *   | 2（原值） | **65.7 s / 66.9 s**（两次） |
     *   | 4（现） | **30.0 / 26.2 / 20.2 s**（三次） |
     *
     *   → 2.3 倍以上。这台 SoC 是 4×A73 + 4×A53，只用 2 个线程等于把大核空着。
     *   没有继续加到 8：小核（A53）算力和带宽都弱，混进来通常只多出同步开销。
     *
     * ⚠ 电池温度 42.5℃ 下测得（未降频），不是"跑热了才这么快"。
     *
 * ✅ **2026-11-08 已落地**：`USE_XNNPACK` + 建会话两级尝试（失败退回默认 CPU EP，
 *   最坏情况与不开完全一致），[session] 会打日志标明用了哪个 EP 与建会话耗时 ——
 *   真机预览一页对比 `logcat -s Colorize` 里的逐页耗时即可验收益。
 *   （当时没进包是因为 /data 只剩 724 MB 装不下新包；0.13.56 起已能正常装机。）
 */
    /**
     * XNNPACK EP 开关（📌 待验项 2026-11-08 实测落地，见 [session] 与下方注释）。
     * 建会话失败自动退回默认 CPU EP —— 最坏情况与不开 XNNPACK 完全一致。
     *
     * ★ **JLN-AL00（Kirin 960）实测失败**：`xnn_create_convolution2d_nhwc_fp16
     *   returned 5` —— 这代 SoC/驱动建不了 fp16 卷积核，回退路径正确兜住（建会话
     *   总耗时 2188ms，其中 XNNPACK 白试约 0.9s，冷启动一次性代价，可接受）。
     *   开关保留 true：换 8 Gen 2 之类的新机后大概率直接生效，无需改代码。
     */
    private const val USE_XNNPACK = true

    private fun options(xnnpack: Boolean): OrtSession.SessionOptions {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        return OrtSession.SessionOptions().apply {
            // 图优化全开（常量折叠 / 算子融合）：对这类固定形状的 CNN 收益最直接，
            // 代价只是一次性的建会话耗时。
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            // XNNPACK：provider 选项留空用默认线程策略（它自己管线程池，
            // 与 setIntraOpNumThreads 各管各的算子）。不支持的算子自动落回 CPU EP。
            if (xnnpack) addXnnpack(emptyMap())
        }
    }

    /**
     * 模型部署：asset 是 APK 里的压缩块，**不能直接喂给 ORT**，必须先落成文件。
     *
     * 拷完常驻私有目录；已存在且大小合理时不重复拷（首次是 61 MB 的 IO，别每页都付）。
     */
    private fun modelFile(ctx: Context): File {
        for ((asset, local) in CANDIDATES) {
            val f = File(ctx.filesDir, local)
            if (f.exists() && f.length() > MODEL_MIN_BYTES) return f
            // assets 里没有这个候选就换下一个（用 open 抛的异常判断，别先 ls）
            val copied = runCatching {
                ctx.assets.open(asset).use { input ->
                    val tmp = File(ctx.filesDir, "$local.tmp")
                    tmp.outputStream().use { out -> input.copyTo(out, bufferSize = 1 shl 20) }
                    if (tmp.length() <= MODEL_MIN_BYTES) {
                        tmp.delete()
                        throw java.io.IOException("模型拷贝不完整：${tmp.length()}B")
                    }
                    if (!tmp.renameTo(f) && !(f.delete() && tmp.renameTo(f))) {
                        tmp.delete()
                        throw java.io.IOException("落盘模型失败")
                    }
                }
                true
            }.getOrDefault(false)
            if (copied) return f
        }
        throw java.io.IOException("assets 里没有可用的上色模型")
    }

    /**
     * 这台设备能不能用。
     *
     * ★ 必须**廉价**：这个方法会在 **UI 线程**被反复调用 ——
     *   `EnhanceBackends.current()` 会对每个注册后端都问一遍，而设置页
     *   （`Pages.buildSettings`）与翻页路径（`PageAdapter` 查离线落盘文件）
     *   都在主线程调 `EnhanceBackends.currentId()`。
     *
     *   早期实现是 `session(ctx) != null`：第一次会在主线程**拷贝 61 MB 模型 + 建 ORT 会话**
     *   （实测几百毫秒~2 秒，低端机更久）→ 点开设置页/首次翻页直接卡死，属 ANR 级缺陷。
     *
     *   现在只判「模型文件能拿到」：已落盘，或 assets 里有（打开即关，不解压）。
     *   真正的拷贝与建会话留到 [enhance] —— 它只在离线任务的后台线程里被调。
     *
     *   代价：模型在、但 ORT 建会话失败时这里仍报 true，表现为「任务跑了却一页没落盘」。
     *   为此 [session] 失败会置 [loadFailed]，之后这里立刻返回 false —— 下一次就能正确降级，
     *   而不是永远选一个用不了的后端。
     */
    override fun available(ctx: Context): Boolean {
        if (loadFailed) return false
        return runCatching { modelAvailable(ctx) }.getOrDefault(false)
    }

    /**
     * 廉价探测：**不拷贝、不建会话**。
     *
     * `assets.open()` 只是从 APK zip 里取一个 entry 的流，几十微秒；`File.length()` 是一次 stat。
     * 两者都可以在 UI 线程跑，与「解压 61 MB」完全是两回事。
     */
    private fun modelAvailable(ctx: Context): Boolean {
        for ((asset, local) in CANDIDATES) {
            val f = File(ctx.filesDir, local)
            if (f.exists() && f.length() > MODEL_MIN_BYTES) return true
            if (runCatching { ctx.assets.open(asset).close() }.isSuccess) return true
        }
        return false
    }

    /**
     * 上色后端**不看显示倍率**：它是"给页面上色"，与"页面够不够大"无关。
     *
     * 沿用 [OfflineEnhance.shouldStore] 的倍率判据会把大量页直接跳过
     * （本来比屏幕大的页 gain < 1），那样离线预增强等于没跑。
     * 这里只保留两条**真正适用**的门槛：档位非关、页像素不超上限。
     */
    override fun shouldStore(
        pageW: Int, pageH: Int,
        viewW: Int, viewH: Int,
        fitWidth: Boolean,
        level: Int,
        gpuMinGain: Float,
        maxPixels: Int,
    ): Boolean {
        if (level == SuperRes.LEVEL_OFF) return false
        if (pageW <= 0 || pageH <= 0) return false
        // ★ 刻意**不沿用**入参的 maxPixels：那是给"放大"后端用的（峰值内存随输出尺寸平方增长），
        //   上色的峰值由 [CAP] 定死，与源页尺寸无关，只多占一份源位图。
        //   实测后果：沿用它会把 1200×1800 的页整批挡掉（12 页只跑了 4 页）。
        //   这里用自己的上限兜住"离谱尺寸"（如超长条漫），避免 OOM。
        if (pageW.toLong() * pageH.toLong() > MAX_SOURCE_PIXELS) return false
        return true
    }

    /** 源页像素上限（8 MP）：够覆盖 4K 扫描页，只挡真正离谱的尺寸。 */
    private const val MAX_SOURCE_PIXELS = 8_000_000L

    override fun enhance(ctx: Context, src: Bitmap, req: EnhanceRequest): EnhanceOutput? {
        lastSkipReason = null
        lastChromaUnsure = false
        val sess = session(ctx) ?: return skip(
            if (loadFailed) "模型加载失败（ORT 建会话失败，看日志 Colorize）"
            else "模型不可用（assets 里没找到上色模型）"
        )

        // ① 彩度闸（见 GATE_MONO 的注释）：三态，不是"过/不过"。
        val ch0 = chromaOf(src)
        // ★ 这一行**不放在 debug 开关里**：阈值是实测标定的，而 release 包上
        //   `run-as` 不可用（package not debuggable），没法创建 colorize_debug 标记，
        //   于是真机上根本看不到标定所依赖的那个数。每页一行，代价可以忽略。
        android.util.Log.i(
            "Colorize",
            "src ${src.width}x${src.height} 彩度=%.2f 闸=%s".format(ch0, gateOf(ch0))
        )
        if (debugOn(ctx)) {
            val m = channelMeans(src)
            android.util.Log.i(
                "Colorize",
                "src ${src.width}x${src.height} R=${m[0]} G=${m[1]} B=${m[2]}"
            )
            // 缩略图本体：拿到 PC 上逐像素看，才知道"彩度"到底从哪来
            val thumb = progressiveThumb(src, CHROMA_THUMB_W)
            runCatching {
                thumb.compress(
                    Bitmap.CompressFormat.PNG, 100,
                    File(ctx.filesDir, "colorize_src_thumb.png").outputStream()
                )
            }
            if (thumb !== src) thumb.recycle()
        }
        when (gateOf(ch0)) {
            ColorGate.COLORED -> return skip(
                "这页已经是彩色的（彩度 %.0f ≥ %.0f），不需要上色".format(ch0, GATE_COLORED)
            )
            // 模糊区：批量跑时保守跳过（毁掉彩页的代价远大于少上一页），
            // 用户主动要求预览时才继续，并把这件事记在 lastChromaUnsure 上让 UI 提醒。
            ColorGate.UNSURE -> if (!req.userAsked) {
                return skip(
                    "这页可能已经是彩色的（彩度 %.0f 落在 %.0f~%.0f 的模糊区间），"
                        .format(ch0, GATE_MONO, GATE_COLORED) +
                        "批量上色时保守跳过；想强制上色可以在阅读器里点「AI 上色预览」"
                )
            } else {
                lastChromaUnsure = true
                android.util.Log.i("Colorize", "彩度 %.0f 落在模糊区间，用户主动要求 → 照做".format(ch0))
            }
            ColorGate.MONO -> Unit
        }

        // ② 先找"有内容"的矩形：阅读端给的是"适配屏幕后的位图"，实测四周留白会把
        //    灰度均值从 0.68 抬到 0.935、标准差从 0.33 压到 0.14 ——
        //    带大白边喂进去，模型看到的是"一张几乎全白的图"，上色结果会淡到看不见。
        //
        //    ★ 只取矩形、**不裁位图**：上色后必须按这个矩形**贴回原位**。
        //    早期实现是裁出新位图、上色后再整张拉回 src 尺寸 —— 那等于把内容
        //    按另一个宽高比拉伸一遍（内容区比例与整页不同），线条和色块对不上，
        //    被裁掉的白边位置还会被拉伸的内容填满。这个错位在"只看推理小图"的
        //    验证里发现不了（`dumpDebug` 存的就是小图），只有真看落盘页才看得出来。
        val trim = findContentRect(src)
        val workW = trim?.width() ?: src.width
        val workH = trim?.height() ?: src.height

        // ③ 灰度化 + 缩到 32 的倍数、长边 ≤ CAP（Python 端 `prep` 同口径）
        //    ★ 尺寸按**内容区**算，不是整页 —— 否则内容被缩成另一个宽高比，贴回时必变形。
        val work = if (trim == null) src
        else Bitmap.createBitmap(src, trim.left, trim.top, workW, workH)
        val gray = toGray(work)
        val (tw, th) = targetSize(workW, workH, CAP)
        val smallW = Bitmap.createScaledBitmap(gray, tw, th, true)
        val grayF = grayPixels(smallW)
        if (smallW !== gray) smallW.recycle()
        // ★ 自动色阶：应用自己存的页是"增强后"的（线条被修细，实测灰度均值 0.68→0.92、
        //   反差 std 0.33→0.20），直接喂模型会得到很淡的结果。
        //   按 1%/99% 分位把黑白拉回 0..1，等于把页恢复到"模型训练时见过的那种对比度"。
        autoLevels(grayF)
        if (gray !== work) gray.recycle()
        if (work !== src) work.recycle()

        // ①′ 近乎空白的页（纯白/纯黑/整页网点底）直接跳过：
        //   这类页在真实书里不少（封面内页、分部页、纯色页），
        //   跑一次推理要几秒而结果仍然是"没东西可上色"，纯属浪费电。
        val std = contrastOf(grayF)
        if (std < MIN_CONTENT_STD) {
            return skip("这页几乎是空白的（对比度 %.3f），没有可上色的内容".format(std))
        }

        // ③ 组装 [1,5,H,W]（NCHW）；无提示 → ch1..ch4 保持 0
        val hw = th * tw
        val planar = FloatArray(5 * hw)
        System.arraycopy(grayF, 0, planar, 0, hw)

        val t0 = System.currentTimeMillis()
        val chw = try {
            val shape = longArrayOf(1, 5, th.toLong(), tw.toLong())
            OnnxTensor.createTensor(env, FloatBuffer.wrap(planar), shape).use { tensor ->
                sess.run(Collections.singletonMap(sess.inputNames.first(), tensor)).use { res ->
                    val out = res.get(0) as OnnxTensor
                    val buf = out.floatBuffer
                    val n = 3 * hw
                    val arr = FloatArray(n)
                    buf.get(arr, 0, n)          // 已经是 NCHW 连续布局
                    arr
                }
            }
        } catch (t: Throwable) {
            return skip("推理失败：${t.message ?: t.javaClass.simpleName}")
        }
        // 计时：性能是这个功能能不能用的前提，必须能量化（本机 512 长边 ≈ 4 s/页）
        android.util.Log.i("Colorize", "推理 ${tw}x${th} 用时 ${System.currentTimeMillis() - t0} ms")
        dumpDebug(ctx, grayF, planar, chw, tw, th, hw)

        // ④ [1,3,H,W] → Bitmap
        val colored = buildBitmap(chw, tw, th)
        // ⑤ 缩回内容区尺寸，再**贴回原页原位**（与 Python 端 `im.resize(gray_img.size, LANCZOS)` 同口径）
        val composed = composeBackWithKill(src, colored, trim)
            ?: return skip("贴回原页失败（内存不足）")
        val full = composed.bmp

        // ⑥ 跨页色彩一致性：用**这本书的彩页**当基准做两级校准 ——
        //    ①彩度（把"上色淡"提上来，色相中性）→ ②色相（发色往彩页靠）。
        //    模型逐页独立推理、没见过彩页，对同一角色会自己"编"发色/猜淡彩度。
        //    bookKey 为 null（单页临时上色）时跳过，不引入额外开销。
        val out = if (req.bookKey != null) bookCalibrate(ctx, req, full) else null
        val res = out ?: full
        // ⑦ 纸白 / 高光洗白（2026-11-03）—— **必须**在校准之后执行。
        //   PC 那边叫 defer_kill：洗白把色度压到 20%，若先洗后归一，k(≤1.6) 又把它放大回去，
        //   纸白重新泛黄、整页的"暖滤镜"观感原样回来。顺序反了等于白做。
        composed.kill?.let {
            com.dsh.comic.color.PaperWash.applyKill(res, it, src.width, src.height)
        }
        return EnhanceOutput(res, SuperRes.LEVEL_ENHANCE, 1f)
    }

    /**
     * 把上色结果贴回原页。
     *
     * @param colored 上色小图（tw×th）。**本方法接管它的所有权并负责回收**。
     * @param trim 内容区矩形；null = 整页都是内容（不裁）
     * @return 贴好的新位图；造画布失败（OOM）时返回 null —— 调用方应当跳过这一页，
     *         **不能**退回"拿 src 顶替"：那会让上层把黑白原图当上色结果，更糟的是
     *         `src` 归 `PageLoader` 的 LruCache 所有，谁 recycle 它谁就把翻页搞崩。
     *
     * 为什么要单独一步：上色是在「裁掉白边后的小图」上做的，直接 `createScaledBitmap`
     * 拉回 `src` 尺寸会把内容按整页的宽高比拉伸（两者比例不同）→ 线条与色块错位。
     * 正确做法是把色度铺到**内容区**、其余位置保留原图像素。
     *
     * ★ 2026-11-01：从"整张缩放"改成 [composeKeepLuma]（亮度取原图、色度取模型）。
     *   原来的写法会把 512 的推理结果整张放大，线稿跟着糊 —— 这是用户反馈
     *   "上色质量有些差"的主因，不是模型本身的问题。详见 [composeKeepLuma] 的注释。
     */
    fun composeBack(src: Bitmap, colored: Bitmap, trim: Rect?): Bitmap? =
        composeBackWithKill(src, colored, trim)?.bmp

    /**
     * [composeKeepLuma] 的产物。
     *
     * `kill` 是**待延迟执行的纸白/高光洗白掩膜**（长度 `src.width × src.height`，
     * 值域 0..255），必须由调用方在跨页色度归一之后用
     * [com.dsh.comic.color.PaperWash.applyKill] 作用上去 —— 顺序理由见 `PaperWash` 的类注释。
     * 为 null 表示这一页没有可洗的纸白。
     */
    internal class Composed(val bmp: Bitmap, val kill: ByteArray?)

    /**
     * 与 [composeBack] 相同，但把延迟洗白掩膜一起交出来（生产路径用这个）。
     *
     * 为什么不改 [composeBack] 的返回值：`composeBack` 是贴回阶段的**唯一公开契约**，
     * 6 个几何用例和 8 个质量用例都钉在它上面；换签名会让那批用例全部重写，
     * 而它们测的是"贴回本身对不对"，与洗白无关。
     */
    internal fun composeBackWithKill(src: Bitmap, colored: Bitmap, trim: Rect?): Composed? {
        val rect = trim ?: Rect(0, 0, src.width, src.height)
        val out = runCatching { composeKeepLuma(src, colored, rect) }.getOrNull()
        colored.recycle()
        if (out == null) android.util.Log.w("Colorize", "贴回失败（画布分配不出来），跳过这页")
        return out
    }

    /**
     * 贴回：**亮度取原图、色度取模型**（YCbCr 重组），而不是把上色小图整张放大。
     *
     * ## 为什么必须这样（2026-11-01，用户反馈"上色质量有些差"）
     *
     * 原来是 `drawBitmap(colored, null, rect, null)` —— 把 512 长边的上色结果
     * **整张双线性放大**到全页。线稿是黑线（高频），一放大就糊成灰边、字发虚、
     * 色块溢到白纸上。
     *
     * 原理：上色模型真正提供的是"这块该是什么颜色"（低频信息），而线稿的明暗
     * （高频信息）**原图里本来就有**，且比 512 的推理结果精确得多。
     * 把两者拆开再拼回去，等于免费拿回全分辨率 —— 不需要提高推理分辨率
     * （那要 4 倍时间），也不需要额外一次推理。
     *
     * ## 只保亮度还不够：黑线会被染色（必须有暗部抑制）
     *
     * 重组公式里 `R = Y + 1.402·Cr`，**Y 很小时色度照样加**。模型在 512 上算出来的
     * 色度经过双线性放大，会从旁边的色块渗到黑线上 —— 黑线（Y≈20）配上 Cr=+40
     * 就成了暗红。PC 上量了 8 张真黑白页（`tools/colorize_compose_eval.py`，
     * cap=512，指标是"Y<70 的像素上的平均彩度"，越小越干净）：
     *
     * | 页 | A 整张缩放（旧） | B 只保亮度 | C 保亮度 + 暗部抑制 |
     * |---|---|---|---|
     * | hr_03 | 14.9 | 13.7 | **3.7** |
     * | hr_04 | 11.9 | 10.5 | **2.4** |
     * | hr_05 | 12.0 | 10.8 | **2.6** |
     * | hr_07 | 10.9 | 9.7 | **2.4** |
     * | hr_08 | 14.6 | 13.9 | **5.4** |
     *
     * 所以光有 B 会把"线糊"换成"线发紫"（肉眼看很明显，白底黑线上的紫边）。
     * C 的 `k = smoothstep(GUARD_LO, GUARD_HI, Y/255)` 让 Y<15 的像素**完全不加色度**，
     * Y>89 的像素全额加 —— 黑线恢复纯黑，中间调与亮部的颜色一点不少。
     *
     * 代价：整体彩度比 A 低 ~20%（21.0→16.9 / 26.8→22.9）。A 的彩度是**虚高**的
     * （颜色糊满了整页、连黑线都染），C 的颜色只在它该在的地方。这个降幅是接受的，
     * 没有再加"饱和增益"补偿：模型本身的色度已经够，增益会带来过饱和风险。
     * 想试就在 `tools/colorize_guard_eval.py` 里改 `gain`（实测 gain=1.2 能把彩度
     * 拉回 A 的水平且看着仍自然，但那是审美判断，没有证据支持，不进包）。
     *
     * ## 已知副作用（不是这里引入的债）
     * 保亮度等于**丢弃源图的色度**。黑白页无所谓，但**彩页漏过彩度闸**时
     * （见 [GATE_MONO]：模糊区里的页在预览时仍会被上色），
     * 原有颜色会被模型的色度整个替换，而且因为亮度还是浅的，看起来比旧做法更"艳"。
     * 所以模糊区在批量路径上一律跳过，预览路径上会明确提示用户。
     *
     * ## ★ 2026-11-01 第二轮：用户说"上色廉价"，又加了两步
     *
     * 上一轮的「保亮度 + 暗部抑制」解决了"线糊"，但用户在真机上看完说**廉价**。
     * PC 上把 7 倍放大图逐块看过，真正的原因不是边缘对齐，而是两件事：
     *
     *  **(a) 色块是"雾状渐变"** —— 同一块皮肤从艳粉渐变到淡粉，真值（人画的）是干净平涂。
     *      根因是色度被纯双线性放大了 3~4 倍，边界是云状的。
     *      → 换成 [com.dsh.comic.color.ChromaFilter] 的**导向滤波**（`q = a·Y + b`）：
     *      色度边界被吸附到线稿上。PC 实测 `edgeAlign`（色度梯度与亮度梯度的相关）
     *      0.538 → **0.683**（+27%），而整页平均彩度一位不变（0.0606 → 0.0606），
     *      说明不是靠"洗淡颜色"换来的。
     *
     *  **(b) 纸白被染色** —— 对话框变奶黄、白衬衫变淡粉、脸上的白变成黄晕。
     *      根因是模型自己在纯白区域也涂了色度，而真实上色里纸就是白的。
     *      → **纸白保护** `k = 1 - smoothstep(0.95, 1.0, Y)`，与暗部抑制合并成一张
     *      256 项查表（[chromaScale]）。PC 实测 `paper` 指标 0.050 → **0.015**（3.3 倍），
     *      `bw_face` 上那层"脸上的黄晕"完全消失。阈值 0.95 是量出来的，见 [PAPER_LO]。
     *
     * 试过但**放弃**的两条（都有实测数据，别再捡回来）：
     *  - **色度量化到 8/12/24 色**：调色板名额被大量"接近白"的颜色占掉，饱和色被挤出去，
     *    整页发白。比现状更差。
     *  - **饱和增益 1.15**：能把整体彩度拉回来，但没有证据支持"更艳=更好"，
     *    而且会让过饱和更明显。审美判断不进包。
     *
     * ## ★ 2026-11-01 第三轮：白脸上只剩一圈橙色轮廓线
     *
     * (a)(b) 落地后再看图，`bw_face` 上出现一个反效果：纸白保护把**皮肤漂成纯白**，
     * 而模型涂在轮廓线上的肤色没被削掉 → **橙色线条成了脸上唯一的颜色**，比之前更扎眼。
     *
     * 为什么暗部抑制没拦住：它只看**绝对亮度**（Y<89 才开始削），而漫画的草稿线、
     * 分格线、铅笔质感线条常常是**中灰**（Y 100~180）。实测这些线像素的平均彩度
     * 是 **40~42**，与填充区完全相同 —— 绝对亮度分不开"中灰的线"和"中灰的填充"。
     *
     * 改用**局部对比度**：`detail = 局部亮度均值 − 本像素亮度`（正数 = 比邻域暗 = 线），
     * `k_line = 1 - smoothstep(20, 60, detail)`。它天然满足三条：
     *  - 平涂区即使亮度不高，局部也是平的 → `detail ≈ 0`，颜色一点不少；
     *  - 网点：黑点 `detail` 大（本来就被暗部抑制归零），白点 `detail` 为负，
     *    中间调 `detail ≈ 0` → **网点区照常上色**（这一点专门看过图）；
     *  - 整体偏暗的区域（纯黑西装）内部 `detail ≈ 0`，不会被误判成线。
     *
     * PC 实测分两条轨（`tools/line_dechroma_stress.py`）：
     *
     * **A 轨：18 种程序生成结构页 + 逐像素线掩码当标准答案**
     * → 线上彩度去掉 **61.1%**，非线像素彩度保住 **99.1%**（最差的一格是文字页 89.2%）。
     * 抓得最准的是水平/垂直 1px 细线（99.9%）、抗锯齿灰晕线（92.9%）、网点（91.9%）；
     * 分格线只有 0.3% 是**对的** —— 纯黑线本来就被暗部抑制归零，无线可去。
     *
     * **B 轨：39 张真页走模型真推理**
     * `bleed`（Y<70 像素的平均彩度）**0.0266 → 0.0069（3.9 倍）**，
     * `meanC` 降 12.0%，`paper`（纸白彩度）**一动不动** —— 两套抑制互不干扰。
     * 逐页收益极不均匀（`col_shoujo` 2000×、`bw_city` 37×、`col_park` 25×），
     * 正好说明它作用在"线"上而不是全局减色。
     *
     * ⚠ `edgeAlign` 在这 39 张上是**降的**（0.596→0.559）。5 页时它升到 0.690 是巧合：
     * 该指标奖励"色度边界贴着亮度边界"，而线条去色故意反着做。别拿它当这轮的卖点。
     *
     * 实现上是 `(2·DET_R+1)` 行环形缓冲（横向前缀和 + 纵向求和），
     * 只要 `13 × 内容区宽 × 4 B ≈ 43 KB`，**与页高无关**（见 ⑤ 的注释）。
     *
     * 不变量（`ColorizeComposeTest` 钉着）：
     *  1. **色度全中性时，输出必须与原图逐像素一致** —— YCbCr 往返不能带任何色偏/亮度偏移
     *     （踩过：`toInt()` 截断会让 128 灰变 127，整页悄悄变暗一级）。
     *     导向滤波在引导平坦处 `a=0, b=mean(P)=0`，所以这条仍然成立；
     *  2. `rect` 外的像素原样保留（被裁掉的是白边，不能被"白底 + 色度"染成彩色）；
     *  3. **纯白区域不能被染色**（纸白保护），且**中灰必须拿到全额颜色**（不能矫枉过正）；
     *  4. **比邻域暗的像素（线）必须去色**，而**同样亮度但平坦的区域必须保住颜色**
     *     —— 这一条是"局部对比度"这个判据的全部意义，测它必须两个方向一起测。
     *
     * @param rect 内容区（`trim` 为 null 时就是整页）
     */
    private fun composeKeepLuma(src: Bitmap, colored: Bitmap, rect: Rect): Composed {
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        val left = rect.left.coerceIn(0, w)
        val right = rect.right.coerceIn(0, w)
        val top = rect.top.coerceIn(0, h)
        val bottom = rect.bottom.coerceIn(0, h)
        val rw = right - left
        val rh = bottom - top
        val cw = colored.width
        val chh = colored.height
        if (rw <= 0 || rh <= 0 || cw <= 0 || chh <= 0) {
            // 退化成"原图照抄"：仍然要走一遍，不能返回 src（所有权在 PageLoader 的缓存里）
            val row = IntArray(w)
            for (y in 0 until h) {
                src.getPixels(row, 0, w, 0, y, w, 1)
                out.setPixels(row, 0, w, 0, y, w, 1)
            }
            return Composed(out, null)
        }

        // ① 纸白保护的空间掩膜（纯白页专用，见 PaperMask 的类注释）。
        //   ★ 放在这里而不是主循环里：它要独立读一遍 src，混进逐行重组会让
        //     `getPixels` 的偏移计算互相干扰。真扫描页在这里直接返回 null
        //     （只花了「统计白占比」那一次扫描），后面逐位退回现状。
        val pm = com.dsh.comic.color.PaperMask.build(src, rect)
        // ① 上色小图 → 低分辨率色度（±0.5 归一化口径，与导向滤波的引导同一量纲）。
        //   ★ 不再用"R 存 Cb / G 存 Cr 的中间位图 + Canvas 放大"那套：
        //     放大出来的色度边界是云状的（用户说的"廉价感"来源之一）。
        //     现在色度只在这里取一次，放大由 ④ 的导向滤波完成。
        val n = cw * chh
        val cbLow = FloatArray(n)
        val crLow = FloatArray(n)
        val cRow = IntArray(cw)
        for (y in 0 until chh) {
            colored.getPixels(cRow, 0, cw, 0, y, cw, 1)
            val off = y * cw
            for (x in 0 until cw) {
                val c = cRow[x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                cbLow[off + x] = (-0.168736f * r - 0.331264f * g + 0.5f * b) / 255f
                crLow[off + x] = (0.5f * r - 0.418688f * g - 0.081312f * b) / 255f
            }
        }

        // ② 低分辨率引导：内容区 → (cw×chh) 的亮度（0..1）。
        //   ★ 必须是**同一内容区**的亮度，不能拿整页缩略图：两者宽高比不同，方差/协方差对不上。
        //   ★ 逐行取样而不是 createBitmap + createScaledBitmap：后者要多开一张内容区大小
        //     的位图（大页 8~16 MB），只为取 18 万个样本不值。
        val guide = FloatArray(n)
        val srcRow = IntArray(rw)
        for (j in 0 until chh) {
            val sy = top + ((j + 0.5f) * rh / chh).toInt().coerceIn(0, rh - 1)
            src.getPixels(srcRow, 0, rw, left, sy, rw, 1)
            val off = j * cw
            for (i in 0 until cw) {
                val sx = ((i + 0.5f) * rw / cw).toInt().coerceIn(0, rw - 1)
                val c = srcRow[sx]
                guide[off + i] = (0.299f * ((c shr 16) and 0xFF) +
                    0.587f * ((c shr 8) and 0xFF) +
                    0.114f * (c and 0xFF)) / 255f
            }
        }

        // ③ 导向滤波的线性系数（低分辨率算）。见 ChromaFilter 的类注释：
        //   低分辨率算不只是省内存（150 MB → 4 MB），实测 edgeAlign 还更高。
        val aCb = FloatArray(n)
        val bCb = FloatArray(n)
        val aCr = FloatArray(n)
        val bCr = FloatArray(n)
        val scratch = FloatArray(n)
        val cf = com.dsh.comic.color.ChromaFilter
        cf.coeffs(guide, cbLow, cw, chh, cf.R, cf.EPS, aCb, bCb, scratch)
        cf.coeffs(guide, crLow, cw, chh, cf.R, cf.EPS, aCr, bCr, scratch)
        // 低分辨率侧的缓冲到此为止，后面的全分辨率循环一个都不再需要
        val rowAB = FloatArray(cw)
        val rowBB = FloatArray(cw)
        val rowAC = FloatArray(cw)
        val rowBC = FloatArray(cw)

        // ④ 横向采样索引（每页算一次）。中心对齐的双线性：
        //   `u = (i + 0.5) * cw / rw - 0.5` —— 这是"像素中心对像素中心"的口径，
        //   与 PIL 的 resize 一致，也是 PC 端验证时用的。
        val x0 = IntArray(rw)
        val x1 = IntArray(rw)
        val fx = FloatArray(rw)
        for (i in 0 until rw) {
            val u = ((i + 0.5f) * cw / rw - 0.5f).coerceIn(0f, (cw - 1).toFloat())
            val i0 = u.toInt()
            x0[i] = i0
            x1[i] = (i0 + 1).coerceAtMost(cw - 1)
            fx[i] = u - i0
        }

        // ⑤ 线条去色要用的「局部亮度均值」。
        //   ★ 为什么是环形缓冲而不是"整页一张局部均值图"：后者大页要多 8~16 MB
        //     （1080×2388 就是 10 MB），而这里只要 `(2·DET_R+1) × 内容区宽 × 4 B`
        //     （832 宽的页约 43 KB），**与页高无关**。算法细节与两个坑见
        //     [com.dsh.comic.color.ChromaFilter.LocalMeanBuffer] 的注释。
        val detRow = IntArray(rw)
        val localMean = FloatArray(rw)
        val lm = com.dsh.comic.color.ChromaFilter.LocalMeanBuffer(rw, cf.DET_R, top, bottom - 1)
        val rowLum = com.dsh.comic.color.ChromaFilter.LocalMeanBuffer.RowLum { row, out ->
            src.getPixels(detRow, 0, rw, left, row, rw, 1)
            for (i in 0 until rw) out[i] = lumOf(detRow[i])
        }
        lm.start(rowLum)

        // ⑤′ 纸白洗白 / 高光洗白要的掩膜（2026-11-03，机制见 [com.dsh.comic.color.PaperWash]）。
        //   ★ 这里只**收集**，不执行 —— 洗白必须放在跨页色度归一之后，否则被 k(≤1.6) 拉回黄。
        //   ★ 肤色掩膜在**低分辨率**算：肤色是成片连通区，缩到 352×512 再放回来形状不变，
        //     而全页做两次形态学要多扫 2.6 M 像素 × 2。
        val pw = com.dsh.comic.color.PaperWash
        val wt = pw.paperThreshold(guide)
        val skinLow = pw.skinMask(cbLow, crLow, cw, chh)
        val skinRow = FloatArray(cw)
        val range5 = com.dsh.comic.color.PaperWash.Range5(rw, top, bottom - 1)
        val rangeRow = FloatArray(rw)
        // 网点掩膜用的 5×5 最小亮度（墨线膨胀带判据，见 PaperWash.htMask）
        val mnRow = FloatArray(rw)
        // 复用同一个行读取回调：Range5 要的是函数类型（`ChromaFilter` 是 internal，
        // 公开类不能暴露它的 SAM 类型）
        val rowLumFn: (Int, FloatArray) -> Unit = { row, buf -> rowLum.read(row, buf) }
        range5.start(rowLumFn)
        val killArr = ByteArray(w * h)
        var killCount = 0

        // ⑥ 逐行重组：亮度取 src（全分辨率），色度 = `a↑·Y + b↑` 再乘两个抑制系数
        val sRow = IntArray(w)
        val oRow = IntArray(w)
        for (y in 0 until h) {
            src.getPixels(sRow, 0, w, 0, y, w, 1)
            if (y < top || y >= bottom) {
                out.setPixels(sRow, 0, w, 0, y, w, 1)
                continue
            }
            lm.mean(localMean)
            range5.range(rangeRow, mnRow)
            val v = ((y - top + 0.5f) * chh / rh - 0.5f).coerceIn(0f, (chh - 1).toFloat())
            val j0 = v.toInt()
            val j1 = (j0 + 1).coerceAtMost(chh - 1)
            val fy = v - j0
            cf.blendRow(aCb, cw, j0, j1, fy, rowAB)
            cf.blendRow(bCb, cw, j0, j1, fy, rowBB)
            cf.blendRow(aCr, cw, j0, j1, fy, rowAC)
            cf.blendRow(bCr, cw, j0, j1, fy, rowBC)
            cf.blendRow(skinLow, cw, j0, j1, fy, skinRow)

            for (x in 0 until w) {
                val s = sRow[x]
                if (x < left || x >= right) { oRow[x] = s; continue }
                val lum = lumOf(s)
                val i = x - left
                val i0 = x0[i]
                val i1 = x1[i]
                val t = fx[i]
                val g = lum / 255f
                val cbv = (rowAB[i0] + (rowAB[i1] - rowAB[i0]) * t) * g +
                    (rowBB[i0] + (rowBB[i1] - rowBB[i0]) * t)
                val crv = (rowAC[i0] + (rowAC[i1] - rowAC[i0]) * t) * g +
                    (rowBC[i0] + (rowBC[i1] - rowBC[i0]) * t)
                // 两个抑制系数：亮度（暗部 + 纸白）× 局部对比度（线条）
                //   ★ 纯白页（`pm != null`）时纸白这一维由空间掩膜决定：
                //     PAPER 削干净、CONTENT 一点都不削、其余仍按亮度表。
                val li = lum.toInt()
                val paperK = if (pm != null) {
                    when (pm.state[(y - top) * rw + i]) {
                        com.dsh.comic.color.PaperMask.PAPER -> 0f
                        com.dsh.comic.color.PaperMask.CONTENT -> 1f
                        else -> PAPER_K[li]
                    }
                } else {
                    PAPER_K[li]
                }
                val k = GUARD[li] * paperK *
                    LINE_K[(localMean[i] - lum).toInt().coerceIn(0, 255)]
                // 色度从 ±0.5 归一化口径换回 ±127.5 的 YCbCr 单位
                var cb = cbv * 255f * k
                var cr = crv * 255f * k
                // ★ 网点分档（2026-11-08，PC §7.1 移植）：网点是阴影不是色块，旧实现
                //   没有专门处理，模型把灰底刷成的暖褐整片留下来。掩膜 = 高频能量 +
                //   局部极差双高、不在墨线膨胀带内、灰度 (70,232)；掩膜内按模型色度
                //   分档 —— 低色度（灰底被刷暖的褐）归零，高色度（彩页里本来的衣服
                //   阴影）留 HT_ALPHA。放在暗部中性化**之前**：PC 同序，且暗部中性化
                //   的 cm 要用压完网点后的值才不会二次误伤。
                if (com.dsh.comic.color.PaperWash.HALFTONE_TIER &&
                    pw.htMask(
                        kotlin.math.abs(localMean[i] - lum),
                        rangeRow[i], lum, mnRow[i]
                    )
                ) {
                    val kh = pw.htAlpha(kotlin.math.hypot(cb, cr))
                    if (kh < 1f) {
                        cb *= kh
                        cr *= kh
                    }
                }
                // ★ 暗部中性化（2026-11-03）：原页画成黑/深灰的地方，模型倾向刷成褐色
                //   "有颜色的黑"。按色度分档 —— 真·高彩暗部（红发、彩色衣服）保留，
                //   中等色度一律退回中性。放在 k 之后：k 是"该不该有这个色"，
                //   fd 是"这个色是不是模型编的"，先筛后判才不会被暗部抑制漏掉。
                if (com.dsh.comic.color.PaperWash.DARK_NEUTRAL > 0f) {
                    val fd = pw.darkNeutralFactor(lum, kotlin.math.hypot(cb, cr))
                    if (fd < 1f) {
                        cb *= fd
                        cr *= fd
                    }
                }
                // ★ 洗白掩膜：只记下来，执行在 bookCalibrate 之后（PaperWash 的顺序约定）
                if (lum > 180f) {
                    // ★ 肤色掩膜是**低分辨率**的，必须用 x0/x1/fx 取样，不能拿全分辨率的 i 直接索引
                    val sk = skinRow[i0] + (skinRow[i1] - skinRow[i0]) * t
                    val kk = pw.killAt(
                        lum, wt, sk, localMean[i], rangeRow[i],
                        kotlin.math.hypot(cb, cr)
                    )
                    if (kk > 0f) {
                        killArr[(y) * w + x] = (kk * 255f).toInt().coerceIn(0, 255).toByte()
                        killCount++
                    }
                }
                val r = to255(lum + 1.402f * cr)
                val gg = to255(lum - 0.344136f * cb - 0.714136f * cr)
                val b = to255(lum + 1.772f * cb)
                oRow[x] = (0xFF shl 24) or (r shl 16) or (gg shl 8) or b
            }
            out.setPixels(oRow, 0, w, 0, y, w, 1)
            // 局部均值 / 局部极差的窗口各下移一行（最后一行不用再滑）
            if (y + 1 < bottom) {
                lm.advance(rowLum)
                range5.advance(rowLumFn)
            }
        }
        // 整页一个洗白像素都没有 → 不把 2.5 MB 的掩膜往上传（白纸少的页很常见）
        return Composed(out, if (killCount > 0) killArr else null)
    }

    /** 四舍五入到 0..255（**不能**用 `toInt()`：截断会让灰 128 变成 127）。 */
    private fun to255(v: Float): Int = (v + 0.5f).toInt().coerceIn(0, 255)

    /**
     * 用**彩页**的色相基准校准这一页（就地修改 [bmp]）。
     *
     * ## 为什么基准必须来自彩页，不能来自本页
     * 旧实现首次遇到这本书时用**这一页自己**建 k-means 色板 —— 那是模型猜的颜色，
     * 拿它当基准等于"以错为准"：模型给橙棕发，色板就记成橙棕，后面所有页都往橙棕靠。
     * 彩页是作者画的真彩，才可信。
     *
     * ## 三态（`refRgb`）
     * 判断逻辑在 [PaletteStore.resolveRef]（那里有单测），这里只负责接线：
     * - 没有基准色（没彩页 / 还没找到 / 调用方没提供）→ 本页不校准，**功能静默关闭**
     * - 有基准色 → 正常校准
     *
     * ★ 拿到基准色的那一次**也校准这一页**（见 `resolveRef` 的注释）。
     *
     * 刻意**不逐页更新基准**：更新会让基准随内容漂移，「全书统一」就名存实亡。
     * 想重来就在设置里清掉这本书的色板。
     *
     * @return 校准后的位图（**与入参同一个对象**）；没校准/失败时返回 null（调用方用原图）
     */
    /**
     * 彩页基准校准的总入口：**彩度先行，色相在后**（同一份 [PaletteStore.BookRef]）。
     *
     * 为什么彩度在前：色相校准（[PaletteStore.calibrate]）会把过闸像素覆写成基准
     * 幅值（≈0.20），若在其后再做彩度增益会冲到 0.30 的妖色；先增益则被覆写回
     * 0.20，天然有界。而彩度增益抬高的 p99 不会破坏色相闸门 —— 闸门本来就钳在
     * `GATE_MIN..GATE_MAX`。
     *
     * 两者都可能判定"跳过"（见各自 Stats.why），跳过不是错误 —— 就地返回原位图。
     */
    private fun bookCalibrate(ctx: Context, req: EnhanceRequest, bmp: Bitmap): Bitmap? =
        runCatching {
            val key = req.bookKey ?: return@runCatching null
            val ref = PaletteStore.resolveBookRef(ctx, key, req.refProvider)
                ?: return@runCatching null
            ref.chroma?.let { t ->
                PaletteStore.calibrateChroma(ctx, bmp, t)
            }
            val rgb = ref.rgb ?: return@runCatching bmp
            val st = PaletteStore.calibrate(ctx, bmp, rgb) ?: return@runCatching bmp
            if (!st.ok) {
                android.util.Log.i("Colorize", "色相校准跳过：${st.why}")
            }
            bmp
        }.getOrNull()

    // ------------------------------------------------------------------
    //  排障：touch filesDir/colorize_debug 后会把「输入灰度 / 输入张量首通道 /
    //  推理结果」写成 PNG + 通道统计日志，与 tools/colorize_eval.py 逐像素对照。
    //  默认关（文件不存在），常驻路径不影响正常使用。
    // ------------------------------------------------------------------
    private fun debugOn(ctx: Context) = File(ctx.filesDir, "colorize_debug").exists()

    private fun dumpDebug(
        ctx: Context, grayF: FloatArray, planar: FloatArray,
        chw: FloatArray, tw: Int, th: Int, hw: Int,
    ) {
        if (!debugOn(ctx)) return
        // 通道统计：一眼看出"输入是不是全灰/全白"与"输出是不是被 clamp 压平"
        val gs = stats(grayF, 0, hw)
        android.util.Log.i("Colorize", "in gray min=${gs[0]} max=${gs[1]} mean=${gs[2]}")
        val ch4 = stats(planar, 4 * hw, hw)
        android.util.Log.i("Colorize", "in ch4(应全0) min=${ch4[0]} max=${ch4[1]}")
        for (c in 0 until 3) {
            val s = stats(chw, c * hw, hw)
            android.util.Log.i("Colorize", "out ch$c min=${s[0]} max=${s[1]} mean=${s[2]}")
        }
        // 输入灰度图（与 Python 的 prep() 输出可比）
        val g = FloatArray(hw)
        System.arraycopy(planar, 0, g, 0, hw)
        saveGray(ctx, "colorize_in.png", g, tw, th)
        saveRgb(ctx, "colorize_out_small.png", chw, tw, th)
        // 小图自身的彩度：与"落盘后的页"对比，就能定位 bug 在推理前还是推理后
        var sum = 0.0
        var cnt = 0
        var i = 0
        while (i < hw) {
            val r = chw[i]
            val gg = chw[hw + i]
            val b = chw[2 * hw + i]
            sum += maxOf(r, gg, b) - minOf(r, gg, b)
            cnt++
            i += 7                     // 抽样，够用且快
        }
        android.util.Log.i("Colorize", "小图彩度(0~1) = ${(sum / cnt) * 255f}")
    }

    /**
     * 逐级折半缩到缩略图。
     *
     * ★ 不能一步缩到位：`createScaledBitmap` 在**大比例缩小**时是抽样而不是面积平均
     *   （一次从 1200 缩到 64 ≈ 19×，双线性只取邻近 4 个像素），解码色度噪声会原样留下
     *   ——实测黑白页仍被判成彩度 ~20。每次减半后相邻像素真正参与平均，噪声才会抵消
     *   （等效于 PIL `resize` 的降采样口径，也是 [chromaOf] 判据成立的前提）。
     */
    private fun progressiveThumb(src: Bitmap, targetW: Int): Bitmap {
        var cur = src
        var cw = cur.width
        var chh = cur.height
        while (cw > targetW * 2 && chh > 2) {
            val nw = (cw / 2).coerceAtLeast(1)
            val nh = (chh / 2).coerceAtLeast(1)
            val next = Bitmap.createScaledBitmap(cur, nw, nh, true)
            if (cur !== src) cur.recycle()
            cur = next
            cw = nw
            chh = nh
        }
        if (cw <= targetW) return cur
        val nh = (chh.toLong() * targetW / cw).toInt().coerceIn(1, 4096)
        val last = Bitmap.createScaledBitmap(cur, targetW, nh, true)
        if (cur !== src) cur.recycle()
        return last
    }

    /** 逐通道均值（排障用：一眼看出位图是不是被整体染过色）。 */
    private fun channelMeans(src: Bitmap): FloatArray {
        val w = src.width
        val row = IntArray(w)
        var r = 0.0; var g = 0.0; var b = 0.0; var n = 0
        var y = 0
        while (y < src.height) {
            val ok = runCatching { src.getPixels(row, 0, w, 0, y, w, 1) }.isSuccess
            if (!ok) break
            for (x in 0 until w step 4) {
                val c = row[x]
                r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
                n++
            }
            y += 8
        }
        if (n == 0) return floatArrayOf(0f, 0f, 0f)
        return floatArrayOf((r / n).toFloat(), (g / n).toFloat(), (b / n).toFloat())
    }

    /** 灰度对比度（标准差，0~1 口径）：用于跳过"近乎空白"的页。 */
    fun contrastOf(g: FloatArray): Float {
        var mean = 0.0
        for (v in g) mean += v
        mean /= g.size.coerceAtLeast(1)
        var s = 0.0
        for (v in g) { val d = v - mean; s += d * d }
        return kotlin.math.sqrt((s / g.size.coerceAtLeast(1)).toFloat())
    }

    private fun stats(src: FloatArray, off: Int, n: Int): FloatArray {
        var mn = Float.MAX_VALUE
        var mx = -Float.MAX_VALUE
        var sum = 0.0
        for (i in 0 until n) {
            val v = src[off + i]
            if (v < mn) mn = v
            if (v > mx) mx = v
            sum += v
        }
        return floatArrayOf(mn, mx, (sum / n).toFloat())
    }

    private fun saveGray(ctx: Context, name: String, g: FloatArray, w: Int, h: Int) {
        val px = IntArray(w * h)
        for (i in px.indices) {
            val v = (g[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v
        }
        // 建出来就自己负责回收：整章排障会调几十次，不回收就是几十张全尺寸位图挂在 GC 里
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        runCatching {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, File(ctx.filesDir, name).outputStream())
        }
        bmp.recycle()
    }

    private fun saveRgb(ctx: Context, name: String, chw: FloatArray, w: Int, h: Int) {
        val n = w * h
        val px = IntArray(n)
        for (i in 0 until n) {
            px[i] = 0xFF000000.toInt() or
                (clampPixel(chw[i]) shl 16) or (clampPixel(chw[n + i]) shl 8) or clampPixel(chw[2 * n + i])
        }
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        runCatching {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, File(ctx.filesDir, name).outputStream())
        }
        bmp.recycle()
    }

    /** H/W 缩放到 32 的倍数，长边不超过 cap（Python `_round32` 同口径）。 */
    fun targetSize(w: Int, h: Int, cap: Int = CAP): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 32 to 32
        val s = minOf(1f, cap.toFloat() / maxOf(w, h))
        return round32(w * s) to round32(h * s)
    }

    private fun round32(v: Float): Int = maxOf(32, kotlin.math.round(v / 32f).toInt() * 32)

    /**
     * 找「有内容」的矩形（坐标相对 [src]）。返回 null 表示**整页都算内容**（不裁）。
     *
     * 判据用"这一行/列有没有比白明显暗的像素"，阈值 0.9 是保守的：
     * 漫画底色的网点/浅灰一般在 0.75 以下，不会被当成白边裁掉。
     *
     * ★ 返回矩形而不是裁好的位图 —— 调用方上色后必须按这个矩形贴回原位
     *   （见 [composeBack]）。返回位图的旧实现会丢掉"从哪裁的"这个信息，
     *   于是只能整张拉伸回去，内容就错位了。
     *
     * 只在缩略图上扫（几千个像素），不在原图上逐像素扫 —— 原图 200 万像素扫一遍太亏。
     */
    fun findContentRect(src: Bitmap): Rect? {
        val w = src.width
        val h = src.height
        if (w <= 8 || h <= 8) return null
        val tw = 128
        val th = (h.toLong() * tw / w).toInt().coerceIn(8, 4096)
        val small = Bitmap.createScaledBitmap(src, tw, th, true)
        val px = IntArray(tw * th)
        val ok = runCatching { small.getPixels(px, 0, tw, 0, 0, tw, th) }.isSuccess
        // ★ 尺寸恰好相等时 createScaledBitmap 返回**入参本身** —— 直接 recycle 会毁掉调用方的图
        if (small !== src) small.recycle()
        if (!ok) return null

        fun dark(x: Int, y: Int): Boolean {
            val c = px[y * tw + x]
            val lum = (((c shr 16) and 0xFF) * 0.299f + ((c shr 8) and 0xFF) * 0.587f + (c and 0xFF) * 0.114f) / 255f
            return lum < 0.9f
        }
        var top = 0
        while (top < th && (0 until tw).none { dark(it, top) }) top++
        if (top >= th) return null                     // 全白：没内容可裁（后面会被"空白页"判定跳过）
        var bottom = th - 1
        while (bottom > top && (0 until tw).none { dark(it, bottom) }) bottom--
        var left = 0
        while (left < tw && (top..bottom).none { dark(left, it) }) left++
        var right = tw - 1
        while (right > left && (top..bottom).none { dark(right, it) }) right--

        val m = 0.02f                                   // 安全边
        val x0 = ((left.toFloat() / tw - m) * w).toInt().coerceIn(0, w)
        val y0 = ((top.toFloat() / th - m) * h).toInt().coerceIn(0, h)
        val x1 = ((right.toFloat() / tw + m) * w).toInt().coerceIn(0, w)
        val y1 = ((bottom.toFloat() / th + m) * h).toInt().coerceIn(0, h)
        val cw = x1 - x0
        val ch2 = y1 - y0
        if (cw < w * 0.5 || ch2 < h * 0.5) return null  // 裁过头了：不裁
        if (cw <= 0 || ch2 <= 0) return null
        if (x0 == 0 && y0 == 0 && cw == w && ch2 == h) return null   // 本来就没白边
        android.util.Log.i("Colorize", "内容区 ${w}x${h} → ($x0,$y0)-($x1,$y1) ${cw}x$ch2")
        return Rect(x0, y0, x1, y1)
    }

    /** 转成灰度图（去饱和，保留原图明暗）。 */
    private fun toGray(src: Bitmap): Bitmap {
        val g = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val m = ColorMatrix().apply { setSaturation(0f) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { colorFilter = ColorMatrixColorFilter(m) }
        Canvas(g).drawBitmap(src, 0f, 0f, paint)
        return g
    }

    /**
     * 自动色阶（1% / 99% 分位拉伸到 0..1），**原地**改。
     *
     * 为什么需要：见 [enhance] 里的说明 —— 书库里存的页已经被自家管线"修"过一遍，
     * 灰度集中在很窄的高亮区间，模型认不出内容，上色就淡到看不见。
     * 分位数而不是 min/max：扫描件常有零星纯黑噪点/纯白边角，用极值会把拉伸毁掉。
     */
    fun autoLevels(g: FloatArray) {
        if (g.isEmpty()) return
        val hist = IntArray(256)
        for (v in g) {
            val i = (v * 255f).toInt().coerceIn(0, 255)
            hist[i]++
        }
        val n = g.size
        val loTarget = (n * 0.01f).toInt()
        val hiTarget = (n * 0.99f).toInt()
        var lo = 0
        var acc = 0
        while (lo < 255 && acc < loTarget) { acc += hist[lo]; lo++ }
        var hi = 255
        acc = 0
        while (hi > 0 && acc < (n - hiTarget)) { acc += hist[hi]; hi-- }
        val loV = lo / 255f
        val hiV = hi / 255f
        if (hiV - loV < 0.05f) return             // 本身已经没什么可拉的了
        val scale = 1f / (hiV - loV)
        for (i in g.indices) g[i] = ((g[i] - loV) * scale).coerceIn(0f, 1f)
    }

    /** 灰度图 → 0..1 亮度数组（NCHW 的 ch0）。 */
    private fun grayPixels(bmp: Bitmap): FloatArray {
        val n = bmp.width * bmp.height
        val rgba = IntArray(n)
        bmp.getPixels(rgba, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val c = rgba[i]
            val lum = ((c shr 16) and 0xFF) * 0.299f +
                ((c shr 8) and 0xFF) * 0.587f +
                (c and 0xFF) * 0.114f
            out[i] = lum / 255f
        }
        return out
    }

    /**
     * 平均彩度（0~255，越大越"有颜色"）。
     *
     * ★ 必须**先缩到缩略图再测**，不能在原图上逐像素取样：
     *   真实踩过的坑 —— 页面是灰度 JPEG，但 Android 解码走的是
     *   **4:2:0 色度抽样 + 放大**，高对比线条处会渗出 ±20 量级的**零均值色度噪声**
     *   （实测纯黑白页被判成"彩度 18.6~38"，于是几乎每一页都被当成彩页跳过）。
     *   噪声是高频的，面积平均能抵消；缩到 64px 后同一页降到 ~2.5，
     *   而真正的彩页仍有 ~36 —— 判据一下就分开了。
     *
     * 附带好处：缩略图只有几千个像素，比整页取样**更快**，也不吃大图内存。
     *
     * ## ★ 2026-11-01：归一化从「灰世界」改成「白点」
     *
     * 归一化本身是必需的：阅读端会给位图上一层**夜间暖色滤镜**（实测白底是
     * `(255,246,215)` 而不是纯白），不消掉这层色偏，黑白页会量出 25~31。
     *
     * 但原来用的**灰世界**（把三通道均值拉齐）是错的方法：它假设"整页平均应该是灰的"。
     * 一页只要有 3% 的真彩色（比如黑白页里几句红色小字），三通道均值就被拉偏，
     * 归一化反过来给**白纸**上一层互补色 —— **测量手段自己制造了假彩度**。
     * 实测：黄字警告页的中位数像素彩度被抬到 5.3、黑白页 `hr_06` 抬到 8.59，
     * 而真彩页最低只有 4.31 —— 三个分布绞在一起，怎么调阈值都不对。
     *
     * **白点归一**用的是另一条假设，而且对漫画页天然成立：**纸是白的**。
     * 取最亮的 3% 像素的平均色当白参考，除以它 —— 纸一定变回中性白，
     * 页面有没有彩色、彩色面积多大，都不影响这个参考。
     *
     * 同一批 15 张页（8 张真扫描 + 7 张生成，含粉彩）在**夜间滤镜下**实测：
     *
     * | 类别 | 灰世界 | **白点（现用）** |
     * |---|---|---|
     * | 真黑白页（11 张） | 0.58 ~ 1.32 | **0.55 ~ 1.72** |
     * | 粉彩整页 `pastel_room` | 4.10 | **12.08** |
     * | 普通彩页（3 张） | 19.7 ~ 38.5 | **24.2 ~ 47.2** |
     *
     * 粉彩页从"混在黑白噪声带里"变成"高出 7 倍"，这才是能用的判据。
     */
    fun chromaOf(src: Bitmap): Float {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return 0f
        val small = progressiveThumb(src, CHROMA_THUMB_W)
        val tw = small.width
        val th = small.height
        val px = IntArray(tw * th)
        // ★ 页宽已经 ≤ 缩略图宽时 progressiveThumb 返回 **src 本身**，
        //   recycle 它会毁掉调用方还要用的位图（后续 findContentRect/toGray 全部对
        //   已回收位图操作 → 这一页永远失败）。所有权只在"它确实是自己造的那张"时才接管。
        runCatching { small.getPixels(px, 0, tw, 0, 0, tw, th) }
            .getOrElse { if (small !== src) small.recycle(); return 0f }
        if (small !== src) small.recycle()
        if (px.isEmpty()) return 0f

        // ★ 白点归一（见上面的长注释）：找最亮 3% 的像素，用它们的平均色当"纸的白"。
        //   用 256 桶亮度直方图找分位，避免对几千个像素排序。
        val lums = IntArray(px.size)
        val hist = IntArray(256)
        for (i in px.indices) {
            val c = px[i]
            val l = ((0.299f * ((c shr 16) and 0xFF) +
                0.587f * ((c shr 8) and 0xFF) +
                0.114f * (c and 0xFF)).toInt()).coerceIn(0, 255)
            lums[i] = l
            hist[l]++
        }
        // 从最亮端往下累加，攒够 3% 的那个亮度就是白参考的下界
        val need = maxOf(1, px.size * WHITE_POINT_PCT / 100)
        var acc = 0
        var lo = 255
        while (lo > 0 && acc + hist[lo] < need) {
            acc += hist[lo]
            lo--
        }
        var wr = 0L
        var wg = 0L
        var wb = 0L
        var wn = 0
        for (i in px.indices) {
            if (lums[i] < lo) continue
            val c = px[i]
            wr += (c shr 16) and 0xFF
            wg += (c shr 8) and 0xFF
            wb += c and 0xFF
            wn++
        }
        if (wn == 0) return 0f
        val refR = wr.toFloat() / wn
        val refG = wg.toFloat() / wn
        val refB = wb.toFloat() / wn
        // 没有"纸"的页（全黑页、极暗页）：白参考不可信，直接不归一。
        // 这类页本来也会被 MIN_CONTENT_STD 挡掉，这里只是别让它算出离谱的彩度。
        val gray = (refR + refG + refB) / 3f
        if (gray < WHITE_POINT_MIN_LUM) return 0f
        // ★ 缩放系数要夹住，不能"某通道接近 0 就放弃归一"：
        //   整页饱和黄（最亮 3% 是纯黄，B≈0）是最典型的反例 —— 放弃归一等于
        //   把一页**最该跳过**的彩页算成彩度 0，反而送去上色。
        //   夹在 [0.5, 2] 之间：最坏情况只把参考色的色度减半/加倍，不会失控。
        val sr = (gray / refR.coerceAtLeast(1f)).coerceIn(0.5f, 2f)
        val sg = (gray / refG.coerceAtLeast(1f)).coerceIn(0.5f, 2f)
        val sb = (gray / refB.coerceAtLeast(1f)).coerceIn(0.5f, 2f)

        var sum = 0f
        for (c in px) {
            val r = ((c shr 16) and 0xFF) * sr
            val g = ((c shr 8) and 0xFF) * sg
            val b = (c and 0xFF) * sb
            sum += (maxOf(r, g, b) - minOf(r, g, b))
        }
        return sum / px.size
    }

    private fun buildBitmap(chw: FloatArray, w: Int, h: Int): Bitmap {
        val n = w * h
        val px = IntArray(n)
        val g0 = n
        val b0 = 2 * n
        for (i in 0 until n) {
            val r = clampPixel(chw[i])
            val g = clampPixel(chw[g0 + i])
            val b = clampPixel(chw[b0 + i])
            px[i] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun clampPixel(v: Float): Int {
        val x = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return x.coerceIn(0, 255)
    }
}
