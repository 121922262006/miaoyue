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
 *   ① inJustDecodeBounds 先只读尺寸
 *   ② 算 inSampleSize，让解码结果接近「屏幕宽 × 缩放余量」，留一点放大余量
 *   ③ 用**按字节数**计的 LruCache 缓存已解码页，内存上限取堆的 1/6
 */
class PageLoader(
    private val session: ComicSession,
    screenWidth: Int,
    screenHeight: Int,
    /** 分辨率档位倍率：1=省流量 2=默认 3=高清 */
    scale: Int = 2,
    /** 初始的自动裁边状态（运行时可改，见 [setCropBorders]）。 */
    cropBorders: Boolean = false,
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
    }

    /** 解码目标宽：屏幕宽 × 档位倍率（给缩放留余量），最终受原图尺寸限制 */
    private val targetW = (screenWidth * scale).coerceAtLeast(720)
    private val targetH = (screenHeight * scale).coerceAtLeast(1280)

    /**
     * 单页解码内存上限（见 [DecodeSizing.budget]）。
     * 用户把档位调到「原图」时，屏幕预算会大得没边，这道上限才是真正的刹车。
     */
    private val byteCap = DecodeSizing.budget(Runtime.getRuntime().maxMemory())

    private val cache = object : LruCache<Int, Bitmap>(maxSize()) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    @Throws(IOException::class)
    fun get(index: Int): Bitmap? {
        cache.get(index)?.let { if (!it.isRecycled) return it }
        val bmp = decode(index) ?: return null
        cache.put(index, bmp)
        return bmp
    }

    fun prefetch(index: Int) {
        if (index < 0 || index >= session.pageCount) return
        if (cache.get(index) != null) return
        // 缓存已用超过 60% 就不再预取：大图场景（单页 20~60 MB）预取两张就可能把堆顶满，
        // 而预取只是"顺带优化"，绝不该导致 OOM
        if (cache.size() > maxSize() * 6 / 10) return
        runCatching { get(index) }
    }

    /**
     * 该页的尺寸（只看缓存、不读盘）。
     * 连续滚动时用它**先占位**：长条页按"宽度 × 高宽比"撑开，图片到了正好填满，不跳。
     */
    fun pageSizeCached(index: Int): ImageSize.Size? = session.pageSizeCached(index)

    fun evictAll() = cache.evictAll()

    private fun decode(index: Int): Bitmap? {
        if (session.isPdf) {
            val bmp = session.renderPdf(index, targetW) ?: return null
            return if (cropBorders) applyCrop(bmp) else bmp
        }

        val bytes = session.imageBytes(index)
        // ① 只读尺寸
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // ② 算采样率：先满足屏幕预算，再受**单页内存上限**约束
        //    （压测实测：8000×12000 的扫描页在「原图」档会解出 384 MB → 真机必被杀）
        val sample = DecodeSizing.sampleSize(
            bounds.outWidth, bounds.outHeight, targetW, targetH, byteCap
        )
        if (sample > 1 && DecodeSizing.guarded(bounds.outWidth, bounds.outHeight, targetW, targetH, byteCap)) {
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
        return if (cropBorders) applyCrop(bmp) else bmp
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

        /** 裁边检测用的缩略图最长边（越大越准、越慢；256 足够找白边）。 */
        const val CROP_SAMPLE_MAX = 256

        fun maxSize(): Int {
            val heap = Runtime.getRuntime().maxMemory()
            return (heap / 6).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}

/** 书架封面：只解第一页的小图 */
object CoverLoader {
    private val cache = object : LruCache<String, Bitmap>(64) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    // ---------------- 磁盘封面缓存 ----------------
    // 封面以前只在内存里缓存，每次冷启动都要重新打开压缩包解码。
    // 落盘之后：冷启动直接读小图，离线也能秒出封面。

    private fun dir(ctx: android.content.Context): File =
        File(ctx.filesDir, "covers").apply { if (!exists()) mkdirs() }

    private fun fileOf(ctx: android.content.Context, key: String): File {
        val h = java.security.MessageDigest.getInstance("MD5")
            .digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir(ctx), "$h.png")
    }

    fun cached(key: String): Bitmap? = cache.get(key)
    /** 丢掉某本书的内存封面（刮削换了新封面后要让它重新从磁盘读） */
    fun invalidate(key: String) {
        cache.remove(key)
    }

    fun diskCount(ctx: android.content.Context): Int =
        dir(ctx).listFiles()?.count { it.name.endsWith(".png") } ?: 0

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
     * ★ 2026-10-10（钉子）：自动清理的设置写的是"超过 N 天"，
     *   但之前直接调 [clear] 把**所有**封面删了 —— 后果是整个书架的封面重新解码
     *   （慢、耗电），而且源文件夹不在线（网盘/授权被回收）时封面直接消失。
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
     * 直接放一张现成的封面进磁盘缓存。
     * 用在导入场景：与其拿第一页顶替，不如用来源自带的那张封面图。
     * （存成 .png 名字，内容可以是 JPEG，BitmapFactory 按内容识别格式）
     */
    fun putDisk(ctx: android.content.Context, key: String, src: File): Boolean {
        if (!src.exists() || src.length() == 0L) return false
        return runCatching {
            val f = fileOf(ctx, key)
            src.inputStream().use { ins ->
                f.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
            }
            cache.remove(key)
            true
        }.getOrDefault(false)
    }

    /**
     * 找「同目录里的独立封面图」（sidecar cover）。
     *
     * 有些来源会把封面单独放一个文件而不是塞在压缩包里，例如：
     * ```
     * 我的漫画/
     *     cover.jpg        ← 这本的封面
     *     第01話.zip
     * ```
     * 或者单文件旁边放同名图：
     * ```
     * 我的漫画.cbz
     *    我的漫画.jpg      ← 它的封面
     * ```
     * 命中就直接拿来用，比拿第一页顶替准确得多；没命中返回 null，
     * 调用方继续走「第一页兜底」。
     *
     * 判定规则（大小写不敏感）：
     *  - 优先 `cover.*` / `folder.*` / `封面.*`
     *  - 其次与书名同名的图片（`<title>.jpg` 之类）
     *  - 只认常见图片扩展名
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

    fun isCoverImageName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
    }

    @Throws(IOException::class)
    fun load(context: android.content.Context, comic: Comic, sizePx: Int): Bitmap? {
        cache.get(comic.key)?.let { if (!it.isRecycled) return it }

        // 1) 磁盘命中（离线也能出封面）
        val f = fileOf(context, comic.key)
        if (f.exists() && f.length() > 0) {
            val b = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            if (b != null) { cache.put(comic.key, b); return b }
            f.delete()
        }

        // 2) 回源解码，然后落盘
        //
        // 这是**兜底策略**：拿第 0 页当封面。
        // 对 WebDAV / HTTP 目录这类通用来源来说，协议里根本没有「封面」这个字段
        // （RemoteClient.Entry 只有 name/url/isDir/size/modified），所以第一页
        // 已经是能拿到的最好结果 —— 除非用户按 findSidecar() 的约定在旁边放了
        // 一张独立封面图（那条路在导入时就写进缓存了，命中会走上面的 1)。
        // 皮皮猫那类自带 Cover 的来源则在导入时 putDisk() 直接写好，同样走 1)。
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
            cache.put(comic.key, it)
            runCatching {
                java.io.FileOutputStream(f).use { os ->
                    it.compress(Bitmap.CompressFormat.PNG, 90, os)
                }
            }
        }
        return bmp
    }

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
