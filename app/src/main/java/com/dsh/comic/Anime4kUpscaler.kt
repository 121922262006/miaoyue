package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap

/**
 * Anime4K 超分的对外入口：**加载着色器 → 交给 [Anime4kGl] 跑**。
 *
 * 分成两层是因为职责不同：
 * - [Anime4kShader]：纯文本变换（mpv hook → GLSL），可 JVM 单测
 * - [Anime4kGl]：GL 资源与渲染，只能在设备上跑
 *
 * 这一层只负责"把 asset 读出来并缓存解析结果"。
 *
 * ## 为什么用动漫专用的小 CNN 而不是通用大模型
 * 实测（见 `docs/research/07-AI超分手机落地方案.md`）同一张漫画线稿 2× 放大：
 * 18 KB 的 Anime4K CNN **26.57 dB**，反超 8 MB 的 Swin2SR transformer（24.96 dB）**1.6 dB**，
 * 且 GPU 实时。**专用性 > 参数量**。
 *
 * ## 失败即回落
 * [upscale2x] 任何一步失败都返回 null —— 上层必须回落到 CPU 锐化路径。
 */
object Anime4kUpscaler {

    /** 着色器资源路径（MIT，见同目录 LICENSE.txt）。 */
    private const val ASSET = "anime4k/Anime4K_Upscale_CNN_x2_S.glsl"

    @Volatile
    private var parsed: List<Anime4kShader.Pass>? = null

    /** 只解析一次；解析失败记空表（不再重试）。 */
    private fun passes(ctx: Context): List<Anime4kShader.Pass> {
        parsed?.let { return it }
        synchronized(this) {
            parsed?.let { return it }
            val list = runCatching {
                val text = ctx.assets.open(ASSET).bufferedReader().use { it.readText() }
                Anime4kShader.parse(text)
            }.getOrElse {
                android.util.Log.w("Anime4k", "着色器解析失败：${it.message}")
                emptyList()
            }
            parsed = list
            return list
        }
    }

    /** 这台设备能不能用 GPU 超分（会做一次真实探测并缓存）。 */
    fun isAvailable(ctx: Context): Boolean =
        passes(ctx).isNotEmpty() && Anime4kGl.isSupported()

    /**
     * 2× 放大。**失败返回 null**（调用方回落 CPU 路径）。
     */
    fun upscale2x(ctx: Context, src: Bitmap): Bitmap? {
        val p = passes(ctx)
        if (p.isEmpty()) return null
        return Anime4kGl.upscale2x(src, p)
    }
}
