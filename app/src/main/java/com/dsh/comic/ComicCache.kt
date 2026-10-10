package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 漫画离线缓存：把用户书架里的漫画**复制进应用私有目录**，从此不依赖原文件夹。
 *
 * 为什么需要：
 *   书架原本直接读用户选的 SAF 目录（content://）。如果那个目录在网盘 / NAS 上、
 *   或者授权被系统回收，离线就打不开了。复制到 filesDir/comics/ 之后，
 *   漫画真正落在本机，断网、拔卡、撤销授权都能读。
 */
object ComicCache {

    private const val INDEX = "index.json"

    data class Entry(
        val id: String,
        val title: String,
        val kind: String,          // ZIP / PDF / FOLDER
        val pageCount: Int,
        val bytes: Long,
        val isDir: Boolean,
        val addedAt: Long,
        /** 原始 content:// 地址，用来和"扫描到的书架条目"对上号 */
        val originUri: String,
        /** ComicInfo.xml 里的作者（没写就是空） */
        val author: String = "",
        /** ComicInfo.xml 里的系列名（没写就是空） */
        val series: String = "",
        /** 首图感知哈希（16 位十六进制）；空 = 还没算过。重复书检测用它 */
        val dhash: String = ""
    )

    fun dir(ctx: Context): File = File(ctx.filesDir, "comics").apply { if (!exists()) mkdirs() }
    private fun indexFile(ctx: Context) = File(dir(ctx), INDEX)

    fun idOf(comic: Comic): String =
        MessageDigest.getInstance("MD5").digest(comic.uri.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }

    // ---------------- 索引 ----------------

    fun list(ctx: Context): List<Entry> {
        val f = indexFile(ctx)
        if (!f.exists()) return emptyList()
        val out = ArrayList<Entry>()
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Entry(
                        o.getString("id"), o.getString("title"), o.getString("kind"),
                        o.optInt("pageCount"), o.optLong("bytes"), o.optBoolean("isDir"),
                        o.optLong("addedAt"), o.optString("originUri"),
                        o.optString("author"), o.optString("series"), o.optString("dhash")
                    )
                )
            }
        }
        return out
    }

    /** 更新某条的元数据字段（作者/系列/首图哈希），其它条目原样保留。 */
    @Synchronized
    fun updateMeta(
        ctx: Context,
        id: String,
        author: String? = null,
        series: String? = null,
        dhash: String? = null,
    ) {
        val cur = list(ctx)
        if (cur.none { it.id == id }) return
        saveIndex(
            ctx,
            cur.map {
                if (it.id != id) it
                else it.copy(
                    author = author ?: it.author,
                    series = series ?: it.series,
                    dhash = dhash ?: it.dhash,
                )
            }
        )
    }

    /**
     * 更新某条的**体积**（离线副本压缩之后要用）。
     *
     * 为什么必须更新：缓存页显示的"已下载到本地 N 本 · X"是索引里 `bytes` 求和，
     * 页面被压小之后不改索引，用户会看到"明明压了、占用却没变"，以为功能没生效。
     */
    @Synchronized
    fun updateBytes(ctx: Context, id: String, bytes: Long) {
        val cur = list(ctx)
        if (cur.none { it.id == id }) return
        saveIndex(ctx, cur.map { if (it.id == id) it.copy(bytes = bytes) else it })
    }

    /**
     * 整体替换索引（备份恢复用）。
     *
     * 与逐条 register* 的区别：这里是「快照覆盖」语义，调用方负责过滤掉文件已不存在的条目。
     */
    @Synchronized
    fun replaceIndex(ctx: Context, list: List<Entry>) {
        saveIndex(ctx, list)
    }

    @Synchronized
    private fun saveIndex(ctx: Context, list: List<Entry>) {
        val arr = JSONArray()
        for (e in list) {
            arr.put(JSONObject().apply {
                put("id", e.id); put("title", e.title); put("kind", e.kind)
                put("pageCount", e.pageCount); put("bytes", e.bytes)
                put("isDir", e.isDir); put("addedAt", e.addedAt)
                put("originUri", e.originUri)
                // 元数据/哈希按需写：没有就不写，索引文件不会因为空字段膨胀
                if (e.author.isNotEmpty()) put("author", e.author)
                if (e.series.isNotEmpty()) put("series", e.series)
                if (e.dhash.isNotEmpty()) put("dhash", e.dhash)
            })
        }
        AtomicWrite.write(indexFile(ctx), arr.toString())
    }

    /** 是否存在这个漫画的离线副本 */
    fun contains(ctx: Context, comic: Comic): Boolean =
        list(ctx).any { it.id == idOf(comic) }

    /** 离线副本对应的实际文件/目录 */
    fun localFile(ctx: Context, e: Entry): File =
        if (e.isDir) File(dir(ctx), e.id) else File(dir(ctx), e.id + extOf(e.kind))

    private fun extOf(kind: String) = when (kind) {
        "PDF" -> ".pdf"
        "ZIP" -> ".cbz"
        else -> ".bin"
    }

    /** 把离线副本还原成可阅读的 Comic（uri 为 file://） */
    fun toComic(ctx: Context, e: Entry): Comic {
        val f = localFile(ctx, e)
        val kind = runCatching { Comic.Kind.valueOf(e.kind) }.getOrDefault(Comic.Kind.ZIP)
        return Comic(Uri.fromFile(f), e.title, kind, e.pageCount, e.bytes)
    }

    fun comics(ctx: Context): List<Comic> = list(ctx).map { toComic(ctx, it) }

    /** 找到某本漫画对应的离线副本条目（扫描来的 / 仅缓存存在的 都能对上） */
    fun entryFor(ctx: Context, comic: Comic): Entry? =
        list(ctx).firstOrNull {
            it.originUri == comic.uri.toString() || Uri.fromFile(localFile(ctx, it)) == comic.uri
        }

    /**
     * 「换源」用：把离线副本原来指向的来源地址改成新的。
     * 漫画换位置后副本仍然有效，只是要记到新地址上，
     * 这样书架上显示成「已缓存」的正常条目，而不是孤立的一本。
     */
    @Synchronized
    fun relink(ctx: Context, oldOrigin: String, newOrigin: String): Boolean {
        if (oldOrigin == newOrigin) return false
        val list = list(ctx).toMutableList()
        val idx = list.indexOfFirst { it.originUri == oldOrigin }
        if (idx < 0) return false
        if (list.any { it.originUri == newOrigin }) return false   // 新地址已有副本，不重复
        list[idx] = list[idx].copy(originUri = newOrigin)
        saveIndex(ctx, list)
        return true
    }

    fun bytes(ctx: Context): Long = list(ctx).sumOf { it.bytes }

    // ---------------- 离线缓存上限（P1 补充） ----------------

    /** 把索引条目转成"清理候选"（带上各自的最后打开时间，供 LRU 排序） */
    fun trimItems(ctx: Context): List<CacheTrim.Item> = list(ctx).map { e ->
        CacheTrim.Item(
            key = e.id,
            title = e.title,
            bytes = e.bytes,
            addedAt = e.addedAt,
            // openedAt 是按"书 key"存的（不是副本 id）：这里用两条可能的 key 取较新的那个
            openedAt = maxOf(Prefs.openedAt(ctx, e.id), Prefs.openedAt(ctx, e.originUri)),
        )
    }

    /** 按 [CacheTrim.Plan] 真删；返回实际释放的字节 */
    @Synchronized
    fun applyTrim(ctx: Context, keys: Collection<String>): Long {
        var freed = 0L
        for (k in keys) {
            val e = list(ctx).firstOrNull { it.id == k } ?: continue
            freed += e.bytes
            remove(ctx, k)
        }
        return freed
    }

    fun count(ctx: Context): Int = list(ctx).size

    // ---------------- 复制 ----------------

    /**
     * 把一本漫画复制到私有目录。在 IO 线程调用。
     * @return 成功返回新 Entry，失败返回 null
     */
    @Synchronized
    fun import(ctx: Context, comic: Comic): Entry? {
        val id = idOf(comic)
        if (list(ctx).any { it.id == id }) return list(ctx).first { it.id == id }

        return runCatching {
            when (comic.kind) {
                Comic.Kind.FOLDER -> copyFolder(ctx, comic, id)
                else -> copyFile(ctx, comic, id)
            }
        }.getOrNull()?.also {
            copySidecarCover(ctx, comic, it)
            // 顺手补元数据（ComicInfo 的作者/系列）+ 首图指纹（重复书检测用）
            // 放在导入路径里，是为了让「从文件管理器打开」「扫描导入」「换源」都自动受益
            ComicMeta.enrichCache(ctx, it.id, comic)
        }
    }

    /**
     * 顺手把来源旁边那张独立封面图（`cover.jpg` / 与书名同名的图）收进封面缓存。
     * 没有就算了 —— 加载时会自然回落到「第一页当封面」。
     * 失败不能影响导入本身，所以整段包在 runCatching 里。
     */
    private fun copySidecarCover(ctx: Context, comic: Comic, e: Entry) {
        runCatching {
            val src: File = when (comic.kind) {
                // 文件夹：封面就是文件夹里那张独立的图
                Comic.Kind.FOLDER -> DocumentFile.fromTreeUri(ctx, comic.uri)
                    ?.let { findSidecarInTree(ctx, it, comic.title) }
                // 单文件：封面是它隔壁的兄弟文件
                else -> comic.uri.path?.let { p ->
                    CoverLoader.findSidecar(File(p).parentFile, comic.title)
                }
            } ?: return@runCatching
            try {
                CoverLoader.putDisk(ctx, e.id, src)
            } finally {
                // SAF 那条路会先落到 cacheDir 的临时文件，用完即删
                if (src.parentFile == ctx.cacheDir) src.delete()
            }
        }
    }

    /** 在 SAF 目录树里找封面图，规则同 CoverLoader.findSidecar（但没有 File 可用） */
    private fun findSidecarInTree(
        ctx: Context, tree: DocumentFile, title: String
    ): File? {
        val imgs = runCatching { tree.listFiles() }.getOrNull()
            ?.filter { it.isFile && CoverLoader.isCoverImageName(it.name ?: "") }
            ?: return null
        val pick = imgs.firstOrNull {
            val s = (it.name ?: "").substringBeforeLast('.').lowercase()
            s == "cover" || s == "folder" || s == "封面"
        } ?: imgs.firstOrNull {
            (it.name ?: "").substringBeforeLast('.').equals(title.trim(), ignoreCase = true)
        } ?: return null
        // SAF 的图不能直接当 File 传给 putDisk，先落一个临时文件
        val tmp = File(ctx.cacheDir, "sidecar_" + System.nanoTime())
        return try {
            openSource(ctx, pick.uri)?.use { ins ->
                tmp.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
            } ?: return null
            tmp
        } catch (ex: Exception) {
            tmp.delete(); null
        }
    }

    private fun copyFile(ctx: Context, comic: Comic, id: String): Entry? {
        val dst = File(dir(ctx), id + extOf(comic.kind.name))
        openSource(ctx, comic.uri)?.use { ins ->
            dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
        } ?: return null
        val e = Entry(id, comic.title, comic.kind.name, pagesOf(ctx, comic, dst), dst.length(), false,
            System.currentTimeMillis(), comic.uri.toString())
        saveIndex(ctx, list(ctx) + e)
        return e
    }

    /**
     * 复制完成后确定"到底多少页"。
     *
     * ★ 2026-10-10（钉子）：走「用别的 App 打开 → 收进喵阅」这条路径时，调用方还没打开过这个包，
     * `comic.pageCount` 是 **0**；照抄就会让索引里永久留着 0 页 ——
     * 书架与详情显示不准、"继续阅读"没有总数、跨设备同步上报的 total 也是 0。
     * 文件夹导入（[copyFolder]）与扫描导入本来就是自己数的，这里补齐。
     */
    private fun pagesOf(ctx: Context, comic: Comic, dst: File): Int {
        if (comic.pageCount > 0) return comic.pageCount
        return runCatching {
            ComicSession.open(
                ctx,
                Comic(Uri.fromFile(dst), comic.title, comic.kind, 0, dst.length())
            ).use { it.pageCount }
        }.getOrDefault(0)
    }

    /**
     * 打开来源流。不能只依赖 contentResolver：
     *  - 有些设备/授权状态下 openInputStream 对 file:// 会返回 null 而不是抛异常
     *  - 反过来 content:// 又必须走 resolver
     * 所以两条路都试一遍。
     */
    fun openSource(ctx: Context, uri: Uri): java.io.InputStream? {
        runCatching { ctx.contentResolver.openInputStream(uri) }.getOrNull()?.let { return it }
        if (uri.scheme == "file") {
            val p = uri.path ?: return null
            runCatching { java.io.FileInputStream(File(p)) }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun copyFolder(ctx: Context, comic: Comic, id: String): Entry? {
        val src = DocumentFile.fromTreeUri(ctx, comic.uri) ?: return null
        val target = File(dir(ctx), id).apply { mkdirs() }
        var n = 0
        var total = 0L
        for (f in runCatching { src.listFiles() }.getOrNull() ?: emptyArray()) {
            if (f.isDirectory) continue
            val name = f.name ?: continue
            if (!ZipArchive.isImage(name)) continue
            val dst = File(target, name)
            openSource(ctx, f.uri)?.use { ins ->
                dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
            } ?: continue
            n++
            total += dst.length()
        }
        if (n == 0) { target.deleteRecursively(); return null }
        val e = Entry(id, comic.title, Comic.Kind.FOLDER.name, n, total, true,
            System.currentTimeMillis(), comic.uri.toString())
        saveIndex(ctx, list(ctx) + e)
        return e
    }

    // ---------------- 远程来源 ----------------

    /** 远程下载的落点：id 由远程地址算出，保证同一本书重复下载不会堆副本 */
    fun remoteId(originUrl: String): String =
        MessageDigest.getInstance("MD5").digest(originUrl.toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun remoteTarget(ctx: Context, originUrl: String, kind: Comic.Kind): File =
        File(dir(ctx), remoteId(originUrl) + extOf(kind.name))

    fun hasRemote(ctx: Context, originUrl: String): Boolean =
        list(ctx).any { it.originUri == originUrl }

    /** 下载完成后登记到索引，书架就会把它当成"已缓存的一本"列出来 */
    @Synchronized
    fun registerRemote(
        ctx: Context, title: String, kind: Comic.Kind, originUrl: String,
        bytes: Long, pageCount: Int
    ): Entry? {
        val f = remoteTarget(ctx, originUrl, kind)
        if (!f.exists() || f.length() == 0L) return null
        val id = remoteId(originUrl)
        val list = list(ctx).toMutableList()
        list.removeAll { it.id == id }
        val e = Entry(id, title, kind.name, pageCount, bytes, false, System.currentTimeMillis(), originUrl)
        list.add(e)
        saveIndex(ctx, list)
        return e
    }

    // ---------------- 目录型副本（整章图片已复制进 filesDir/comics/<id>/）----------------

    /** 给已经填好内容的目录登记索引，书架就会把它当成「已收进喵阅」的一本 */
    @Synchronized
    fun registerDir(
        ctx: Context, id: String, title: String, pageCount: Int, bytes: Long, origin: String
    ): Entry? {
        val d = File(dir(ctx), id)
        if (!d.isDirectory) return null
        val n = d.listFiles()?.count { it.isFile } ?: 0
        if (n == 0) return null
        val list = list(ctx).toMutableList()
        list.removeAll { it.id == id }
        val e = Entry(
            id, title, Comic.Kind.FOLDER.name, if (pageCount > 0) pageCount else n,
            bytes, true, System.currentTimeMillis(), origin
        )
        list.add(e)
        saveIndex(ctx, list)
        return e
    }

    // ---------------- 按文件路径导入（迅雷下载 / SD 卡 / 任意目录）----------------

    /**
     * 从本地路径导入。与 import() 的区别是不依赖 SAF 的 content://，
     * 直接按 File 读，覆盖迅雷下载目录、外插 SD 卡这类场景。
     */
    @Synchronized
    fun importLocal(
        ctx: Context,
        f: DeviceScanner.Found,
        onProgress: (String) -> Unit = {}
    ): Entry? {
        val id = remoteId(f.origin)
        return runCatching {
            when (f.kind) {
                Comic.Kind.FOLDER -> {
                    val target = File(dir(ctx), id)
                    if (target.exists()) target.deleteRecursively()
                    if (!target.mkdirs()) return@runCatching null
                    var n = 0
                    var total = 0L
                    val imgs = DeviceScanner.safeList(f.file)
                        .filter { it.isFile && ZipArchive.isImage(it.name) }
                        .sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
                    if (imgs.isEmpty()) return@runCatching null
                    for ((i, img) in imgs.withIndex()) {
                        onProgress("${f.title}  ${i + 1}/${imgs.size}")
                        val dst = File(target, String.format("%05d.jpg", i))
                        img.inputStream().use { ins ->
                            dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
                        }
                        n++; total += dst.length()
                    }
                    registerDir(ctx, id, f.title, n, total, f.origin)
                }
                else -> {
                    val dst = File(dir(ctx), id + extOf(f.kind.name))
                    onProgress(f.title)
                    f.file.inputStream().use { ins ->
                        dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
                    }
                    val list = list(ctx).toMutableList()
                    list.removeAll { it.id == id }
                    val e = Entry(id, f.title, f.kind.name, f.pageCount, dst.length(), false,
                        System.currentTimeMillis(), f.origin)
                    list.add(e)
                    saveIndex(ctx, list)
                    e
                }
            }
        }.getOrNull()
    }

    // ---------------- 删除 ----------------

    @Synchronized
    fun remove(ctx: Context, id: String) {
        val list = list(ctx)
        val e = list.firstOrNull { it.id == id } ?: return
        runCatching {
            if (e.isDir) File(dir(ctx), e.id).deleteRecursively()
            else localFile(ctx, e).delete()
        }
        saveIndex(ctx, list.filter { it.id != id })
    }

    @Synchronized
    fun clear(ctx: Context): Long {
        var freed = 0L
        list(ctx).forEach { e ->
            freed += runCatching {
                if (e.isDir) {
                    val d = File(dir(ctx), e.id)
                    val s = d.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
                    d.deleteRecursively(); s
                } else {
                    val f = localFile(ctx, e)
                    val s = f.length(); f.delete(); s
                }
            }.getOrDefault(0L)
        }
        saveIndex(ctx, emptyList())
        return freed
    }
}
