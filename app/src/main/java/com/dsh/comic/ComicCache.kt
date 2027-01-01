package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.dsh.comic.tasks.TranslateQueue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 漫画离线缓存：把用户书架里的漫画**复制进应用私有目录**，从此不依赖原文件夹。
 *
 * 为什么需要：
 * 书架原本直接读用户选的 SAF 目录（content://）。如果那个目录在网盘 / NAS 上、
 * 或者授权被系统回收，离线就打不开了。复制到 filesDir/comics/ 之后，
 * 漫画真正落在本机，断网、拔卡、撤销授权都能读。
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
        val dhash: String = "",
        /**
         * **引用模式的原始目录绝对路径**（空 = 普通离线副本）。
         *
         * 为什么要有这个：本机导入原来是「逐张复制进私有目录」，
         * 用户 `/sdcard/本子` 有 **84 GB / 10.8 万张图 / 1375 个书目录**，手机只剩 22 GB，
         * 复制必然爆盘 —— 用户看到的现象就是「扫到了但收不进去」。
         *
         * 改成引用后：书架只存路径，`localFile` 直接返回原目录，
         * 阅读器本来就支持 `file://` 目录就地读页（离线副本走的就是这条路），
         * 所以**不需要复制、不占额外空间、导入是秒级**。
         * 代价：原文件被删/移动后条目失效，需要提示用户重新定位。
         */
        val refPath: String = "",
        /**
         * **所属书的书名**（只对在线章节缓存有意义；空 = 不知道 / 老条目）。
         *
         * 为什么要有它（真机复现）：在线章的标题是
         * `SourceEngine.titleOf(书名, 章名)` = 「书名 · 章名」，而「清除本书译文」
         * 只有书级 key（`源id|书名`），只能拿标题去猜哪些章属于这本书。
         *
         * 猜法是「标题等于书名，或以「书名 · 」开头」—— 遇到
         * 《本地测试漫画》与《本地测试漫画 · 番外》这种**书名互为前缀**的组合就误判：
         * 清 A 会把 B 的译文（含手动改过的）一起删掉。真机实测确认。
         *
         * 现在缓存章节时把书名一起记下来，反解时优先**精确比对书名**；
         * 老条目没有这个字段，才回退到标题前缀猜法。
         */
        val bookTitle: String = ""
    )

    fun dir(ctx: Context): File = dirFor(ctx, Prefs.cacheRootMode(ctx))
    private fun dirFor(ctx: Context, mode: Int): File {
        val base = if (mode == 1) (ctx.getExternalFilesDir(null) ?: ctx.filesDir) else ctx.filesDir
        return File(base, "comics").apply { if (!exists()) mkdirs() }
    }
    /** R86 / A-11：把当前缓存目录迁移到目标存储档位（复制 → 逐本校验 → 切换偏好 → 清理旧目录）。 */
    fun migrateRoot(ctx: Context, toExternal: Boolean): CacheMigration.Result {
        val fromMode = Prefs.cacheRootMode(ctx)
        val toMode = if (toExternal) 1 else 0
        if (fromMode == toMode) return CacheMigration.Result(true, CacheMigration.Phase.DONE)
        val source = File(if (fromMode == 1) (ctx.getExternalFilesDir(null) ?: ctx.filesDir) else ctx.filesDir, "comics")
        val target = File(if (toMode == 1) (ctx.getExternalFilesDir(null) ?: ctx.filesDir) else ctx.filesDir, "comics")
        val r = CacheMigration.migrate(source, target, cleanSource = false)
        if (!r.ok) return r
        Prefs.setCacheRootMode(ctx, toMode)
        val cleaned = runCatching { if (source.exists() && source.canonicalPath != target.canonicalPath) source.deleteRecursively() else true }.getOrDefault(false)
        return if (cleaned) r else r.copy(error = "旧目录可手动清理")
    }
    private fun indexFile(ctx: Context) = File(dir(ctx), INDEX)

    fun idOf(comic: Comic): String = Hex.md5(comic.uri.toString())

    // - ----- ----- ----- 索引 - ----- ----- -----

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
                        o.optString("author"), o.optString("series"), o.optString("dhash"),
                        // refPath 必须读回来：引用式条目（皮皮喵零拷贝引用 / 本机扫描目录引用）
                        // 不复制文件，localFile()/isRef()/keyOfEntry() 全指着它；漏读会退化成本地副本、
                        // 指向从未创建过的私有目录 → 书架显示 0 B、点开失败，且下一次写索引把 refPath 抹掉。
                        refPath = o.optString("refPath"),
                        bookTitle = o.optString("bookTitle")
                    )
                )
            }
        }
        return out
    }

    /** 更新某条的元数据字段（作者/系列/首图哈希/标题），其它条目原样保留。 */
    @Synchronized
    fun updateMeta(
        ctx: Context,
        id: String,
        author: String? = null,
        series: String? = null,
        dhash: String? = null,
        title: String? = null,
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
                    title = title ?: it.title,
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
                // refPath 必须落盘：漏写会让引用式条目在每次索引重写（updateMeta/updateBytes/导入/恢复）后
                // 变回空串 —— 书架上书还在、点开必然失败；isRef() 变 false 还会被报成「文件已丢失」。
                if (e.refPath.isNotEmpty()) put("refPath", e.refPath)
                if (e.bookTitle.isNotEmpty()) put("bookTitle", e.bookTitle)
            })
        }
        AtomicWrite.write(indexFile(ctx), arr.toString())
    }

    /** 是否存在这个漫画的离线副本 */
    fun contains(ctx: Context, comic: Comic): Boolean =
        list(ctx).any { it.id == idOf(comic) }

    /** 离线副本对应的实际文件/目录；引用模式直接指向用户原来的目录 */
    fun localFile(ctx: Context, e: Entry): File =
        if (e.refPath.isNotEmpty()) File(e.refPath)
        else if (e.isDir) File(dir(ctx), e.id) else File(dir(ctx), e.id + extOf(e.kind))

    /** 引用模式：不占应用私有空间，所以缓存页/清理都当它不存在 */
    fun isRef(e: Entry): Boolean = e.refPath.isNotEmpty()

    private fun extOf(kind: String) = when (kind) {
        "PDF" -> ".pdf"
        "ZIP" -> ".cbz"
        else -> ".bin"
    }

    /**
     * 文件/目录的**真实**占用（字节）。只走 stat，不读内容。
     *
     * 为什么要自己算一遍：索引里的 `bytes` 是**写入那一刻**记下的快照，
     * 只要有一条写错了，缓存页总数、缓存上限判定、LRU 清理就全都跟着错——
     * 而用户看到的是「明明占着 155 MB、界面写 0 B」这种没法解释的账。
     */
    private fun sizeOf(f: File): Long =
        if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        else if (f.exists()) f.length() else 0L

    /**
     * 存量自愈：把 `bytes <= 0` 但文件还在的条目按磁盘重算一次。
     *
     * 真机抓到一条「江口家的純情魅魔」——`bytes = 0`，磁盘 155 MB。
     * 根因在导入侧「已是最新」早退分支（已修），但**已经写坏的索引不会自己好**：
     * 用户不重导一次，这本书在缓存页永远是 0 B，且不计入缓存上限（等于隐形占位）。
     * 进缓存页时顺手修一遍，代价只是对少数几条走 stat。
     *
     * @return 修好的条数
     */
    /**
     * 【崩溃修复】对账/自愈专用锁。
     *
     * 原来这两个方法都标 `@Synchronized`（= 锁住整个 `ComicCache` 对象），而方法体里
     * 的 `sizeOf` 是逐页 `walkTopDown` 的慢 IO。后台对账一旦碰上 486 本 / 60 G 的大库，
     * 会把对象锁占住几分钟，主线程所有 `@Synchronized` 缓存操作（add / remove /
     * updateBytes…）全部排队 → ANR → 进程被杀。改用**独立的对账锁**串行化这两个
     * 方法，慢 IO 期间不再阻塞主线程的其它缓存操作；写索引仍由 `saveIndex` 自己的
     * 对象锁保护。
     */
    private val auditLock = Any()

    fun repairZeroBytes(ctx: Context): Int = synchronized(auditLock) {
        val cur = list(ctx)
        if (cur.none { it.bytes <= 0L }) return@synchronized 0
        val fixes = HashMap<String, Long>()
        for (e in cur) {
            if (e.bytes > 0L) continue
            // ⚠ 引用条目 bytes 恒为 0 是**正确的**（不占私有空间），
            // 而且 sizeOf(原目录) 会把用户那 84 GB 记到缓存头上 —— 必须跳过。
            if (isRef(e)) continue
            val real = sizeOf(localFile(ctx, e))
            if (real <= 0L) continue
            fixes[e.id] = real
        }
        if (fixes.isEmpty()) return@synchronized 0
        applyByteFixes(ctx, fixes)
    }

    /**
     * 把对账算出的「id → 正确字节数」写回索引（v0.13.466）。
     *
     * 为什么单独抽出来、且在对象锁内**重读索引**再改：对账（[repairZeroBytes] / [verifyBytes]）
     * 要逐条 stat / walkTopDown，慢 IO 不能在对象锁里做（会 ANR，见 [auditLock] 的说明），
     * 所以它在 `auditLock` 下算完 fixes 再回写。但「读全表 → 改 → 写全表」若拿的是算 fixes
     * 时那份旧快照，期间用户删掉的条目会被原样写回（复活）、新导入的条目会被抹掉。
     * 这里在对象锁内重新读一遍索引，只按 id 改 bytes，其余条目以磁盘最新为准。
     */
    @Synchronized
    internal fun applyByteFixes(ctx: Context, fixes: Map<String, Long>): Int {
        if (fixes.isEmpty()) return 0
        val cur = list(ctx)
        var fixed = 0
        val next = cur.map { e ->
            val b = fixes[e.id]
            if (b != null && b != e.bytes) {
                fixed++
                e.copy(bytes = b)
            } else e
        }
        if (fixed > 0) saveIndex(ctx, next)
        return fixed
    }

    /**
     * 宽口径对账：**逐条**把 `bytes` 和磁盘实况比一遍，偏差超过 [tolerance] 才回写。
     *
     * （A4）：[repairZeroBytes] 只治 `bytes == 0` 这一种病，但根因是
     * **`bytes` 天生就是「写入那一刻的快照」**，不是实时值。任何一条改动了副本体积
     * 却没回写 `updateBytes` 的路径（压缩 `ComicCompress`、离线预增强
     * `OfflineEnhanceStore`、以后新写的）都会留下**非零但错**的账 —— 这种更难发现，
     * 因为它看起来"有数"。
     *
     * 为什么不改成"每次现算"：缓存页主线程 `walkTopDown` 51 个目录会明显卡顿。
     * 所以这里是**后台 + 节流**调用（见 [StorageAudit]），发现偏差才重建页面。
     *
     * 边界：
     * - 文件/目录**不存在**的条目一律不动 —— 那是「书架体检」的活，
     * 在这里乱填只会把一个错数换成另一个错数；
     * - `real <= 0`（空目录/0 字节文件）不动，避免把正常的空壳写成 0；
     * - 判据用**相对偏差**：`abs(real - bytes) > bytes * tolerance`。
     * 小文件几 KB 的块对齐差异不会被当成失真（`du` 与 `length` 本来就有出入）。
     *
     * @param tolerance 相对容差，默认 5%
     * @param only 只对账这些 id（null = 全部）。私密库用它只处理可见副本。
     * @return 实际回写的条数（0 = 账是准的）
     */
    fun verifyBytes(
        ctx: Context,
        tolerance: Double = 0.05,
        only: Collection<String>? = null,
    ): Int = synchronized(auditLock) {
        val cur = list(ctx)
        if (cur.isEmpty()) return@synchronized 0
        val tol = if (tolerance.isNaN() || tolerance < 0.0) 0.05 else tolerance
        val fixes = HashMap<String, Long>()
        for (e in cur) {
            if (only != null && e.id !in only) continue
            val f = localFile(ctx, e)
            if (!f.exists()) continue
            val real = sizeOf(f)
            if (real <= 0L) continue
            val off = if (e.bytes <= 0L) Double.MAX_VALUE
            else kotlin.math.abs(real - e.bytes).toDouble() / e.bytes.toDouble()
            if (off <= tol) continue
            fixes[e.id] = real
        }
        if (fixes.isEmpty()) return@synchronized 0
        applyByteFixes(ctx, fixes)
    }

    /** 孤儿副本：磁盘上有、索引里没有的东西（中断的导入/下载、旧版本残留） */
    data class Orphan(val file: File, val bytes: Long) {
        val name: String get() = file.name
    }

    /**
     * 找**孤儿副本** —— [missingFiles] 的反方向。
     *
     * [missingFiles] 管「索引里有、文件没了」（点开会失败）；
     * 这里管「文件还在、索引没了」：这些字节永远算不进缓存页的总数，
     * 「清空全部离线副本」也删不到它们，等于**永久泄漏**。
     * 真机实测：一个 3.0 MB 的目录 + 一个 39 KB 的 cbz + 一个 97 KB 的
     * `index.json.bak_*` 旧备份，从 10-09 一直躺到 10-20 都没人发现。
     *
     * 两道护栏（都会让"正在写"的目录看起来**不像**孤儿）：
     * 1. `DownloadQueue` 里还挂着这个 comicKey → 跳过（下载中的目录）；
     * 2. 最近 [minAgeMs] 内被改动过 → 跳过（导入/压缩正在写）。
     *
     * @param minAgeMs 只把「静置超过这么久」的项当孤儿，默认 10 分钟
     */
    fun orphans(ctx: Context, minAgeMs: Long = 10 * 60 * 1000L): List<Orphan> {
        val d = dir(ctx)
        val keep = HashSet<String>()
        keep.add(INDEX)
        for (e in list(ctx)) keep.add(localFile(ctx, e).name)
        val inflight = runCatching {
            DownloadQueue.snapshot().map { it.comicKey }.filter { it.isNotEmpty() }.toSet()
        }.getOrDefault(emptySet())
        val now = System.currentTimeMillis()
        return (d.listFiles() ?: return emptyList())
            .filter { it.name !in keep }
            .filter { it.name !in inflight && it.name.substringBeforeLast('.') !in inflight }
            .filter { now - it.lastModified() > minAgeMs }
            .map { Orphan(it, sizeOf(it)) }
            .filter { it.bytes > 0L || it.file.isFile }
            .sortedByDescending { it.bytes }
    }

    /** 删掉 [orphans] 给出的项，返回实际释放的字节 */
    @Synchronized
    fun purgeOrphans(ctx: Context, items: List<Orphan>): Long {
        var freed = 0L
        for (o in items) {
            val n = if (o.file.isDirectory) sizeOf(o.file) else o.file.length()
            val ok = runCatching {
                if (o.file.isDirectory) o.file.deleteRecursively() else o.file.delete()
            }.getOrDefault(false)
            if (ok) freed += n
        }
        return freed
    }

    /** 把离线副本还原成可阅读的 Comic（uri 为 file://） */
    fun toComic(ctx: Context, e: Entry): Comic {
        val f = localFile(ctx, e)
        val kind = runCatching { Comic.Kind.valueOf(e.kind) }.getOrDefault(Comic.Kind.ZIP)
        return Comic(Uri.fromFile(f), e.title, kind, e.pageCount, e.bytes)
    }

    fun comics(ctx: Context): List<Comic> = list(ctx).map { toComic(ctx, it) }

    /**
     * 缓存条目的**书架键**（= `toComic(ctx, e).key`，但不经 Uri —— 平台安全）。
     *
     * （真机推翻旧结论）：这里原来无条件写 `e.id + extOf(e.kind)`，
     * 注释声称"= toComic.key"，实际只对**文件型**条目成立 ——
     * `localFile` 对目录型条目返回的是 `File(dir, id)`（**没有扩展名**），
     * 于是 `toComic.key` = `<id>`，本函数却给 `<id>.bin`。
     *
     * 后果不是"键不好看"：译文一律按 `Comic.key` 落盘，而
     * [com.dsh.comic.translate.TranslateStore.chapterKeysOfBook] 用它反解「这本书的章」，
     * 两个口径一错，「清除本书译文」在**在线多章书**（章缓存全是目录型）上
     * 删的是一堆不存在的 `<md5>.bin` 目录 → 提示清了多少页、实际一点没清。
     * 旧单测没抓住是因为它拿 `kind="ZIP", isDir=false` 造数据 —— 与生产形状不符。
     *
     * 现在三种形态都与 `toComic.key` 对齐（由
     * `ComicCacheRobolectricTest.keyOfEntryEqualsComicKeyForEveryShape` 钉住）：
     * - 目录型（在线章缓存 / 本地目录导入）→ `<id>`
     * - 引用模式（`refPath`）→ 原目录名
     * - 文件型（ZIP/PDF）→ `<id><ext>`
     *
     * 收藏位（ShelfGhosts）与译文都靠这个键，键断了进度/元数据就丢了。
     */
    fun keyOfEntry(e: Entry): String = when {
        e.refPath.isNotEmpty() -> File(e.refPath).name
        e.isDir -> e.id
        else -> e.id + extOf(e.kind)
    }

    /**
     * 「书架体检」：本地文件已丢失的离线副本条目（被系统空间清理/手动误删）。
     * 条目还在索引里，但书架点开会打不开 —— 静默坏，只有体检能发现。
     */
    fun missingFiles(ctx: Context): List<Entry> =
        list(ctx).filter { !localFile(ctx, it).exists() }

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

    // - ----- ----- ----- 离线缓存上限（P1 补充） - ----- ----- -----

    /**
     * 把索引条目转成"清理候选"（带上各自的最后打开时间，供 LRU 排序）。
     *
     * @param only 只统计这些条目（传 null = 全部）。）用它让
     * 锁定态的缓存页**只对可见副本**计算超限与清理计划——否则清理对话框会把
     * 私密书的标题列出来，还会删掉用户看不到的副本。
     */
    fun trimItems(ctx: Context, only: List<Entry>? = null): List<CacheTrim.Item> = (only ?: list(ctx)).map { e ->
        CacheTrim.Item(
            key = e.id,
            title = e.title,
            bytes = e.bytes,
            addedAt = e.addedAt,
            // 进度/打开时间一律按 **Comic.key** 存：
            // `Prefs.setOpenedAt(…, comic.key, …)`（ReaderActivity / LibraryActivity），
            // 而 Comic.key = `uri.lastPathSegment`。
            // 原来这里查的是 `e.id`（副本文件的 MD5 名）和 `e.originUri`（整个 content:// 串），
            // 两个**都不是** key → 永远取到 0 → 「最近 7 天打开过就保护」形同虚设，
            // 自动清理会把刚看完的副本也排进删除队列。
            // 正确取法是还原成 Comic 再取它在书架上的 key（与写入端同一口径）。
            openedAt = Prefs.openedAt(ctx, toComic(ctx, e).key),
        )
    }

    /** 按 [CacheTrim.Plan] 真删；返回实际释放的字节 */
    @Synchronized
    fun applyTrim(ctx: Context, keys: Collection<String>): Long {
        var freed = 0L
        for (k in keys) {
            val e = list(ctx).firstOrNull { it.id == k } ?: continue
            // 释放量按**磁盘实况**算，不用 `e.bytes`。
            // 那是写入时的快照，压缩/漏回写之后会失真 —— 用户会看到「释放 155 MB」
            // 而实际只腾出 3 MB（或反过来），两种都像 bug。
            val before = sizeOf(localFile(ctx, e))
            if (remove(ctx, k)) freed += before
        }
        return freed
    }

    fun count(ctx: Context): Int = list(ctx).size

    // - ----- ----- ----- 复制 - ----- ----- -----

    /**
     * 把一本漫画收进私有目录。在 IO 线程调用。
     *
     * **单文件是「移动」不是「复制」** —— 搬完就把源删掉
     * （见 [moveFileInto] / [deleteSourceDocument]）。目录类仍是复制，
     * 因为删一个几十 GB 的源目录风险太高，而目录另有「引用模式」可选。
     *
     * @return 成功返回新 Entry，失败返回 null
     */
    @Synchronized
    fun import(ctx: Context, comic: Comic): Entry? {
        val id = idOf(comic)
        if (list(ctx).any { it.id == id }) return list(ctx).first { it.id == id }
        // 损坏 / 纯文本改名的 ZIP 扫出来页数是 0：别把它收成一本 0 页空书，
        // 返回 null 让批量导入把它列进「这些没导进来」失败清单（v0.13.459）。
        if (comic.kind == Comic.Kind.ZIP && comic.pageCount <= 0) return null

        return runCatching {
            when (comic.kind) {
                Comic.Kind.FOLDER -> copyFolder(ctx, comic, id)
                else -> copyFile(ctx, comic, id)
            }
        }.getOrNull()?.also {
            copySidecarCover(ctx, comic, it)
            // 把进度从「来源 key」接到「副本 key」上。
            // 两者不一样：来源是 SAF documentId（`primary:Comics/x.cbz`），
            // 副本是 files/comics 下的 `<md5>.cbz`。而阅读进度按 Comic.key 存，
            // 不搬的话用户「缓存到本地」之后进度直接从零开始（书架显示未读）。
            val copyKey = toComic(ctx, it).key
            if (copyKey != comic.key) {
                runCatching { Prefs.mergeProgress(ctx, comic.key, copyKey) }
                // 标签/合集**也按 Comic.key 存**（ShelfMeta），
                // 同样要从「来源 key」搬到「副本 key」。不搬的话用户「缓存到本地」之后
                // 那本书的标签与合集归属就查不到了（书还在，分组消失）。
                runCatching { ShelfMeta.mergeKeys(ctx, comic.key, copyKey) }
            }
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
                // 导入时来源自带的是原图，落到「大横幅」档；后续各档按需各自采样落盘。
                CoverLoader.putDisk(ctx, e.id, src, CoverLoader.BANNER_COVER_SIZE)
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
        // 移动语义。索引写完、副本非空之后才动源文件 ——
        // 顺序反了就会出现「源删了、索引没写成」这种最坏情况。
        if (dst.length() > 0) deleteSourceDocument(ctx, comic.uri)
        return e
    }

    /**
     * 复制完成后确定"到底多少页"。
     *
     * 走「用别的 App 打开 → 收进喵阅」这条路径时，调用方还没打开过这个包，
     * `comic.pageCount` 是 **0**；沿用就会让索引里永久留着 0 页 ——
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
     * - 有些设备/授权状态下 openInputStream 对 file:// 会返回 null 而不是抛异常
     * - 反过来 content:// 又必须走 resolver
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

    // - ----- ----- ----- 移动语义 ----- ----- ------

    /**
     * 把源文件搬进私有目录。**只负责「把副本弄好」，不删源** ——
     * 删源由调用方在索引写完之后做（见 [dropSourceAfterMove]），
     * 这样「索引没写成」时源文件还在，不会两头落空。
     *
     * 为什么分两档：
     * - `/sdcard` → `/data/data/.../files` 是**跨挂载点**，`renameTo` 必定返回 false
     * （Linux 的 rename 不能跨文件系统），所以不能只靠改名。
     * - 同一分区时 `renameTo` 是原子操作、零拷贝，比复制快几个数量级，优先走它。
     * ⚠ 这条路本身就会把源移走，属于「已经移动完成」。
     *
     * 校验用「长度一致且非 0」——比校验内容便宜，且能挡住截断 / 0 字节这类真实故障。
     *
     * @return true = 私有目录里已有一份完整副本
     */
    private fun moveFileInto(src: File, dst: File): Boolean {
        dst.parentFile?.mkdirs()
        if (dst.exists() && !dst.delete()) return false

        // 档 1：同分区改名，零拷贝（源已被原子移走）
        if (runCatching { src.renameTo(dst) }.getOrDefault(false)) return true

        // 档 2：跨分区复制 → 校验。源留在这里，等索引写完再删。
        val copied = runCatching {
            src.inputStream().use { ins ->
                dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
            }
        }.isSuccess
        val ok = copied && dst.length() > 0 && dst.length() == src.length()
        if (!ok) {
            // 副本不完整：删掉半截文件，源文件原封不动
            runCatching { dst.delete() }
            return false
        }
        return true
    }

    /**
     * 索引已经写成功之后，删掉搬移留下的源文件。
     *
     * 只在「副本还在、长度和源一致」时才删 —— 这一步是纯清理，
     * 删不掉（只读卡 / 被别的 App 占用）就留着，绝不能影响导入结果。
     */
    private fun dropSourceAfterMove(src: File, dst: File) {
        runCatching {
            if (!src.exists()) return@runCatching      // 走 rename 的，源早就没了
            if (dst.length() > 0 && dst.length() == src.length()) src.delete()
        }
    }

    /**
     * 删掉 SAF 导入的源文档（移动语义）。**只删自己能确认可写的**：
     * - `file://`：直接删文件
     * - `content://`：必须 `canWrite` 为真，再走 `DocumentsContract.deleteDocument`
     *
     * 为什么这么保守：`import` 也被「用别的 App 打开 → 收进喵阅」复用，
     * 那种来源可能是邮件附件、聊天记录的临时 URI，删掉就是把别人的东西弄没了。
     * 删不动一律静默 —— 副本已经落盘，导入本身是成功的。
     */
    private fun deleteSourceDocument(ctx: Context, uri: Uri) {
        runCatching {
            if (uri.scheme == "file") {
                uri.path?.let { File(it).delete() }
                return@runCatching
            }
            val doc = DocumentFile.fromSingleUri(ctx, uri) ?: return@runCatching
            if (!doc.canWrite()) return@runCatching
            android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri)
        }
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

    // - ----- ----- ----- 远程来源 - ----- ----- -----

    /** 远程下载的落点：id 由远程地址算出，保证同一本书重复下载不会堆副本 */
    fun remoteId(originUrl: String): String = Hex.md5(originUrl)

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

    // - ----- ----- ----- 目录型副本（整章图片已复制进 filesDir/comics/<id>/） ----- ----- ------

    /** 给已经填好内容的目录登记索引，书架就会把它当成「已收进喵阅」的一本 */
    @Synchronized
    fun registerDir(
        ctx: Context, id: String, title: String, pageCount: Int, bytes: Long, origin: String,
        refPath: String = "",
        /** 所属书名（在线章节缓存必传，见 [Entry.bookTitle]） */
        bookTitle: String = "",
    ): Entry? {
        // 引用模式：不复制，直接指向用户原目录。bytes 记 0 —— 它不占应用私有空间，
        // 缓存页统计/上限判定/LRU 清理都按 0 处理才是对的。
        if (refPath.isNotEmpty()) {
            if (!File(refPath).isDirectory) return null
            val list0 = list(ctx).toMutableList()
            list0.removeAll { it.id == id }
            val e0 = Entry(id, title, Comic.Kind.FOLDER.name, pageCount, 0L, true,
                System.currentTimeMillis(), origin, refPath = refPath, bookTitle = bookTitle)
            list0.add(e0)
            saveIndex(ctx, list0)
            return e0
        }
        val d = File(dir(ctx), id)
        if (!d.isDirectory) return null
        val n = d.listFiles()?.count { it.isFile } ?: 0
        if (n == 0) return null
        val list = list(ctx).toMutableList()
        list.removeAll { it.id == id }
        // bytes 传 0 时按磁盘重算。
        // 调用方（导入的「已是最新」分支）曾经把 0 写死，真机上留下一条
        // 「磁盘 155 MB / 索引 0」的条目：缓存页显示 0 B、清空统计漏算、
        // 缓存上限与 LRU 清理都当它不存在。这里兜一层，任何调用方漏算都不会再落盘成 0。
        val real = if (bytes > 0L) bytes else sizeOf(d)
        val e = Entry(
            id, title, Comic.Kind.FOLDER.name, if (pageCount > 0) pageCount else n,
            real, true, System.currentTimeMillis(), origin, bookTitle = bookTitle
        )
        list.add(e)
        saveIndex(ctx, list)
        return e
    }

    // - ----- ----- ----- 按文件路径导入（迅雷下载 / SD 卡 / 任意目录） ----- ----- ------

    /**
     * 从本地路径导入。与 import 的区别是不依赖 SAF 的 content://，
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
                    // **引用模式**，不再逐张复制。
                    // 实测用户库 84 GB / 10.8 万张图，手机剩 22 GB，复制必然爆盘
                    // —— 现象就是「扫到了但收不进去」。这里只登记路径，
                    // 阅读时 `ComicSession` 走 `file://` 目录就地读页。
                    val imgs = DeviceScanner.safeList(f.file)
                        .filter { it.isFile && ZipArchive.isImage(it.name) }
                        .sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
                    if (imgs.isEmpty()) return@runCatching null
                    registerDir(ctx, id, f.title, imgs.size, 0L, f.origin,
                        refPath = f.file.absolutePath)
                }
                else -> {
                    val dst = File(dir(ctx), id + extOf(f.kind.name))
                    onProgress(f.title)
                    // （用户要求）：单文件导入从「复制」改成「移动」。
                    // 以前是 copyTo，源文件留在下载目录里，同一本书占两份空间。
                    // 搬移的失败语义见 [moveFileInto]：**副本没校验通过就绝不删源**。
                    if (!moveFileInto(f.file, dst)) return@runCatching null
                    val list = list(ctx).toMutableList()
                    list.removeAll { it.id == id }
                    val e = Entry(id, f.title, f.kind.name, f.pageCount, dst.length(), false,
                        System.currentTimeMillis(), f.origin)
                    list.add(e)
                    saveIndex(ctx, list)
                    // 索引落地之后才清理源文件（顺序见 [moveFileInto] 的说明）
                    dropSourceAfterMove(f.file, dst)
                    e
                }
            }
        }.getOrNull()
    }

    // - ----- ----- ----- 删除 - ----- ----- -----

    /**
     * 删除一条离线副本。
     *
     * 锁边界（候选 3）：对象锁内只做「查索引、删文件、落盘索引、算出待清理条目」；
     * 翻译队列 SP 读写与离线增强目录删除放到锁外执行，避免批量删除时阻塞书架列表 /
     * 详情读取。[removeByOrigin] / [removeFor] 仍可在自己的同步上下文里调用本函数，
     * 内在锁可重入；产物清理在退出本函数前于锁外完成。
     *
     * 找不到就**返回 false**，别再静默 return。
     * 原先返回 Unit 时，调用方（书架的「删除离线副本」）传了个错的 id 也照样
     * 弹「已删除」—— 用户看到的是"提示成功但书还在"，是最难排查的一类反馈。
     */
    fun remove(ctx: Context, id: String): Boolean {
        val e = synchronized(this) {
            val list = list(ctx)
            val found = list.firstOrNull { it.id == id } ?: return false
            runCatching {
                // ⚠ 引用模式**绝不能**删原目录 —— 那里面是用户自己的 84 GB 文件。
                // 只把索引条目去掉即可。
                if (isRef(found)) return@runCatching
                if (found.isDir) File(dir(ctx), found.id).deleteRecursively()
                else localFile(ctx, found).delete()
            }
            saveIndex(ctx, list.filter { it.id != id })
            found
        }
        // 条目删掉后统一收口联动清理：翻译队列条目 + 离线预增强产物。
        // 放在对象锁外执行：队列 SP 读写与目录递归删除不占用 ComicCache 锁，
        // 批量删除时其它线程读索引 / 详情不会被长时间阻塞。
        purgeBookArtifacts(ctx, e)
        return true
    }

    /**
     * 条目删除成功后的联动清理：按 [keyOfEntry] 算出书架键，删掉翻译队列里同一本书的条目，
     * 并回收离线预增强产物（jpg / `.rejected` 标记 / 报告）。两侧都做空操作兜底，
     * 队列 / 产物不存在时不抛异常；各删除入口不必再各自重复这套调用。
     *
     * ⚠ 本方法在 ComicCache 对象锁**之外**执行（见 [remove] 的锁边界说明），内部不持锁。
     */
    private fun purgeBookArtifacts(ctx: Context, e: Entry) {
        val key = keyOfEntry(e)
        if (key.isEmpty()) return
        runCatching { OfflineEnhanceStore.clearFor(ctx, key) }
        runCatching { TranslateQueue.remove(ctx, key) }
    }

    /**
     * 按 origin（章节/来源地址）删除一条离线副本，返回释放的字节数。
     *
     * 章节缓存每章是一条独立 Entry，`origin = SourceEngine.originOf(...)`。
     * 删除章节缓存时调用方手上通常只有 origin、没有 Entry.id，故提供这个入口。
     *
     * 本函数保留自身同步段（内在锁可重入）；队列 / 产物清理在 [remove] 的锁外区域完成，
     * 不在 ComicCache 对象锁内做目录递归删除与 SP 读写。
     */
    @Synchronized
    fun removeByOrigin(ctx: Context, origin: String): Long {
        val e = list(ctx).firstOrNull { it.originUri == origin } ?: return 0L
        val bytes = e.bytes
        return if (remove(ctx, e.id)) bytes else 0L
    }

    /**
     * 按 Comic 删除离线副本 —— **外部调用方应该一律用这个**。
     *
     * `remove(ctx, id)` 需要调用方自己把 id 算对，而 id 有两种口径：
     * 索引里的 `Entry.id` = `idOf(来源 comic)`（`import` 时生成），
     * 而书架上那本缓存书的 `comic.uri` 是 `file://…/<md5>.cbz` —— 对它再算一次 `idOf`
     * 得到的是**另一个值**。`LibraryActivity.removeOffline` 就踩了这个坑：
     * 删不掉、还弹成功。这里用 [entryFor] 统一匹配（它同时认来源 uri 和本地文件 uri），
     * 调用方不必再关心自己手上这本 comic 是"扫描态"还是"缓存态"。
     *
     * @return true 表示确实删掉了一条
     */
    @Synchronized
    fun removeFor(ctx: Context, comic: Comic): Boolean {
        val e = entryFor(ctx, comic) ?: return false
        val copyKey = toComic(ctx, e).key
        val ok = remove(ctx, e.id)
        // 删掉副本后，书架上的这本书会**回到扫描态**（key 变成 SAF documentId）——
        // 所以标签/合集要从「副本 key」搬回「来源 key」，否则删副本后分组消失。
        // 来源 key 的算法与 `Comic.key` 一致：originUri 存的就是当初扫描态 comic.uri 的字符串
        // （见 copyFile 里 `comic.uri.toString`），所以 `Uri.parse(originUri).lastPathSegment` 即 key。
        if (ok) {
            // 离线预增强产物与翻译队列条目已由 [remove] 内的 [purgeBookArtifacts] 统一清掉；
            // 这里只做标签/合集 key 的回迁（删副本后书回到扫描态，key 变成 SAF documentId）。
            val originKey = runCatching {
                val u = Uri.parse(e.originUri)
                u.lastPathSegment ?: e.originUri
            }.getOrNull()
            if (!originKey.isNullOrEmpty() && originKey != copyKey) {
                runCatching { ShelfMeta.mergeKeys(ctx, copyKey, originKey) }
            }
        }
        return ok
    }

    /**
     * 清空全部离线副本。
     *
     * 锁边界与 [remove] 一致：对象锁内完成文件删除与空索引落盘，并收集待清理条目；
     * 队列条目与离线增强产物在锁外逐条回收，避免 bulk 清理长时间占用 ComicCache 锁。
     */
    fun clear(ctx: Context): Long {
        val toPurge: List<Entry>
        var freed = 0L
        synchronized(this) {
            val entries = list(ctx)
            toPurge = entries
            entries.forEach { e ->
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
        }
        // 与单条删除同口径：索引 / 文件清空后，锁外逐条清队列条目与离线增强产物。
        toPurge.forEach { purgeBookArtifacts(ctx, it) }
        return freed
    }
}
