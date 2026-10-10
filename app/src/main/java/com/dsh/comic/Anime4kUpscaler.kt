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
 * ## 两档：M（更清晰）与 S（更省显存）
 * 同一张图 2× 放大，**M 档 27.84 dB vs S 档 26.57 dB（+1.27 dB）**，代价只是多 19 KB 着色器；
 * 但它多一层卷积、且**稠密层要同时读 7 张中间纹理** —— 峰值显存约 68 字节/源像素，
 * 是大页面上跑不动的那一档。所以：
 * - **装得下就用 M，装不下就用 S**（[Anime4kPlan.pick] + [SuperRes.gpuTextureBudget]）；
 * - 一个都不装不下也照样跑 S：那是加 M 之前的既有行为，不能因为新档位反而变差。
 *
 * ## 失败即回落
 * [upscale2x] 任何一步失败都返回 null —— 上层必须回落到 CPU 锐化路径。
 */
object Anime4kUpscaler {

    /**
     * 档位表：**按清晰度从高到低**（[Anime4kPlan.pick] 依赖这个顺序）。
     * 都是 MIT 许可，见同目录 `LICENSE.txt`。
     */
    private val TIERS = listOf(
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

    /**
     * 2× 放大。**失败返回 null**（调用方回落 CPU 路径）。
     *
     * 选档 → 从该档**逐个往下试**：M 档可能因为显存/驱动在运行时失败，
     * 那时要退到 S，而不是直接掉到 CPU —— "多了 M 档反而比之前差"是不能接受的。
     */
    fun upscale2x(ctx: Context, src: Bitmap): Bitmap? {
        val candidates = ArrayList<Pair<String, Anime4kPlan.Plan>>(TIERS.size)
        for ((name, asset) in TIERS) {
            val p = Anime4kPlan.plan(passes(ctx, asset), src.width, src.height) ?: continue
            candidates.add(name to p)
        }
        if (candidates.isEmpty()) return null

        val cap = budget()
        val start = Anime4kPlan.pick(candidates, cap) ?: return null
        val top = candidates.first()
        for (i in start until candidates.size) {
            val (tier, plan) = candidates[i]
            // 把"为什么不是首档"写清楚，否则看着像"接错了档"。
            // ⚠ 两种原因要分开说：**预算不够（一开始就跳过）** 与 **上一档跑挂了（运行期降级）** ——
            //   曾经两种情况都写成"超出预算"，于是 M 明明装得下却临时失败时，日志会冤枉预算（误导排查）。
            val note = when {
                top.first == tier -> ""
                i == start -> "（${top.first} 档峰值 ${Anime4kPlan.mb(top.second.peakBytes)} 超出预算 ${Anime4kPlan.mb(cap)}）"
                else -> "（${candidates[i - 1].first} 档执行失败后降级）"
            }
            android.util.Log.i(
                "Anime4k",
                "档位 $tier：${src.width}x${src.height} → ${plan.outW}x${plan.outH}，" +
                    "${plan.passCount} 个 pass，峰值显存 ${Anime4kPlan.mb(plan.peakBytes)}$note"
            )
            val out = Anime4kGl.upscale2x(src, plan)
            if (out != null) return out
            android.util.Log.w("Anime4k", "档位 $tier 执行失败，降级重试")
        }
        return null
    }
}
