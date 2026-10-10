package com.dsh.comic

import android.graphics.Bitmap
import java.util.concurrent.Executors

/**
 * 超分的 **Android 胶水层**：只做「Bitmap ↔ IntArray」的搬运、重采样调度和线程调度，
 * 真正的算法在 [Resample]（双三次重采样）与 [SuperResFilter]（就地 USM），两者都是纯逻辑、有单测。
 *
 * ## 处理顺序：先放大、再锐化
 * 0.12.0 的第一版是在**解码后的低清位图**上锐化，再交给 Canvas 放大 ——
 * 锐化出来的高频又被放大过程抹掉一截。改成「先重采样到显示分辨率、再锐化」后实测
 * （见 `docs/research/06-超分能力评估.md`）：
 *
 * | 指标 | 旧（先锐化→放大） | 新（放大→锐化） |
 * |---|---|---|
 * | PSNR | 20.50 | **21.35** |
 * | 边缘能量 | 7.08 | **8.05** |
 * | 平坦区噪声放大 | +54% | **+38%** |
 *
 * 三个指标**同时**变好 —— 噪声反而更低，因为锐化作用在已被放大平滑过的噪声上，
 * 边缘自适应门限也更有效。
 *
 * ## 为什么是 CPU 软件处理而不是 GPU shader
 * 上 GPU 有两条路，这里都**刻意不走**：
 *  - `GLSurfaceView`：要把 [ZoomImageView] 的缩放/拖动/切段整套手势逻辑重写成 GL 渲染循环，
 *    风险远大于收益；
 *  - 引入 native `.so`（ncnn / Anime4K 的 Vulkan 后端）：APK 膨胀、挑机型，
 *    且 `docs/research/04` 早就记过"引入 ncnn 成本过高 → 不做"。
 */
object SuperResRenderer {

    /**
     * 单线程执行器：增强是 CPU 密集的，并发跑只会互相抢核、还可能堆出多份大数组。
     * 串行排队对"当前页优先、其余丢弃"的策略也最友好。
     */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "super-res").apply { isDaemon = true }
    }

    /** 交给 [executor] 异步执行（不阻塞 UI 线程）。 */
    fun submit(task: Runnable) = executor.execute(task)

    /**
     * 像素上限：超过就不做增强。见 [SuperRes.maxPixels] 的推导
     * （跟着解码预算走，而不是拍一个固定数字——第一版硬编码 4M 时
     * 2000×3000 的常见扫描页会被整体跳过，功能等于没做）。
     *
     * ⚠ 这是**输出**像素的上限：放大后的像素数不能超它，否则内存按倍率的平方爆炸。
     */
    fun maxPixels(): Int = SuperRes.maxPixels(Runtime.getRuntime().maxMemory())

    /**
     * 增强结果。
     *
     * @param bitmap 增强后的位图；**可能与入参是同一个对象**（未处理时）
     * @param scale 它是按几倍放大算出来的。宿主绘制时要用 `1/scale` 补偿矩阵，
     *   否则画面尺寸会跳。1f = 没放大（尺寸与源图一致）。
     */
    data class Enhanced(val bitmap: Bitmap, val scale: Float)

    /**
     * 同步增强一张位图。
     *
     * - [SuperRes.LEVEL_GPU]：走 GPU 的 Anime4K CNN（**真的重建细节**）；
     *   设备不支持 / 任何一步失败 → **自动回落到 CPU 的增强档**，绝不让画面变差或空白。
     * - 其余档位：先按 [gain] 重采样到显示分辨率，再锐化（CPU）。
     *
     * 档位为关 / 尺寸过小 / 超过 [maxPixels] 时**原样返回入参**（`scale = 1f`）。
     *
     * ⚠ 调用方需自行保证在后台线程执行（CPU 密集 + GPU 同步等待）。
     * ⚠ 返回值可能与入参是**同一个对象**（未做处理时），调用方据此判断要不要 recycle 原图。
     */
    fun enhance(ctx: android.content.Context, src: Bitmap, level: Int, gain: Float): Enhanced {
        if (level == SuperRes.LEVEL_OFF) return Enhanced(src, 1f)
        val sw = src.width
        val sh = src.height
        if (sw < 3 || sh < 3) return Enhanced(src, 1f)
        if (src.isRecycled) return Enhanced(src, 1f)

        val cap = maxPixels()
        if (sw.toLong() * sh.toLong() > cap) {
            android.util.Log.i("SuperRes", "跳过增强：${sw}x${sh} 超过像素上限 $cap")
            return Enhanced(src, 1f)
        }

        // GPU 档：先试 AI 超分，失败就落到 CPU 的增强档（而不是直接放弃）
        if (SuperRes.isGpuLevel(level)) {
            val gpu = runCatching { enhanceGpu(ctx, src, gain, cap) }.getOrNull()
            if (gpu != null) return gpu
            android.util.Log.i("SuperRes", "GPU 超分不可用，回落 CPU 增强档")
            return enhanceCpu(src, SuperRes.LEVEL_ENHANCE, gain, cap)
        }
        return enhanceCpu(src, level, gain, cap)
    }

    /**
     * GPU 路径：反复跑 Anime4K（固定 2×）直到覆盖所需倍率。
     *
     * 为什么可以"多跑几轮"：CNN 是 2× 的，目标倍率 3.2 时跑两轮得到 4×，
     * 交给绘制矩阵按 `1/4` 补偿即可 —— 视觉上仍是 3.2×，不需要额外做一次精确缩放。
     *
     * ★ 收手时机（2026-10-10 设备验证时改）：**先算这一轮会不会超像素上限，超了就地收手**，
     * 用已经算好的那一张。原来的写法是"跑完再检查、超了就整个放弃 → 回落 CPU"，
     * 实测（560×2000 的条漫页，gain 2.29）后果很蠢：第一轮 2× 明明已经算好了（S 档、峰值 30 MB），
     * 第二轮 4× 会到 1790 万像素超上限 → 把两轮结果**一起丢掉**，改走 CPU 锐化。
     * 用户看到的是"开了 AI 超分却明显不如预期"，日志还会说"GPU 超分不可用"（误导）。
     * 现在：2× 的结果留着（绘制时再放大 1.14×，几乎无损），只有"第一轮就超上限"才回落。
     */
    private fun enhanceGpu(
        ctx: android.content.Context,
        src: Bitmap,
        gain: Float,
        cap: Int,
    ): Enhanced? {
        if (!Anime4kUpscaler.isAvailable(ctx)) return null
        val target = minOf(gain, SuperRes.MAX_UPSCALE)
        var cur: Bitmap = src
        var scale = 1f
        while (SuperRes.gpuWantsAnotherRound(scale, target, cur.width, cur.height, cap)) {
            val next = Anime4kUpscaler.upscale2x(ctx, cur) ?: return null
            if (cur !== src) cur.recycle()
            cur = next
            scale *= 2f
        }
        return if (cur === src) null else {
            android.util.Log.i(
                "SuperRes",
                "GPU 超分: ${src.width}x${src.height} -> ${cur.width}x${cur.height} (x$scale)"
            )
            Enhanced(cur, scale)
        }
    }

    /** CPU 路径：先重采样到显示分辨率，再锐化。 */
    private fun enhanceCpu(src: Bitmap, level: Int, gain: Float, cap: Int): Enhanced {
        return try {
            val k = SuperRes.upscaleFor(src.width, src.height, gain, cap)
            val dw = (src.width * k).toInt().coerceAtLeast(1)
            val dh = (src.height * k).toInt().coerceAtLeast(1)

            var px = IntArray(src.width * src.height)
            src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)

            if (k > 1f) {
                px = Resample.resize(px, src.width, src.height, dw, dh)
            }

            if (!SuperResFilter.enhanceInPlace(px, dw, dh, level)) {
                return if (k > 1f) Enhanced(toBitmap(px, dw, dh), k) else Enhanced(src, 1f)
            }
            Enhanced(toBitmap(px, dw, dh), k)
        } catch (t: Throwable) {
            android.util.Log.w("SuperRes", "增强失败，退回原图: ${t.message}")
            Enhanced(src, 1f)
        }
    }

    private fun toBitmap(px: IntArray, w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }
}
