package com.dsh.comic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 从「皮皮喵」的外部存储目录导入已缓存的漫画。
 *
 * 背景：皮皮喵默认把缓存放在**私有内部存储**，任何其他 App 都读不到。
 * 但它的「缓存管理 → 外部储存位置 + 迁移数据到外部储存」会把内容搬到
 * `/sdcard/皮皮喵/DownData/`，那是**公共目录**，喵阅 可以读。
 *
 * 目录结构（实测）：
 * ```
 * DownData/<漫画哈希>/
 *     Cover                    封面（JPEG）
 *     <章节哈希>/
 *         .download            清单 JSON：noteName / chapterIndex / chapterName
 *         .content
 *         0 1 2 3 …            每页 JPEG（无扩展名）
 * ```
 *
 * ⚠️ 只做**本地文件的读取与整理**：不联网、不解析任何站点、不涉及抓取规则。
 *    能导入什么，完全取决于用户自己在皮皮喵里已经下载了什么。
 *
 * 导入策略：
 *   - 多章节**合并成一本书**，按 chapterIndex 排序，读起来连贯
 *   - **增量**：已导入的章节原样保留，只追加新章节（靠 .miao.json 记录章节指纹）
 *   - 章节顺序变了（比如中间插了新章）则自动全量重来，保证页码顺序正确
 */
object PpcatImporter {

    val ROOT = File("/sdcard/皮皮喵/DownData")
    private const val MARKER = ".download"
    private const val MANIFEST = ".miao.json"

    data class Chapter(val dir: File, val index: Int, val name: String, val pages: List<File>)

    data class Book(
        val hash: String,
        val title: String,
        val chapters: List<Chapter>,
        val cover: File?
    ) {
        val pageCount: Int get() = chapters.sumOf { it.pages.size }
        val bytes: Long get() = chapters.sumOf { c -> c.pages.sumOf { it.length() } }
        val chapterCount: Int get() = chapters.size
    }

    /**
     * @param freed 调用方在 [cleanSources] 之后回填的「清理源缓存释放的字节」。
     *   由 [ImportController] 回填（`import` 本身不负责清理，拿不到这个数），
     *   默认 0 表示没清理 / 未回填。
     */
    data class Result(
        val entry: ComicCache.Entry?,
        val addedPages: Int,
        val addedChapters: Int,
        val upToDate: Boolean,
        var freed: Long = 0L,
    )

    fun available(): Boolean = ROOT.isDirectory && ROOT.canRead()

    fun rootPath(): String = ROOT.absolutePath

    // ================= 扫描 =================

    fun scan(onProgress: (String) -> Unit = {}): List<Book> {
        if (!available()) return emptyList()
        val out = ArrayList<Book>()
        val comicDirs = DeviceScanner.safeList(ROOT).filter { it.isDirectory }
        for (cd in comicDirs) {
            onProgress("正在读取 ${cd.name.take(8)}…")
            val chapters = ArrayList<Chapter>()
            var title = ""
            var cover: File? = null
            DeviceScanner.safeList(cd).forEach { f ->
                if (f.isFile && f.name == "Cover") { cover = f; return@forEach }
                if (!f.isDirectory) return@forEach
                val marker = File(f, MARKER)
                if (!marker.exists()) return@forEach
                val meta = runCatching { JSONObject(marker.readText()) }.getOrNull() ?: return@forEach
                if (title.isEmpty()) title = meta.optString("noteName")
                val pages = DeviceScanner.safeList(f)
                    .filter { it.isFile && it.name.all { ch -> ch.isDigit() } && it.length() > 0 }
                    .sortedBy { it.name.toIntOrNull() ?: 0 }
                if (pages.isEmpty()) return@forEach          // 还没迁完的章节先跳过
                chapters.add(
                    Chapter(f, meta.optInt("chapterIndex", 0), meta.optString("chapterName"), pages)
                )
            }
            if (chapters.isEmpty()) continue
            if (title.isEmpty()) title = "皮皮喵漫画 ${cd.name.take(6)}"
            out.add(Book(cd.name, title, chapters.sortedBy { it.index }, cover))
        }
        return out.sortedBy { it.title }
    }

    // ================= 状态判断 =================

    private fun originOf(b: Book) = "ppcat://${b.hash}"

    fun idOf(b: Book): String = ComicCache.remoteId(originOf(b))

    fun alreadyImported(ctx: Context, b: Book): Boolean =
        ComicCache.list(ctx).any { it.originUri == originOf(b) }

    /** 已经导入过几章（给界面显示「已导入 3/15 章」用） */
    fun importedChapters(ctx: Context, b: Book): Int {
        val d = File(ComicCache.dir(ctx), idOf(b))
        if (!d.isDirectory) return 0
        return loadManifest(d).size
    }

    private fun loadManifest(dir: File): Map<String, Int> {
        val f = File(dir, MANIFEST)
        if (!f.exists()) return emptyMap()
        val out = LinkedHashMap<String, Int>()
        runCatching {
            val o = JSONObject(f.readText())
            val arr = o.optJSONArray("chapters") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                out[c.optString("hash")] = c.optInt("pages")
            }
        }
        return out
    }

    private fun saveManifest(dir: File, chapters: List<Chapter>) {
        val arr = JSONArray()
        for (c in chapters) {
            arr.put(JSONObject().apply {
                put("hash", c.dir.name)
                put("pages", c.pages.size)
                put("name", c.name)
                put("index", c.index)
            })
        }
        runCatching {
            File(dir, MANIFEST).writeText(JSONObject().put("chapters", arr).toString())
        }
    }

    // ================= 导入 =================

    /**
     * 增量导入。
     * - 已导入的章节指纹与源的前 N 章完全一致 → 只追加后面的新章节
     * - 全部一致 → 直接返回，不做任何复制
     * - 顺序不一致 → 全量重来（保证页码顺序）
     */
    fun import(ctx: Context, b: Book, onProgress: (String) -> Unit): Result {
        val id = idOf(b)
        val target = File(ComicCache.dir(ctx), id)
        val existedBefore = target.isDirectory
        val old = if (existedBefore) loadManifest(target) else emptyMap()

        val pagesBefore = old.values.sum()
        val prefixOk = old.isNotEmpty() && old.size <= b.chapters.size &&
            b.chapters.take(old.size).all { old[it.dir.name] == it.pages.size }

        if (prefixOk && old.size == b.chapters.size && existedBefore) {
            onProgress("${b.title}  已是最新")
            // ★ 2026-10-25：这里原来把 bytes 写死 **0**。后果不是"数字难看"——
            //   重跑一次「从皮皮猫导入」，这本在索引里的体积就被清零，
            //   而缓存页总数、缓存上限、LRU 清理**全部按 Entry.bytes 算**，
            //   等于这本书在存储账上彻底隐形。真机实测：「江口家的純情魅魔」
            //   磁盘占 155.2 MB，索引里是 0，整库差额 167 MB 里它一个人占 155。
            //   早退分支不复制任何文件，但**必须把磁盘实况读回来**。
            val bytes = target.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val e = ComicCache.registerDir(ctx, id, b.title, pagesBefore, bytes, originOf(b))
            return Result(e, 0, 0, true)
        }

        val append = prefixOk && existedBefore
        var n: Int
        if (append) {
            n = pagesBefore
            onProgress("${b.title}  发现 ${b.chapters.size - old.size} 个新章节，只补这些")
        } else {
            if (target.exists()) target.deleteRecursively()
            if (!target.mkdirs()) return Result(null, 0, 0, false)
            n = 0
        }

        val startChapter = if (append) old.size else 0
        var added = 0
        for (ci in startChapter until b.chapters.size) {
            val ch = b.chapters[ci]
            for ((pi, page) in ch.pages.withIndex()) {
                onProgress("正在收进书架  ${b.title}\n${ch.name}  ${pi + 1}/${ch.pages.size}")
                val dst = File(target, String.format("%05d.jpg", n))
                val ok = runCatching {
                    page.inputStream().use { ins ->
                        dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
                    }
                }.isSuccess
                if (!ok) {
                    dst.delete()
                    if (!append) target.deleteRecursively()
                    return Result(null, added, ci - startChapter, false)
                }
                n++
                added++
            }
        }

        saveManifest(target, b.chapters)
        val bytes = target.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        onProgress("正在登记  ${b.title}")
        val e = ComicCache.registerDir(ctx, id, b.title, n, bytes, originOf(b))
        // 封面优先用皮皮猫自带那张 Cover，而不是拿第一页顶替
        if (e != null) {
            val key = ComicCache.toComic(ctx, e).key
            runCatching {
                b.cover?.let { c -> CoverLoader.putDisk(ctx, key, c, CoverLoader.BANNER_COVER_SIZE) }
            }
        }
        return Result(e, added, b.chapters.size - startChapter, false)
    }

    // ================= 导入后清理源 =================

    /**
     * 删掉已经成功导入的章节在皮皮喵那边的数据（页面 + 清单），省一半空间。
     * 只删这一本里、且已经被喵阅收下的章节；没导成功的原样保留。
     * @return 释放的字节数
     */
    fun cleanSources(ctx: Context, b: Book, onProgress: (String) -> Unit): Long {
        val id = idOf(b)
        val imported = loadManifest(File(ComicCache.dir(ctx), id))
        if (imported.isEmpty()) return 0
        var freed = 0L
        for (ch in b.chapters) {
            if (imported[ch.dir.name] != ch.pages.size) continue   // 没导过或页数对不上，不动它
            onProgress("正在清理源缓存  ${b.title}\n${ch.name}")
            ch.pages.forEach { freed += it.length(); it.delete() }
            val marker = File(ch.dir, MARKER)
            val content = File(ch.dir, ".content")
            freed += marker.length() + content.length()
            marker.delete(); content.delete()
            runCatching { if (ch.dir.listFiles()?.isEmpty() != false) ch.dir.delete() }
        }
        // 整本的章节都清掉了，就连封面和父目录一起收走
        if (b.chapters.all { !it.dir.exists() }) {
            b.cover?.let { freed += it.length(); it.delete() }
            runCatching { b.chapters.firstOrNull()?.dir?.parentFile?.delete() }
        }
        return freed
    }

    fun remove(ctx: Context, b: Book) {
        ComicCache.remove(ctx, idOf(b))
    }
}
