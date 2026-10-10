package com.dsh.comic

import android.graphics.Bitmap
import java.util.concurrent.Executors

/**
 * 超分的 **Android 胶水层**：只做「Bitmap ↔ IntArray」的搬运和线程调度，
 * 真正的像素运算在 [SuperResFilter]（纯逻辑、有单测）。
 *
 * ## 为什么是 CPU 软件处理而不是 GPU shader
 * 上 GPU 有两条路，这里都**刻意不走**：
 *  - `GLSurfaceView`：要把 [ZoomImageView] 的缩放/拖动/切段整套手势逻辑重写成 GL 渲染循环，
 *    风险远大于收益；
 *  - 引入 native `.so`（ncnn / Anime4K 的 Vulkan 后端）：APK 膨胀几十 MB、
 *    挑机型，且 `docs/research/04` 早就记过"引入 ncnn 成本过高 → 不做"。
 *
 * 软件处理的实际代价可以接受：只在**真的在放大**（见 [SuperRes.shouldApply]）时才跑，
 * 且每页只算一次、算完缓存住，翻回来不重算。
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
     */
    fun maxPixels(): Int = SuperRes.maxPixels(Runtime.getRuntime().maxMemory())

    /**
     * 同步增强一张位图。档位为关 / 尺寸过小 / 超过 [maxPixels] 时**原样返回入参**。
     *
     * ⚠ 调用方需自行保证在后台线程执行（CPU 密集）。
     * ⚠ 返回值可能与入参是**同一个对象**（未做处理时），调用方据此判断要不要 recycle 原图。
     */
    fun enhance(src: Bitmap, level: Int): Bitmap {
        if (level == SuperRes.LEVEL_OFF) return src
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        if (src.isRecycled) return src
        val cap = maxPixels()
        if (w.toLong() * h.toLong() > cap) {
            android.util.Log.i("SuperRes", "跳过增强：${w}x${h} 超过像素上限 $cap")
            return src
        }

        return try {
            // 就地增强：只需要「一个像素数组 + 一张结果位图」，
            // 不像第一版那样还要多一份输出数组（见 SuperResFilter 类注释的内存账）。
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, 0, 0, w, h)
            if (!SuperResFilter.enhanceInPlace(px, w, h, level)) return src
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(px, 0, w, 0, 0, w, h)
            bmp
        } catch (t: Throwable) {
            // 增强失败绝不能影响"能不能看"：退回原图
            android.util.Log.w("SuperRes", "增强失败，退回原图: ${t.message}")
            src
        }
    }
}
