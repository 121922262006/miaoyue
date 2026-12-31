package com.dsh.comic

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.dsh.comic.mihon.LoadedSource
import com.dsh.comic.mihon.MihonExtensionLoader
import com.dsh.comic.mihon.MihonHost
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File

/**
 * Mihon/Tachiyomi 扩展（实验）。
 *
 * 只加载用户自己导入的扩展 APK；扩展是第三方代码，执行前请确认来源可信。
 * 这里提供最小闭环：导入 APK → 列源 → 搜索 → 选章 → 下载进书架。
 */
class MihonActivity : AppCompatActivity() {

    private lateinit var listBox: LinearLayout
    private lateinit var statusView: TextView
    private var loaded: List<LoadedSource> = emptyList()

    private val importApk = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val dlg = Feedback.loading(this, "正在导入扩展…")
        lifecycleScope.launch {
            val apk = try {
                withContext(Dispatchers.IO) { MihonExtensionLoader.import(this@MihonActivity, uri) }
            } finally {
                // R25：异常/取消都关掉加载框，别让弹窗卡在已销毁的页面上
                dlg.dismiss()
            }
            if (apk == null) {
                Feedback.err(this@MihonActivity, "读取 APK 失败", 20)
            } else {
                Feedback.ok(this@MihonActivity, "已导入：${apk.name}", 20)
                refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MihonHost.init(this)
        setContentView(buildUi())
        refresh()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.cPage(this@MihonActivity))
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(12), dp(8))
        }
        val back = TextView(this).apply {
            text = "‹ 返回"
            textSize = 16f
            setTextColor(UiKit.cTitle(this@MihonActivity))
            setPadding(dp(8), dp(10), dp(12), dp(10))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "Mihon 扩展"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiKit.cTitle(this@MihonActivity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val importBtn = TextView(this).apply {
            text = "导入 APK"
            textSize = 14f
            setTextColor(UiKit.cTitle(this@MihonActivity))
            setPadding(dp(12), dp(10), dp(4), dp(10))
            setOnClickListener {
                importApk.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
            }
        }
        top.addView(back)
        top.addView(title)
        top.addView(importBtn)
        root.addView(top)

        val hint = TextView(this).apply {
            text = "扩展是第三方 APK，只加载你信任的文件。\n" +
                "搜索/章节/取图走扩展自己的实现；下载后存进书架。"
            textSize = 11f
            setTextColor(UiKit.cValue(this@MihonActivity))
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        root.addView(hint)

        val sv = ScrollView(this)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sv.addView(listBox)
        root.addView(sv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        statusView = TextView(this).apply {
            text = "正在加载…"
            textSize = 11f
            setTextColor(UiKit.cValue(this@MihonActivity))
            setPadding(dp(16), dp(6), dp(16), dp(12))
        }
        root.addView(statusView)
        return root
    }

    private fun refresh() {
        statusView.text = "正在加载扩展…"
        lifecycleScope.launch {
            val (list, errors) = withContext(Dispatchers.IO) {
                MihonExtensionLoader.loadAll(this@MihonActivity)
            }
            loaded = list
            render(errors)
        }
    }

    private fun render(errors: List<com.dsh.comic.mihon.ExtensionError>) {
        val errorCount = errors.size
        listBox.removeAllViews()
        if (loaded.isEmpty()) {
            val empty = TextView(this).apply {
                text = if (errorCount == 0) {
                    "还没有扩展。点右上角「导入 APK」，选择 Mihon/Tachiyomi 的扩展 APK。"
                } else {
                    "没有加载出可用的源；$errorCount 个扩展加载失败，看底部状态。"
                }
                textSize = 13f
                setTextColor(UiKit.cValue(this@MihonActivity))
                setPadding(dp(16), dp(24), dp(16), dp(24))
            }
            listBox.addView(empty)
        } else {
            loaded.groupBy { it.packageName }.forEach { (pkg, group) ->
                listBox.addView(UiKit.groupTitle(this, pkg))
                group.forEach { ls ->
                    val row = UiKit.rowChevron(
                        this,
                        R.drawable.ic_discover,
                        ls.source.name,
                        (ls.source as? eu.kanade.tachiyomi.source.CatalogueSource)?.lang ?: "",
                    ) { searchDialog(ls.source) }
                    row.setOnLongClickListener {
                        confirmDelete(ls)
                        true
                    }
                    listBox.addView(row)
                }
            }
        }
        if (errors.isNotEmpty()) {
            listBox.addView(UiKit.rowAction(
                this,
                R.drawable.ic_warn,
                "查看扩展加载错误（${errors.size}）",
                "点开看原因",
            ) {
                AlertDialog.Builder(this)
                    .setTitle("扩展加载错误")
                    .setMessage(errors.joinToString("\n\n") { "${it.apk.name}\n${it.message}" })
                    .setPositiveButton("知道了", null)
                    .show()
            })
        }
        statusView.text = "已加载 ${loaded.size} 个源" +
            if (errorCount > 0) "；$errorCount 个扩展加载失败" else ""
    }

    private fun confirmDelete(ls: LoadedSource) {
        AlertDialog.Builder(this)
            .setTitle("删除这个扩展？")
            .setMessage("${ls.packageName}\n\n只会删除导入的 APK，不会动书架里已下载的内容。")
            .setPositiveButton("删除") { _, _ ->
                MihonExtensionLoader.delete(this, ls.apk)
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun searchDialog(source: Source) {
        val et = EditText(this).apply {
            hint = "书名 / 关键词"
            inputType = InputType.TYPE_CLASS_TEXT
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        AlertDialog.Builder(this)
            .setTitle("搜索 · ${source.name}")
            .setView(et)
            .setPositiveButton("搜索") { _, _ -> doSearch(source, et.text.toString().trim()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doSearch(source: Source, query: String) {
        if (query.isEmpty()) return
        val dlg = Feedback.loading(this, "正在搜索…")
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching { source.getSearchManga(1, query, source.getFilterList()) }
                }
            } finally {
                dlg.dismiss()
            }
            val page = result.getOrNull()
            if (page == null) {
                val e = result.exceptionOrNull()
                android.util.Log.e("MihonActivity", "search failed", e)
                Feedback.err(this@MihonActivity, "搜索失败：${e?.message ?: e?.javaClass?.simpleName}", 30)
                return@launch
            }
            if (page.mangas.isEmpty()) {
                Feedback.info(this@MihonActivity, "没有搜到结果", 20)
                return@launch
            }
            val list = page.mangas
            val labels = list.map { m ->
                m.title + if (m.author.isNullOrBlank()) "" else " · ${m.author}"
            }.toTypedArray()
            AlertDialog.Builder(this@MihonActivity)
                .setTitle("搜索结果 · ${list.size}")
                .setItems(labels) { _, i -> openManga(source, list[i]) }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun openManga(source: Source, manga: SManga) {
        val dlg = Feedback.loading(this, "正在读取章节…")
        lifecycleScope.launch {
            val update = try {
                withContext(Dispatchers.IO) {
                    runCatching { source.getMangaUpdate(manga, emptyList(), true, true) }.getOrNull()
                }
            } finally {
                dlg.dismiss()
            }
            if (update == null) {
                Feedback.err(this@MihonActivity, "读取详情失败", 20)
                return@launch
            }
            val chapters = update.chapters.sortedByDescending { it.chapter_number }
            if (chapters.isEmpty()) {
                Feedback.info(this@MihonActivity, "这本没有章节", 20)
                return@launch
            }
            // R64：整本全选下载 —— 章节弹窗改 RecyclerView 多选，全选覆盖全部章节（展示上限 300 仅影响列表渲染）
            val cached = ComicCache.list(this@MihonActivity).map { it.originUri }.toHashSet()
            val items = chapters.map { c ->
                val done = "mihon://${source.id}/${manga.url}/${c.url}" in cached
                ChapterSelect.Item(
                    key = c.url,
                    title = c.name.ifBlank { "未命名章节" },
                    subtitle = listOfNotNull(
                        c.scanlator?.takeIf { it.isNotBlank() },
                        "已下载".takeIf { done },
                    ).joinToString(" · "),
                    downloaded = done,
                )
            }
            val byUrl = chapters.associateBy { it.url }
            ChapterSelectDialog.show(
                this@MihonActivity,
                "${manga.title.ifBlank { "Mihon 漫画" }} · ${chapters.size} 章",
                items,
                300,
            ) { chosen ->
                val sel = chosen.mapNotNull { byUrl[it.key] }
                if (sel.isEmpty()) return@show
                val n = enqueueMihonBatch(source, manga, sel)
                if (n > 0) {
                    Feedback.ok(this@MihonActivity, "已加入下载队列 $n 章，可在「缓存」页查看进度", 24)
                } else {
                    Feedback.info(this@MihonActivity, "所选章节已在下载队列中", 20)
                }
            }
        }
    }

    /** R64：把选中的 Mihon 章节一次性投入全局下载队列（复用暂停/重试/前台保活）。 */
    private fun enqueueMihonBatch(source: Source, manga: SManga, chapters: List<SChapter>): Int {
        DownloadQueue.attach(this)
        return DownloadQueue.enqueueMihon(source, manga, manga.title, chapters)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}

/** R23：Mihon 章下载的落盘小工具（纯函数，便于 JVM 单测）。 */
internal object MihonDownload {

    /**
     * R64：下载一章 Mihon 扩展章节（供 DownloadQueue 队列任务调用，运行在 IO 线程）。
     *
     * 与旧版单章直下的落盘规则完全一致：先写 `.tmp` 临时目录，全部成功后再整体替换旧目录；
     * 失败 / 取消 / 成功都会清掉残留临时目录。成功返回成功页数；无可下载页或一页都没成功抛异常，
     * 由队列统一标失败并走自动重试 / 手动重试。
     */
    suspend fun fetchChapter(
        ctx: Context,
        source: Source,
        manga: SManga,
        chapter: SChapter,
        onProgress: (String) -> Unit = {},
    ): Int {
        val pages = source.getPageList(chapter)
        if (pages.isNullOrEmpty()) throw IllegalStateException("这一章没有可下载的页面")
        val title = manga.title.ifBlank { "Mihon 漫画" }
        val chapterTitle = chapter.name.ifBlank { "未命名章节" }
        val origin = "mihon://${source.id}/${manga.url}/${chapter.url}"
        val id = ComicCache.remoteId(origin)
        val dir = File(ComicCache.dir(ctx), id)
        val tmp = File(dir.parentFile, dir.name + ".tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        var bytes = 0L
        var ok = 0
        try {
            for (i in pages.indices) {
                val page = pages[i]
                val http = source as? HttpSource
                val request = http?.let { runCatching { it.getImageRequest(page) }.getOrNull() }
                    ?: runCatching {
                        val raw = page.imageUrl?.takeIf { it.isNotBlank() }
                            ?: http?.getImageUrl(page)
                            ?: page.url
                        val url = resolvePageUrl(source, chapter, raw) ?: return@runCatching null
                        Request.Builder()
                            .url(url)
                            .headers(http?.headers ?: Headers.Builder().build())
                            .build()
                    }.getOrNull()
                    ?: continue
                val client = http?.client ?: MihonHost.network.client
                runCatching {
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@use
                        val body = response.body ?: return@use
                        val data = body.bytes()
                        File(tmp, pageFileName(i)).writeBytes(data)
                        bytes += data.size
                        ok++
                    }
                }
                if (i % 5 == 0) onProgress("正在下载 ${i + 1}/${pages.size}")
            }
            if (ok == 0) throw IllegalStateException("下载失败：没有一页成功")
            if (!commit(tmp, dir)) throw IllegalStateException("下载失败：写入缓存目录失败")
            ComicCache.registerDir(ctx, id, "$title · $chapterTitle", ok, bytes, origin, bookTitle = title)
            return ok
        } finally {
            // commit 成功后 tmp 已改名不存在；失败/取消时清掉残留临时目录
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    /** 扩展有时返回相对图片路径；按章节地址 / baseUrl 解析成绝对地址。 */
    private fun resolvePageUrl(source: Source, chapter: SChapter, raw: String): String? {
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        val http = source as? HttpSource
        val bases = listOfNotNull(
            http?.let { runCatching { it.getChapterUrl(chapter) }.getOrNull() },
            http?.baseUrl,
        )
        for (base in bases) {
            val resolved = runCatching {
                base.toHttpUrlOrNull()?.resolve(raw)?.toString()
            }.getOrNull()
            if (!resolved.isNullOrBlank()) return resolved
        }
        return null
    }
    /** 页码 —— 固定 Locale.US，避免阿拉伯数字区域生成非 ASCII 文件名。 */
    fun pageFileName(i: Int): String = String.format(java.util.Locale.US, "%05d.jpg", i)

    /**
     * 把临时目录换成正式目录：仅当新目录有内容时替换。
     * 先删旧目录再 rename；rename 失败则退回逐文件拷贝，仍失败返回 false（调用方删临时目录）。
     */
    fun commit(tmp: File, target: File): Boolean {
        if (!tmp.isDirectory || tmp.listFiles().isNullOrEmpty()) return false
        target.deleteRecursively()
        if (tmp.renameTo(target)) return true
        return runCatching {
            target.mkdirs()
            tmp.listFiles()?.forEach { f ->
                if (f.isFile) f.copyTo(File(target, f.name), overwrite = true)
            }
            tmp.listFiles().isNullOrEmpty() || target.listFiles()?.isNotEmpty() == true
        }.getOrDefault(false)
    }
}
