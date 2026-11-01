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
import kotlin.math.roundToInt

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
 *     条漫被显著改色，饱和比 >1）。因此 [enhance] 先测彩度，超阈值直接返回 null（= 跳过这一页）。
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

    /** 调色板色数：10 色够覆盖一部漫画的主要配色，再多会互相抢。 */
    private const val PALETTE_K = 10

    /** 吸附强度：0.35 是「看得出统一、又不至于把渐变压平成色块」的折中。 */
    private const val PALETTE_STRENGTH = 0.35f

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
     * 跳过阈值（源平均彩度，取值 0~255）。
     *
     * ★ 30 是**实测定的**，不是拍的。设备上的实测分布：
     *   · 纯黑白页 —— 源图彩度 0.0，但经"4:2:0 解码 + 放大 + 阅读端暖色滤镜"后
     *     测出来是 **16~21**（滤镜的色偏是随内容变化的，灰世界归一也只能消掉约 4）；
     *   · 真正有彩色的页 —— 源图彩度就是 38，设备上只会更高。
     *   所以阈值必须**高于 21**、低于 38 —— 取 30 落在这段空档中间。
     *
     *   用 18（早先按源图口径定的）会把几乎每一页都误判成彩页跳过，
     *   表现是"离线预增强跑了、却只落盘几页"。
     *
     * ## ⚠ 2026-11-01：这条判据**不可靠**，别拿它当"彩页一定跳过"
     *
     * 起因：在真机上对一张**明显是高饱和插画**的彩页点「AI 上色预览」，
     * 它没跳过、老老实实跑了 66 秒（当时还是 2 线程）重画了一遍颜色。
     *
     * 按本类同一套算法（缩到 64px → 灰世界归一 → 逐像素 max-min 取均值）
     * 在 PC 上量了同一本书的 7 页：
     *
     * | 页 | 彩度 | 页 | 彩度 |
     * |---|---|---|---|
     * | 0001 | 62.1 | 0005 | 22.6 |
     * | 0014 | 46.1 | 0019 | 20.0 |
     * | 0009 | 28.8 | 0002 | **16.1** |
     * | 0003 | 24.4 | | |
     *
     * 也就是说**真彩页可以低到 16**，正好压在"黑白页设备上 16~21"这段噪声带里 ——
     * 两个分布在粉彩/低饱和画风上**直接重叠**，不存在能分开的阈值。
     * 原来那句"真正有彩色的页 38+"只对**高饱和**的页成立。
     *
     * 后果（都还没修，因为手机上 `/data` 只剩 724 MB、装不上新包验证）：
     * - 粉彩画风的彩漫：大部分页被判成"需要上色"，白跑 20~30 s/页，
     *   而且模型会**重画**本来正确的颜色（结果落盘到预增强目录，原图不受影响，
     *   但用户看到的是重画版）；
     * - 浅色底 + 色块的灰度页：被判成彩页跳过（量到 ~32）。
     *
     * 想真正解决得换判据（单页统计量分不开），候选：
     * 1. **书级判定**：一本抽样 8 页取中位数/最大值再决定，彩漫一定有一页高饱和；
     * 2. 有彩色像素的**色相离散度**：均匀纸色 vs 真正多色画面，这一维可能分得开；
     * 3. 预览端遇到"模糊区间"（16~30）时明说「这页可能已经是彩色的，仍要重画？」。
     */
    private const val COLORED_CHROMA = 30f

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
        val s = runCatching {
            val f = modelFile(ctx)
            val e = OrtEnvironment.getEnvironment()
            val created = e.createSession(f.absolutePath, options())
            env = e
            created
        }.getOrNull()
        if (s == null) {
            loadFailed = true
            android.util.Log.w("Colorize", "ORT 会话创建失败，AI 上色不可用")
        } else {
            session = s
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
     * 📌 **待验**：`addXnnpack(...)` 在 ORT 1.30 里存在（`mapping.txt` 里有这个方法），
     *   对固定形状 CNN 通常还能再快一截。但这台手机的 `/data` 只剩 724 MB，
     *   新包 `INSTALL_FAILED_INSUFFICIENT_STORAGE` 装不上去，**没能实测** ——
     *   没测过的东西不进包，所以这轮没加。下一轮腾出空间后值得试（要带 fallback：
     *   XNNPACK 建会话失败必须退回默认 CPU EP，否则一个 EP 不可用就把整个功能打死）。
     */
    private fun options(): OrtSession.SessionOptions {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        return OrtSession.SessionOptions().apply {
            // 图优化全开（常量折叠 / 算子融合）：对这类固定形状的 CNN 收益最直接，
            // 代价只是一次性的建会话耗时。
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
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
        val sess = session(ctx) ?: return skip(
            if (loadFailed) "模型加载失败（ORT 建会话失败，看日志 Colorize）"
            else "模型不可用（assets 里没找到上色模型）"
        )

        // ① 已经是彩色的页：跳过（见类注释结论 2）
        val ch0 = chromaOf(src)
        if (debugOn(ctx)) {
            val m = channelMeans(src)
            android.util.Log.i(
                "Colorize",
                "src ${src.width}x${src.height} 彩度=$ch0 R=${m[0]} G=${m[1]} B=${m[2]}"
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
        if (ch0 > COLORED_CHROMA) {
            return skip("这页已经是彩色的（彩度 %.0f，阈值 %.0f），不需要上色".format(ch0, COLORED_CHROMA))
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
        val full = composeBack(src, colored, trim) ?: return skip("贴回原页失败（内存不足）")

        // ⑥ 跨页色彩一致性：把本页颜色吸附到「这本书」的调色板。
        //    模型是逐页独立推理的，没有跨页记忆 —— 同一角色在第 3 页和第 12 页
        //    可能变成两种颜色，用户一眼就看出「不是一个人」。
        //    bookKey 为 null（单页临时上色）时跳过，不引入额外开销。
        val out = req.bookKey?.let { key ->
            val snapped = paletteSnap(ctx, key, full)
            // applyTo 返回的是 copy，原图没人再用了 —— 不回收就是每页漏一张全尺寸位图
            if (snapped != null && snapped !== full) full.recycle()
            snapped
        } ?: full
        return EnhanceOutput(out, SuperRes.LEVEL_ENHANCE, 1f)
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
    fun composeBack(src: Bitmap, colored: Bitmap, trim: Rect?): Bitmap? {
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
     * （见 [COLORED_CHROMA] 那段：粉彩画风的彩页最低只量到 16，与黑白页噪声带重叠），
     * 原有颜色会被模型的色度整个替换，而且因为亮度还是浅的，看起来比旧做法更"艳"。
     * 这是彩度判据的债，等换判据（书级抽样）时一起解决。
     *
     * 不变量（`ColorizeComposeTest` 钉着）：
     *  1. **色度全中性时，输出必须与原图逐像素一致** —— YCbCr 往返不能带任何色偏/亮度偏移
     *     （踩过：`toInt()` 截断会让 128 灰变 127，整页悄悄变暗一级）；
     *  2. `rect` 外的像素原样保留（被裁掉的是白边，不能被"白底 + 色度"染成彩色）。
     *
     * @param rect 内容区（`trim` 为 null 时就是整页）
     */
    private fun composeKeepLuma(src: Bitmap, colored: Bitmap, rect: Rect): Bitmap {
        val w = src.width
        val h = src.height

        // ① 上色小图 → 纯色度图：R 存 Cb、G 存 Cr（都带 +128 偏移），B 不用。
        //   ★ alpha 必须全 255：Canvas 内部按**预乘 alpha** 过滤，半透明会把色度乘暗。
        //   ★ 用 roundToInt 而不是 toInt：截断对负值朝 0 取整，会给 Cb/Cr 引入 0.5 的偏置。
        val cw = colored.width
        val chh = colored.height
        val chroma = Bitmap.createBitmap(cw, chh, Bitmap.Config.ARGB_8888)
        val cRow = IntArray(cw)
        for (y in 0 until chh) {
            colored.getPixels(cRow, 0, cw, 0, y, cw, 1)
            for (x in 0 until cw) {
                val c = cRow[x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val cb = (-0.168736f * r - 0.331264f * g + 0.5f * b + 128f)
                    .roundToInt().coerceIn(0, 255)
                val cr = (0.5f * r - 0.418688f * g - 0.081312f * b + 128f)
                    .roundToInt().coerceIn(0, 255)
                cRow[x] = (0xFF shl 24) or (cb shl 16) or (cr shl 8)
            }
            chroma.setPixels(cRow, 0, cw, 0, y, cw, 1)
        }

        // ② 色度双线性放大到内容区。**只放大色度** —— 这正是"线不糊"的全部来源。
        //   不铺底色：下面逐行会把每个像素都覆盖掉（矩形外的行搬原图、矩形内逐像素重组），
        //   所以这里画成什么样都无所谓，只需要 rect 那一块的色度是对的。
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(chroma, null, rect, Paint(Paint.FILTER_BITMAP_FLAG))
        chroma.recycle()

        // ③ 逐行重组：亮度取 src（全分辨率），色度取放大后的 chroma
        val sRow = IntArray(w)
        val cRow2 = IntArray(w)
        val oRow = IntArray(w)
        val left = rect.left.coerceIn(0, w)
        val right = rect.right.coerceIn(0, w)
        val top = rect.top.coerceIn(0, h)
        val bottom = rect.bottom.coerceIn(0, h)
        for (y in 0 until h) {
            src.getPixels(sRow, 0, w, 0, y, w, 1)
            if (y < top || y >= bottom) {
                out.setPixels(sRow, 0, w, 0, y, w, 1)
                continue
            }
            out.getPixels(cRow2, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val s = sRow[x]
                if (x < left || x >= right) { oRow[x] = s; continue }
                val sr = (s shr 16) and 0xFF
                val sg = (s shr 8) and 0xFF
                val sb = s and 0xFF
                val lum = 0.299f * sr + 0.587f * sg + 0.114f * sb
                val c = cRow2[x]
                val k = chromaGuard(lum.toInt())
                val cb = (((c shr 16) and 0xFF) - 128) * k
                val cr = (((c shr 8) and 0xFF) - 128) * k
                val r = to255(lum + 1.402f * cr)
                val g = to255(lum - 0.344136f * cb - 0.714136f * cr)
                val b = to255(lum + 1.772f * cb)
                oRow[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out.setPixels(oRow, 0, w, 0, y, w, 1)
        }
        return out
    }

    /** 四舍五入到 0..255（**不能**用 `toInt()`：截断会让灰 128 变成 127）。 */
    private fun to255(v: Float): Int = (v + 0.5f).toInt().coerceIn(0, 255)

    /**
     * 把一页的颜色吸附到本书调色板。
     *
     * 首次遇到这本书时用这一页**建板**（10 色），之后所有页都吸附过去 ——
     * **刻意不逐页更新色板**：更新会让基准随内容漂移，「全书统一」就名存实亡了。
     * 想重建就在设置里清掉这本书的色板。
     *
     * @return 吸附后的新位图；没有色板/失败时返回 null（调用方用原图）
     */
    private fun paletteSnap(ctx: Context, bookKey: String, bmp: Bitmap): Bitmap? = runCatching {
        val pal = PaletteStore.load(ctx, bookKey)
        if (pal == null) {
            // 首次：本页建板。本页自己没基准可依，原样返回。
            val colors = PaletteStore.extractFrom(listOf(bmp), PALETTE_K)
            if (colors.isEmpty()) return@runCatching null
            PaletteStore.save(
                ctx, bookKey,
                PaletteStore.BookPalette(
                    bookKey = bookKey,
                    colors = colors,
                    samplePages = 1,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            android.util.Log.i("Colorize", "建板 $bookKey：${colors.size} 色")
            return@runCatching null
        }
        PaletteStore.applyTo(bmp, pal.colors, PALETTE_STRENGTH)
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

        // ★ 灰世界归一：阅读端会给位图上一层**夜间暖色滤镜**（实测白底是 (255,246,215)
        //   而不是 (255,255,255)）。这层整体色偏会让"平均彩度"虚高到 ~20，
        //   于是每一页都被误判成彩页跳过。先把三个通道的均值拉齐再测，
        //   色偏就被消掉了，剩下的才是**页面真的有颜色**的部分。
        var mr = 0.0; var mg = 0.0; var mb = 0.0
        for (c in px) {
            mr += (c shr 16) and 0xFF
            mg += (c shr 8) and 0xFF
            mb += c and 0xFF
        }
        val n = px.size.toDouble()
        mr /= n; mg /= n; mb /= n
        val gray = (mr + mg + mb) / 3.0
        if (gray <= 1.0) return 0f                       // 全黑页：没有可判断的信息
        val sr = (gray / mr.coerceAtLeast(1.0)).toFloat()
        val sg = (gray / mg.coerceAtLeast(1.0)).toFloat()
        val sb = (gray / mb.coerceAtLeast(1.0)).toFloat()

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
