package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap

/**
 * Anime4K 超分的对外入口：**加载着色器 → 规划渲染图 → 交给 [Anime4kGl] 跑**。
 *
 * 分成三层是因为职责不同：
 * - [Anime4kShader]：纯文本变换（mpv hook → GLSL），可 JVM 单测
 * - [Anime4kPlan]：纯逻辑规划（名字 → 纹理、尺寸、引用计数、峰值显存），可 JVM 单测
 * - [Anime4kGl]：GL 资源与渲染，只能在设备上跑
 *
 * 这一层负责"读 asset、解析缓存、按显存预算选档"。
 *
 * ## 为什么用动漫专用的小 CNN 而不是通用大模型
 * 实测（见 `docs/research/07-AI超分手机落地方案.md`）同一张漫画线稿 2× 放大：
 * 18 KB 的 Anime4K CNN **26.57 dB**，反超 8 MB 的 Swin2SR transformer（24.96 dB）**1.6 dB**，
 * 且 GPU 实时。**专用性 > 参数量**。
 *
 * ## 三档：UL（最清晰）/ M（更清晰）/ S（更省显存）
 * 同一张图 2× 放大，**M 档 27.84 dB vs S 档 26.57 dB（+1.27 dB）**，代价只是多 19 KB 着色器；
 * 但它多一层卷积、且**稠密层要同时读 7 张中间纹理** —— 峰值显存约 68 字节/源像素，
 * 是大页面上跑不动的那一档。所以：
 * - **装得下就用 UL，退而 M，再退 S**（[Anime4kPlan.pick] + [SuperRes.gpuTextureBudget]）；
 * - 一个都不装不下也照样跑 S：那是加 M 之前的既有行为，不能因为新档位反而变差。
 *
 * ## 失败即回落
 * [upscale2x] 任何一步失败都返回 null —— 上层必须回落到 CPU 锐化路径。
 */
object Anime4kUpscaler {

    /**
     * 档位表：**按清晰度从高到低**（[Anime4kPlan.pick] 依赖这个顺序）。
     * 都是 MIT 许可，见同目录 `LICENSE.txt`。
     *
     * **UL 于 2026-10-18 加入并置于首档**（Anime4K v4.x 的「大」档：25 层卷积，末层卷积
     * 直接渲染到 2× 网格，不再是 v3.2 的 Depth-to-Space）。真实 8 张 640px 页 ×2 对照
     * （`tools/enhance_real_eval.py`，指标 = 边缘能量 / 平坦区噪声σ / OCR 置信）：
     * M 为 29.33 / 0.80 / 0.239，UL 为 29.56 / **0.62** / **0.274**；合成线稿上 UL 27.93 dB
     * 也胜过 M 的 27.17 dB —— **对我们的每一项测量都严格不劣**，故直接取代 M 成为首档，
     * M 仅作为装不下 UL 时的退档保留。
     *
     * （同批实验里的 GAN 档在**干净源**上更强，但会把**退化源**的噪声放大到比双三次还差
     *  —— 它需要一个「源是否退化」的判定，故暂未纳入。）
     */
    private val TIERS = listOf(
        "UL" to "anime4k/Anime4K_Upscale_CNN_x2_UL.glsl",
        "M" to "anime4k/Anime4K_Upscale_CNN_x2_M.glsl",
        "S" to "anime4k/Anime4K_Upscale_CNN_x2_S.glsl",
    )

    /**
     * 已解析的着色器。用 **ConcurrentHashMap**：解析可能发生在后台增强线程，
     * 而 `isAvailable` 也可能在别的线程被问到（同类问题踩过坑，见 HANDOFF 坑 44）。
     */
    private val parsed = java.util.concurrent.ConcurrentHashMap<String, List<Anime4kShader.Pass>>()

    /** 读 asset 并解析，结果缓存（含失败：失败记空表，不再重试）。 */
    private fun passes(ctx: Context, asset: String): List<Anime4kShader.Pass> {
        parsed[asset]?.let { return it }
        return synchronized(this) {
            parsed[asset]?.let { return@synchronized it }
            val list = runCatching {
                val text = ctx.assets.open(asset).bufferedReader().use { it.readText() }
                Anime4kShader.parse(text)
            }.getOrElse {
                android.util.Log.w("Anime4k", "着色器解析失败（$asset）：${it.message}")
                emptyList()
            }
            parsed[asset] = list
            list
        }
    }

    /** 这台设备能不能用 GPU 超分（会做一次真实探测并缓存）。 */
    fun isAvailable(ctx: Context): Boolean =
        TIERS.any { passes(ctx, it.second).isNotEmpty() } && Anime4kGl.isSupported()

    /** 显存预算（字节）。见 [SuperRes.gpuTextureBudget]。 */
    private fun budget(): Long = SuperRes.gpuTextureBudget(Runtime.getRuntime().maxMemory())

    /** 一档的三种可能：整页能跑 / 整页跑不动但能分块跑 / 都跑不动。 */
    private class TierPlan(
        val name: String,
        val passes: List<Anime4kShader.Pass>,
        val whole: Anime4kPlan.Plan,
        val tiling: Anime4kPlan.Tiling?,
    )

    /**
     * 2× 放大。**失败返回 null**（调用方回落 CPU 路径）。
     *
     * 两件事一起决定：
     * - **选档**：装得下就用更清晰的 M；装不下退 S；都装不下也照样跑最省的那档
     *   （那是加 M 档之前的既有行为，不能因为多了新档反而变差）。
     * - **分块**：整页的中间纹理装不下显存时（大页面），改成横条渲染 —— 每条多带 8 像素邻域，
     *   块内部结果与整页**逐像素一致**，而峰值显存只看**一条**的高度。
     *
     * 逐档往下试：某档可能在运行时失败（显存/驱动），那就退下一档，而不是直接掉到 CPU。
     */
    fun upscale2x(ctx: Context, src: Bitmap): Bitmap? {
        val cap = budget()
        val tiers = ArrayList<TierPlan>(TIERS.size)
        for ((name, asset) in TIERS) {
            val p = passes(ctx, asset)
            val whole = Anime4kPlan.plan(p, src.width, src.height) ?: continue
            // 整页装得下就不用算分块（省一次规划）
            val tiling = if (whole.peakBytes <= cap) null
            else Anime4kPlan.tiling(p, src.width, src.height, cap)
            tiers.add(TierPlan(name, p, whole, tiling))
        }
        if (tiers.isEmpty()) return null

        val start = Anime4kPlan.pick(
            tiers.map { it.name to Anime4kPlan.effectivePeak(it.whole, it.tiling, cap) }, cap
        ) ?: return null
        val top = tiers.first()
        for (i in start until tiers.size) {
            val t = tiers[i]
            // 把"为什么不是首档"写清楚，否则看着像"接错了档"。
            // ⚠ 两种原因要分开说：**预算不够（一开始就跳过）** 与 **上一档跑挂了（运行期降级）** ——
            //   曾经两种情况都写成"超出预算"，于是 M 明明装得下却临时失败时，日志会冤枉预算（误导排查）。
            val note = when {
                top.name == t.name -> ""
                i == start -> {
                    val peak = Anime4kPlan.effectivePeak(top.whole, top.tiling, cap)
                    val how = if (top.tiling != null) "分块后峰值" else "峰值"
                    val shown = if (peak == Long.MAX_VALUE) "怎么分块都装不下" else "$how ${Anime4kPlan.mb(peak)}"
                    "（${top.name} 档$shown，超出预算 ${Anime4kPlan.mb(cap)}）"
                }
                else -> "（${tiers[i - 1].name} 档执行失败后降级）"
            }
            val size = "${src.width}x${src.height} → ${t.whole.outW}x${t.whole.outH}"

            if (t.whole.peakBytes <= cap) {
                android.util.Log.i(
                    "Anime4k",
                    "档位 ${t.name}：$size，${t.whole.passCount} 个 pass，峰值显存 ${Anime4kPlan.mb(t.whole.peakBytes)}$note"
                )
                val out = Anime4kGl.upscale2x(src, t.whole)
                if (out != null) return out
            } else if (t.tiling != null) {
                android.util.Log.i(
                    "Anime4k",
                    "档位 ${t.name}（分块 ${t.tiling.bands.size} 块，每块带 ${t.tiling.halo} 像素重叠）：$size，" +
                        "整页峰值 ${Anime4kPlan.mb(t.whole.peakBytes)} 超出预算 ${Anime4kPlan.mb(cap)}，" +
                        "分块后峰值 ${Anime4kPlan.mb(t.tiling.bandPeakBytes)}$note"
                )
                val out = Anime4kGl.upscale2xTiled(src, t.passes, t.tiling)
                if (out != null) return out
            } else if (i == tiers.lastIndex) {
                // 连分块都放不下（页太宽/预算太小）：仍按整页试一次 —— 既有行为，不能因为加了分块反而变差
                android.util.Log.i(
                    "Anime4k",
                    "档位 ${t.name}：$size，${t.whole.passCount} 个 pass，峰值显存 ${Anime4kPlan.mb(t.whole.peakBytes)}" +
                        "（超预算 ${Anime4kPlan.mb(cap)} 且无法再分块，仍按整页跑）$note"
                )
                val out = Anime4kGl.upscale2x(src, t.whole)
                if (out != null) return out
            }
            android.util.Log.w("Anime4k", "档位 ${t.name} 执行失败，降级重试")
        }
        return null
    }
}
