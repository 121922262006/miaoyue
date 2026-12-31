package com.dsh.comic.novel

import java.io.File

/**
 * 小说内嵌插图存储（R54 / D-01）。
 *
 * 图片落 `cache/<novelId>/img/<章>_<序号>.<扩展名>`：
 * - 「序号」= 该章正文里第几个 `[图片]` 占位（0-based，见 [NovelText.placeholderOffsets]），
 *   解析器按占位出现顺序回调 [ChapterSink.image]，因此某张图缺失 / 格式不支持时不会让后面的图错位；
 * - 与章节文本 / 进度口径完全隔离：原文占位符不动，字数口径（[NovelText.countChars]）本来就不计它；
 * - 删书 / 清理缓存随 `cache/<novelId>` 目录一并删除；
 * - 所有写入失败都吞掉返回 false（插图是增强特性，绝不让导入失败）。
 */
object NovelImages {

    /** 单张插图上限 8 MB（超过多半是扫描大图 / 误识别，跳过省内存） */
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    /** 单章最多保留 60 张插图 */
    const val MAX_IMAGES_PER_CHAPTER = 60

    const val IMG_DIR = "img"

    /** 某本书缓存目录下的插图目录。 */
    fun dir(bookCacheDir: File): File = File(bookCacheDir, IMG_DIR)

    /** 按魔数识别图片类型并返回扩展名（png / jpg / gif / webp / bmp；未知或太短返回 null）。 */
    fun detectExt(b: ByteArray): String? {
        if (b.size < 12) return null
        val png = b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
        val jpg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        val gif = b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == '8'.code.toByte()
        val webp = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() && b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()
        val bmp = b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte()
        return when {
            png -> "png"
            jpg -> "jpg"
            gif -> "gif"
            webp -> "webp"
            bmp -> "bmp"
            else -> null
        }
    }

    /** 是否可作为插图保存（格式可识别且体积不超上限）。 */
    fun isSupported(b: ByteArray): Boolean = b.size <= MAX_IMAGE_BYTES && detectExt(b) != null

    /** 文件命名：`<chapter>_<ordinal>.<ext>`。 */
    fun fileName(chapter: Int, ordinal: Int, ext: String): String = "${chapter}_$ordinal.$ext"

    /**
     * 写一张插图：不合规（体积 / 格式）、序号越界、单章超上限、写盘失败都返回 false。
     */
    fun save(bookCacheDir: File, chapter: Int, ordinal: Int, bytes: ByteArray): Boolean {
        if (chapter < 0 || ordinal !in 0 until MAX_IMAGES_PER_CHAPTER) return false
        val ext = detectExt(bytes) ?: return false
        if (bytes.size > MAX_IMAGE_BYTES) return false
        val dir = dir(bookCacheDir)
        if (!dir.exists() && !dir.mkdirs()) return false
        val target = File(dir, fileName(chapter, ordinal, ext))
        // 覆盖同序号旧图（可能换了扩展名）不占新名额；全新序号超过单章上限才拒绝
        val replacing = dir.listFiles()?.any { it.isFile && it.name.startsWith("${chapter}_$ordinal.") } == true
        if (!replacing && countFor(dir, chapter) >= MAX_IMAGES_PER_CHAPTER) return false
        val tmp = File(dir, "tmp_${chapter}_$ordinal")
        return runCatching {
            tmp.writeBytes(bytes)
            // 同序号旧图（如重解析换了扩展名）先清掉，保证一个序号只有一张图
            val prefix = "${chapter}_$ordinal."
            dir.listFiles()?.forEach { old ->
                if (old.isFile && old.name.startsWith(prefix) && old.name != target.name) old.delete()
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrElse {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun countFor(dir: File, chapter: Int): Int =
        dir.listFiles()?.count { it.isFile && ordinalOf(it.name) >= 0 && chapterOf(it.name) == chapter } ?: 0

    private fun chapterOf(name: String): Int = name.substringBefore('_').toIntOrNull() ?: -1

    /** 文件名里的插图序号（非法名返回 -1）。 */
    fun ordinalOf(name: String): Int {
        val rest = name.substringAfter('_', "")
        return rest.substringBefore('.').toIntOrNull() ?: -1
    }

    /** 某章某序号已存的插图文件（没有返回 null）。 */
    fun fileFor(bookCacheDir: File, chapter: Int, ordinal: Int): File? {
        if (ordinal < 0) return null
        val prefix = "${chapter}_$ordinal."
        return dir(bookCacheDir).listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith(prefix) && it.length() > 0L
        }
    }

    /** 某章 `序号 → 插图文件` 映射（序号升序，空目录返回空 Map）。 */
    fun mapFor(bookCacheDir: File, chapter: Int): Map<Int, File> {
        if (chapter < 0) return emptyMap()
        val files = dir(bookCacheDir).listFiles() ?: return emptyMap()
        val out = java.util.TreeMap<Int, File>()
        for (f in files) {
            if (!f.isFile || f.length() <= 0L) continue
            if (chapterOf(f.name) != chapter) continue
            val ord = ordinalOf(f.name)
            if (ord >= 0 && !out.containsKey(ord)) out[ord] = f
        }
        return out
    }

    /** 某章全部插图（按序号升序）。 */
    fun list(bookCacheDir: File, chapter: Int): List<File> = mapFor(bookCacheDir, chapter).values.toList()
}
