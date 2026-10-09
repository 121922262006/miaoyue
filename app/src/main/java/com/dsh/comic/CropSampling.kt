package com.dsh.comic

import kotlin.math.min
import kotlin.math.sqrt

/**
 * 裁边检测用的缩略图缩放（纯逻辑，可单测）。
 *
 * 为什么不能简单"最长边缩到 256"：
 * 一张 800×6000 的条漫页按最长边缩会变成 **34×256** —— 左右各 10px 的留白
 * 只剩 0.4 个像素，**列检测直接失效**（实测：长条页的左右白边裁不掉）。
 * 而"留白宽度"是相对**宽度**的，所以长条页要按**宽度**缩。
 *
 * 另外要防止缩略图本身太大：极端条漫（800×20000）按宽度缩会得到 256×6400 = 160 万像素，
 * IntArray 约 6.5 MB（一次性、可接受），但再长就必须整体缩小 —— 用 [MAX_PIXELS] 兜住。
 */
object CropSampling {

    /** 普通页：最长边上限（越大越准、越慢；256 足够找白边） */
    const val MAX_SIDE = 256

    /** 长条页：**宽度**上限（保证左右留白至少有几个像素可判） */
    const val MAX_WIDTH_FOR_STRIP = 256

    /** 缩略图像素总数上限（超了整体缩小，避免一次申请几十 MB） */
    const val MAX_PIXELS = 2_000_000

    /**
     * @param w/h 原图尺寸
     * @param longStrip 是否长条页（高宽比 ≥ [PageSizing.LONG_STRIP_RATIO]）
     * @return 缩放比例（≤1，不放大）
     */
    fun thumbScale(w: Int, h: Int, longStrip: Boolean): Float {
        if (w <= 0 || h <= 0) return 1f
        var s = if (longStrip) {
            min(1f, MAX_WIDTH_FOR_STRIP.toFloat() / w)
        } else {
            min(1f, MAX_SIDE.toFloat() / maxOf(w, h))
        }
        val pixels = (w * s).toDouble() * (h * s)
        if (pixels > MAX_PIXELS) {
            s *= sqrt(MAX_PIXELS / pixels).toFloat()
        }
        return s.coerceIn(1f / 512f, 1f)
    }
}
