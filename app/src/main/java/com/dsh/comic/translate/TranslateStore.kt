package com.dsh.comic.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.dsh.comic.AtomicWrite
import com.dsh.comic.ComicCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 单页译文记录。 */
data class PageTranslation(
    val index: Int,
    val bubbles: List<Bubble>,
    /** 原文 → 译文 */
    val zh: Map<String, String>,
    /** 渲染页文件名；null = 只存了文本、没渲染 */
    val rendered: String?,
    val updatedAt: Long,
)

/**
 * 译文持久化：**原文与译文一起存**，渲染页单独落盘。
 *
 * ## 目录约定
 * ```
 * <files>/translate/<bookKey>/
 * manifest.json 每页的气泡几何 + 原文 + 译文
 * 12.jpg 第 12 页的渲染结果（覆盖了译文）
 * ```
 *
 * ## 为什么源书永不改写
 * 漫画文件是用户的原始资产。译文只写到独立目录，阅读器按开关决定读哪一份 ——
 * "撤销"就是删掉渲染文件，原始页一个字节都没动过。
 *
 * ## 为什么要存原文
 * 用户要求"保留原文以便回退"。manifest 里逐气泡存了 [Bubble.text]，
 * 所以即使渲染页删了，原文和译文对照仍在，可以随时重新渲染。
 */
object TranslateStore {

    private const val SCHEMA_VERSION = 1

    fun dir(ctx: Context, bookKey: String): File =
        File(File(ctx.filesDir, "translate"), sanitize(bookKey))

    fun manifest(ctx: Context, bookKey: String): File = File(dir(ctx, bookKey), "manifest.json")

    fun renderedFile(ctx: Context, bookKey: String, index: Int): File =
        File(dir(ctx, bookKey), "$index.jpg")

    private fun sanitize(key: String): String =
        key.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    /**
     * 把**书级** key 反解成「这本书已经落盘的各章 key」（审核修正）。
     *
     * ## 为什么需要它
     * 译文一律按**章级** key 存（`TranslateRunner.storeKey` 就是章的 key），
     * 而 UI 上有几处只有书级 key（`源id|书名`）。两者之间**没有文本关系**：
     * 在线章的 key 是缓存条目的名字（目录型是 `<md5>`、文件型是 `<md5><ext>`，
     * 见 [ComicCache.keyOfEntry]），不是"书 key + 后缀"，所以前缀匹配行不通，
     * 只能反查缓存索引。
     *
     * ⚠ 反解必须与**阅读器写入时**的 key 逐字相同（`ReaderActivity.chapterKeyOf`
     * → `ChapterWindow.Seg.key` → `Comic.key`）。真机踩过：`keyOfEntry` 早先给目录型
     * 条目多加了 `.bin`，本函数于是返回一堆不存在的键，清除时"提示成功、实际没清"。
     *
     * 之前「清除本书译文」直接拿书级 key 去 `clear`，在线多章书上删的是一个
     * 根本不存在的目录 → 提示「已清除 0 页」，脏数据与断点一点没清。
     *
     * ## 怎么认「同一本书」
     * 先看缓存条目里记的 `bookTitle`（[ComicCache.Entry.bookTitle]，抓章时落盘）：
     * 有就**精确比对**，这是唯一可靠的判据。
     * 老条目没有这个字段，才回退到「`originUri` 是同一个源 + 标题等于书名或以
     * 「书名 · 」开头」——回退会误伤《X》与《X · 番外》这种书名互为前缀的组合
     * （真机复现：清《本地测试漫画》把《本地测试漫画 · 番外》的译文也删了），
     * 所以新缓存一律带书名。
     *
     * 只有**下载/打开过**的章才会有缓存条目，而没有条目的章本来也不可能存过译文，
     * 所以对「清除本书译文」来说这个集合是够用的。
     *
     * 本地单文件书没有 `|`：书 key 就是章 key，原样返回。
     */
    fun chapterKeysOfBook(ctx: Context, bookKey: String): List<String> {
        val bar = bookKey.indexOf('|')
        if (bar <= 0 || bar == bookKey.length - 1) return listOf(bookKey)
        val srcId = bookKey.substring(0, bar)
        val bookTitle = bookKey.substring(bar + 1)
        val prefix = "online:$srcId:"
        val out = LinkedHashSet<String>()
        runCatching {
            ComicCache.list(ctx).forEach { e ->
                if (!e.originUri.startsWith(prefix)) return@forEach
                // ① 新条目：缓存时记了书名，**精确比对**即可。
                // 不要退化成标题前缀猜法 —— 《X》与《X · 番外》互为前缀，
                // 猜法会把番外的译文一起清掉（真机复现）。
                if (e.bookTitle.isNotEmpty()) {
                    if (e.bookTitle != bookTitle) return@forEach
                } else {
                    // ② 老条目（升级前缓存，没有 bookTitle）：只能靠标题猜，
                    // 判据是「等于书名」或「书名 · 章名」（SourceEngine.titleOf 的格式）。
                    // 已知会误伤书名互为前缀的书，属于可接受的降级。
                    val t = e.title
                    if (t != bookTitle && !t.startsWith("$bookTitle · ")) return@forEach
                }
                out += ComicCache.keyOfEntry(e)
            }
        }
        return out.toList()
    }

    /**
     * 读路径的进程内快照。
     *
     * ## 为什么需要
     * `savePage` 是「读全表 → 改一页 → 写全表」，而 [load] 每次都要把整份
     * `manifest.json` 解析回对象。整章翻译时这就是 **O(页数²)** 的解析量：
     * 一本 500 页的书，第 500 页那次写入要先把前面 499 页的 JSON 全部重新
     * `JSONObject()` 一遍（含每个气泡的 Rect、原文、译文）。真机上翻到后半本
     * 越来越慢，一部分就是这个。
     *
     * ## 失效判据
     * `写代数 + 绝对路径 + mtime + length + 文件内容哈希`。写代数（[writeGen]）与内容哈希是
     * 必需的 —— 同一毫秒内连写两次、或外部工具同长度改写，`mtime + length` 会误判"没变"；
     * 解析失败/读失败的结果不进快照（坏文件修好后必须能重新加载）。
     * 写路径（[writeManifest]）成功后立刻预填快照（哈希用落盘文本算，与读路径同一口径），
     * 所以"写完再读"也不需要解析。
     *
     * 只留最近一份：阅读器一次只看一章，翻译队列串行，没有多本并发的场景。
     */
    private class Snap(val stamp: String, val pages: Map<Int, PageTranslation>)

    @Volatile private var snap: Snap? = null

    /** 本进程内对该文件的写入次数（见 [Snap]）。 */
    private val writeGen = java.util.concurrent.atomic.AtomicLong()

    private fun stampOf(f: File, contentHash: Int): String =
        "${writeGen.get()}|${f.absolutePath}|${f.lastModified()}|${f.length()}|$contentHash"

    /** 读出全书已翻译页（只读 manifest，不碰图片）。 */
    fun load(ctx: Context, bookKey: String): Map<Int, PageTranslation> {
        val f = manifest(ctx, bookKey)
        if (!f.exists()) {
            val empty = emptyMap<Int, PageTranslation>()
            snap = Snap(stampOf(f, 0), empty)
            return empty
        }
        val txt = runCatching { f.readText() }.getOrNull()
        if (txt == null) {
            // 读/解析失败不进快照：坏文件被修好后不能一直返回缓存的空表（否则要再写一次才刷新）。
            snap = null
            return emptyMap()
        }
        // 内容指纹：同毫秒、同长度的外部改写也能被检出（不能只靠 mtime + length）。
        // 读盘取文本只花一次顺序读 + hashCode，**解析（JSONObject/PageTranslation）才是大头**；
        // 指纹命中直接用快照，省掉的仍是整份 manifest 的解析（见 [Snap]）。
        val stamp = stampOf(f, txt.hashCode())
        snap?.let { if (it.stamp == stamp) return it.pages }
        val pages = runCatching {
            val root = JSONObject(txt)
            val pages = root.optJSONObject("pages") ?: return@runCatching emptyMap()
            val out = HashMap<Int, PageTranslation>()
            val keys = pages.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val idx = k.toIntOrNull() ?: continue
                val obj = pages.optJSONObject(k) ?: continue
                out[idx] = PageTranslation(
                    index = idx,
                    bubbles = parseBubbles(obj.optJSONArray("bubbles")),
                    zh = parseMap(obj.optJSONObject("zh")),
                    rendered = obj.optString("rendered").takeIf { it.isNotEmpty() },
                    updatedAt = obj.optLong("updatedAt"),
                )
            }
            out
        }.getOrNull()
        if (pages == null) {
            snap = null
            return emptyMap()
        }
        snap = Snap(stamp, pages)
        return pages
    }

/**
     * 两个气泡是否是「同一个位置」（合并去重用）。
     *
     * 判据用**矩形重叠**而不是文本相等：OCR 同一位置两次识别的文字常有一两个字的
     * 差异（`かんけい` vs `かんけい`），按文本比会被当成新气泡重复叠加，
     * 页面上就会出现两个重叠的译文框。
     */
    /** 两个框是否有任何重叠（哪怕 1 像素）。用于「同文本必然同一处」的判定。 */
    private fun overlaps(a: Bubble, b: Bubble): Boolean {
        val ra = a.rect; val rb = b.rect
        return minOf(ra.right, rb.right) > maxOf(ra.left, rb.left) &&
            minOf(ra.bottom, rb.bottom) > maxOf(ra.top, rb.top)
    }

    private fun sameSpot(a: Bubble, b: Bubble): Boolean {
        val ra = a.rect; val rb = b.rect
        val iw = minOf(ra.right, rb.right) - maxOf(ra.left, rb.left)
        val ih = minOf(ra.bottom, rb.bottom) - maxOf(ra.top, rb.top)
        if (iw <= 0 || ih <= 0) return false
        val inter = iw.toLong() * ih
        val small = minOf(ra.width().toLong() * ra.height(), rb.width().toLong() * rb.height())
        if (small <= 0L) return false
        return inter * 2 >= small      // 小框有一半以上被盖住即视为同一处
    }
    /**
     * 写入一页结果（**原子写**：临时文件 + rename，避免断电/被杀导致 manifest 半截）。
     *
     * @param bitmap 传入则同时落盘渲染页（JPEG q=90）
     */
    @Synchronized
    fun savePage(
        ctx: Context,
        bookKey: String,
        index: Int,
        bubbles: List<Bubble>,
        zh: Map<String, String>,
        bitmap: Bitmap? = null,
    ) {
        runCatching {
            val d = dir(ctx, bookKey)
            d.mkdirs()

            var renderedName: String? = null
            if (bitmap != null) {
                val out = renderedFile(ctx, bookKey, index)
                val tmp = File(out.path + ".tmp")
                tmp.outputStream().use { os ->
                    // q=90：文字边缘要清晰，压太狠会糊；体积与质量的折中
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, os)
                }
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
                renderedName = out.name
            }

            val all = load(ctx, bookKey).toMutableMap()
            // 【整本翻译「越跑越生肉」根因】：原先是**整页覆盖写**。
            //
            // 现象：手动翻过第 12 页（5 处译文）后跑「翻译整本」，同一页只剩 1 处译文，
            // 而且越跑越差。原因是 OCR 每次识别的气泡集合并不完全一致（同一页这次
            // 5 块、下次 2 块），覆盖写会把上一次已翻好的气泡直接抹掉。
            //
            // 改成**合并**：旧记录的气泡与译文保留，新结果只做补充（同一位置去重）。
            // 重复跑只会让覆盖变多，不可能变少。
            val prev = all[index]
            all[index] = if (prev == null) {
                PageTranslation(index, bubbles, zh, renderedName, System.currentTimeMillis())
            } else {
                val zhMerged = LinkedHashMap<String, String>(prev.zh).apply { putAll(zh) }
                val bubbleMerged = ArrayList<Bubble>(prev.bubbles)
                var added = 0
                for (b in bubbles) {
                    // **同文本 + 有重叠**也算同一处。
                    //
                    // 原来只比位置（小框被盖住一半）。但 OCR 每次返回的框会略有偏移，
                    // 同一句话两次的框经常只重叠 30~40% → 判定失败 → 又加一条。
                    // 真机实测：第 17 页被翻了 22 次，气泡数从 13 长到 **30**，
                    // 页面上同一句译文叠了两三遍。
                    //
                    // 文本相同 + 有任何重叠 → 必然是同一处。
                    // 不能只靠文本：`……`「あ」这类短句在页面不同位置合法地出现多次，
                    // 所以必须叠加「有重叠」这个条件。
                    val dup = bubbleMerged.any { old ->
                        sameSpot(old, b) || (old.text == b.text && overlaps(old, b))
                    }
                    if (!dup) { bubbleMerged.add(b); added++ }
                }
                // 渲染图只在「本次没有新增气泡」时才算最新；否则置空，让上层按
                // bubbles+zh 重画 —— 否则旧译文因为不在新渲染图里而看不见。
                val keepRendered = if (added == 0) (renderedName ?: prev.rendered) else null
                PageTranslation(index, bubbleMerged, zhMerged, keepRendered, System.currentTimeMillis())
            }
            writeManifest(ctx, bookKey, all)
        }
    }

    /**
     * 手动改一句译文：只替换 [original] 对应的译文，其余原样保留。
     *
     * ## 为什么渲染图必须置空
     *
     * 用户改完译文后看到的应该是新字。`savePage` 的合并语义在「没有新增气泡」时
     * 会保留旧渲染图（那是给「重复跑同一页」用的），但手动改译文恰恰没有新气泡 ——
     * 若沿用那条逻辑，旧图还盖着旧字，用户会以为改动没生效。
     * 所以这里显式把 [PageTranslation.rendered] 置 null，上层据此重渲。
     *
     * 纯函数、不碰 Context，便于单测。
     *
     * @return 修改后的页；若 [original] 在这页不存在则返回 null（不改动、调用方提示）
     */
    internal fun applyManualEdit(
        page: PageTranslation,
        original: String,
        newZh: String,
    ): PageTranslation? {
        if (original !in page.zh) return null
        val trimmed = newZh.trim()
        if (trimmed == page.zh[original]) return page.copy(rendered = null)
        val updated = LinkedHashMap(page.zh).apply { put(original, trimmed) }
        return page.copy(zh = updated, rendered = null, updatedAt = System.currentTimeMillis())
    }

    /**
     * 把手动改写的译文落盘：更新 manifest + 删掉旧的渲染页文件。
     *
     * 渲染页必须真删文件，光把 manifest 里的 [PageTranslation.rendered] 置 null 不够 ——
     * 阅读器另有按文件名直接读图的路径（`ReaderActivity` 的 `renderedFile`），
     * 留着旧 jpg 就还会显示旧字。
     *
     * @return true = 这一页确实存在该原文并已落盘
     */
    // @Synchronized（v0.13.465）：与 savePage 同一把锁。两者都是「读全表 → 改 → 写全表」，
    // 手动改译文和整章翻译并行时不同步会互相覆盖（改完的那句被后台写回抹掉）。
    @Synchronized
    fun updateTranslation(
        ctx: Context,
        bookKey: String,
        index: Int,
        original: String,
        newZh: String,
    ): Boolean {
        val all = load(ctx, bookKey).toMutableMap()
        val page = all[index] ?: return false
        val edited = applyManualEdit(page, original, newZh) ?: return false
        all[index] = edited
        runCatching { renderedFile(ctx, bookKey, index).delete() }
        writeManifest(ctx, bookKey, all)
        return true
    }

    /**
     * 整表回写（导入用）。与 [savePage] 共用同一套写盘格式和原子写策略。
     *
     * 特意暴露它而不是让调用方自己拼 JSON——manifest 的 schemaVersion 和字段口径
     * 只能有一个来源，否则版本升级时导入路径会静默写 old 格式。
     */
    // @Synchronized（v0.13.465）：整表回写也是读-改-写，与 savePage 共用同一把锁防丢页
    @Synchronized
    fun saveAll(ctx: Context, bookKey: String, pages: Map<Int, PageTranslation>) =
        writeManifest(ctx, bookKey, pages)

    private fun writeManifest(ctx: Context, bookKey: String, pages: Map<Int, PageTranslation>) {
        val root = JSONObject().apply { put("schemaVersion", SCHEMA_VERSION); put("bookKey", bookKey) }
        val pageObj = JSONObject()
        for ((idx, p) in pages) {
            val arr = JSONArray()
            for (b in p.bubbles) {
                arr.put(JSONObject().apply {
                    put("l", b.rect.left); put("t", b.rect.top)
                    put("r", b.rect.right); put("b", b.rect.bottom)
                    put("v", b.vertical)
                    put("ja", b.text)
                })
            }
            val zhObj = JSONObject()
            for ((k, v) in p.zh) zhObj.put(k, v)
            pageObj.put(
                idx.toString(),
                JSONObject().apply {
                    put("bubbles", arr)
                    put("zh", zhObj)
                    put("rendered", p.rendered.orEmpty())
                    put("updatedAt", p.updatedAt)
                }
            )
        }
        root.put("pages", pageObj)
        val serialized = root.toString()
        val ok = runCatching { AtomicWrite.write(manifest(ctx, bookKey), serialized) }
            .getOrDefault(false)
        // ★ 写成功之后**立刻预填快照** —— 下一次 `load()` 不必把刚写出去
        //   的整份 JSON 再解析回来（这是 savePage 的必经路径，等于省掉一半解析）。
        //   写失败就不预填：宁可下次重新读盘，也不要让内存里有一份磁盘上没有的数据。
        //   `writeGen` 必须推进：同一毫秒连写两次、长度又相同的话，
        //   光靠 mtime + length 会误判"没变"，读到上一版。
        if (ok) {
            writeGen.incrementAndGet()
            // 内容指纹与 load 口径一致（落盘文本的哈希），外部同 mtime/长度改写也能失效。
            // `toMap()` 是浅拷贝（只复制引用），价格可忽略，但能防止调用方之后继续改
            // 传入的 map 时污染快照。
            snap = Snap(stampOf(manifest(ctx, bookKey), serialized.hashCode()), pages.toMap())
        }
    }

    private fun parseBubbles(arr: JSONArray?): List<Bubble> {
        if (arr == null) return emptyList()
        val out = ArrayList<Bubble>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ja = o.optString("ja")
            if (ja.isEmpty()) continue
            out += Bubble(
                rect = Rect(o.optInt("l"), o.optInt("t"), o.optInt("r"), o.optInt("b")),
                text = ja,
                lines = listOf(ja),
                vertical = o.optBoolean("v"),
            )
        }
        return out
    }

    private fun parseMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = HashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.optString(k)
        }
        return out
    }

    /** 该书已渲染的页数（设置页展示用）。 */
    fun renderedCount(ctx: Context, bookKey: String): Int =
        load(ctx, bookKey).values.count { !it.rendered.isNullOrEmpty() }

    /** 清空一本书的译文（**只删我们自己的目录**，不碰源书）。 */
    fun clear(ctx: Context, bookKey: String): Int {
        val d = dir(ctx, bookKey)
        // 先丢快照：目录不存在的提前返回不能让旧页留在内存快照里，否则下次 load
        // 会按旧 mtime/length 命中缓存，读到已删的页。
        snap = null
        if (!d.exists()) return 0
        var freed = 0L
        d.listFiles()?.forEach { f -> freed += f.length(); f.delete() }
        d.delete()
        return (freed / 1024).toInt()
    }

    /**
     * **清空所有书的译文**（整目录删除）。
     *
     * ## 为什么需要
     *
     * 单本清理的入口在阅读器长按菜单里，但「书架上每本书都被翻过、而且都是旧版本
     * 留下的脏数据」这种情况，一本本点根本清不完。真机现场：3070 条翻译记录里
     * 300 个页被重复翻过（第 7 页 24 次），气泡从 13 涨到 30。
     *
     * ## 只删自己造的东西
     *
     * `files/translate/` 整个目录都是译文与渲染图，源漫画文件一个字节都不在里面，
     * 所以整目录删是安全的。顺带把各书的 `task.json` 断点也带走 —— 不清断点的话，
     * 「清除后重翻」会被断点直接快进跳过。
     *
     * @return 释放的 KB
     */
    fun clearAll(ctx: Context): Int {
        val root = File(ctx.filesDir, "translate")
        // 整目录删除后进程内快照一并作废：目录不存在的提前返回也不能留旧页。
        snap = null
        if (!root.exists()) return 0
        var freed = 0L
        runCatching {
            root.walkTopDown().filter { it.isFile }.forEach { freed += it.length() }
        }
        root.deleteRecursively()
        return (freed / 1024).toInt()
    }

    /** 全部译文占用的 KB（给设置页显示「当前占用」用）。 */
    fun totalBytesKb(ctx: Context): Int {
        val root = File(ctx.filesDir, "translate")
        if (!root.exists()) return 0
        var total = 0L
        runCatching { root.walkTopDown().filter { it.isFile }.forEach { total += it.length() } }
        return (total / 1024).toInt()
    }

    /** 有多少本书存过译文（给确认框显示数量用）。 */
    fun bookCount(ctx: Context): Int {
        val root = File(ctx.filesDir, "translate")
        if (!root.exists()) return 0
        return root.listFiles()?.count { it.isDirectory } ?: 0
    }
}
