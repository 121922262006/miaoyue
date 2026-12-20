package com.dsh.comic.color

import android.content.Context
import android.graphics.Bitmap
import com.dsh.comic.AtomicWrite
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ★★ 准则一（第一条准则）：**所有上色都必须以漫画内自带的彩页为第一标准。** ★★
 *
 * 参考色只从本书内的真彩页取，经 [RefPage] 筛真彩页 + 裁人物主体后统计；
 * 全书共用一份，不逐页更新；书内没有合格彩页就关闭校准，**绝不退回通用参考图**。
 * 取舍顺序：彩页配色 > 逐页自然度 > 鲜艳度 > 笔触质感。
 *
 * ---
 *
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
         * 彩页的"作者鲜艳度"（高彩区平均彩度，见 [HueRef.chromaTargetFrom]）。
         * 与 [refRgb] 同一次提取、同一页算出；null = 没算过（旧版本文件会整条
         * 重提取，因为 schemaVersion 拒读）。
         */
        val refChroma: Float? = null,
        /**
         * 已经**放弃**找彩页基准色了（试满 [REF_MAX_TRIES] 次都没找到）。
         *
         * 必须有这个字段：[refRgb] 为 null 有两种意思 ——「还没找」和「找过了，没有彩页」。
         * 分不开的话，没有彩页的书每上一页都会去解一次首页（几十毫秒 × 全本页数），
         * 而且日志会刷满。
         */
        val refTried: Boolean = false,
        /**
         * 已经试了几次找彩页。
         *
         * 为什么不能只用一个布尔：取彩页要**解码一张图**，这一步会偶发失败
         * （压缩包坏页、`getForOcr` 一次分配 24 MB 撞 OOM）。一次偶发失败就把整本书
         * 的校准永久关掉，用户看到的是"这书时好时坏" —— 给几次重试机会再认输。
         */
        val refTries: Int = 0,
        val schemaVersion: Int = SCHEMA_VERSION,
    )

    /**
     * 3：加了 [BookPalette.refTries]（负缓存可重试），并修掉"第一次拿到基准的那一页
     * 反而不校准"。
     * 4：加了 [BookPalette.refChroma]（作者鲜艳度，彩度校准用）。
     * 5：准则一落地（[RefPage] 真彩页筛选 + 主体裁切，0.13.56）—— **必须作废全部旧基准**：
     * 旧文件里的 refRgb 是"整页彩度加权平均"算的，红发会被背景/标题中和成中间色；
     * 不作废的话，升级后的老书永远用错基准（三态缓存不会自动重算）。
     * 6：参考页从「第一张合格彩页」改为「窗口内择优」（见 [pickRefInWindow]）——
     * 基准可能换一页（比如从封面换成带角色的卷头彩页），同样作废重取。
     *
     * 版本一变旧文件 `load` 直接返回 null → 重新提取，不会读出错色的基准。
     * 代价只是每本书重解一次彩页（一次 IO，几毫秒），可以接受。
     * ★ 以后每次改"基准色怎么算"，都要把这里 +1 —— 这是色板自动失效的唯一开关。
     */
    private const val SCHEMA_VERSION = 6

    /**
     * 找彩页最多试几次（每次发生在"上色一页"的时候）。
     *
     * 3 次：偶发的解码失败通常下一次就好了；真有问题的书（纯黑白本）多试两次
     * 也只多解两张图，比起"整本书的功能被一次 OOM 关掉"便宜太多。
     */
    const val REF_MAX_TRIES = 3

    /**
     * 找彩页时最多看前几页（有的本子封面后才是彩页）。两侧调用方必须用同一个数。
     *
     * 3 → 8，为准则一兜底。不少单行本的彩页在扉页/目录/广告之后
     * （第 4~6 页），只扫 3 页会把整本书误判成「没有彩页」而关闭色相校准。
     * 代价：本书第一次上色时多解 5 张低清 `preview`，之后走三态缓存，不再解图。
     * PC 侧 `auto_ref` 是整本扫，这里是端侧的性能折中，见 [RefPage] 的类注释。
     */
    const val REF_PAGES = 8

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
     * 依据：ColorizeBackend.chromaOf 实测过 —— 灰度 JPEG 经 4:2:0 色度抽样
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
                // -1.0 = 没算过鲜艳度
                put("refChroma", palette.refChroma?.toDouble() ?: -1.0)
                put("refTried", palette.refTried)
                put("refTries", palette.refTries)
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
            val refChroma = root.optDouble("refChroma", -1.0)
                ?.takeIf { it in 0.0..1.0 }?.toFloat()
            val refTried = root.optBoolean("refTried", false)
            val refTries = root.optInt("refTries", 0)
            // 没有主色也没有参考色、连找都没找过 = 空记录，当作没建过。
            // ★ refTries 也要算"有内容"：只试过 1 次没找到（refTried=false）的记录
            // 如果被当成空记录丢掉，重试次数永远停在 1，就退化成无限重试了。
            if (colors.isEmpty() && refRgb == null && !refTried && refTries == 0) {
                return@runCatching null
            }
            BookPalette(
                bookKey = root.optString("bookKey").ifEmpty { bookKey },
                colors = colors,
                samplePages = root.optInt("samplePages", 0),
                updatedAt = root.optLong("updatedAt", 0L),
                refRgb = refRgb,
                refChroma = refChroma,
                refTried = refTried,
                refTries = refTries,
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

    /** 一本书的彩页基准：招牌色（色相校准用）+ 作者鲜艳度（彩度校准用）。 */
    data class BookRef(val rgb: Int?, val chroma: Float?)

    /** 一张合格彩页的统计 + 窗口择优分（[refQuality]）。 */
    private class RefHit(val ref: BookRef, val quality: Float)

    /**
     * 参考页择优分 = `sat × col × 主体分`（窗口里有好几张合格彩页时，谁高取谁）。
     *
     * 这是 PC `auto_ref` 选页公式 `sat × col × 面积 × 位置` 在端侧拿得到的三项：
     * - `sat`  = 整页中位饱和度 [RefPage.Crop.medianS]（"是不是真彩页"的那道闸）
     * - `col`  = 高彩像素占比 [RefPage.Crop.hiFrac]（与 PC 的 col 同口径）
     * - `主体分` = 最大高饱和连通域的「平均饱和 × √面积」[RefPage.Crop.subjectScore]
     *   —— [RefPage.crop] 挑人物主体用的就是它。没有合格主体 = 0：无人物的纯场景页
     *   不该抢过有角色的彩页（PC `tools/ref_audit.py` 把「无人物」列为警告）。
     * - 「位置」不另设权重：同分不换人（严格大于才替换），位置只做平手裁决 ——
     *   保持"靠前的页优先"的原行为，也免得为微小分差把卷首的官方彩页换掉。
     */
    private fun refQuality(crop: RefPage.Crop): Float =
        crop.medianS * crop.hiFrac * crop.subjectScore

    /**
     * 从一张**彩页**里取基准统计（招牌色 + 鲜艳度）。
     *
     * 只在本书第一次上色时调一次（结果存进 [BookPalette.refRgb]/[BookPalette.refChroma]）。
     * 降采样到长边 384 再统计 —— 主色是统计量，全分辨率纯属白耗。
     *
     * 起走 [RefPage]（准则一）：先判「是不是书内真彩页」，再把
     * 高饱和最大连通域（人物主体）裁出来，**只在主体内**统计。整页彩度加权平均会把
     * 红发跟肤色/背景/标题中和成一个中间色 —— 那不是作者设定，不能当全书基准。
     *
     * @return 不是彩页（中位饱和不够 / 高彩像素太少）时返回 null。
     * 调用方据此继续找下一页，**绝不退回通用参考图**。
     */
    fun refStatsFrom(page: Bitmap): BookRef? = refHitFrom(page)?.ref

    /** [refStatsFrom] 的完整形态：顺带把这一页的择优分 [refQuality] 带回来。 */
    private fun refHitFrom(page: Bitmap): RefHit? {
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

        val crop = RefPage.crop(px, w, h) ?: return null
        // 裁切后区域变小时 refFrom / chromaTargetFrom 可能因样本不足返回 null。
        // 这不是「没有彩页」，退回整页统计，别把一本有彩页的书误判成没基准。
        val base = HueRef.refFrom(crop.px) ?: HueRef.refFrom(px) ?: return null
        val chroma = HueRef.chromaTargetFrom(crop.px) ?: HueRef.chromaTargetFrom(px)
        android.util.Log.i(
            "Colorize",
            "准则一：书内彩页 sat=%.2f col=%.2f 主体分=%.1f｜%s → 基准色 #%06X"
                .format(
                    crop.medianS, crop.hiFrac, crop.subjectScore,
                    if (crop.cropped) "主体裁切 ${crop.box!![0]},${crop.box[1]}..${crop.box[2]},${crop.box[3]}"
                    else "无合格主体，整页统计",
                    base.rgb and 0xFFFFFF,
                ),
        )
        return RefHit(BookRef(base.rgb, chroma), refQuality(crop))
    }

    /** 兼容壳：只要招牌色的旧入口。 */
    fun refColorFrom(page: Bitmap): Int? = refStatsFrom(page)?.rgb

    /**
     * 从一本书的**前 [REF_PAGES] 页**里找彩页基准色。
     *
     * ## 为什么两侧必须共用这一个函数
     * 预览路径和离线批量路径各写一份的话，"谁先跑"就决定了这本书用哪个基准色 ——
     * 同一本书同一页，先预览再离线 与 先离线再预览 会得到两种颜色。这类 bug
     * 不会报错，只会让用户觉得"颜色不稳定"。
     *
     * ## 为什么给的是 `preview`（低清）而不是全清
     * 取基准色只做统计：`refFrom` 会自己降到长边 384 再数。而 `inSampleSize` 是
     * **抽样**（取原图上真实的像素值），比连续折半的**面积平均**更保真 —— 折半会把
     * 发丝和黑线混在一起，彩度被拉低，基准色反而变淡。低清还顺带省掉 3 × 24 MB 的峰值。
     *
     * @param count 看几页（一般传 [REF_PAGES]）
     * @param skip 从第几页开始看（重试窗口递进，见 [resolveBookRef]；默认 0）
     * @param load 取第 i 页；**返回的位图所有权归 [load] 自己，这里只读不回收**
     * @return 窗口内择优那一页的基准色；窗口里没有合格彩页返回 null
     */
    fun refColorFromPages(count: Int, skip: Int = 0, load: (Int) -> Bitmap?): Int? =
        refStatsFromPages(count, skip, load)?.rgb

    /** 同 [refColorFromPages]，但把同一页算出的鲜艳度一起带回来。窗口内按 [refQuality] 择优。 */
    fun refStatsFromPages(count: Int, skip: Int = 0, load: (Int) -> Bitmap?): BookRef? =
        pickRefInWindow(count, skip, load)?.ref

    /**
     * 从一本书的窗口里找**择优的那张彩页本身**（不是统计量）。
     *
     * 为什么需要它：端侧模型只需要"基准色"（[refStatsFromPages] 给的 `rgb`/`chroma`），
     * 但服务端上色要把**参考页原图**发给 PC —— 那边用 `precompute_context` 把彩页
     * 编码进扩散条件（准则一），统计量喂不进去。
     *
     * 与 [refStatsFromPages] 走**同一个** [pickRefInWindow]（同一套判据、同一个分数、
     * 同一份窗口），所以"哪一页算彩页"在两条路径上不会有第二种答案 ——
     * 否则会出现"基准色取自第 3 页、参考图取自第 5 页"的错位。
     *
     * @param load 取第 i 页；**返回的位图所有权归 [load] 自己，这里只读不回收**
     * （通常是 `PageLoader.preview`，位图归 previewCache 所有）
     */
    fun refPageFromPages(count: Int, skip: Int = 0, load: (Int) -> Bitmap?): Bitmap? =
        pickRefInWindow(count, skip, load)?.bitmap

    /** 窗口择优的结果：选中的那张位图（归 load 所有）+ 它的统计/页号/分数。 */
    private class RefPick(val bitmap: Bitmap, val ref: BookRef, val page: Int, val quality: Float)

    /**
     * 扫完窗口 [skip, skip + count) 里的每一页，取 [refQuality] 最高的合格彩页
     * （同分不换人 → 取靠前的页）。
     *
     * 2026-12-20 之前是「找到第一张合格彩页就停」：封面通常最先合格，但封面往往
     * 是海报式插画、没有人物主体，不如带角色的卷头彩页适合当参考。现在扫完整窗口
     * 择优 —— 窗口上限只有 [REF_PAGES] 页，且只在本书第一次找参考页时发生一次。
     */
    private fun pickRefInWindow(count: Int, skip: Int, load: (Int) -> Bitmap?): RefPick? {
        var best: RefPick? = null
        var eligible = 0
        for (i in skip until skip + count) {
            val b = runCatching { load(i) }.getOrNull() ?: continue
            val hit = runCatching { refHitFrom(b) }.getOrNull() ?: continue
            eligible++
            if (best == null || hit.quality > best.quality) {
                best = RefPick(b, hit.ref, i, hit.quality)
            }
        }
        val win = best ?: return null
        if (eligible > 1) {
            android.util.Log.i(
                "Colorize",
                "参考页择优：窗口 $skip..${skip + count - 1} 共 $eligible 张合格彩页，取第 ${win.page} 页（分 %.3f）"
                    .format(win.quality),
            )
        }
        return win
    }

    /**
     * 决定"这一页能不能拿到彩页基准色"，并维护三态。
     *
     * | 现状 | 行为 |
     * |---|---|
     * | 已有 [BookPalette.refRgb] | 直接返回，**不问** provider |
     * | 已放弃（`refTried`） | 返回 null，不问 provider |
     * | provider 为 null | 返回 null 且**不落盘** —— 调用方没给 ≠ 这本书没有彩页 |
     * | 试过但没找到 | 再试，试满 [REF_MAX_TRIES] 次才认输 |
     *
     * ## ★ 拿到的那一次也要返回
     * 旧实现在这里 `return null`（"这一页没有基准可依"），结果是**一本书的第一页
     * 永远不校准**：用户第一次预览某页看到的是"什么都没变"，得再预览一次才有效果。
     * 基准色这一刻就在手上，没有任何理由不用。
     *
     * @param provider 由调用方提供（后端只有一页 Bitmap，不知道这本书有哪些页）；
     * 收到的 Int 是**跳过的页数**（重试窗口递进，见 [resolveBookRef]）
     */
    fun resolveRef(ctx: Context, bookKey: String, provider: ((Int) -> Int?)?): Int? =
        resolveBookRef(ctx, bookKey, provider?.let { p -> { skip: Int -> BookRef(p(skip), null) } })?.rgb

    /**
     * 决定"这一页能不能拿到彩页基准"，并维护三态 —— [resolveRef] 的双统计版。
     * 招牌色与鲜艳度**同一页、同一次**提取（provider 一次跑完两样都拿回来）。
     *
     * ## 重试窗口递进
     * 重试若每次都扫同样的前 [REF_PAGES] 页，结果永远相同 —— 纯浪费。
     * 现在第 1 次扫 0..7、第 2 次扫 8..15、第 3 次扫 16..23：同样的重试预算，
     * 覆盖面 ×3，彩页在第 9 页之后（短篇合集/次卷预告）的书因此能被找到。
     * provider 收到的 Int 就是这个 skip；调用方解第 i 页时用**绝对页号** i。
     */
    fun resolveBookRef(ctx: Context, bookKey: String, provider: ((Int) -> BookRef?)?): BookRef? {
        val pal = load(ctx, bookKey)
        pal?.refRgb?.let { return BookRef(it, pal.refChroma) }
        if (pal != null && pal.refTried) return null
        val get = provider ?: return null
        val tries = (pal?.refTries ?: 0) + 1
        val skip = (pal?.refTries ?: 0) * REF_PAGES
        val ref = runCatching { get(skip) }.getOrNull()
        val giveUp = ref?.rgb != null || tries >= REF_MAX_TRIES
        save(
            ctx, bookKey,
            BookPalette(
                bookKey = bookKey,
                colors = pal?.colors ?: emptyList(),
                samplePages = pal?.samplePages ?: 0,
                updatedAt = System.currentTimeMillis(),
                refRgb = ref?.rgb,
                refChroma = ref?.chroma,
                refTried = giveUp,
                refTries = tries,
            )
        )
        android.util.Log.i(
            "Colorize",
            if (ref?.rgb == null) {
                "本书第 $tries 次找彩页（窗口 $skip..${skip + REF_PAGES - 1}）：没找到" +
                    if (giveUp) "（不再重试；准则一：书内无合格彩页，色相/彩度校准关闭，不使用通用参考图）"
                    else "（下次上色往后扫再试）"
            } else {
                "本书彩页基准色 #%06X 鲜艳度 %.3f"
                    .format(ref.rgb and 0xFFFFFF, ref.chroma ?: 0f)
            }
        )
        return ref
    }

    /**
     * 彩度校准：把本页高彩区的平均彩度对齐 [target]（彩页鲜艳度）。
     *
     * ## 为什么必须做（评测结论）
     * PC 侧脚本 实测模型输出的高彩彩度一致比作者真色低 23~51%，
     * 这是"上色淡/廉价感"的直接来源；色相类方法（[calibrate]）治不了它，
     * 因为彩度缩放是色相中性的 —— 正好各管各的。
     *
     * 两趟逐行，与 [calibrate] 同构：① 统计本页彩度 → 判定增益；② 整页
     * [HueRef.gainRow]（内含纸白/黑线保护与防霓虹上限）。
     *
     * ★ 与色相校准的顺序必须**彩度在前**：色相校准会把过闸像素覆写成基准幅值
     * （≈0.20），若在其后再增益会冲到 0.30 的妖色；先增益则被覆写回 0.20，
     * 天然有界。
     */
    fun calibrateChroma(ctx: Context, src: Bitmap, target: Float): HueRef.ChromaStats? {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return null
        val row = IntArray(w)
        val t0 = System.nanoTime()

        // ① 本页高彩区平均彩度（口径与 chromaTargetFrom 完全一致）
        var n = 0L
        var sum = 0.0
        for (y in 0 until h) {
            if (!runCatching { src.getPixels(row, 0, w, 0, y, w, 1) }.isSuccess) continue
            for (c in row) {
                if ((c ushr 24) < 0xFF) continue
                val yy = HueRef.lumOf(c)
                if (yy < 40f || yy > 250f) continue
                val ch = HueRef.chromaOf(c)
                if (ch < HueRef.CH_TARGET_LO) continue
                sum += ch
                n++
            }
        }
        if (n < 50L) return HueRef.ChromaStats(1f, 0f, target, false, "本页高彩区太小")
        val st = HueRef.chromaStatsOf((sum / n).toFloat(), target)
        if (!st.ok) {
            android.util.Log.i("Colorize", "彩度校准跳过：${st.why}")
            return st
        }

        // ② 整行增益写回
        var changed = 0
        for (y in 0 until h) {
            if (!runCatching { src.getPixels(row, 0, w, 0, y, w, 1) }.isSuccess) continue
            changed += HueRef.gainRow(row, st.gain)
            runCatching { src.setPixels(row, 0, w, 0, y, w, 1) }
        }
        android.util.Log.i(
            "Colorize",
            "彩度校准：目标 %.3f 本页 %.3f → ×%.2f（改 %d 像素）耗时 %d ms"
                .format(target, st.pageChroma, st.gain, changed,
                    (System.nanoTime() - t0) / 1_000_000)
        )
        return st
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
        val t0 = System.nanoTime()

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
            "色相校准：主峰 %.0f° 段宽 %.0f° 高彩 %.1f%% Δ%.0f° p99 %.3f 闸 %.3f → 涂 %d 像素(%.1f%%) 耗时 %d ms"
                .format(
                    st.peakDeg, st.bandDeg, 100 * st.hiFrac, st.deltaDeg, st.p99, lo,
                    painted, 100f * painted / (w.toFloat() * h),
                    (System.nanoTime() - t0) / 1_000_000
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
