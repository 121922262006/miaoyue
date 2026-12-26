package com.dsh.comic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/**
 * 单本书的页面解码 + 缓存。
 *
 * 漫画页往往 2000~4000px 宽，直接整页解码极易 OOM。做法：
 * ① inJustDecodeBounds 先只读尺寸
 * ② 算 inSampleSize，让解码结果接近「屏幕宽 × 缩放余量」，留一点放大余量
 * ③ 用**按字节数**计的 LruCache 缓存已解码页，内存上限自适应：
 * 普通机 堆/6（上限 96 MB）、低内存机 堆/10（上限 48 MB），见 [DecodeSizing.cacheBudget]
 */
class PageLoader(
    private val session: ComicSession,
    private val screenWidth: Int,
    private val screenHeight: Int,
    /** 分辨率档位倍率：1=省流量 2=默认 3=高清 100=原图（运行时可改，见 [setResolutionScale]） */
    scale: Int = 2,
    /** 初始的自动裁边状态（运行时可改，见 [setCropBorders]）。 */
    cropBorders: Boolean = false,
    /** 低内存设备（R8）：缓存容量减档，见 [DecodeSizing.cacheBudget]。 */
    private val lowRam: Boolean = false,
) {
    /** 自动裁边（裁掉扫描件四周的白边/黑边）。 */
    var cropBorders: Boolean = cropBorders
        private set

    /**
     * 运行时切换裁边。
     *
     * ⚠ 必须**清空已解码缓存**：裁过的位图就存在 LruCache 里，
     * 只改标志位不清缓存的话，用户会看到「开关拨了但画面一点没变」（实测踩到）。
     */
    fun setCropBorders(enabled: Boolean) {
        if (enabled == cropBorders) return
        cropBorders = enabled
        cache.evictAll()
        // 预览池里是没有裁边的旧缩略图，不清的话关/开裁边后滚动途中还会先闪旧图
        previewCache.evictAll()
    }

    /**
     * 运行时切换分辨率档位。
     *
     * 目标尺寸原先在构造时算死（`targetW/targetH` 是 val），阅读设置里改「分辨率」后
     * `applyReaderSettings` 没有任何分支处理它 —— 已经缓存的页还是旧档的模糊图，
     * 新解出来的页也继续按旧预算采样，必须退出重开本书才生效。
     * 现在换档重算目标尺寸，并把正式缓存与预览缓存一起清掉（和 [setCropBorders] 同理：
     * 不清就是「拨了档位画面不变」）。
     */
    fun setResolutionScale(newScale: Int) {
        val s = newScale.coerceAtLeast(1)
        if (s == scaleFactor) return
        scaleFactor = s
        targetW = DecodeSizing.targetWidth(screenWidth, s)
        targetH = DecodeSizing.targetHeight(screenHeight, s)
        cache.evictAll()
        previewCache.evictAll()
    }

    /** 当前分辨率档位倍率（单测/诊断用）。 */
    val resolutionScale: Int get() = scaleFactor

    private var scaleFactor: Int = scale

    /** 解码目标宽：屏幕宽 × 档位倍率（给缩放留余量），最终受原图尺寸限制 */
    private var targetW = DecodeSizing.targetWidth(screenWidth, scale)
    private var targetH = DecodeSizing.targetHeight(screenHeight, scale)

    /**
     * 单页解码内存上限（见 [DecodeSizing.budget]）。
     * 用户把档位调到「原图」时，屏幕预算会大得没边，这道上限才是真正的刹车。
     */
    private val byteCap = DecodeSizing.budget(Runtime.getRuntime().maxMemory())

    private fun maxSize(): Int = DecodeSizing.cacheBudget(Runtime.getRuntime().maxMemory(), lowRam)

    private val cache = object : LruCache<Int, Bitmap>(maxSize()) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    /**
     * 低清预览缓存（F2）：**与正式缓存分开**。
     *
     * 预览图很小（1/16 像素量），如果和正式图共用按页号索引的 LruCache，
     * 同一页号的"预览"会覆盖"全清"，用户会看到图突然变糊——所以必须分池。
     * 容量给得很小（堆/32，上限 8 MB），它只是"滚动过程中的短暂占位"。
     */
    private val previewCache = object : LruCache<Int, Bitmap>(previewMaxSize()) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
    }

    private fun previewMaxSize(): Int =
        (Runtime.getRuntime().maxMemory() / 32).coerceIn(2L * 1024 * 1024, 8L * 1024 * 1024).toInt()

    /** 该页的**全清**是否已在内存缓存里（F2 决定要不要再走预览）。 */
    fun isCachedFull(index: Int): Boolean {
        val b = cache.get(index) ?: return false
        if (b.isRecycled) {
            cache.remove(index)
            return false
        }
        return true
    }

    /**
     * 只查内存缓存、**绝不解码**（给重绑快路径用）。
     *
     * 与 [get] 的区别：[get] 未命中会走解码（IO + 几十 MB），绝不能在主线程调；
     * 这里未命中返回 null，调用方自己退回异步路径。重绑（尺寸预热后的刷新、
     * 改设置）时命中率高 —— 同步上屏就省掉"清空再等一帧"的那一下闪黑。
     */
    fun getIfCached(index: Int): Bitmap? {
        val b = cache.get(index) ?: return null
        if (b.isRecycled) {
            cache.remove(index)
            return null
        }
        return b
    }

    @Throws(IOException::class)
    fun get(index: Int): Bitmap? {
        // 越界下标绝不能落到 session 上：越界异常会被 adapter 的 runCatching 吞成空白页，
        // 且不触发点按重试。与 getForOcr / preview / prefetch 同一口径。
        if (index < 0 || index >= session.pageCount) return null
        cache.get(index)?.let { if (!it.isRecycled) return it }
        val bmp = decode(index) ?: return null
        cache.put(index, bmp)
        return bmp
    }

    /**
     * 翻译 / OCR 专用的**高清取图**。
     *
     * 为什么要与 [get] 分开：OCR 的识别率与字高直接挂钩 —— ML Kit 对日文假名的
     * 有效下限约 40px 字高。而 [decode] 的目标尺寸是「屏幕宽 × 档位倍率」：
     * 720p 设备上 1200×1800 的页会被压到 ~720 宽，64px 的字只剩 ~38px，
     * 实测误读率飙升（佐藤さん、ちょっと来てくれないか。→ 佐藤さん、ちめっと来さく!）。
     * 彩云/gtx 的在线通道被这个坑了两年没人发现，因为"翻个大概意思"看不出来；
     * 本地 LLM 一上，错 30% 的输入就是错 30% 的译文，问题才暴露。
     *
     * 与 [get] 的差异：
     * - 长边目标放到 [OCR_TARGET_LONG_EDGE]（原图更小就用原图）
     * - 仍受 [byteCap] 兜底 —— 8000×12000 的扫描页不能整页进内存
     * - **不进正式缓存**：翻译一次性用完就丢，缓存留给翻页路径
     * （否则一次整章翻译就能把翻页缓存顶穿）
     *
     * ⚠️ 与 [get] 的所有权约定不同：**返回的 Bitmap 归调用方所有，用完必须 recycle**。
     * [get] 返回的是 LruCache 里的图，回收它会让翻页崩；这里是每次新建的，
     * 不回收就是整章翻译每页漏 12~24 MB（2000 长边 ARGB_8888）。
     */
    fun getForOcr(index: Int): Bitmap? {
        if (index < 0 || index >= session.pageCount) return null
        val bmp = runCatching {
            decode(index, tw = OCR_TARGET_LONG_EDGE, th = OCR_TARGET_LONG_EDGE)
        }.getOrNull() ?: return null
        if (bmp.isRecycled) return null
        return bmp
    }

    /**
     * 低清预览（F2）：只为"滚动时先看得见"，不进正式缓存。
     * 失败/不支持时返回 null，调用方直接退回正式解码即可。
     */
    fun preview(index: Int): Bitmap? {
        if (index < 0 || index >= session.pageCount) return null
        previewCache.get(index)?.let { if (!it.isRecycled) return it }
        val bmp = runCatching { decode(index, preview = true) }.getOrNull() ?: return null
        previewCache.put(index, bmp)
        return bmp
    }

    fun prefetch(index: Int) {
        if (index < 0 || index >= session.pageCount) return
        // v0.13.484（R19-2）：缓存里的位图若已被回收不算命中，照常继续预取；
        // 旧写法只要 cache.get 非 null 就 return，被回收的条目会永久挡住这一页的预取。
        if (cache.get(index)?.let { !it.isRecycled } == true) return
        // 缓存已用超过 60% 就不再预取：大图场景（单页 20~60 MB）预取两张就可能把堆顶满，
        // 而预取只是"顺带优化"，绝不该导致 OOM
        if (cache.size() > maxSize() * 6 / 10) return
        runCatching { get(index) }
    }

    // 动画 WebP 判定缓存（键 = 页号；headBytes 对 RAR 是整页读，必须缓存）
    private val animFlags = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()

    /**
     * 只查动画 WebP 判定缓存、**绝不做 IO**（给 onBindViewHolder 主线程用）。
     *
     * v0.13.484（R19-1）：null = 还没探测过；调用方必须把 [isAnimatedPage]
     * 挪到 IO 线程探测后再回来，不能在主线程直接调（zip 读 64KB 头、RAR 甚至整页读）。
     */
    fun animatedFlagCached(index: Int): Boolean? = animFlags[index]

    /**
     * 该页是否为动画 WebP（先查缓存；未知时读文件头判定）。
     * PDF 页恒否（PdfRenderer 本来就是静态渲染）。
     */
    fun isAnimatedPage(index: Int): Boolean {
        if (session.isPdf) return false
        animFlags[index]?.let { return it }
        val head = runCatching { session.headBytes(index, 64 * 1024) }.getOrNull()
        val anim = WebpAnim.isAnimated(head)
        animFlags[index] = anim
        return anim
    }

    /**
     * 动画 WebP 解码（ImageDecoder，**API 31+**；低版本/非动画页/失败 → null，
     * 调用方退回静态路径 —— 第一帧，即旧行为）。
     *
     * 门槛为什么是 31 而不是 28：`createSource(File)` 确实是 API 28，但本方法传的是
     * `ByteArray`，走的是 `createSource(byte[])` —— `api-versions.xml` 里标 `since="31"`。
     * 28–30 上调下去必抛 `NoSuchMethodError`，被下面的 `runCatching` 吞掉，
     * 表现成"静默退第一帧"，实际是**每页白抛一次异常**。
     * 门槛提到 `isAnimatedPage` 之前，顺带省掉一次 64KB 头读。
     */
    fun decodeAnimated(index: Int): android.graphics.drawable.AnimatedImageDrawable? {
        if (android.os.Build.VERSION.SDK_INT < 31) return null
        if (index < 0 || index >= session.pageCount) return null
        if (!isAnimatedPage(index)) return null
        return runCatching {
            val bytes = session.imageBytes(index)
            val drawable = android.graphics.ImageDecoder.decodeDrawable(
                android.graphics.ImageDecoder.createSource(bytes)
            )
            (drawable as? android.graphics.drawable.AnimatedImageDrawable)?.apply {
                repeatCount = android.graphics.drawable.AnimatedImageDrawable.REPEAT_INFINITE
            }
        }.getOrNull()
    }

    /**
     * 该页的尺寸（只看缓存、不读盘）。
     * 连续滚动时用它**先占位**：长条页按"宽度 × 高宽比"撑开，图片到了正好填满，不跳。
     */
    fun pageSizeCached(index: Int): ImageSize.Size? = session.pageSizeCached(index)

    // - ----- ----- ----- C1：离线预增强结果的读取 - ----- ----- -----

    /** 本书的书架 key（C1 用它定位离线预增强目录）。 */
    val comicKey: String get() = session.comic.key

    /**
     * 解码一张**已落盘的预增强页**（C1）。
     *
     * 两点与实时解码不同，都是刻意的：
     * - **不裁边**：落盘图在生成时已经裁过边（[OfflineEnhanceWorker] 用 [get] 取图），
     * 再裁一次等于二次处理；且裁边检测本身有耗时。
     * - **仍然按屏幕预算采样**：落盘图可能比屏幕大（按增益放大的），
     * 不采样会解出比实时路径更大的位图 —— 内存守卫必须继续生效。
     *
     * [index] 用于把落盘图的真实尺寸登记进缓存（同 [decode]，连续滚动的占位高度靠它）。
     */
    fun decodeStored(index: Int, file: File): Bitmap? {
        if (index < 0 || index >= session.pageCount) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        session.noteSize(index, bounds.outWidth, bounds.outHeight)
        val sample = DecodeSizing.sampleSize(bounds.outWidth, bounds.outHeight, targetW, targetH, byteCap)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.path, opts)
    }

    fun evictAll() {
        cache.evictAll()
        // 预览池与正式池分开存，只清一个会在 onTrimMemory/翻章回收后留下预览位图
        previewCache.evictAll()
    }

    /**
     * @param tw 解码目标宽（覆盖屏幕预算；OCR 路径传高清目标）
     * @param th 解码目标高（同上）
     */
    private fun decode(
        index: Int,
        preview: Boolean = false,
        tw: Int = targetW,
        th: Int = targetH,
    ): Bitmap? {
        if (session.isPdf) {
            val bmp = session.renderPdf(index, tw, preview) ?: return null
            return if (cropBorders && !preview) applyCrop(bmp) else bmp
        }

        val bytes = session.imageBytes(index)
        // ① 只读尺寸
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // 解码顺手登记真实尺寸：连续滚动的占位高度靠它（见 ComicSession.noteSize）。
        // 预热窗口外的页，第一次被解码后尺寸缓存也就齐了，之后重算高度不用再读文件头。
        session.noteSize(index, bounds.outWidth, bounds.outHeight)

        // ② 算采样率：先满足目标尺寸，再受**单页内存上限**约束
        // （压测实测：8000×12000 的扫描页在「原图」档会解出 384 MB → 真机必被杀）
        val sample0 = DecodeSizing.sampleSize(
            bounds.outWidth, bounds.outHeight, tw, th, byteCap
        )
        val sample = if (preview) DecodeSizing.previewSample(sample0) else sample0
        if (sample > 1 && DecodeSizing.guarded(bounds.outWidth, bounds.outHeight, tw, th, byteCap)) {
            android.util.Log.i(
                TAG,
                "大图降级解码: ${bounds.outWidth}x${bounds.outHeight} sample=$sample " +
                    "≈${DecodeSizing.decodedBytes(bounds.outWidth, bounds.outHeight, sample) / 1048576}MB"
            )
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeStream(ByteArrayInputStream(bytes), null, opts) ?: return null
        // 预览**不裁边**：裁边本身有耗时（要在缩略图上跑列/行检测），而预览只是滚动中的
        // 短暂占位，快比准更重要；几何差异也只存在一瞬间，全清到达就修正了。
        return if (cropBorders && !preview) applyCrop(bmp) else bmp
    }

    /**
     * 自动裁边：**在缩略图上检测**（最长边 ≤ [CROP_SAMPLE_MAX]），把矩形按比例映射回原图再裁。
     *
     * 为什么不直接在原图上算：一张 3000×2000 的页 `getPixels` 就是 24 MB 的 IntArray，
     * 而我们本来就在抠内存；缩略图检测的误差在几十像素级别，对「裁白边」完全够用。
     * 任何异常都退回原图——裁边失败绝不能影响能不能看。
     */
    private fun applyCrop(src: Bitmap): Bitmap {
        if (src.width < 64 || src.height < 64) return src
        return try {
            // 长条页按**宽度**缩（否则 800×6000 会缩成 34×256，左右留白不足 1 像素、列检测失效）
            val longStrip = src.height.toFloat() / src.width >= PageSizing.LONG_STRIP_RATIO
            val sampleScale = CropSampling.thumbScale(src.width, src.height, longStrip)
            val sw = (src.width * sampleScale).toInt().coerceAtLeast(16)
            val sh = (src.height * sampleScale).toInt().coerceAtLeast(16)
            val small = if (sampleScale < 1f) Bitmap.createScaledBitmap(src, sw, sh, true) else src
            val px = IntArray(sw * sh)
            small.getPixels(px, 0, sw, 0, 0, sw, sh)
            if (small !== src) small.recycle()

            // 长条页（高宽比 ≥ 2.2）**只裁左右**：检测跑在缩略图上再按比例映射回原图 ——
            // 6000px 高的页上纵向误差会被放得很大，上下裁错一点就是画面
            // （条漫的留白本来也主要在左右）。
            val r = BorderCrop.detect(
                px, sw, sh,
                BorderCrop.Options(
                    step = 1,
                    axes = if (longStrip) BorderCrop.Axes.HORIZONTAL_ONLY else BorderCrop.Axes.BOTH
                )
            )

            if (r.left == 0 && r.top == 0 && r.width == sw && r.height == sh) return src

            // 映射回原图坐标（各自按比例放大，并夹到边界内）
            val left = (r.left / sampleScale).toInt().coerceIn(0, src.width - 1)
            val top = (r.top / sampleScale).toInt().coerceIn(0, src.height - 1)
            val right = ((r.left + r.width) / sampleScale).toInt().coerceIn(left + 1, src.width)
            val bottom = ((r.top + r.height) / sampleScale).toInt().coerceIn(top + 1, src.height)
            val cropped = Bitmap.createBitmap(src, left, top, right - left, bottom - top)
            if (cropped !== src) src.recycle()
            cropped
        } catch (_: Throwable) {
            src
        }
    }


    private companion object {
        const val TAG = "MiaoyuePageLoader"

        /**
         * OCR 取图的长边目标（见 [getForOcr]）。
         *
         * 取值依据：ML Kit 日文假名的有效下限约 40px 字高，倒推扫描漫画的
         * 常见字号（原图 1200~1600px 宽的页，假名约 40~60px），
         * 2000 是「覆盖常见扫描页 + 不至于把内存打爆」的折中。
         */
        const val OCR_TARGET_LONG_EDGE = 2000

        /** 裁边检测用的缩略图最长边（越大越准、越慢；256 足够找白边）。 */
        const val CROP_SAMPLE_MAX = 256
    }
}

/** 书架封面：只解第一页的小图 */
object CoverLoader {
    /**
     * 内存缓存：按**字节数**上限，不再是"条目数 64"。
     *
     * 原来 `LruCache<String, Bitmap>(64) { sizeOf = 1 }` ——
     * 一张 2000×3000 的 sidecar 封面（`copySidecarCover` 会按**原尺寸**落盘）
     * 解出来是 24 MB，64 张就是 1.5 GB。按条目计数完全挡不住这种量级。
     */
    private val cache = object : LruCache<String, Bitmap>(cacheLimitBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
    }

    /** 内存封面缓存上限：堆的 1/8（与页解码的 1/6 分开算，别互相挤）。 */
    private fun cacheLimitBytes(): Int =
        (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    // - ----- ----- ----- 磁盘封面缓存 - ----- ----- -----
    // 封面以前只在内存里缓存，每次冷启动都要重新打开压缩包解码。
    // 落盘之后：冷启动直接读小图，离线也能秒出封面。

    private fun dir(ctx: android.content.Context): File =
        File(ctx.filesDir, "covers").apply { if (!exists()) mkdirs() }

    /**
     * 磁盘封面文件名 —— **带上尺寸档**。
     *
     * 原来名字只由 `comic.key` 决定，而调用方有三档尺寸需求：
     * 指纹计算要 96（`Dedup.firstPageHash`）、书架网格要 320（`LibraryAdapter`）、
     * 大横幅要 480（`LibraryActivity`）。而 96 那次是**自动**跑的
     * （`ComicCache.import` → `ComicMeta.enrichCache`），于是导入一本离线副本就会
     * 先把一张 96px 的 PNG 钉在磁盘上 —— 书架封面从此永远是 96px 拉伸的糊图，
     * **重启也不会自愈**（磁盘那份就是 96px）。
     * 把尺寸编进键之后，各档各存各的，谁先跑都不会污染别人。
     */
    /**
     * 磁盘封面文件名（**internal**：，见 [diskStatsFor]）。
     */
    internal fun fileOf(ctx: android.content.Context, key: String, sizePx: Int): File {
        val h = Hex.md5("$key@$sizePx")
        return File(dir(ctx), "$h.png")
    }

    /**
     * 取内存封面 —— **必须带上调用方的尺寸档**。
     *
     * 内存键已改为 `key@sizePx`（见 [cacheKey]），所以调用方
     * 如果还用旧的无尺寸签名，就会拿到 null 并白白回源一次。
     *
     * [sizePx] 默认值只是给「不关心清晰度、仅做占位判断」的场景兜底，
     * 正式取图请显式传 [GRID_COVER_SIZE] / [BANNER_COVER_SIZE]。
     */
    fun cached(key: String, sizePx: Int = BANNER_COVER_SIZE): Bitmap? = cache.get(cacheKey(key, sizePx))

    /** 丢掉某本书**所有尺寸档**的内存封面（刮削换了新封面后要让它重新从磁盘读） */
    fun invalidate(key: String) {
        for (s in SIZE_TIERS) cache.remove(cacheKey(key, s))
    }

    fun diskCount(ctx: android.content.Context): Int =
        dir(ctx).listFiles()?.count { it.name.endsWith(".png") } ?: 0

    /**
     * 只按给定 key 集合统计磁盘封面（张数 / 字节）。
     *
     *）用：锁定态界面若全量统计，「封面缓存 N 张」
     * 会比可见书架多出来——用户数一数书就知道"还有看不见的书"，等于从侧面报数。
     * 磁盘文件名 = `md5(key@size)`，所以可以**正向枚举**（拿可见书的 key 算文件名查存在性），
     * 不需要任何反向映射，也不碰未在集合里的 key。
     *
     * 注意：解锁态界面仍用全量 [diskCount] / [bytes]——清空动作两种状态都清**全部**
     * （删封面是安全动作：会重新解码，且对隐私更有利；没必要留"删不掉的隐藏封面"）。
     */
    fun diskStatsFor(ctx: android.content.Context, keys: Collection<String>): Pair<Int, Long> {
        var n = 0
        var bytes = 0L
        for (k in keys) for (s in SIZE_TIERS) {
            val f = fileOf(ctx, k, s)
            if (f.isFile) {
                n++
                bytes += f.length()
            }
        }
        return n to bytes
    }

    /** 内存 + 磁盘的总占用 */
    fun bytes(ctx: android.content.Context? = null): Long {
        var total = 0L
        val snap = cache.snapshot()
        for (k in snap.keys) total += snap[k]?.byteCount?.toLong() ?: 0L
        if (ctx != null) total += dir(ctx).listFiles()?.sumOf { it.length() } ?: 0L
        return total
    }

    fun clear(ctx: android.content.Context? = null) {
        cache.evictAll()
        if (ctx != null) dir(ctx).listFiles()?.forEach { it.delete() }
    }

    /**
     * 只删**超过 [days] 天**的封面（按文件修改时间）。
     *
     * 自动清理的设置写的是"超过 N 天"，
     * 但之前直接调 [clear] 把**所有**封面删了 —— 后果是整个书架的封面重新解码
     * （慢、耗电），而且源文件夹不在线（网盘/授权被回收）时封面直接消失。
     */
    fun deleteOlderThan(ctx: android.content.Context, days: Int): Int {
        if (days <= 0) return 0
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        var n = 0
        dir(ctx).listFiles()?.forEach {
            if (it.isFile && it.lastModified() < cutoff && it.delete()) {
                n++
            }
        }
        if (n > 0) cache.evictAll()   // 磁盘变了，内存里那份也别留
        return n
    }

    /**
     * 直接放一张现成的封面进磁盘缓存（导入场景）。
     *
     * 存的是**原尺寸**（来源自带的那张封面图），按 `sizePx` 分档存放——
     * 见 [fileOf] 的说明：不带尺寸档会互相污染。
     */
    fun putDisk(ctx: android.content.Context, key: String, src: File, sizePx: Int = DEFAULT_PUT_SIZE): Boolean {
        if (!src.exists() || src.length() == 0L) return false
        return runCatching {
            val f = fileOf(ctx, key, sizePx)
            src.inputStream().use { ins ->
                f.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
            }
            // 各档都要失效：磁盘换了新封面图，之前缓存的糊图不能再命中
            for (s in SIZE_TIERS) cache.remove(cacheKey(key, s))
            true
        }.getOrDefault(false)
    }

    /**
     * 找「同目录里的独立封面图」（sidecar cover）。
     *
     * 有些来源会把封面单独放一个文件而不是塞在压缩包里，例如：
     * ```
     * 我的漫画/
     * cover.jpg ← 这本的封面
     * 第01話.zip
     * ```
     * 或者单文件旁边放同名图：
     * ```
     * 我的漫画.cbz
     * 我的漫画.jpg ← 它的封面
     * ```
     * 命中就直接拿来用，比拿第一页顶替准确得多；没命中返回 null，
     * 调用方继续走「第一页兜底」。
     *
     * 判定规则（大小写不敏感）：
     * - 优先 `cover.*` / `folder.*` / `封面.*`
     * - 其次与书名同名的图片（`<title>.jpg` 之类）
     * - 只认常见图片扩展名
     */
    fun findSidecar(dir: File?, title: String): File? {
        if (dir == null || !dir.isDirectory) return null
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return null

        val named = files.filter { it.isFile && isCoverImageName(it.name) }
        if (named.isEmpty()) return null

        // 1) 套路化的封面名
        for (f in named) {
            val stem = f.name.substringBeforeLast('.').lowercase()
            if (stem == "cover" || stem == "folder" || stem == "封面") return f
        }
        // 2) 与书名同名的图片
        val t = title.trim()
        if (t.isNotEmpty()) {
            for (f in named) {
                if (f.name.substringBeforeLast('.').equals(t, ignoreCase = true)) return f
            }
        }
        return null
    }

    /** 封面图扩展名集合（v0.13.484 R19-3：提成常量，避免每次判名都新建 Set）。 */
    private val COVER_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    fun isCoverImageName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in COVER_EXTS
    }

    @Throws(IOException::class)
    fun load(context: android.content.Context, comic: Comic, sizePx: Int): Bitmap? {
        // ★ 缓存键带上尺寸档（见 fileOf 的长注释）：不同调用方要不同清晰度，
        // 共用一个键会让"先跑的小图"把"后要的大图"顶掉，且磁盘上也永久是糊的。
        val ck = cacheKey(comic.key, sizePx)
        cache.get(ck)?.let { if (!it.isRecycled) return it }

        // 1) 磁盘命中（离线也能出封面）
        val f = fileOf(context, comic.key, sizePx)
        if (f.exists() && f.length() > 0) {
            val b = runCatching { decodeSampled(f, sizePx) }.getOrNull()
            if (b != null) { cache.put(ck, b); return b }
            f.delete()
        }

        // 2) 回源解码，然后落盘
        //
        // 这是**兜底策略**：拿第 0 页当封面。
        // 对 WebDAV / HTTP 目录这类通用来源来说，协议里根本没有「封面」这个字段
        // （RemoteClient.Entry 只有 name/url/isDir/size/modified），所以第一页
        // 已经是能拿到的最好结果 —— 除非用户按 findSidecar 的约定在旁边放了
        // 一张独立封面图（那条路在导入时就写进缓存了，命中会走上面的 1)。
        // 自带 Cover 的来源则在导入时 putDisk 直接写好，同样走 1)。
        val bmp = try {
            ComicSession.open(context, comic).use {
                if (it.pageCount == 0) null
                else if (it.isPdf) it.renderPdf(0, sizePx)
                else {
                    val bytes = it.imageBytes(0)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = coverSample(bounds.outWidth, bounds.outHeight, sizePx)
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    BitmapFactory.decodeStream(ByteArrayInputStream(bytes), null, opts)
                }
            }
        } catch (e: Exception) {
            null
        }
        bmp?.let {
            cache.put(ck, it)
            runCatching {
                java.io.FileOutputStream(f).use { os ->
                    it.compress(Bitmap.CompressFormat.PNG, 90, os)
                }
            }
        }
        return bmp
    }

    /** 缓存键 = `key@sizePx`（与磁盘文件名同一套口径）。 */
    private fun cacheKey(key: String, sizePx: Int): String = "$key@$sizePx"

    /**
     * 读盘时按目标尺寸采样 —— 补上"磁盘里的图比要的尺寸大"的情况
     * （例如 sidecar 原图落盘、而调用方只要 320）。用 `inSampleSize` 而不是整张解出来再缩，
     * 免得为了一张缩略图在堆里放一张 2000×3000 的位图。
     */
    private fun decodeSampled(f: File, target: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = coverSample(bounds.outWidth, bounds.outHeight, target)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(f.absolutePath, opts)
    }

    /** 导入侧写盘用的尺寸档（sidecar / 导入自带 Cover 走这一档）。 */
    const val DEFAULT_PUT_SIZE = 480

    /** 书架网格封面档（`LibraryAdapter`）。 */
    const val GRID_COVER_SIZE = 320

    /** 书架大横幅封面档（`LibraryActivity` 继续阅读卡）。 */
    const val BANNER_COVER_SIZE = 480

    /** 指纹计算用的极小档（`Dedup.firstPageHash`）。 */
    const val HASH_COVER_SIZE = 96

    /** 各尺寸档（失效时要把这几档都清掉）。 */
    private val SIZE_TIERS = intArrayOf(HASH_COVER_SIZE, GRID_COVER_SIZE, BANNER_COVER_SIZE)

    private fun coverSample(w: Int, h: Int, target: Int): Int {
        var s = 1
        var cw = w
        var chh = h
        while (cw / 2 >= target && chh / 2 >= target) {
            cw /= 2; chh /= 2; s *= 2
        }
        return s
    }
}
