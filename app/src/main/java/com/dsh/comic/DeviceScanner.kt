package com.dsh.comic

import android.os.Environment
import java.io.File

/**
 * 按**文件路径**扫描手机上的漫画（区别于 LibraryScanner 走 SAF 的 DocumentFile）。
 *
 * 用武之地：
 * - 迅雷/夸克/浏览器下载目录（常见是 /sdcard/ThunderDownload 之类）
 * - 手机自带的 Download / Documents
 * - **外插 SD 卡**（挂在 /storage/XXXX-XXXX/）
 * 这些都靠「所有文件访问」权限直接读，不用再让用户一个个去 SAF 里翻。
 */
object DeviceScanner {

    /**
     * ⚠️ 不要直接用 File.listFiles 扫外部目录！
     *
     * Android 的 `UnixFileSystem.list0` 在 native 层用 `NewStringUTF` 解文件名，
     * 一旦某个文件名是**截断的非法 UTF-8**（实测：「出包王女三维?」这种），
     * JNI 会直接 `SIGABRT` 掉整个进程 —— try/catch 拦不住，是硬崩溃。
     *
     * `java.nio.file.Files.newDirectoryStream` 在 Java 层用 CharsetDecoder 解码，
     * 非法字节最多是替换字符或抛可捕获的异常，不会崩。
     * API < 26 没有 java.nio.file，只能退回（那种老机器上遇到坏文件名仍会崩，
     * 但至少新机器安全）。
     */
    fun safeList(dir: File): List<File> {
        if (!dir.isDirectory) return emptyList()
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            runCatching {
                java.nio.file.Files.newDirectoryStream(dir.toPath()).use { s ->
                    s.map { it.toFile() }
                }
            }.getOrNull() ?: emptyList()
        } else {
            runCatching { dir.listFiles()?.toList() }.getOrNull() ?: emptyList()
        }
    }

    data class Found(
        val file: File,
        val title: String,
        val kind: Comic.Kind,
        val bytes: Long,
        val pageCount: Int
    ) {
        val origin: String get() = file.absolutePath
    }

    /** 这些目录进去没意义，跳过省时间 */
    private val SKIP_DIRS = setOf(
        "Android", "data", "obb", "DCIM", "Pictures", "Movies", "Music", "Alarms",
        "Notifications", "Ringtones", "Podcasts", "MIUI", "backup", "Backups", "tencent",
        ".thumbnails", ".trash", ".cache", "logs", "Crash", "cache", "temp", "tmp",
        "Telegram", "WeChat", "MicroMsg", "QQ", "baidu", "BaiduNetdisk", "huawei",
        // 补丁/备份类目录 —— 实测 `所有补丁备份` 里塞着
        // zip 补丁（内容是 json 数据 + 零图片），会被按扩展名误收成漫画。
        // ⚠️ 注意别用「下划线前缀」一刀切：实测 `/本子/_delA1` 里其实装着
        // 6 部真漫画（`999973-1565374` 1000 张图那种），排掉会误伤用户真实内容。
        "所有补丁备份", "补丁备份", "补丁", "备份", "缓存", "回收"
    )

    /**
     * **图片文件夹的收录阈值：从 3 提到 8**。
     *
     * 实测误报（真机 /sdcard 扫描，e1_test 对照）：
     * `[Pixiv] abmayo`(3 张) —— 单张 pixiv 图，不是漫画
     * `【汉化】…万华镜1…`(5 张) —— ONS 模拟器游戏目录，不是漫画
     * `597535-999962`(4 张) —— 游戏/杂项
     * 而真漫画样本 `E1-漫画B` 也有 12 张 —— 所以阈值卡在 8 张能
     * 「滤掉零散图片、保留真漫画」。（章节目录那种一话几页的结构走 ChapterDir 另一条路，
     * 不受这里影响。）
     *
     * ⚠：阈值已收进 [FolderBookRule.MIN_IMAGES]（**两条扫描路径共用**）。
     * 这里保留一个别名只为兼容旧引用；**别再直接用它做判定**，否则又会分叉。
     */
    @Suppress("unused")
    private const val MIN_IMAGES_FOLDER = FolderBookRule.MIN_IMAGES

    /**
     * **压缩包（zip/cbz）的最小页数**。
     * 实测 `N2-小说打包.zip`（90.7 MB，纯 txt）被按扩展名当成漫画收进来。
     * ZipArchive 构造时已能数出包内图片数（无图会抛异常），
     * 这里再加一道下限：页数 < 5 的 zip 不当作漫画（防"小说/资料 zip 里夹一两张图"）。
     */
    private const val MIN_PAGES_ARCHIVE = 5

    /**
     * 只扫「漫画/下载类」目录。
     * 刻意**不收**通用的 Download / Documents —— 那里什么都有（学习资料、安装包…），
     * 扫出来几十个无关 PDF 反而是干扰。要手动挑的话用「导入漫画文件」。
     */
    fun downloadRoots(): List<File> {
        val ext = Environment.getExternalStorageDirectory() ?: File("/sdcard")
        val names = listOf(
            "ThunderDownload", "XunLei", "xunlei", "迅雷下载",     // 迅雷
            "QuarkDownloads", "QwenDownloads", "UCDownloads",     // 夸克 / UC
            "QQBrowser/download", "QQBrowser/下载",                // QQ 浏览器
            "Books", "Comics", "Manga", "manga",                  // 通用
            "漫画", "本子", "漫画下载"                              // 中文习惯
        )
        val out = ArrayList<File>()
        names.forEach { n -> File(ext, n).takeIf { it.isDirectory }?.let { out.add(it) } }
        return out
    }

    /**
     * 外插存储卡。可移动卡在 /storage/<UUID> 下（形如 1234-ABCD）。
     * emulated / self / sdcard0 都是内置存储的别名，排掉免得重复扫。
     */
    fun sdRoots(): List<File> {
        val storage = File("/storage")
        return safeList(storage)
            .filter { it.isDirectory }
            .filter { it.name !in setOf("emulated", "self", "sdcard0", "enc_emulated") }
            .filter { it.canRead() }
    }

    /** 所有候选根目录（下载目录 + SD 卡） */
    fun roots(): List<File> {
        val out = LinkedHashSet<File>()
        out.addAll(downloadRoots())
        out.addAll(sdRoots())
        return out.toList()
    }

    fun scan(onProgress: (String) -> Unit = {}): List<Found> = scanRoots(roots(), onProgress)

    /**
     * 扫描指定的若干根目录（[scan] 去掉"去哪找根目录"之后的**纯逻辑**）。
     *
     * 单独抽出来是为了能在 JVM 单测里用临时目录驱动它 —— 扫描逻辑一旦出错，
     * 用户看到的现象就是"我的漫画扫不出来"，而这类 bug 很难靠人工点几下发现。
     */
    fun scanRoots(roots: List<File>, onProgress: (String) -> Unit = {}): List<Found> {
        val out = ArrayList<Found>()
        val seen = HashSet<String>()
        for (root in roots) {
            onProgress("正在扫描 ${root.name}…")
            // 3 → 6。实测用户的 `/sdcard/本子` 是
            // `本子/_delA1/<批次>/<书>/`（深度 3）和 `本子/本子/本子/<书>`，
            // 还有 3 本在深度 4；按 3 会漏。目录列举很便宜，放宽到 6 没有性能问题
            // （真正的成本在"数图片"，而那只发生在被判定成书的目录上）。
            walk(root, 0, 6, out, seen, onProgress)
        }
        return out.sortedWith { a, b -> NaturalOrder.compare(a.title, b.title) }
    }

    /**
     * 子目录里有没有"自己就像一本书"的（直接装着 ≥ [FolderBookRule.MIN_IMAGES] 张图）。
     *
     * 判据统一在 [FolderBookRule]（与 SAF 那条路径 `LibraryScanner` 共用同一套规则，
     * 两边曾经各写一份、最后一处分叉出 bug —— 详见 [FolderBookRule] 的注释）。
     */
    private fun hasBookLikeSubdir(subDirs: List<File>): Boolean {
        for (d in subDirs) {
            var n = 0
            for (f in safeList(d)) {
                val name = f.name ?: continue
                if (f.isDirectory) continue
                if (name.startsWith(".")) continue
                if (LibraryScanner.kindOf(name) == null && ZipArchive.isImage(name)) n++
                if (FolderBookRule.looksLikeBook(n)) return true
            }
        }
        return false
    }

    private fun headOf(f: File): ByteArray? =
        runCatching { f.inputStream().use { ArchiveSniff.readHead(it) } }.getOrNull()

    private fun walk(
        dir: File, depth: Int, maxDepth: Int,
        out: MutableList<Found>, seen: HashSet<String>,
        onProgress: (String) -> Unit
    ) {
        if (depth > maxDepth) return
        val children = safeList(dir)
        if (children.isEmpty()) return
        var images = 0
        val subDirs = ArrayList<File>()

        for (f in children) {
            val name = f.name ?: continue
            if (name.startsWith(".")) continue
            if (f.isDirectory) {
                if (name in SKIP_DIRS) continue
                subDirs.add(f)
                continue
            }
            // 「章节目录 + 无扩展名页」的结构单独处理，避免误判。
            // 扩展名属于归档/PDF 时再读前 16 字节魔数纠偏（图片不读，零额外开销）：
            // 下载站常把 RAR 直接改名 .zip/.cbz（或反过来），按真实内容选解析器才不会误跳过。
            val extKind = LibraryScanner.kindOf(name)
            val kind = if (extKind != null) ArchiveSniff.resolve(headOf(f), extKind) else null
            when (kind) {
                Comic.Kind.ZIP -> {
                    // **必须验内容**，不能只看扩展名。
                    // 实测 `N2-小说打包.zip`（90.7 MB 纯 txt）就是这样被误收的。
                    // openFile 会数出包内图片数（无图直接抛异常），页数太少的一律跳过。
                    if (seen.add(f.absolutePath)) {
                        val pages = runCatching { ZipArchive.openFile(f).use { it.pageCount } }
                            .getOrDefault(0)
                        if (pages >= MIN_PAGES_ARCHIVE) {
                            out.add(Found(f, name.substringBeforeLast('.'), Comic.Kind.ZIP,
                                f.length(), pages))
                        }
                    }
                }
                Comic.Kind.RAR -> {
                    // rar 同样验内容（不只看扩展名）。
                    // 注意 rar 必须整文件流式读，这里拿到的是真实路径，成本可以接受；
                    // 页数太少的当作杂项/资料包跳过。
                    if (seen.add(f.absolutePath)) {
                        val pages = runCatching { RarArchive.openFile(f).use { it.pageCount } }
                            .getOrDefault(0)
                        if (pages >= MIN_PAGES_ARCHIVE) {
                            out.add(Found(f, name.substringBeforeLast('.'), Comic.Kind.RAR,
                                f.length(), pages))
                        }
                    }
                }
                Comic.Kind.PDF -> {
                    if (seen.add(f.absolutePath)) {
                        out.add(Found(f, name.substringBeforeLast('.'), Comic.Kind.PDF, f.length(), 0))
                    }
                }
                else -> if (ZipArchive.isImage(name)) images++
            }
        }

        if (FolderBookRule.isBookFolder(images, hasBookLikeSubdir(subDirs))) {
            // 直接装着图片 → 算一本，不再往里钻
            //
            // 判定条件里加了 `!hasBookLikeSubdir(subDirs)`。
            // 原实现只看图片数就判定成一本并**停止递归**，于是
            // 「根目录里有 8 张散图 + 若干本漫画子目录」时，根目录会吞掉整棵子树 ——
            // 用户的现象是"我明明有一堆漫画，扫出来只剩一个叫迅雷下载的东西"。
            // ⚠ 但也不能简单地改成"有子目录就递归"：真漫画目录常常带着一个
            // `特典/`、`scans/` 之类的小子目录，那样会把整本书弄丢。
            // 所以只在"子目录本身像一本书"时才让位给它。
            // 这套判据已抽到 [FolderBookRule]，**与 SAF 路径共用** ——
            // 因为上面这个 bug 后来在 SAF 路径（`LibraryScanner`）里原样复发了一次，
            // 根因正是"同一规则写了两遍、只改了一处"。
            if (seen.add(dir.absolutePath)) {
                onProgress("发现 ${dir.name}")
                out.add(Found(dir, dir.name, Comic.Kind.FOLDER, 0, images))
            }
        } else {
            for (d in subDirs) walk(d, depth + 1, maxDepth, out, seen, onProgress)
        }
    }
}
