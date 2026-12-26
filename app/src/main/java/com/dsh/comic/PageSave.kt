package com.dsh.comic

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 把当前页保存成图片。
 *
 * 阅读器此前**没有任何"存这一页"的入口**，用户只能截图（还带工具栏）。
 *
 * 落点选择（[decide]）：
 * * Android 10（API 29）及以上：写进系统相册（`MediaStore` 的 `Pictures/喵阅/`）——
 * **不需要任何存储权限**，用户在图库里直接能看到；
 * * 更老的系统：写进应用自己的相册目录（`Android/data/…/Pictures`），也不需要权限。
 * 旧系统写公共相册要 `WRITE_EXTERNAL_STORAGE` 运行时授权，
 * 为了"存一张图"去要整个存储权限不划算，所以宁可选一个用户能找到、又不用授权的落点，
 * 并在提示里说清路径。
 */
object PageSave {

    const val ALBUM = "喵阅"

    enum class Target { MEDIA_STORE, APP_DIR }

    fun decide(sdkInt: Int): Target =
        if (sdkInt >= Build.VERSION_CODES.Q) Target.MEDIA_STORE else Target.APP_DIR

    /** 文件名：书名 + 页码（补零便于排序）；把路径里不安全的字符换掉 */
    fun fileName(bookTitle: String, page: Int, total: Int, ext: String = "jpg"): String {
        // 尾部的非法字符被换成 "_" 后要再剪掉：否则「标题*」这类书名会落成 `标题__01.jpg`，
        // 与 [CbzExport.fileName] 同一套口径；全非法字符的标题退回「漫画」兜底。
        // 截断长度与 CBZ 导出共用 [CbzExport.TITLE_SAFE_MAX]，同书两条路径前缀长短一致。
        val safe = bookTitle
            .replace(Regex("""[\\/:*?"<>|\n\r\t]"""), "_")
            .trim()
            .take(CbzExport.TITLE_SAFE_MAX)
            .trimEnd('_', ' ', '.')
            .ifEmpty { "漫画" }
        val width = total.coerceAtLeast(1).toString().length
        val p = page.toString().padStart(width, '0')
        return "${safe}_$p.$ext"
    }

    fun mimeOf(ext: String): String = when (ext.lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> "image/jpeg"
    }

    /**
     * 按文件头判真实图片格式（返回扩展名）。
     *
     * 阅读器保存的是**原始页字节**（不重新编码），PNG / WebP / GIF 页很常见；
     * 以前一律命名 `.jpg` + `image/jpeg`，MediaStore 记的 MIME 与实际内容不符，
     * 图库/分享时会被按 JPEG 解码而失败或显示异常。认不出的格式退回 `jpg`（旧行为），
     * 保证任何未知字节流仍按原样落盘。
     */
    fun sniffExt(bytes: ByteArray): String {
        fun at(i: Int): Int = if (i in bytes.indices) bytes[i].toInt() and 0xFF else -1
        if (bytes.size >= 3 && at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) return "jpg"
        if (bytes.size >= 8 && at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 &&
            at(4) == 0x0D && at(5) == 0x0A && at(6) == 0x1A && at(7) == 0x0A
        ) return "png"
        if (bytes.size >= 12 && at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50
        ) return "webp"
        if (bytes.size >= 6 && at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x38 &&
            (at(4) == 0x37 || at(4) == 0x39) && at(5) == 0x61
        ) return "gif"
        return "jpg"
    }

    /**
     * 真正落盘。
     *
     * @return 人类可读的落点说明（用于提示）；失败返回 null。
     */
    fun save(ctx: Context, bytes: ByteArray, name: String, mime: String): String? = runCatching {
        when (decide(Build.VERSION.SDK_INT)) {
            Target.MEDIA_STORE -> {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching null
                // 写失败必须删掉刚插入的占位行：留着就是一条永远 IS_PENDING=1 的坏图，
                // 图库里显示成打不开的条目，用户还删不掉。
                var written = false
                try {
                    ctx.contentResolver.openOutputStream(uri)?.use {
                        it.write(bytes)
                        written = true
                    }
                } catch (e: Exception) {
                    android.util.Log.w("PageSave", "写入相册失败: ${e.message}")
                }
                if (!written) {
                    runCatching { ctx.contentResolver.delete(uri, null, null) }
                    return@runCatching null
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                ctx.contentResolver.update(uri, values, null, null)
                "相册/$ALBUM/$name"
            }
            Target.APP_DIR -> {
                val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), ALBUM).apply { mkdirs() }
                val f = File(dir, name)
                f.writeBytes(bytes)
                f.absolutePath
            }
        }
    }.getOrNull()

    /** PDF 页没有原始字节：渲染后压成 JPEG */
    fun bitmapToJpeg(bmp: Bitmap, quality: Int = 90): ByteArray {
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }
}
