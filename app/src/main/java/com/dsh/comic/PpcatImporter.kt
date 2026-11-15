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
/**
 * 一个章节的"清单记录"。[hasIndex] 为 false 表示老 manifest 里没写 chapterIndex。
 *
 * ★ 2026-11-15：皮皮喵「导出到外部数据」是**一批批**来的 —— 同一本书这次导出
 *   前几章、下次导出后几章，源目录里往往只是这本书的一部分章节，且 index 不连续。
 *   所以书架里的 manifest 是**各批次的并集**，源目录只是「本次待合并的一批」。
 */
internal data class MergeRec(
    val hash: String,
    val pages: Int,
    val index: Int,
    val hasIndex: Boolean,
    val name: String = "",
)

/** 纯逻辑：把「书架已有章节」与「源目录这一批」合并成目标章节序列。可单测。 */
internal object MergePlanner {

    fun plan(old: List<MergeRec>, batch: List<MergeRec>): List<MergeRec> {
        if (batch.isEmpty()) return old
        // 老 manifest 缺 index：无法可靠判断绝对顺序，保守地保持旧顺序、只把新章追加在后面。
        if (old.any { !it.hasIndex }) {
            val known = old.mapTo(HashSet()) { it.hash }
            return old + batch.filter { it.hash !in known }
        }
        val byHash = LinkedHashMap<String, MergeRec>()
        old.forEach { byHash[it.hash] = it }
        batch.forEach { c ->
            val prev = byHash[c.hash]
            when {
                prev == null -> byHash[c.hash] = c
                // 同一章重新导出：源页数变少时（正在写入/没导完）绝不替换书架里的完整页。
                c.pages >= prev.pages -> byHash[c.hash] = c.copy(pages = maxOf(c.pages, prev.pages))
            }
        }
        // index 相同（番外、重复章号）时用 hash 兜底，保证顺序稳定不抖动。
        return byHash.values.sortedWith(compareBy<MergeRec> { it.index }.thenBy { it.hash })
    }

    /** 旧章节是否仍完整占据 plan 的前缀 —— 是则可以直接追加，无需重排已有页。 */
    fun appendOnly(old: List<MergeRec>, plan: List<MergeRec>): Boolean {
        if (plan.size < old.size) return false
        return old.indices.all { i -> plan[i].hash == old[i].hash && plan[i].pages == old[i].pages }
    }

    /** 目标序列与书架现有序列完全一致（hash 与页数都对得上）= 已是最新。 */
    fun upToDate(old: List<MergeRec>, plan: List<MergeRec>): Boolean =
        plan.size == old.size && appendOnly(old, plan)
}

object PpcatImporter {

    val ROOT = File("/sdcard/皮皮喵/DownData")
    private const val MARKER = ".download"
    private const val MANIFEST = ".miao.json"

    /**
     * 回收区目录名（在 `DownData/` 下）。
     *
     * 用中文名是**故意的**：用户要在系统文件管理器里认出它、并放心地整个删掉。
     * 一串哈希名没人敢删。
     */
    private const val TRASH_DIR = "_喵阅已导入"

    /**
     * 「可删源缓存」归集目录（在 `DownData/` 下）。
     * 用中文名是故意的：用户要在系统文件管理器里一眼认出、并放心地整个删掉。
     */
    private const val COLLECT_DIR = "喵阅可删除"

    /** 进度回调节流间隔：80 ms 足够让进度条看着是连续的，又不至于灌满主线程队列 */
    private const val PROGRESS_MS = 80L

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
        /**
         * 本次靠 rename **整章搬走**（而不是复制）的章节目录名。
         *
         * [cleanSources] 必须跳过这些章节：源文件已经不在原位了，再去逐页
         * `length()` + `delete()` 只是白跑几十万次系统调用（220 GB 的库约 55 万页）。
         */
        val movedChapters: Set<String> = emptySet(),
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
            scanOne(cd)?.let { out.add(it) }
        }
        return out.sortedBy { it.title }
    }

    /**
     * 只扫描**一本书**（[scan] 的单本版本）。
     *
     * ★ 2026-11-15：抽出来是为了「清理源缓存」能**扫一本删一本**。
     *   整库扫描在鸿蒙上要遍历十几万个页文件（每个文件都要过一次容器桥），
     *   真机实测用户盯着"还在读取"好几分钟、空间一个字节没动 ——
     *   而这种时刻用户往往正是快满盘了，等的就是空间。
     *   逐本处理后第一本书几秒钟就能开始删。
     */
    private fun scanOne(cd: File): Book? {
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
            // ★ 2026-11-15【流式提速】只看文件名，**不 stat 每个页文件**。
            //   原来 `it.isFile && it.length() > 0` 会对每页各做一次 stat，在鸿蒙
            //   bindfs 上每次都要过容器桥 —— 全库十几万页就是「点了还在读取」好几
            //   分钟的元凶。章节目录里除 `.download` / `.content` 外全是纯数字页文件，
            //   按名字筛足够；搬页时 movePage 自己会校验长度。
            val pages = DeviceScanner.safeList(f)
                .filter { it.name.isNotEmpty() && it.name.all { ch -> ch.isDigit() } }
                .sortedBy { it.name.toIntOrNull() ?: 0 }
            if (pages.isEmpty()) return@forEach          // 还没迁完的章节先跳过
            chapters.add(
                Chapter(f, meta.optInt("chapterIndex", 0), meta.optString("chapterName"), pages)
            )
        }
        if (chapters.isEmpty()) return null
        if (title.isEmpty()) title = "皮皮喵漫画 ${cd.name.take(6)}"
        return Book(cd.name, title, chapters.sortedBy { it.index }, cover)
    }

    /** 只真正扫**一本**（给流式导入用：读一本、导一本，不等全库扫完）。 */
    fun scanBook(cd: File): Book? = scanOne(cd)

    /**
     * 一本书的轻量摘要：目录名 + 书名 + 章节目录名。
     *
     * ★ 2026-11-15：导入列表原本靠 [scan] —— 它会把**全库每本的每个页文件**都
     *   stat 一遍才弹出选择框，鸿蒙上要等好几分钟。这里只做一次 readdir/本，
     *   再读第一个 `.download` 拿书名（1 次小文件 IO），不碰任何页文件。
     *   真正的章节/页扫描推迟到 [scanBook]，且逐本进行。
     */
    data class BookSummary(
        val dir: File,
        val title: String,
        val chapterNames: List<String>,
    )

    fun summaries(): List<BookSummary> {
        if (!available()) return emptyList()
        val out = ArrayList<BookSummary>()
        val skip = setOf(TRASH_DIR, COLLECT_DIR, "Backups")
        for (cd in DeviceScanner.safeList(ROOT)) {
            if (!cd.isDirectory || cd.name in skip || cd.name.startsWith(".")) continue
            val chapters = DeviceScanner.safeList(cd)
                .filter { it.isDirectory && !it.name.startsWith(".") }
                .map { it.name }
            if (chapters.isEmpty()) continue
            var title = ""
            for (name in chapters.take(3)) {
                val marker = File(File(cd, name), MARKER)
                if (!marker.exists()) continue
                title = runCatching { JSONObject(marker.readText()).optString("noteName") }
                    .getOrNull().orEmpty()
                if (title.isNotEmpty()) break
            }
            if (title.isEmpty()) title = "皮皮喵漫画 ${cd.name.take(6)}"
            out.add(BookSummary(cd, title, chapters))
        }
        return out.sortedBy { it.title }
    }

    /** 轻量版「这一批有几章新章」：只比章节目录名，不数页（数页在 [import] 里做）。 */
    fun newChapterCount(ctx: Context, s: BookSummary): Int {
        val id = ComicCache.remoteId("ppcat://${s.dir.name}")
        val recs = loadManifestRecs(File(ComicCache.dir(ctx), id))
        if (recs.isEmpty()) return s.chapterNames.size
        val known = recs.mapTo(HashSet()) { it.hash }
        return s.chapterNames.count { it !in known }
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
        saveManifestRecs(dir, chapters.map {
            MergeRec(it.dir.name, it.pages.size, it.index, true, it.name)
        })
    }

    /**
     * 读**完整**清单（顺序 = 书架里页文件的章节顺序）。
     *
     * 老 manifest 没有 `index` 字段时 [MergeRec.hasIndex] 为 false，合并逻辑会退回
     * 「保持旧顺序、只追加」，绝不拿绝对章号去猜一个没记录过的顺序。
     */
    private fun loadManifestRecs(dir: File): List<MergeRec> {
        val f = File(dir, MANIFEST)
        if (!f.exists()) return emptyList()
        val out = ArrayList<MergeRec>()
        runCatching {
            val o = JSONObject(f.readText())
            val arr = o.optJSONArray("chapters") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                val hash = c.optString("hash")
                if (hash.isEmpty()) continue
                out.add(
                    MergeRec(
                        hash = hash,
                        pages = c.optInt("pages"),
                        index = c.optInt("index", i),
                        hasIndex = c.has("index"),
                        name = c.optString("name"),
                    )
                )
            }
        }
        return out
    }

    private fun saveManifestRecs(dir: File, recs: List<MergeRec>) {
        val arr = JSONArray()
        for (c in recs) {
            arr.put(JSONObject().apply {
                put("hash", c.hash)
                put("pages", c.pages)
                put("name", c.name)
                put("index", c.index)
            })
        }
        runCatching {
            File(dir, MANIFEST).writeText(JSONObject().put("chapters", arr).toString())
        }
    }

    /**
     * 源目录「这一批」里有多少章是书架还没有、或页数对不上的。
     *
     * ★ 2026-11-15：导入勾选框原来用 `importedChapters < b.chapterCount` 判断，
     *   分批导出时会误判 —— 书架里累计已有 10 章、源目录这次只导出后 3 章，
     *   `done >= 3` 就被标成「已全部导入」并默认不勾，后 3 章永远导不进来。
     */
    fun newChapterCount(ctx: Context, b: Book): Int {
        val recs = loadManifestRecs(File(ComicCache.dir(ctx), idOf(b)))
        if (recs.isEmpty()) return b.chapters.size
        val byHash = recs.associateBy { it.hash }
        return b.chapters.count { ch ->
            val old = byHash[ch.dir.name]
            old == null || old.pages != ch.pages.size
        }
    }

    private class RebuildResult(
        val ok: Boolean,
        val pageCount: Int,
        val movedChapters: Set<String>,
    )

    /**
     * 章节顺序变了（后到的批次插在前面）时，按 chapterIndex **重排**书架目录。
     *
     * ## 为什么必须能回滚
     * 书架里的页是扁平连续编号 `00000.jpg…`，插入章节就得整体重新编号。
     * 这一步碰到的是用户已经导好的书，任何中途失败都必须原样还回去。
     *
     * 做法：先把整个 target 改名为 backup（元数据操作），再把页按新顺序
     * **rename** 到 tmp（同分区、零拷贝），全部成功后 tmp 改名为 target。
     * 任何失败都把 tmp 里来自 backup 的页改回去，再把 backup 改回 target。
     *
     * ## 为什么重建时源页一律复制
     * 若用 rename 搬源页，中途失败会出现「源已搬走、书架又没建成」的双输。
     * 重建只在分批乱序时发生（少数情况），复制的代价可以接受；源随后由
     * `cleanSources` / 归集按章节粒度处理。
     */
    private fun rebuildTarget(
        target: File,
        old: List<MergeRec>,
        plan: List<MergeRec>,
        batchByHash: Map<String, Chapter>,
        onProgress: (String) -> Unit,
    ): RebuildResult {
        val parent = target.parentFile ?: return RebuildResult(false, 0, emptySet())
        val backup = File(parent, target.name + ".bak")
        val tmp = File(parent, target.name + ".merge")
        runCatching { backup.deleteRecursively() }
        runCatching { tmp.deleteRecursively() }
        if (!runCatching { target.renameTo(backup) }.getOrDefault(false) || !tmp.mkdirs()) {
            runCatching { tmp.deleteRecursively() }
            if (backup.exists() && !target.exists()) runCatching { backup.renameTo(target) }
            return RebuildResult(false, 0, emptySet())
        }

        // manifest 的章节顺序 == 页文件顺序，按累计页数定位每章的页区间。
        val oldByHash = old.associateBy { it.hash }
        val offset = HashMap<String, Int>(old.size)
        var acc = 0
        for (r in old) {
            offset[r.hash] = acc
            acc += r.pages
        }

        val undo = ArrayList<Pair<File, File>>()   // (tmp 新位置, backup 原名)
        var n = 0
        var lastTick = 0L

        fun rollback(): RebuildResult {
            for ((t, b) in undo) runCatching { t.renameTo(b) }
            runCatching { tmp.deleteRecursively() }
            if (backup.exists() && !target.exists()) runCatching { backup.renameTo(target) }
            return RebuildResult(false, 0, emptySet())
        }

        for ((ci, rec) in plan.withIndex()) {
            val now = System.currentTimeMillis()
            if (now - lastTick >= PROGRESS_MS) {
                lastTick = now
                onProgress("正在按章节号重排  ${rec.name}  ${ci + 1}/${plan.size}")
            }
            val oldRec = oldByHash[rec.hash]
            // 页数没变才复用书架里的旧页（零拷贝）；页数变了必须整章用源页重建。
            val reuseOld = oldRec != null && oldRec.pages == rec.pages
            val srcCh = if (reuseOld) null else batchByHash[rec.hash] ?: return rollback()
            for (k in 0 until rec.pages) {
                val dst = File(tmp, String.format("%05d.jpg", n))
                val ok = if (reuseOld) {
                    val start = offset[rec.hash] ?: return rollback()
                    val src = File(backup, String.format("%05d.jpg", start + k))
                    if (runCatching { src.renameTo(dst) }.getOrDefault(false)) {
                        undo.add(dst to src)
                        true
                    } else {
                        runCatching {
                            src.inputStream().use { ins ->
                                dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
                            }
                        }.isSuccess && dst.length() == src.length()
                    }
                } else {
                    val p = srcCh!!.pages[k]
                    val copied = runCatching {
                        p.inputStream().use { ins ->
                            dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
                        }
                    }.isSuccess
                    copied && dst.length() == p.length()
                }
                if (!ok) return rollback()
                n++
            }
        }
        saveManifestRecs(tmp, plan)
        if (!runCatching { tmp.renameTo(target) }.getOrDefault(false)) return rollback()
        runCatching { backup.deleteRecursively() }
        return RebuildResult(true, n, emptySet())
    }

    // ================= 导入 =================

    /**
     * 分批导出安全的合并导入（2026-11-15 重写）。
     *
     * - **源目录 = 本次导出的一批章节**，不是全书；书架 `.miao.json` 才是各批次并集
     * - 按 `chapterIndex` 合并：后到的前几章会插到正确位置，不会把已导入的章删掉重建
     * - 旧章仍占前缀 → 零拷贝直接追加；顺序变了 → 带回滚的零拷贝重排
     * - 全部一致 → 直接返回，不做任何复制
     *
     * @param move 为 true 时**追加路径**优先用 rename 把源页搬过来（同分区 = 零拷贝）。
     *   重排路径为保数据安全一律复制源页，源随后由清理/归集按章节粒度处理。
     */
    fun import(
        ctx: Context,
        b: Book,
        onProgress: (String) -> Unit,
        move: Boolean = false,
    ): Result {
        val id = idOf(b)
        val target = File(ComicCache.dir(ctx), id)
        val existedBefore = target.isDirectory
        val old = if (existedBefore) loadManifestRecs(target) else emptyList()
        val pagesBefore = old.sumOf { it.pages }

        // ★ 2026-11-15【分批导出】：源目录只是「这次导出的一批」，不是全书。
        //   可能只有前几章、也可能只有后几章；书架 manifest 才是各批次的并集。
        val batchByHash = b.chapters.associateBy { it.dir.name }
        val batch = b.chapters.map {
            MergeRec(it.dir.name, it.pages.size, it.index, true, it.name)
        }
        val plan = MergePlanner.plan(old, batch)

        if (existedBefore && MergePlanner.upToDate(old, plan)) {
            onProgress("${b.title}  已是最新")
            // 早退分支不复制任何文件，但必须把磁盘实况读回来：Entry.bytes 参与
            // 缓存上限 / LRU 计算，写死 0 会让这本书在存储账上彻底隐形。
            val bytes = target.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val e = ComicCache.registerDir(ctx, id, b.title, pagesBefore, bytes, originOf(b))
            return Result(e, 0, 0, true)
        }

        // 后到的批次插在已有章节前面（先导出后几章、再导出前几章）→ 按章号重排。
        // 正常的「往后追加」不走这里，保持零拷贝追加。
        if (existedBefore && !MergePlanner.appendOnly(old, plan)) {
            onProgress("${b.title}  章节顺序有变化，正在按章节号重排")
            val r = rebuildTarget(target, old, plan, batchByHash, onProgress)
            if (!r.ok) {
                onProgress("${b.title}  重排失败，原有内容已保留")
                return Result(null, 0, 0, false)
            }
            saveManifestRecs(target, plan)
            val bytes = target.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val e = ComicCache.registerDir(ctx, id, b.title, r.pageCount, bytes, originOf(b))
            if (e != null) {
                val key = ComicCache.toComic(ctx, e).key
                runCatching {
                    b.cover?.let { c -> CoverLoader.putDisk(ctx, key, c, CoverLoader.BANNER_COVER_SIZE) }
                }
            }
            return Result(
                e, (r.pageCount - pagesBefore).coerceAtLeast(0),
                plan.size - old.size, false, movedChapters = r.movedChapters,
            )
        }

        val startChapter = if (existedBefore) old.size else 0

        // ★ 2026-11-15【原生批量搬移】把追加段每页的目标序号先算好。
        //   目标是书架目录里的连续编号页（%05d.jpg），章节要合并进同一目录，
        //   所以「整章目录一次 rename」在目标侧行不通，只能逐页搬 ——
        //   但**执行方式**可以换：把几百次 Java renameTo（每次都过一遍鸿蒙
        //   anco_service_broker 容器桥，皮皮喵同时迁移 225G 时每次都排队）
        //   写成一个 sh 脚本、交给**一个**原生进程循环 rename —— N 次往返压成 1 次。
        //   与 [deleteTree] 的 `rm -rf`、[nativeSize] 的 `du -sk` 是同一个思路。
        val seq = ArrayList<Triple<String, File, File>>()   // (章节名, 源页, 目标页)
        run {
            var seqN = pagesBefore
            for (ci in startChapter until plan.size) {
                val ch = batchByHash[plan[ci].hash] ?: return Result(null, 0, 0, false)
                for (page in ch.pages) {
                    seq.add(Triple(ch.name, page, File(target, String.format("%05d.jpg", seqN))))
                    seqN++
                }
            }
        }
        // move=true 时整批预执行；返回 null = 脚本没跑起来，退回 Java 逐页（不比现在差）
        val batchRenamed: Set<String>? = if (move && seq.isNotEmpty()) {
            nativeMoveBatch(ctx, seq) { chName -> onProgress("正在收进书架  ${b.title}\n$chName") }
        } else null

        var n = pagesBefore
        if (existedBefore) {
            onProgress("${b.title}  发现 ${plan.size - old.size} 个新章节，只补这些")
        } else {
            if (target.exists()) target.deleteRecursively()
            if (!target.mkdirs()) return Result(null, 0, 0, false)
        }
        var added = 0
        val movedChapters = HashSet<String>()
        var lastTick = 0L
        for (ci in startChapter until plan.size) {
            // 追加段必然来自源目录这一批；书架已有章节走不到这里（重排路径单独处理）。
            val ch = batchByHash[plan[ci].hash]
                ?: return Result(null, added, ci - startChapter, false, movedChapters = movedChapters)
            var chapterFullyMoved = true
            for ((pi, page) in ch.pages.withIndex()) {
                val dst = File(target, String.format("%05d.jpg", n))
                // 批量预执行已经 rename 成功的页：源已不在原位，直接登记，
                // 不再发逐页进度（一个 sh 进程内native 循环，进度由 MIAO_CH 按章推）。
                val preRenamed = batchRenamed != null && page.absolutePath in batchRenamed
                val r = if (preRenamed) MoveResult(true, true) else {
                    // 进度按时间节流，章节首帧必发（逐页 post 会灌满主线程队列）。
                    val now = System.currentTimeMillis()
                    if (pi == 0 || now - lastTick >= PROGRESS_MS) {
                        lastTick = now
                        onProgress("正在收进书架  ${b.title}\n${ch.name}  ${pi + 1}/${ch.pages.size}")
                    }
                    movePage(page, dst, move)
                }
                if (!r.ok) {
                    dst.delete()
                    if (!existedBefore) {
                        target.deleteRecursively()
                    } else if (ci > startChapter) {
                        // 已经整章收下的部分必须落进清单：否则下次会当成新章重搬，
                        // 而开了「清理源缓存」时源可能已经被 rename 走了。
                        runCatching { saveManifestRecs(target, plan.take(ci)) }
                    }
                    return Result(null, added, ci - startChapter, false, movedChapters = movedChapters)
                }
                if (!r.renamed) chapterFullyMoved = false
                n++
                added++
            }
            if (chapterFullyMoved) movedChapters.add(ch.dir.name)
        }

        saveManifestRecs(target, plan)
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
        return Result(
            e, added, plan.size - startChapter, false,
            movedChapters = movedChapters,
        )
    }

    /** 单页搬运结果：[renamed] 为真表示走的是 rename（零拷贝），源已不在原位 */
    private class MoveResult(val ok: Boolean, val renamed: Boolean)

    /**
     * 把一页从皮皮猫缓存搬进书架。
     *
     * ★ 2026-11-14：**先试 rename，失败才复制**。
     *
     * 源（`/sdcard/皮皮喵/DownData`）和目标（`filesDir/comics`）在同一块 UFS 上，
     * 复制等于把同样的数据读写两遍、再回头把源删掉 —— 220 GB 的库要跑几小时，
     * 还白吃一倍写入寿命。rename 只改目录项，纯元数据操作，几分钟就能搬完，
     * **额外空间为 0**。
     *
     * 跨分区（EXDEV）时 renameTo 返回 false，退回逐页复制 + 长度校验，
     * 语义与旧实现完全一致 —— 最坏情况只是「跟以前一样慢」，不会更差。
     */
    private fun movePage(src: File, dst: File, move: Boolean): MoveResult {
        // 档 1：同分区改名，零拷贝
        if (move && runCatching { src.renameTo(dst) }.getOrDefault(false)) {
            return MoveResult(true, true)
        }
        // 档 2：复制
        val copied = runCatching {
            src.inputStream().use { ins ->
                dst.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
            }
        }.isSuccess
        if (!copied) {
            runCatching { dst.delete() }
            return MoveResult(false, false)
        }
        // 副本长度必须对得上，否则当失败（半截文件不能进书架）
        if (dst.length() != src.length()) {
            runCatching { dst.delete() }
            return MoveResult(false, false)
        }
        return MoveResult(true, false)
    }

    // ================= 原生批量执行（把 N 次跨桥往返压成 1 个进程） =================

    /**
     * 单引号 shell 转义：`'` → `'\''`。源/目标都是纯数字或 hash 命名，
     * 实际碰不到单引号，但转义必须正确 —— 这是安全底线，不能靠「碰不到」。
     */
    internal fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 生成「逐页 rename」的 sh 脚本。
     *
     * - 每章第一次出现时 `echo MIAO_CH:<章节名>`，供进度按章推进；
     * - 每行 `mv src dst || echo MIAO_FAIL:<src>`：失败的页源还在原位，
     *   调用方对失败页退回 Java [movePage]（复制语义）兜底；
     * - `mv` 在同一块 UFS 上是纯元数据操作，成功即零拷贝。
     */
    internal fun buildMoveScript(entries: List<Triple<String, String, String>>): String {
        val sb = StringBuilder()
        var lastChapter = ""
        for ((chapter, src, dst) in entries) {
            if (chapter != lastChapter) {
                sb.append("echo ").append(shQuote("MIAO_CH:$chapter")).append('\n')
                lastChapter = chapter
            }
            sb.append("mv ").append(shQuote(src)).append(' ').append(shQuote(dst))
                .append(" || echo ").append(shQuote("MIAO_FAIL:$src")).append('\n')
        }
        return sb.toString()
    }

    /**
     * 生成「移入回收区」的 sh 脚本：全部章节的 `mv` + **一次** `du -sk` 量完所有
     * 目标目录（原来每章起一个 du 进程，213 本 × 6 章 = 上千次进程创建）。
     * 失败回显用 `MIAO_FAIL:<目标路径>`（含重名规避加的 " (2)" 后缀，便于定位）。
     */
    internal fun buildTrashScript(moves: List<Pair<String, String>>, duTargets: List<String>): String {
        val sb = StringBuilder()
        for ((src, dst) in moves) {
            sb.append("mv ").append(shQuote(src)).append(' ').append(shQuote(dst))
                .append(" || echo ").append(shQuote("MIAO_FAIL:$dst")).append('\n')
        }
        if (duTargets.isNotEmpty()) {
            sb.append("du -sk")
            for (t in duTargets) sb.append(' ').append(shQuote(t))
            sb.append('\n')
        }
        return sb.toString()
    }

    /** 在一个原生 `sh` 进程里跑脚本，逐行回传输出。false = 进程没能启动。 */
    private fun runScript(script: File, onLine: (String) -> Unit): Boolean = runCatching {
        val p = ProcessBuilder("sh", script.absolutePath).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().forEachLine(onLine)
        p.waitFor()
        script.delete()
        true
    }.getOrDefault(false)

    /** 归集脚本的一行：源章目录、目标章目录、期望页数（原地校验）、源章名（回显用）。 */
    internal data class CollectMove(val src: String, val dst: String, val pages: Int, val srcName: String)

    /**
     * 生成「归集」的 sh 脚本：**校验和搬移都在 native 进程里完成**。
     *
     * - 每行：页数校验（`ls | grep -cE '^[0-9]+$'`，一次 readdir）通过才 `mv`；
     *   页数不符 → `MIAO_PAGES:<章名>`；mv 失败 → `MIAO_FAIL:<章名>`；
     *   搬成功 → 无输出。Java 侧用 `moves.size - skip 数` 算成功数。
     * - 校验在脚本里做意味着 Java 侧**完全不用逐章 readdir** —— 原来每章
     *   「1 次 readdir 数页 + 3 次 exists/mkdirs stat + 1 次 rename」全在跨桥排队，
     *   皮皮喵占桥时一章要几分钟；现在一本书 = 1 个进程。
     */
    internal fun buildCollectScript(mkdirs: List<String>, moves: List<CollectMove>): String {
        val sb = StringBuilder()
        for (d in mkdirs) sb.append("mkdir -p ").append(shQuote(d)).append('\n')
        for (m in moves) {
            sb.append("if [ \"$(ls ").append(shQuote(m.src))
                .append(" | grep -cE '^[0-9]+$')\" = \"").append(m.pages)
                .append("\" ]; then mv ").append(shQuote(m.src)).append(' ').append(shQuote(m.dst))
                .append(" || echo ").append(shQuote("MIAO_FAIL:" + m.srcName))
                .append("; else echo ").append(shQuote("MIAO_PAGES:" + m.srcName))
                .append("; fi").append('\n')
        }
        return sb.toString()
    }

    private fun writeScript(ctx: Context, body: String): File? = runCatching {
        File(ctx.cacheDir, "miao_batch_${System.nanoTime()}.sh").apply { writeText(body) }
    }.getOrNull()

    /**
     * 目标重名**绝不覆盖**：加 " (2)" 序号。
     *
     * ★ 2026-11-15：回收区/归集区都是用户眼里「我的源文件还在这儿」的地方，
     *   偷偷覆盖掉上次搬进去的内容是最不能接受的失败方式 —— 一个字节都不删。
     * ★ 2026-11-15【批量版】重名检测从「每章一次 exists() stat」改成
     *   「每本一次 listFiles() readdir」：目录内容读进 used 集合，纯内存去重。
     */
    private fun uniqueName(used: MutableSet<String>, name: String): String {
        if (name !in used) { used.add(name); return name }
        var i = 2
        while (i <= 99) {
            val c = "$name ($i)"
            if (c !in used) { used.add(c); return c }
            i++
        }
        val c = "$name (${System.currentTimeMillis()})"
        used.add(c)
        return c
    }

    /**
     * 把一批 (章节名, 源页, 目标页) 交给**一个**原生 sh 进程批量 rename。
     *
     * @return 被 rename 搬走的**源绝对路径**集合（源已不在原位）；
     *   null = 脚本没能执行（无 sh / 写脚本失败），调用方退回 Java 逐页。
     *   失败页不在集合里：源还在原位，退回 [movePage] 复制兜底。
     */
    private fun nativeMoveBatch(
        ctx: Context,
        entries: List<Triple<String, File, File>>,
        onChapter: (String) -> Unit,
    ): Set<String>? {
        if (entries.isEmpty()) return emptySet()
        val script = writeScript(ctx, buildMoveScript(
            entries.map { Triple(it.first, it.second.absolutePath, it.third.absolutePath) }
        )) ?: return null
        val fails = HashSet<String>()
        val ok = runScript(script) { line ->
            when {
                line.startsWith("MIAO_FAIL:") -> fails.add(line.removePrefix("MIAO_FAIL:"))
                line.startsWith("MIAO_CH:") -> onChapter(line.removePrefix("MIAO_CH:"))
            }
        }
        if (!ok) return null
        val all = entries.mapTo(HashSet()) { it.second.absolutePath }
        all.removeAll(fails)
        return all
    }

    // ================= 原生批处理（桥往返压缩） =================

    /**
     * ★ 2026-11-15【移入回收区/导入变慢的根治】
     *
     * 鸿蒙 ANCO 容器上，Java 侧**每一次**文件系统调用都要过一次
     * `anco_service_broker` 桥；皮皮喵同时在迁移几百 G 时每次都要排队。
     * 逐页 rename（一章几百页）、逐章 stat、每章一个 `du` 进程 —— 全是 N 次往返。
     * 与 `rm -rf` / `du -sk` 已验证的思路一致：把 N 次往返压成**一个 sh 进程**，
     * 在 native 里循环执行。
     *
     * 协议：脚本里每行 `mv src dst && echo 'MIAO_OK:<序号>' || echo 'MIAO_FAIL:<序号>'`。
     * **汇报过 OK 的才算搬走**；FAIL 或没汇报的（脚本中途死掉）由调用方走 Java
     * 逐条兜底 —— 源还在原位，语义与旧实现完全一致，绝不丢数据。
     */

    /** 单引号包裹的 shell 字面量（路径出现单引号时闭合转义）。纯函数，可单测。 */
    internal fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 一批同属一个章节的搬移任务（[label] 用于进度显示）。 */
    internal class MoveBatch(val label: String, val items: List<Pair<File, File>>)

    /**
     * 生成批量 mv 脚本：每批先 `echo MIAO_CH:<批序号>`（进度标记），再逐行 mv。
     * 序号是**跨批连续**的全局序号，与调用方展开的 (src,dst) 列表一一对应。
     * 纯函数，可单测。
     */
    internal fun buildBatchMoveScript(batches: List<MoveBatch>): String = buildString {
        var idx = 0
        for ((bi, b) in batches.withIndex()) {
            append("echo 'MIAO_CH:").append(bi).append("'\n")
            for ((src, dst) in b.items) {
                append("mv ").append(shellQuote(src.absolutePath)).append(' ')
                    .append(shellQuote(dst.absolutePath))
                    .append(" && echo 'MIAO_OK:").append(idx)
                    .append("' || echo 'MIAO_FAIL:").append(idx).append("'\n")
                idx++
            }
        }
    }

    /**
     * 把脚本交给一个 `sh` 进程执行，逐行回调合并后的输出。
     *
     * @return 退出码；**null = 进程没起来**（无 sh / 被禁），调用方整体退回 Java 逐条。
     */
    private fun runShellScript(ctx: Context, script: String, onLine: (String) -> Unit): Int? {
        val f = File(ctx.cacheDir, "miao_batch_${System.nanoTime()}.sh")
        return try {
            f.writeText(script)
            val p = ProcessBuilder("sh", f.absolutePath).redirectErrorStream(true).start()
            p.inputStream.bufferedReader().forEachLine(onLine)
            p.waitFor()
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { f.delete() }
        }
    }

    // ================= 导入后清理源 =================

    /**
     * 删掉已经成功导入的章节在皮皮喵那边的数据（页面 + 清单），省一半空间。
     * 只删这一本里、且已经被喵阅收下的章节；没导成功的原样保留。
     *
     * @param skip 已经被 rename 整章搬走的章节目录名（[Result.movedChapters]）。
     *   这些章节的源文件早就不在原位了，再逐页 `length()` + `delete()`
     *   等于白跑几十万次系统调用 —— 220 GB / 55 万页的库，这一段能省下好几分钟。
     * @return 释放的字节数
     */
    fun cleanSources(
        ctx: Context,
        b: Book,
        onProgress: (String) -> Unit,
        skip: Set<String> = emptySet(),
        trash: Boolean = false,
    ): Long {
        val id = idOf(b)
        val imported = loadManifest(File(ComicCache.dir(ctx), id))
        if (imported.isEmpty()) return 0

        // 移入回收区：一次 rename 顶掉几千次 delete，见 [moveToTrash] 的注释
        if (trash) return moveToTrash(ctx, b, imported, onProgress)

        // ★ 2026-11-14【鸿蒙真机实测】清理改成**整章交给原生 `rm -rf`**。
        //
        //   现象：清理一章要 3 分钟，402 本（约 220GB）算下来要 19 天。
        //
        //   实测排除了一堆常见原因：`iowait` 只有 4%、CPU 空闲 52%、内存还剩 616M
        //   —— 系统没忙起来；同一批数据的**复制**只要 42ms/页，删除却要 1~7 秒/页。
        //   所以不是带宽问题，是**每次 unlink 都要过一次容器桥**
        //   （`anco_service_broker` 实测占 51.8% CPU），外加 Java 侧每个文件
        //   都要新建 File 对象、走一次 JNI。
        //
        //   改法：把整章目录交给 `/system/bin/rm -rf`。一个进程在 native 里循环
        //   `unlinkat`，只付一次进程启动 + 一次桥往返，把 N 次往返压成 1 次。
        //   顺带用 `du -sk` 把字节数量出来（同样是 native 遍历）。
        //   失败（没有 rm / 权限不够）自动退回 Java 递归删，语义不变。
        var freed = 0L
        for (ch in b.chapters) {
            // ★ 2026-11-15：`skip` 以前是个**从未被读过**的参数（签名有、循环里没判），
            //   于是 `import(move=true)` 已经整章改名搬走的那批还会被再走一遍。
            //   当前后果只是白跑（目录已不存在 → deleteTree 返回 0），但语义是错的：
            //   调用方明确说了"这些章别动"，就必须真的别动。
            if (ch.dir.name in skip) continue
            if (imported[ch.dir.name] != ch.pages.size) continue   // 没导过或页数对不上，不动它
            onProgress("正在清理源缓存  ${b.title}\n${ch.name}")
            freed += deleteTree(ch.dir)
        }
        // 整本的章节都清掉了，就连封面和父目录一起收走
        if (b.chapters.all { !it.dir.exists() }) {
            b.cover?.let { freed += deleteTree(it) }
            runCatching { b.chapters.firstOrNull()?.dir?.parentFile?.delete() }
        }
        return freed
    }

    /**
     * 删掉一整棵目录树，返回释放的字节数（0 = 没删成或本来就是空的）。
     *
     * **优先用原生 `rm -rf`**：鸿蒙上源目录在 bindfs 共享存储，每删一个文件都要
     * 过一次容器桥。交给 rm 之后，几千次往返压成 1 次。
     * 失败才退回 Java 递归删（老行为，慢但不丢功能）。
     */
    internal fun deleteTree(f: File): Long {
        if (!f.exists()) return 0L
        val path = f.absolutePath
        val bytes = runCatching { nativeSize(path) }.getOrDefault(0L)
        val ok = runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("rm", "-rf", path))
            p.waitFor() == 0
        }.getOrDefault(false)
        if (ok && !f.exists()) return bytes
        // 退回 Java 递归删：至少把功能兜住
        return runCatching {
            var n = 0L
            f.walkBottomUp().forEach { c ->
                if (c.isFile) n += c.length()
                c.delete()
            }
            n
        }.getOrDefault(0L)
    }

    /** `du -sk` 量目录大小（native 遍历，比 Java 逐文件 stat 快得多）。 */
    private fun nativeSize(path: String): Long = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("du", "-sk", path))
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        out.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()?.times(1024L) ?: 0L
    }.getOrDefault(0L)

    /** 回收区目录（`DownData/_喵阅已导入`）。 */
    fun trashDir(): File = File(ROOT, TRASH_DIR)

    /** 回收区当前占用（0 = 没有回收区）。**要在后台线程调**。 */
    fun trashSize(): Long = runCatching { nativeSize(trashDir().absolutePath) }.getOrDefault(0L)

    /**
     * 回收区里到底有哪些书（书名 → 占用字节）。**要在后台线程调。**
     *
     * ★ 2026-11-15：加这个是因为「移入回收区」之后用户完全无从确认自己的东西去哪了
     * —— 回收区在容器沙箱里，系统文件管理器和 hdc 都看不见。只给一个总占用字节数
     * 不足以让人放心（"这 60G 是我的书还是缓存？"），必须能点名。
     * 只量前 [limit] 本，避免几百本时卡住对话框。
     */
    fun trashBooks(limit: Int = 12): List<Pair<String, Long>> = runCatching {
        val root = trashDir()
        if (!root.isDirectory) return emptyList()
        (root.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .sortedBy { it.name }
            .take(limit)
            .map { it.name to nativeSize(it.absolutePath) }
    }.getOrDefault(emptyList())

    /**
     * 清空回收区，返回释放的字节数。
     *
     * 为什么必须有这个入口：「移入回收区」只做 rename，**不释放空间**。
     * 而回收区在容器沙箱里，鸿蒙的文件管理器和 hdc 都看不见它
     * （实测 `/storage/media/100/local` 下的路径、`/mnt/user/100/currentUser/other`
     * 全是 Permission denied，`hdc smode` 也被拒：undebuggable version），
     * 所以用户根本没法在外面删 —— 必须由 App 自己提供出口。
     */
    fun emptyTrash(onProgress: (String) -> Unit): Long {
        val root = trashDir()
        if (!root.isDirectory) return 0L
        val books = root.listFiles() ?: return 0L
        var freed = 0L
        for ((i, book) in books.withIndex()) {
            onProgress("正在清空回收区  ${i + 1}/${books.size}")
            freed += deleteTree(book)
        }
        runCatching { root.delete() }
        return freed
    }

    /**
     * 把「已完整导入」的源内容**改名**到回收区 `DownData/_喵阅已导入/`。
     *
     * ## 为什么这是最优解
     * 鸿蒙上源目录在 bindfs 共享存储、书架在 `/data/data/...`，**跨文件系统**，
     * `renameTo` 到书架必然返回 false（EXDEV），所以只能"复制 + 删除"。
     * 而逐页删除要过一次容器桥（`anco_service_broker`），实测 **3 分钟一章**。
     *
     * 但 `/sdcard` **内部**改名是纯元数据操作：整本书一次 `renameTo` 就完事，
     * 毫秒级。几千次 delete 直接变成 **1 次 rename**。
     *
     * ## 顺带解决了"不敢手删"
     * 回收区里**只会有已经完整导入**的内容（判据和逐页删完全一样：
     * `imported[hash] == pages.size`）。用户想手动腾空间，在文件管理器里
     * 删 `_喵阅已导入` 这一个文件夹就行 —— 不可能碰到还没导入的书。
     *
     * @return 移入回收区的字节数。**注意此时空间还没真正释放**，
     *   要等回收区被删掉，所以调用方的文案得说"移入回收区"而不是"释放"。
     */
    private fun moveToTrash(
        ctx: Context,
        b: Book,
        imported: Map<String, Int>,
        onProgress: (String) -> Unit,
    ): Long {
        val bookDir = b.chapters.firstOrNull()?.dir?.parentFile ?: return 0
        val downData = bookDir.parentFile ?: return 0
        val root = File(downData, TRASH_DIR)

        /**
         * 目标重名时**绝不覆盖**。
         *
         * ★ 2026-11-15：原来这里写的是 `if (dst.exists()) dst.deleteRecursively()`，
         *   等于"回收区里上次搬进去的那本，这次直接删掉"。回收区是用户眼里
         *   「我的源文件还在这儿」的地方，偷偷删掉是最不能接受的失败方式
         *   —— 尤其它可能正是用户唯一的那份。改成加序号，一个字节都不删。
         *   （实现已提升为 [uniqueName]，归集路径共用。）
         */

        // ★ 2026-11-15：删掉「整本一次 rename」的快速路径。
        //   皮皮喵导出到外部数据是一批批的，`allImported` 只能证明「这一批都导过了」，
        //   整本搬走会让后续批次无处可落、再导入时章节顺序也对不上。
        //   一律逐章搬，父书目录留在原位；没导过的章节原样留着，绝不动。
        //
        // ★ 2026-11-15【原生批量】整本的章节 rename + 体积统计写进**一个** sh 脚本：
        //   原来 Java 逐章搬，每章 5~6 次 exists/mkdirs 跨桥 stat + 1 次 rename +
        //   1 个 du 进程；皮皮喵同时迁移 225G 时每次跨桥都在排队，一章 15 秒。
        //   现在一本书 = 1 次进程启动 + native 循环（与 rm -rf / du -sk 同一思路）。
        val chapters = b.chapters.filter { imported[it.dir.name] == it.pages.size }
        if (chapters.isEmpty()) return 0
        if (!root.isDirectory) root.mkdirs()
        val dstBook = File(root, bookDir.name)
        if (!dstBook.isDirectory) dstBook.mkdirs()
        val used = dstBook.listFiles()?.mapTo(HashSet()) { it.name } ?: HashSet()
        val names = LinkedHashMap<String, String>()          // 源章目录名 → 回收区目录名
        for (ch in chapters) names[ch.dir.name] = uniqueName(used, ch.dir.name)

        val moves = chapters.mapNotNull { ch ->
            names[ch.dir.name]?.let { ch.dir.absolutePath to File(dstBook, it).absolutePath }
        }
        val duTargets = moves.map { it.second }
        onProgress("正在移入回收区  ${b.title}\n（原生批量 ${chapters.size} 章）")

        val script = writeScript(ctx, buildTrashScript(moves, duTargets))
        var bytes = 0L
        var failed = 0
        if (script == null) {
            // 退回 Java 逐章（老行为）：慢，但语义完全一致
            for (ch in chapters) {
                val dst = File(dstBook, names[ch.dir.name] ?: continue)
                val ok = runCatching { ch.dir.renameTo(dst) }.getOrDefault(false) && dst.isDirectory
                if (ok) bytes += nativeSize(dst.absolutePath) else failed++
            }
            if (failed > 0) onProgress("${b.title}  $failed 章没能移入回收区（源保持原样）")
            return bytes
        }
        val duKb = HashMap<String, Long>()
        val ok = runScript(script) { line ->
            when {
                line.startsWith("MIAO_FAIL:") -> failed++
                // du 输出："<KB>\t<路径>"
                line.contains('\t') && line.split('\t').firstOrNull()?.toLongOrNull() != null -> {
                    val (kb, path) = line.split('\t', limit = 2)
                    duKb[path] = (kb.toLongOrNull() ?: 0L)
                }
            }
        }
        if (!ok) {
            // 理论到不了（runScript 只有 exec 失败才 false，脚本可能已部分执行）；
            // 保险：失败的章按失败计，已搬走的用 du 结果算。
            script.delete()
        }
        for (ch in chapters) {
            val dstName = names[ch.dir.name] ?: continue
            val dstPath = File(dstBook, dstName).absolutePath
            if (dstPath in duKb) bytes += (duKb[dstPath] ?: 0L) * 1024L else failed++
        }
        if (failed > 0) {
            onProgress("${b.title}  $failed 章没能移入回收区（源保持原样）")
        }
        return bytes
    }

    fun remove(ctx: Context, b: Book) {
        ComicCache.remove(ctx, idOf(b))
    }

    /**
     * 一次性清掉**已经完整导入**的源缓存，返回释放的字节数。（2026-11-15）
     *
     * ## 为什么需要这个独立入口
     * 原来「清理源缓存」只挂在导入流程里：用户想腾空间，必须把几百本书
     * 重新扫一遍、再走一次导入，才轮得到 [cleanSources]。而真机上正好卡在
     * 这个位置 —— 60 GB 导完，`/data` 只剩 4 G，人却没有任何"只清源"的按钮。
     *
     * ## 安全边界（和导入流程里那条**完全一样**，没有任何放宽）
     * 只删 `manifest` 里记着、且**页数对得上**的章；没导过的、导了一半的、
     * 页数不符的一律不动。这条规则由 [cleanSources] 内部保证，这里只负责遍历。
     */
    /** 归集目录（DownData/喵阅可删除/）。 */
    fun collectDir(): File = File(ROOT, COLLECT_DIR)

    /**
     * 把「已确认导入的**章节目录**」搬到 DownData/喵阅可删除/&lt;书哈希&gt;/。
     *
     * ★ 2026-11-15【分批导出修复】原来是整本搬：
     *   判据 `names.all { it in manifest }` 只能说明「源目录里这一批都导过了」，
     *   而皮皮喵导出到外部数据是**一批批**的 —— 源目录里可能只有这本书的前几章
     *   或后几章。于是「只导入了部分章节」的书被判成整本已导入、整个目录被搬走；
     *   用户在系统文件管理器里一删，后续批次就没地方落，再导入时章节顺序也对不上。
     *
     * 现在**根本不判断整本是否完整**：只逐章搬「manifest 记着、且源页数完全对得上」
     * 的章节目录；没导过的、导了一半的一律留在原位；**父书目录永远保留**，
     * 下一批导出还能继续往里写。用户在系统侧删「喵阅可删除」整个文件夹即可，
     * 体验不变。只搬不删，完全可逆。
     *
     * 返回 Triple(有章节被归集的书数, 一章都没搬的书数, 有搬移失败的书数)。
     */
    fun collectImported(ctx: Context, onProgress: (String) -> Unit): Triple<Int, Int, Int> {
        if (!available()) return Triple(0, 0, 0)
        val importedOrigins = runCatching {
            ComicCache.list(ctx).map { it.originUri }.toHashSet()
        }.getOrDefault(HashSet())
        val dest = collectDir()
        val dirs = (ROOT.list() ?: emptyArray())
            .filter { it != TRASH_DIR && it != COLLECT_DIR && it != "Backups" && !it.startsWith(".") }
            .map { File(ROOT, it) }
            .filter { it.isDirectory }
        var moved = 0
        var kept = 0
        var failed = 0
        for ((i, cd) in dirs.withIndex()) {
            val origin = "ppcat://${cd.name}"
            if (origin !in importedOrigins) { kept++; continue }
            val recs = runCatching {
                loadManifestRecs(File(ComicCache.dir(ctx), ComicCache.remoteId(origin)))
            }.getOrDefault(emptyList())
            if (recs.isEmpty()) { kept++; continue }
            val byHash = recs.associateBy { it.hash }
            val chapters = runCatching { cd.listFiles() ?: emptyArray() }
                .getOrDefault(emptyArray())
                .filter { it.isDirectory && !it.name.startsWith(".") }
            if (chapters.isEmpty()) { kept++; continue }
            val dstBook = File(dest, cd.name)
            val used = dstBook.listFiles()?.mapTo(HashSet()) { it.name } ?: HashSet()
            val moves = ArrayList<CollectMove>()
            for (chDir in chapters) {
                val rec = byHash[chDir.name] ?: continue   // 没导入过的章：原样留着
                moves.add(CollectMove(
                    src = chDir.absolutePath,
                    dst = File(dstBook, uniqueName(used, chDir.name)).absolutePath,
                    pages = rec.pages,
                    srcName = chDir.name,
                ))
            }
            if (moves.isEmpty()) { kept++; continue }

            // ★ 2026-11-15【原生批量】页数校验 + mv 全部写进一个 sh 进程：
            //   原来每章「1 次 readdir 数页 + 3 次跨桥 stat + 1 次 rename」，皮皮喵
            //   占桥时一章要几分钟、296 本按天算；现在一本书 = 1 个进程。
            onProgress("正在归集 ${i + 1}/${dirs.size}  ${cd.name.take(10)}（原生批量 ${moves.size} 章）")
            val script = writeScript(ctx, buildCollectScript(
                listOf(dest.absolutePath, dstBook.absolutePath), moves))
            var movedCh = 0
            var failedCh = 0
            if (script == null) {
                // 退回 Java 逐章（老行为）：慢，但语义完全一致
                for (m in moves) {
                    val src = File(m.src)
                    val pages = runCatching { src.list() ?: emptyArray() }
                        .getOrDefault(emptyArray())
                        .count { n -> n.isNotEmpty() && n.all { c -> c.isDigit() } }
                    if (pages != m.pages) continue
                    val ok = runCatching { src.renameTo(File(m.dst)) }.getOrDefault(false) &&
                        File(m.dst).isDirectory
                    if (ok) movedCh++ else failedCh++
                }
            } else {
                var skippedPages = 0
                val ok = runScript(script) { line ->
                    when {
                        line.startsWith("MIAO_FAIL:") -> failedCh++
                        line.startsWith("MIAO_PAGES:") -> skippedPages++
                    }
                }
                movedCh = if (ok) moves.size - failedCh - skippedPages else 0
                if (!ok) failedCh = moves.size
            }
            when {
                failedCh > 0 -> failed++
                movedCh > 0 -> moved++
                else -> kept++
            }
        }
        return Triple(moved, kept, failed)
    }

    fun cleanAllImported(ctx: Context, onProgress: (String) -> Unit): Long {
        if (!available()) return 0L
        // 先拿「已导入」的 origin 集合：没导入过的书**连章节都不用列**，
        // 光这一步就能省掉整库绝大部分遍历（402 本里真正导过的是少数）。
        val importedOrigins = runCatching {
            ComicCache.list(ctx).map { it.originUri }.toHashSet()
        }.getOrDefault(HashSet())
        val dirs = DeviceScanner.safeList(ROOT)
            .filter { it.isDirectory && "ppcat://${it.name}" in importedOrigins }
        if (dirs.isEmpty()) {
            onProgress("源目录里没有已导入的书（可能已经清过了）")
            return 0L
        }
        var freed = 0L
        var deleted = 0
        // 释放量用 StatFs 前后相减：零成本、且比逐章 du 更准（du 会把硬链接/稀疏文件算重）。
        val freeBefore = dataFreeBytes()
        for ((i, cd) in dirs.withIndex()) {
            val id = ComicCache.remoteId("ppcat://${cd.name}")
            val manifest = loadManifest(File(ComicCache.dir(ctx), id))
            if (manifest.isEmpty()) continue
            onProgress("正在清理 ${i + 1}/${dirs.size}  ${cd.name.take(10)}（${manifest.size} 章）")
            val r = cleanBookNative(ctx, cd, manifest)
            freed += r.first
            deleted += r.second
        }
        val delta = (dataFreeBytes() - freeBefore).coerceAtLeast(0L)
        onProgress("清理完成：共删 $deleted 章")
        return if (delta > 0L) delta else freed
    }

    /** `/data` 当前可用字节（数据分区；StatFs 只读一次超级块，几乎无成本）。 */
    private fun dataFreeBytes(): Long = runCatching {
        android.os.StatFs("/data").availableBytes
    }.getOrDefault(0L)

    /** shell 单引号转义（章节名里可能有空格、引号、中文）。 */
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * **一本书的清理压成一条 shell 命令**，返回 (释放字节, 删除章数)。
     *
     * ★ 2026-11-15【为什么必须这样写】
     *
     *   逐本版仍然慢到用户看不到进展，根因不在"删"而在"数"：
     *   `cleanSources` 要用 `ch.pages.size` 和 manifest 比对页数，而
     *   `scanOne` 是 **Java 逐个 File 去 stat** 每一页。一章上百页、整库几万页，
     *   每次 stat 都要过一次容器桥（bindfs 上这就是当初"3 分钟一章"的同一笔开销），
     *   于是"数页数"比"删文件"还贵几十倍。
     *
     *   改成把「逐章判断 + 数页 + 量大小 + 删除」整段交给 `sh -c`：
     *   一个进程内部完成全部 readdir/unlinkat，**一本书只付一次进程启动开销**。
     *   页数只在 shell 里用 `ls | grep -c '^[0-9]*$'` 数（和 Java 侧同一条判据：
     *   只数纯数字文件名，`.download` 之类的标记不计入）。
     *
     *   删不删仍然只由**页数完全一致**决定 —— 判据没有放宽，只是换了执行者。
     */
    private fun cleanBookNative(ctx: Context, bookDir: File, manifest: Map<String, Int>): Pair<Long, Int> {
        val sb = StringBuilder()
        sb.append("cd ").append(shq(bookDir.absolutePath)).append(" 2>/dev/null || exit 9\n")
        sb.append("freed=0; cnt=0\n")
        for ((name, want) in manifest) {
            val q = shq(name)
            sb.append("if [ -d ").append(q).append(" ]; then ")
            sb.append("n=\$(ls -1 ").append(q).append(" 2>/dev/null | grep -c '^[0-9][0-9]*\$'); ")
            sb.append("if [ \"\$n\" = \"").append(want).append("\" ]; then ")
            // ★ 2026-11-15【真机实测：`du` 是新的瓶颈，必须去掉】
            //   这里原来还有 `freed=$((freed + $(du -sk ...)))`。`du` 虽然是 native，
            //   但它要 **stat 每一个文件**，而 bindfs 上每次 stat 都要过一次 FUSE 桥 ——
            //   8 章的一本书光"量大小"就要一分多钟（界面卡在 10/486 超过 60 秒就是它）。
            //   而 `ls | grep -c` 只走 readdir、不逐文件 stat，便宜得多。
            //   释放量改由调用方用 StatFs 前后相减得到（零成本且更准）。
            sb.append("rm -rf ").append(q).append("; cnt=\$((cnt+1)); fi; fi\n")
        }
        sb.append("echo RESULT:\$freed:\$cnt\n")

        val (out, code) = runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("/system/bin/sh", "-c", sb.toString()))
            val text = p.inputStream.bufferedReader().use { it.readText() }
            val rc = p.waitFor()
            text to rc
        }.getOrElse { "" to -1 }
        if (code != 0) {
            // 没 sh / 没权限 / 脚本异常：退回 Java 逐章删（慢，但语义一致，不能什么都不做）
            android.util.Log.w("PpcatClean", "native 清理失败(code=$code) ${bookDir.name}，退回 Java 路径")
            val b = scanOne(bookDir) ?: return 0L to 0
            return cleanSources(ctx, b, {}) to manifest.size
        }
        val line = out.lineSequence().lastOrNull { it.startsWith("RESULT:") } ?: return 0L to 0
        val parts = line.removePrefix("RESULT:").trim().split(":")
        val kb = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val cnt = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return kb * 1024L to cnt
    }

}
