package com.dsh.comic.color

import android.content.Context
import android.graphics.Bitmap
import com.dsh.comic.AtomicWrite
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 全书调色板的持久化 + Bitmap 适配：纯算法在 [Palette] / [HueRef]，这里只做三件事 ——
 * 读写 JSON、把页降采样成像素样本、把结果画回位图。
 *
 * ## 目录约定
 * ```
 * <files>/palette/<sanitized bookKey>.json
 * ```
 * 一本书一个文件（和 TranslateStore 的 per-book 目录不同：调色板全书只有一份）。
 *
 * ## ★ 0.13.51 起：主用 [HueRef]（彩页色相校准），[applyTo] 不再接线
 *
 * 原来的"吸附到 k-means 调色板"实测**无效**（见 [HueRef] 的类注释：redmean 距离 227、
 * 最近邻天然改不了色相），现在改用"从**彩页**取一个招牌色，把黑白页的高彩区涂成它"。
 * [colors] / [extractFrom] / [applyTo] 保留下来是因为 [PaletteTest] 还在测，
 * 而且它们是正确的通用工具（只是不适合这个场景）—— 但上色管线里**不再调用**。
 */
object PaletteStore {

    /** 一本书的调色板 + 彩页参考色。 */
    data class BookPalette(
        val bookKey: String,
        /** 主色（ARGB，不透明），按出现权重降序。0.13.51 起上色管线不再用它。 */
        val colors: List<Int>,
        /** 提取时采样了几页（排障用：样本太少的结果不可信）。 */
        val samplePages: Int,
        val updatedAt: Long,
        /**
         * 彩页的"招牌色"（ARGB）。**null = 这本书没有彩页**（或已经找过但没找到）。
         *
         * 这个字段是三态的关键：null 表示"别再找了"，避免每页都去解一次首页；
         * 有值才是可用的基准。
         */
        val refRgb: Int? = null,
        /**
         * 有没有**找过**彩页基准色。
         *
         * 必须有这个字段：[refRgb] 为 null 有两种意思 ——「还没找」和「找过了，没有彩页」。
         * 分不开的话，没有彩页的书每上一页都会去解一次首页（几十毫秒 × 全本页数），
         * 而且日志会刷满。
         */
        val refTried: Boolean = false,
        val schemaVersion: Int = SCHEMA_VERSION,
    )

    /**
     * 2：加了 [BookPalette.refRgb]，且上色管线从"吸附"改成"色相校准"。
     * 版本一变旧文件 `load` 直接返回 null → 重新提取，不会读出错色的基准。
     */
    private const val SCHEMA_VERSION = 2

    /** 降采样目标：每页长边 ≤ 256。再大样本更多但主色不变，白耗内存和时间。 */
    private const val EXTRACT_LONG_EDGE = 256

    /** 取参考色 / 判定的降采样长边。统计量而已，384 已经远超所需。 */
    private const val REF_LONG_EDGE = 384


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
                // -1 = 没有参考色（无符号存储，和 colors 同一策略）
                put("refRgb", palette.refRgb?.let { it.toLong() and 0xFFFFFFFFL } ?: -1L)
                put("refTried", palette.refTried)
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
            val arr = root.optJSONArray("colors") ?: JSONArray()
            val colors = (0 until arr.length()).mapNotNull { i ->
                val l = arr.optLong(i, -1L)
                if (l in 0..0xFFFFFFFFL) l.toInt() else null
            }
            val refLong = root.optLong("refRgb", -1L)
            val refRgb = if (refLong in 0..0xFFFFFFFFL) refLong.toInt() else null
            val refTried = root.optBoolean("refTried", false)
            // 没有主色也没有参考色、连找都没找过 = 空记录，当作没建过
            if (colors.isEmpty() && refRgb == null && !refTried) return@runCatching null
            BookPalette(
                bookKey = root.optString("bookKey").ifEmpty { bookKey },
                colors = colors,
                samplePages = root.optInt("samplePages", 0),
                updatedAt = root.optLong("updatedAt", 0L),
                refRgb = refRgb,
                refTried = refTried,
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
     * 从一张**彩页**里取"这本书的招牌色"（ARGB）。
     *
     * 只在本书第一次上色时调一次（结果存进 [BookPalette.refRgb]）。降采样到长边 384
     * 再统计 —— 主色是统计量，全分辨率纯属白耗。
     *
     * @return 不是彩页（高彩像素太少/占比太低）时返回 null
     */
    fun refColorFrom(page: Bitmap): Int? {
        val small = halveToLongEdge(page, REF_LONG_EDGE)
        val w = small.width
        val h = small.height
        if (w <= 0 || h <= 0) {
            if (small !== page) small.recycle()
            return null
        }
        val px = IntArray(w * h)
        val ok = runCatching { small.getPixels(px, 0, w, 0, 0, w, h) }.isSuccess
        if (small !== page) small.recycle()
        if (!ok) return null
        return HueRef.refFrom(px)?.rgb
    }

    /**
     * 彩度闸的排障旋钮：`<external files>/hue_gate` 里写一个 0.02~0.30 的数，
     * 就覆盖自适应算出来的闸门。
     *
     * 为什么要有：闸门依赖"本页最艳的地方有多艳"，而 App 管线的彩度随
     * `LINE_K` / 纸白保护 / 模型分辨率变化 —— 每次调都要重新构建 + 装包（6 分钟）。
     * 有这个文件就能在真机上直接试几个值。**线上不存在这个文件**，行为完全由
     * [HueRef.GATE_REL] 决定。
     */
    private fun gateOverride(ctx: Context): Float? = runCatching {
        val f = File(ctx.getExternalFilesDir(null), "hue_gate")
        if (!f.exists()) return@runCatching null
        f.readText().trim().toFloatOrNull()?.takeIf { it in 0.02f..0.30f }
    }.getOrNull()

    /**
     * 用彩页参考色校准一张已上色的页。**就地修改 [src]**（调用方拥有它）。
     *
     * ## 三趟逐行扫描，不整页取像素
     * 整页 `IntArray` 是 10 MB（1080×2388），和 `composeKeepLuma` 的全页位图叠在
     * 一起就是内存尖峰（这个项目在 `composeBack` 上踩过 OOM）。逐行只多一行。
     *
     * 三趟是必需的：闸门 `lo` 依赖本页彩度 p99（第 1 趟），色相直方图依赖 `lo`
     * （第 2 趟），涂色依赖判定（第 3 趟）。判定不通过时第 3 趟整趟跳过。
     *
     * @return 统计结果（`ok == false` 时 `why` 说明为什么不动）；取不到像素时返回 null
     */
    fun calibrate(ctx: Context, src: Bitmap, refRgb: Int): HueRef.Stats? {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return null
        val row = IntArray(w)
        val acc = HueRef.PageAcc()

        // ① 彩度直方图 → p99
        var rows = 0
        for (y in 0 until h) {
            if (!runCatching { src.getPixels(row, 0, w, 0, y, w, 1) }.isSuccess) continue
            acc.addChroma(row)
            rows++
        }
        if (rows == 0) return null
        val lo = acc.decideGate(gateOverride(ctx))

        // ② 色相直方图 + 占比（闸门已定）
        for (y in 0 until h) {
            if (!runCatching { src.getPixels(row, 0, w, 0, y, w, 1) }.isSuccess) continue
            acc.addHue(row)
        }
        val ref = HueRef.refFromRgb(refRgb)
        val st = acc.stats(ref) ?: return null
        if (!st.ok) return st

        // ③ 涂色
        var painted = 0
        for (y in 0 until h) {
            // 读失败就整行跳过 —— 不能"读失败还照写"，那会把上一行的内容写进这一行
            if (!runCatching { src.getPixels(row, 0, w, 0, y, w, 1) }.isSuccess) continue
            painted += HueRef.paintRow(row, ref, lo, lo + HueRef.GATE_SPAN)
            runCatching { src.setPixels(row, 0, w, 0, y, w, 1) }
        }
        android.util.Log.i(
            "Colorize",
            "色相校准：主峰 %.0f° 段宽 %.0f° 高彩 %.1f%% Δ%.0f° p99 %.3f 闸 %.3f → 涂 %d 像素(%.1f%%)"
                .format(
                    st.peakDeg, st.bandDeg, 100 * st.hiFrac, st.deltaDeg, st.p99, lo,
                    painted, 100f * painted / (w.toFloat() * h)
                )
        )
        return st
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
