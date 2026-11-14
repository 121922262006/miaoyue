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
            val pages = DeviceScanner.safeList(f)
                .filter { it.isFile && it.name.all { ch -> ch.isDigit() } && it.length() > 0 }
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
     *
     * @param move 为 true 时**优先用 rename 把页搬过来**（同分区 = 零拷贝）。
     *   由调用方按「清理源缓存」开关决定：用户既然勾了清理，源本来就要删，
     *   那就没有理由先复制一份、再回头把源删掉——那是把同样的数据读写两遍。
     *   rename 失败（跨分区）会自动退回逐页复制，语义与旧实现一致。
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
        val old = if (existedBefore) loadManifest(target) else emptyMap()

        val pagesBefore = old.values.sum()
        val prefixOk = old.isNotEmpty() && old.size <= b.chapters.size &&
            b.chapters.take(old.size).all { old[it.dir.name] == it.pages.size }

        // ★ 2026-11-14【数据安全】源缓存被清理过时的保护。
        //
        //   `cleanSources` 会把「已完整导入」的章节目录从源里删掉，于是下次扫描
        //   源目录时 `b.chapters` 只剩下**还没导的那几章**，出现
        //   `old.size > b.chapters.size`。
        //
        //   而旧逻辑里 `prefixOk` 此时必为 false（因为 `old.size <= b.chapters.size`
        //   不成立）→ `append = false` → 走「全量重来」→ `target.deleteRecursively()`
        //   把已经导入的章节**全删掉**，再用源里剩下的那几章重建。
        //   **等于把用户已经导好的书毁了。**
        //
        //   这个状态是本 App 自己造成的（清理源缓存），所以它一定会出现，
        //   不是理论边界。宁可这本书这次不追加，也绝不能删掉已导入的内容。
        if (existedBefore && old.size > b.chapters.size) {
            onProgress("${b.title}  源缓存已清理过，跳过（避免覆盖已导入的章节）")
            return Result(null, 0, 0, true)
        }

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
        val movedChapters = HashSet<String>()
        var lastTick = 0L
        for (ci in startChapter until b.chapters.size) {
            val ch = b.chapters[ci]
            var chapterFullyMoved = true
            for ((pi, page) in ch.pages.withIndex()) {
                // ★ 2026-11-14：进度回调原来是**逐页**往主线程 post 一次。
                //   几千上万页会把主线程队列灌满，进度条严重滞后——用户看到的现象
                //   是「明明在动，却像卡死」。改成按时间节流，章节首帧必发。
                val now = System.currentTimeMillis()
                if (pi == 0 || now - lastTick >= PROGRESS_MS) {
                    lastTick = now
                    onProgress("正在收进书架  ${b.title}\n${ch.name}  ${pi + 1}/${ch.pages.size}")
                }
                val dst = File(target, String.format("%05d.jpg", n))
                val r = movePage(page, dst, move)
                if (!r.ok) {
                    dst.delete()
                    if (!append) target.deleteRecursively()
                    return Result(null, added, ci - startChapter, false, movedChapters = movedChapters)
                }
                if (!r.renamed) chapterFullyMoved = false
                n++
                added++
            }
            if (chapterFullyMoved) movedChapters.add(ch.dir.name)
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
        return Result(
            e, added, b.chapters.size - startChapter, false,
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
        if (trash) return moveToTrash(b, imported, onProgress)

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
        b: Book,
        imported: Map<String, Int>,
        onProgress: (String) -> Unit,
    ): Long {
        val bookDir = b.chapters.firstOrNull()?.dir?.parentFile ?: return 0
        val downData = bookDir.parentFile ?: return 0
        val root = File(downData, TRASH_DIR)
        if (!root.isDirectory) root.mkdirs()

        /**
         * 目标重名时**绝不覆盖**。
         *
         * ★ 2026-11-15：原来这里写的是 `if (dst.exists()) dst.deleteRecursively()`，
         *   等于"回收区里上次搬进去的那本，这次直接删掉"。回收区是用户眼里
         *   「我的源文件还在这儿」的地方，偷偷删掉是最不能接受的失败方式
         *   —— 尤其它可能正是用户唯一的那份。改成加序号，一个字节都不删。
         */
        fun uniqueDst(dir: File, name: String): File {
            var c = File(dir, name)
            var i = 2
            while (c.exists()) {
                c = File(dir, "$name ($i)")
                i++
                if (i > 99) break
            }
            return c
        }

        /**
         * 尺寸用 `du -sk` 量（一次 native 遍历）。
         *
         * ★ 2026-11-15：原来是 `walkTopDown().sumOf { length() }`，在鸿蒙的
         *   bindfs 上每个文件都要过一次容器桥 —— 60 GB / 十几万页的库光"量一下"
         *   就要几分钟，和当初清理慢是同一个坑。
         */
        fun sizeOf(f: File): Long = nativeSize(f.absolutePath)

        // ① 整本都导过 → 整本一次改名，最快（1 次元数据操作）
        //
        //    但**回收区里已经有同名目录**时不能走这条路：那说明上次只搬了一部分，
        //    再整本 rename 会变成 `书名 (2)`，同一本书被拆进两个目录，用户根本认不出。
        //    这种情况交给 ② 逐章并入同一个目录。
        val allImported = b.chapters.isNotEmpty() &&
            b.chapters.all { imported[it.dir.name] == it.pages.size }
        val dstBook = File(root, bookDir.name)
        if (allImported && bookDir.exists() && !dstBook.exists()) {
            onProgress("正在移入回收区  ${b.title}")
            val bytes = sizeOf(bookDir)
            val ok = runCatching { bookDir.renameTo(dstBook) }.getOrDefault(false) && dstBook.isDirectory
            // ★ 2026-11-15：**必须校验**。原来这里不看返回值就直接 `return bytes`，
            //   而跨分区/权限不足时 renameTo 返回 false —— 用户看到"已移入回收区"，
            //   源文件其实原地没动、空间一点没释放，于是"清理了却还是满的"。
            //   失败就明确说出来，源保持原样（回收区的语义就是"不动数据"）。
            if (ok) return bytes
            onProgress("${b.title}  移入回收区失败（跨分区或权限不足），源文件未改动")
        }

        // ② 只导了一部分（或回收区已有同名目录）→ 逐章改名。
        //    **没导过的章节原样留在源里，绝不动。**
        var bytes = 0L
        var failed = 0
        for (ch in b.chapters) {
            if (imported[ch.dir.name] != ch.pages.size) continue
            if (!ch.dir.exists()) continue
            onProgress("正在移入回收区  ${b.title}\n${ch.name}")
            if (!root.isDirectory) root.mkdirs()
            if (!dstBook.isDirectory) dstBook.mkdirs()
            val dst = uniqueDst(dstBook, ch.dir.name)
            val ok = runCatching { ch.dir.renameTo(dst) }.getOrDefault(false) && dst.isDirectory
            if (ok) bytes += sizeOf(dst) else failed++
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
     * 把「整本都导入到书架」的源书目录 **搬到** DownData/喵阅可删除/。
     *
     * ★ 2026-11-15：为什么必须有这一步。源目录在 anco 安卓容器的 bindfs 上，
     *   逐页 unlink 每次都要过一次 FUSE 桥，实测 0.09 MB/s —— 清 60 G 要上百小时，
     *   `rm -rf` 也一样绕不过去。但鸿蒙侧的**系统文件管理器**能直接看到 DownData，
     *   从那边删目录不走这层桥。于是把「可删」的东西先归到一个文件夹，
     *   用户就能在系统文件管理器里一次删掉，几分钟完事。
     *
     * **只搬不删，完全可逆。** 判据（宁可漏、绝不误伤）：
     *   - origin 必须在书架索引里（ComicCache.list 的 originUri）
     *   - 该书必须有导入 manifest
     *   - 源书目录里除 Cover / 隐藏文件外的**每一个**条目，都必须是 manifest 里记着的章
     *     —— 只要有一章没导过，整本原样不动（孤本/半导入绝不会被搬走）
     *   - 全程只做目录级 readdir（File.list），不 stat 每一页，不枚举页文件
     *
     * 返回 Triple(已归集本数, 保留本数, rename 失败本数)。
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
        var moved = 0
        var kept = 0
        var failed = 0
        for ((i, cd) in dirs.withIndex()) {
            val origin = "ppcat://${cd.name}"
            val manifest = runCatching {
                loadManifest(File(ComicCache.dir(ctx), ComicCache.remoteId(origin)))
            }.getOrDefault(emptyMap())
            val names = (cd.list() ?: emptyArray())
                .filter { it != "Cover" && !it.startsWith(".") }
            val complete = origin in importedOrigins && manifest.isNotEmpty() &&
                names.isNotEmpty() && names.all { it in manifest }
            if (!complete) {
                kept++
                continue
            }
            onProgress("正在归集 ${i + 1}/${dirs.size}  ${cd.name.take(10)}")
            if (!dest.isDirectory) dest.mkdirs()
            var dst = File(dest, cd.name)
            var n = 2
            while (dst.exists()) {
                dst = File(dest, "${cd.name}($n)")
                n++
            }
            // 必须校验返回值：0.13.99 就是不检查，rename 失败了还报「已移入回收区」。
            val ok = runCatching { cd.renameTo(dst) }.getOrDefault(false) && dst.isDirectory
            if (ok) moved++ else failed++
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
