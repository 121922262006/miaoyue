package com.dsh.comic

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * 给单页算感知指纹（[PageDedup] 的输入）。
 *
 * 与 [Dedup] 的分工：`Dedup` 用**封面加载器**拿首图（顺带利用封面缓存）；
 * 这里要逐页扫，封面缓存帮不上忙，所以直接走 [ComicSession] 取每页的小图。
 *
 * ## 为什么要 inSampleSize 而不是整页解码
 * 一张 1200×1800 的页整页解出来是 8.6 MB，扫 40 页就是 344 MB 的解码量；
 * 而 dHash 最终只需要 9×8 的灰度。按目标宽 96 降采样后每页只解 ~150×225，
 * 内存和耗时都降两个数量级。
 */
object PageHasher {

    /**
     * 哈希用的目标宽度。96 已经远超 dHash 需要的 9 列，再大只是浪费。
     * 太小（<9）会让 dHash 退化，所以下面还有一道尺寸检查。
     */
    private const val TARGET_W = 96

    /**
     * 算第 [index] 页的指纹。**0L = 无效**（纯色/空白页、解码失败、尺寸过小），
     * 调用方必须把 0 当成"无指纹"跳过（见 [PageDedup.findDuplicates]）。
     */
    fun hashOf(session: ComicSession, index: Int): Long {
        val bmp = thumbnail(session, index) ?: return 0L
        return try {
            // dHash 内部要缩到 9×8，比这还小的图算出来没有区分度
            if (bmp.width < 9 || bmp.height < 8) 0L else Dedup.hashOf(bmp)
        } catch (t: Throwable) {
            0L
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /** 逐页算指纹。扫描途中任何一页失败都只让那一页记 0，不打断整批。 */
    fun hashes(session: ComicSession, onProgress: ((done: Int, total: Int) -> Unit)? = null): List<Long> {
        val n = session.pageCount
        if (n <= 0) return emptyList()
        val out = ArrayList<Long>(n)
        for (i in 0 until n) {
            out.add(hashOf(session, i))
            onProgress?.invoke(i + 1, n)
        }
        return out
    }

    /**
     * 按目标宽选 2 的幂降采样系数（纯函数，可 JVM 单测）。
     *
     * 只要 2 的幂，且保证降采样后仍 >= [targetW]（否则细节丢太多，哈希会飘）。
     * 非正宽返回 1（与原循环一致：除不开不会再翻倍）。
     */
    internal fun sampleSize(width: Int, targetW: Int = TARGET_W): Int {
        if (width <= 0) return 1
        var sample = 1
        while (width / (sample * 2) >= targetW) sample *= 2
        return sample
    }

    private fun thumbnail(session: ComicSession, index: Int): Bitmap? {
        if (session.isPdf) {
            // PDF 没有原始字节，只能渲染；给个够用的宽度即可
            return runCatching { session.renderPdf(index, TARGET_W) }.getOrNull()
        }
        val bytes = runCatching { session.imageBytes(index) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // 只要 2 的幂，且保证降采样后仍 >= TARGET_W（否则细节丢太多，哈希会飘）
        val sample = sampleSize(bounds.outWidth)

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            // 灰度计算用不上彩色，RGB_565 省一半内存
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()
    }
}
