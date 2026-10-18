package com.dsh.comic.color

import android.content.Context
import android.graphics.Bitmap
import com.dsh.comic.AtomicWrite
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 全书调色板的持久化 + Bitmap 适配：纯算法在 [Palette]，这里只做三件事 ——
 * 读写 JSON、把页降采样成像素样本、把吸附结果画回位图。
 *
 * ## 目录约定
 * ```
 * <files>/palette/<sanitized bookKey>.json
 * ```
 * 一本书一个文件（和 TranslateStore 的 per-book 目录不同：调色板全书只有一份）。
 *
 * ## 为什么只存不接线
 * 把调色板接进上色管线要动 ColorizeBackend（有三处实测修复不许回退），
 * 那一步由交付方做；本类保证「提取 → 存 → 取 → 吸附」每个环节独立可用。
 */
object PaletteStore {

    /** 一本书的调色板。 */
    data class BookPalette(
        val bookKey: String,
        /** 主色（ARGB，不透明），按出现权重降序。 */
        val colors: List<Int>,
        /** 提取时采样了几页（排障用：样本太少的结果不可信）。 */
        val samplePages: Int,
        val updatedAt: Long,
        val schemaVersion: Int = SCHEMA_VERSION,
    )

    private const val SCHEMA_VERSION = 1

    /** 降采样目标：每页长边 ≤ 256。再大样本更多但主色不变，白耗内存和时间。 */
    private const val EXTRACT_LONG_EDGE = 256

    /**
     * 全书采样上限。为什么需要：超长本（几百页）不设上限会把几万×几百页的样本
     * 一次塞进 KMeans。主色是全书统计量，6 万个样本已经远超收敛所需。
     */
    private const val MAX_SAMPLES = 60_000

    /**
     * 吸附的彩度阈值（max(r,g,b) - min(r,g,b)）。
     *
     * 依据：ColorizeBackend.chromaOf() 实测过 —— 灰度 JPEG 经 4:2:0 色度抽样
     * 解码后，高对比线条处会渗出 ±20 量级的零均值色度噪声。阈值取 24：
     * 高于噪声上限留了余量（灰页的噪声像素不会被拉向主色），而真彩区
     * 平均彩度 ~36，稳稳过线。低于它的一律不动 —— 白气泡、黑描边、灰网点
     * 被拉向主色会让整页发脏，这是本功能最不能接受的副作用。
     */
    private const val SNAP_MIN_CHROMA = 24

    fun file(ctx: Context, bookKey: String): File =
        File(File(ctx.filesDir, "palette"), sanitize(bookKey) + ".json")

    /** 和 TranslateStore 同一策略：只留安全字符，截断 80，防路径穿越/非法文件名。 */
    private fun sanitize(key: String): String =
        key.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    @Synchronized
    fun save(ctx: Context, bookKey: String, palette: BookPalette) {
        runCatching {
            val root = JSONObject().apply {
                put("schemaVersion", palette.schemaVersion)
                put("bookKey", palette.bookKey.ifEmpty { bookKey })
                put("samplePages", palette.samplePages)
                put("updatedAt", palette.updatedAt)
                // 颜色存无符号长整（0..0xFFFFFFFF）：ARGB 的 Int 是负数，
                // 直接存负数 JSON 也能活，但无符号形式肉眼可读、不怕手改
                put("colors", JSONArray().apply {
                    palette.colors.forEach { put(it.toLong() and 0xFFFFFFFFL) }
                })
            }
            AtomicWrite.write(file(ctx, bookKey), root.toString())
        }
    }

    fun load(ctx: Context, bookKey: String): BookPalette? {
        val f = file(ctx, bookKey)
        if (!f.exists()) return null
        val txt = runCatching { f.readText() }.getOrNull() ?: return null
        return runCatching {
            val root = JSONObject(txt)
            val v = root.optInt("schemaVersion", -1)
            // 版本不认识就不猜格式：宁可返回 null 让调用方重新提取，也不读出错色
            if (v != SCHEMA_VERSION) return@runCatching null
            val arr = root.optJSONArray("colors") ?: return@runCatching null
            val colors = (0 until arr.length()).mapNotNull { i ->
                val l = arr.optLong(i, -1L)
                if (l in 0..0xFFFFFFFFL) l.toInt() else null
            }
            if (colors.isEmpty()) return@runCatching null
            BookPalette(
                bookKey = root.optString("bookKey").ifEmpty { bookKey },
                colors = colors,
                samplePages = root.optInt("samplePages", 0),
                updatedAt = root.optLong("updatedAt", 0L),
                schemaVersion = v,
            )
        }.getOrNull()
    }

    /** 清掉一本书的调色板（书删了/重新提取前的复位）。 */
    fun clear(ctx: Context, bookKey: String) {
        runCatching { file(ctx, bookKey).delete() }
    }

    /**
     * 把一批已上色的页降采样后交给 [Palette.cluster]。
     *
     * 降采样必须**逐级折半**：直接一步 `createScaledBitmap` 到目标是抽样
     * 不是平均，会放大 JPEG 的高频色度噪声（项目在 ColorizeBackend 里踩过，
     * 见 chromaOf 的注释）——折半每一步都在做面积平均，噪声被抵消。
     *
     * 采样步长 4×4：256 长边一页约 4 万像素 → 取约 2500 个样本/页，
     * 对「统计主色」绰绰有余，又不会把几百万像素塞进算法。
     */
    fun extractFrom(pages: List<Bitmap>, k: Int = 10): List<Int> {
        val buf = ArrayList<Int>(4096)
        outer@ for (page in pages) {
            if (page == null || page.width <= 0 || page.height <= 0) continue
            val small = halveToLongEdge(page, EXTRACT_LONG_EDGE)
            val w = small.width
            val h = small.height
            var px: IntArray? = null
            if (w > 0 && h > 0) {
                val arr = IntArray(w * h)
                if (runCatching { small.getPixels(arr, 0, w, 0, 0, w, h) }.isSuccess) px = arr
            }
            if (small !== page) small.recycle()      // 中间产物立刻还，别等 GC
            val arr = px ?: continue
            for (y in 0 until h step 4) {
                val row = y * w
                for (x in 0 until w step 4) {
                    val c = arr[row + x]
                    // 半透明像素不是页面内容（合成到背景上是什么色取决于背景），跳过
                    if ((c ushr 24) < 0xFF) continue
                    buf.add(c)
                    if (buf.size >= MAX_SAMPLES) break@outer
                }
            }
        }
        if (buf.isEmpty()) return emptyList()
        return Palette.cluster(buf.toIntArray(), k)
    }

    /**
     * 对一张已上色的页做吸附，返回新位图（**不改原图** —— 原图是渲染管线
     * 可能还在用的资产，改了就是跨页连锁事故）。
     *
     * 只对彩度 ≥ [SNAP_MIN_CHROMA] 的像素吸附；strength 语义同 [Palette.snap]。
     * @return 吸附后的新图；没有调色板/拷贝失败时返回 null（调用方按「没吸附」处理）
     */
    fun applyTo(src: Bitmap, palette: List<Int>, strength: Float = 0.35f): Bitmap? {
        if (palette.isEmpty()) return null
        val out = runCatching { src.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull() ?: return null
        val w = out.width
        val h = out.height
        if (w <= 0 || h <= 0) { out.recycle(); return null }
        val px = IntArray(w * h)
        if (!runCatching { out.getPixels(px, 0, w, 0, 0, w, h) }.isSuccess) {
            out.recycle(); return null
        }
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            // 彩度 = max-min，与 chromaOf 同一口径；低于阈值的是黑白灰，不碰
            if (maxOf(r, g, b) - minOf(r, g, b) < SNAP_MIN_CHROMA) continue
            px[i] = Palette.snap(c, palette, strength)
        }
        if (!runCatching { out.setPixels(px, 0, w, 0, 0, w, h) }.isSuccess) {
            out.recycle(); return null
        }
        return out
    }

    /**
     * 逐级折半缩到长边 ≤ [maxEdge]（照 ColorizeBackend.progressiveThumb 的口径，
     * 只是判据从宽度改成长边 —— 漫画页是竖长的，按宽缩会缩不够）。
     * 返回值可能是 [src] 本身（已够小时），调用方据此决定要不要 recycle。
     */
    private fun halveToLongEdge(src: Bitmap, maxEdge: Int): Bitmap {
        var cur = src
        var w = cur.width
        var h = cur.height
        while (maxOf(w, h) > maxEdge * 2) {
            val nw = (w / 2).coerceAtLeast(1)
            val nh = (h / 2).coerceAtLeast(1)
            val next = Bitmap.createScaledBitmap(cur, nw, nh, true)
            if (cur !== src) cur.recycle()
            cur = next
            w = nw; h = nh
        }
        val long = maxOf(w, h)
        if (long > maxEdge) {
            val nw = if (w >= h) maxEdge else (w.toLong() * maxEdge / h).toInt().coerceIn(1, 4096)
            val nh = if (h > w) maxEdge else (h.toLong() * maxEdge / w).toInt().coerceIn(1, 4096)
            val next = Bitmap.createScaledBitmap(cur, nw, nh, true)
            if (cur !== src) cur.recycle()
            cur = next
        }
        return cur
    }
}
