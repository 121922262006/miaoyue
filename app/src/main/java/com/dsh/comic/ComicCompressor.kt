package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 离线副本压缩的 **Android 干活层**：把已经缓存到本地的页重编码成 WebP（见 [ComicCompress] 的判据），
 * 逐页**校验后原子替换**。判定逻辑都在纯逻辑层，这里只管"读—解码—编码—校验—换"。
 *
 * ## 为什么放在手机上做
 * 弱机（4GB / Android 9 那台）**不支持 USB 调试**，电脑压好也没法推进去；
 * 而这些页本来就在手机上，就地压最省事。代价是慢（纯 CPU），所以：
 * - 跑在 [QueueScope] 上（进程级作用域）——**离开这个页面/退到后台也继续**；
 * - **可中断可续跑**：压过的页已经是 WebP，下次自然跳过（[ComicCompress.isWebp] 就是判据）；
 * - 每页失败只跳过这一页，绝不让整批挂掉。
 *
 * ## 安全（这是"用户数据"，不是缓存）
 * 1. 先写 `.tmp`，**校验**（能解码 + 尺寸一致）通过后才 `renameTo` 原子替换；
 * 2. **转完更大就保留原文件**（有些页本来就压得很狠）；
 * 3. 动图一律不动（见 [ComicCompress.Decision.SKIP_GIF]）；
 * 4. 像素数超过 [ComicCompress.MAX_PIXELS] 的巨页让路，不赌它不会 OOM。
 */
object ComicCompressor {

    @Volatile
    private var running = false

    @Volatile
    private var stopRequested = false

    /** 正在压吗（UI 用它把入口改成"停止"）。 */
    fun isRunning(): Boolean = running

    /** 请求停止：当前这一页压完就收手，已压的保留。 */
    fun cancel() {
        stopRequested = true
    }

    /**
     * 开始前的扫描结果（给确认框与预估用）。
     *
     * ⚠ 预估必须**只算压得动的页**：库里常混着动图 GIF（实测某本 89 页全是 4.8 MB 的多帧 GIF，
     * 一律原样保留）和已经压得很狠的页（转完更大 → 退回原字节）。
     * 用"离线副本总体积 × 三成"这种算法会把预估吹大一倍以上。
     */
    data class Scan(
        val pages: Int,
        val bytes: Long,
        val compressiblePages: Int,
        val compressibleBytes: Long,
        val alreadyWebp: Int,
        val gifSkipped: Int,
        val smallSkipped: Int,
    ) {
        val estimatedSaving: Long get() = (compressibleBytes * ComicCompress.ASSUMED_SAVING).toLong()

        /** 用户能看懂的一句话。 */
        fun text(): String = when {
            pages == 0 -> "没有离线副本"
            compressiblePages == 0 -> "${pages} 页里没有可压的（已是 WebP / 动图 / 太小）"
            else -> "可压 $compressiblePages 页（共 ${ComicCompress.mb(compressibleBytes)}），" +
                "预计省 ${ComicCompress.mb(estimatedSaving)}" +
                (if (alreadyWebp + gifSkipped + smallSkipped > 0)
                    "；跳过 ${alreadyWebp + gifSkipped + smallSkipped} 页" else "")
        }
    }

    /** 扫一遍离线副本：有多少页、总体积多少、其中压得动的有多少（只读每页头 16 字节，很快）。 */
    fun scan(ctx: Context): Scan {
        var pages = 0
        var bytes = 0L
        var okPages = 0
        var okBytes = 0L
        var webp = 0
        var gif = 0
        var small = 0
        forEachPage(ctx) { f ->
            val size = f.length()
            pages++
            bytes += size
            when (ComicCompress.decide(size, readHead(f))) {
                ComicCompress.Decision.COMPRESS -> { okPages++; okBytes += size }
                ComicCompress.Decision.SKIP_WEBP -> webp++
                ComicCompress.Decision.SKIP_GIF -> gif++
                ComicCompress.Decision.SKIP_SMALL -> small++
                else -> {}
            }
        }
        return Scan(pages, bytes, okPages, okBytes, webp, gif, small)
    }

    /**
     * 全量压一遍。**阻塞**（调用方放在后台线程/协程里）。
     *
     * @param onProgress 每处理若干页回调一次（done, total, 已省字节）；在**调用线程**上执行
     */
    fun run(ctx: Context, onProgress: (Int, Int, Long) -> Unit = { _, _, _ -> }): ComicCompress.Report {
        if (running) return ComicCompress.Report()          // 防重入
        running = true
        stopRequested = false
        val rep = ComicCompress.Report()
        try {
            val all = ArrayList<Pair<String, File>>()
            forEachPagePair(ctx) { id, f -> all.add(id to f) }
            val total = all.size
            val newBytes = HashMap<String, Long>()          // 每本压完的新体积，最后写回索引
            for ((i, item) in all.withIndex()) {
                if (stopRequested) break
                val (id, f) = item
                val size = f.length()
                val head = readHead(f)
                when (ComicCompress.decide(size, head)) {
                    ComicCompress.Decision.COMPRESS -> {
                        val after = compressPage(f)
                        if (after != null) {
                            rep.pages++
                            rep.before += size
                            rep.after += after
                            newBytes[id] = (newBytes[id] ?: -1L)
                        } else {
                            rep.failed++
                        }
                    }
                    else -> rep.skipped++
                }
                if (i % 8 == 0 || i == total - 1) onProgress(i + 1, total, rep.saved)
            }
            // 索引里的体积要跟着更新，否则缓存页显示的占用是旧数（用户会以为没省）
            for (id in newBytes.keys) {
                val dir = File(ComicCache.dir(ctx), id)
                val sum = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: continue
                ComicCache.updateBytes(ctx, id, sum)
            }
        } catch (t: Throwable) {
            android.util.Log.w("ComicCompress", "压缩中断：${t.message}")
        } finally {
            running = false
            stopRequested = false
        }
        return rep
    }

    // - ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- -----

    private fun forEachPage(ctx: Context, action: (File) -> Unit) =
        forEachPagePair(ctx) { _, f -> action(f) }

    private fun forEachPagePair(ctx: Context, action: (String, File) -> Unit) {
        val root = ComicCache.dir(ctx)
        for (e in ComicCache.list(ctx)) {
            val d = File(root, e.id)
            if (!d.isDirectory) continue
            d.listFiles()?.sortedBy { it.name }?.forEach { f ->
                if (f.isFile && f.name != "ComicInfo.xml") action(e.id, f)
            }
        }
    }

    private fun readHead(f: File): ByteArray = try {
        val buf = ByteArray(16)
        f.inputStream().use { val n = it.read(buf); if (n < buf.size) buf.copyOf(n) else buf }
    } catch (t: Throwable) {
        ByteArray(0)
    }

    /**
     * 压一页。
     * @return 压完的字节数；null = **没压**（调用方按"失败/跳过"计，原文件保持不动）
     */
    private fun compressPage(f: File): Long? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        if (w.toLong() * h.toLong() > ComicCompress.MAX_PIXELS) return null

        val bmp = BitmapFactory.decodeFile(f.path) ?: return null
        val out = try {
            val buf = ByteArrayOutputStream(1 shl 16)
            @Suppress("DEPRECATION")
            val fmt = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY
            else Bitmap.CompressFormat.WEBP
            if (!bmp.compress(fmt, ComicCompress.QUALITY, buf)) return null
            buf.toByteArray()
        } finally {
            bmp.recycle()
        }
        if (out.isEmpty() || out.size >= f.length()) return null      // 变更大（或没编出来）→ 保留原文件

        // 校验：能解码且尺寸一致（防止"编出来是个坏文件"）
        val check = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(out, 0, out.size, check)
        if (check.outWidth != w || check.outHeight != h) return null

        val tmp = File(f.parentFile, f.name + ".tmp")
        return try {
            tmp.writeBytes(out)
            if (tmp.renameTo(f)) out.size.toLong() else null
        } catch (t: Throwable) {
            null
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
