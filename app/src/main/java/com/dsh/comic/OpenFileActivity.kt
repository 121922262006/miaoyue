package com.dsh.comic

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.dsh.comic.novel.Novel
import com.dsh.comic.novel.NovelImporter
import com.dsh.comic.novel.NovelParseException
import com.dsh.comic.novel.NovelSniff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 接住「用其他应用打开 / 分享到喵阅」的文件。
 *
 * 落点设计：**先收进喵阅自己的书库**（filesDir/comics 或 filesDir/novels）再打开。
 * 因为系统给的 content:// 授权是临时的，活动一结束就失效；
 * 收进来之后才真正属于喵阅，断源也能读——这正是「把漫画下到喵阅里」的做法。
 *
 * R109：除漫画归档 / PDF 外，也接收小说书架支持的 `.txt/.epub/.fb2/.docx/.mobi/...`
 * （去向由 [IncomingFileRoute] 纯逻辑判定），单本成功后可一键进入对应阅读器。
 */
class OpenFileActivity : AppCompatActivity() {

    private data class Incoming(
        val uri: Uri,
        val name: String,
        val route: IncomingFileRoute.Decision,
    )

    private lateinit var icon: ImageView
    private lateinit var title: TextView
    private lateinit var message: TextView
    private lateinit var progress: ProgressBar
    private lateinit var actions: LinearLayout

    private var items: List<Incoming> = emptyList()
    private var lastComic: ComicCache.Entry? = null
    private var lastNovel: Novel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_open_file)
        H.log("onCreate action=${intent?.action} data=${intent?.data} type=${intent?.type}")

        icon = findViewById(R.id.icon)
        title = findViewById(R.id.title)
        message = findViewById(R.id.message)
        progress = findViewById(R.id.progress)
        actions = findViewById(R.id.actions)

        items = collectUris(intent).mapNotNull { u ->
            val name = displayName(u) ?: u.lastPathSegment?.substringAfterLast('/') ?: "未命名"
            // 网盘 / 下载器常给无扩展名或 .bin 的通用文件名，补一次文件头识别：
            // 漫画归档 16 字节即可；R114 小说嗅探需读 MOBI 60..67 / FB2 根元素，统一读 256 字节
            val head = runCatching {
                contentResolver.openInputStream(u)?.use {
                    ArchiveSniff.readHead(it, maxOf(ArchiveSniff.HEAD_BYTES, NovelSniff.HEAD_BYTES))
                }
            }.getOrNull()
            val route = IncomingFileRoute.decide(name, head)
            H.log("uri=$u name=$name target=${route.target} kind=${route.kind} legacyDoc=${route.legacyDoc}")
            if (route.accepted) Incoming(u, name, route) else null
        }

        if (items.isEmpty()) {
            showProblem(
                "这个文件喵阅读不了",
                "漫画支持 .cbz / .zip / .cbr / .rar / .pdf（也按文件内容识别）；" +
                    "小说支持 .txt / .epub / .fb2 / .docx / .mobi / .azw3。\n" +
                    "收到的可能是别的类型，或者没有读取权限。"
            )
            return
        }

        val first = items.first().name
        icon.setImageResource(R.drawable.ic_book)
        title.text = if (items.size == 1) first else "收到 ${items.size} 个文件"
        // 体积要写进确认文案：142 MB 和 1.2 GB 的用户，决定不一样。
        // 拿不到 SIZE 就整句不出现，不补一个「未知大小」——那句话没有信息量，只是噪声。
        val totalBytes = items.mapNotNull { it.sizeOf() }.takeIf { it.isNotEmpty() }?.sum()
        val sizeText = totalBytes?.let { Fmt.bytes(it) }
        message.text = when {
            items.size == 1 && sizeText != null ->
                "$sizeText · 要收进书架吗\n之后不用再依赖原来的 App"
            items.size == 1 ->
                "要收进书架吗\n之后不用再依赖原来的 App"
            sizeText != null ->
                "共 $sizeText · 全部收进书架？\n收进来后都归喵阅管"
            else ->
                "全部收进书架？\n收进来后都归喵阅管"
        }

        progress.visibility = View.GONE
        actions.visibility = View.VISIBLE
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_cancel)
            .setOnClickListener { finish() }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_ok)
            .setOnClickListener { doImport() }
    }

    private fun Incoming.sizeOf(): Long? = sizeOf(uri)

    private fun doImport() {
        actions.visibility = View.GONE
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            var ok = 0
            val failed = ArrayList<String>()
            lastComic = null
            lastNovel = null
            for ((i, item) in items.withIndex()) {
                val (uri, name, route) = item
                title.text = "正在收进书架"
                message.text = "${i + 1}/${items.size}  $name"
                when (route.target) {
                    IncomingFileRoute.Target.COMIC -> {
                        val kind = route.kind ?: continue
                        val c = Comic(uri, name.substringBeforeLast('.').ifBlank { name }, kind, 0, 0)
                        val res = withContext(Dispatchers.IO) {
                            runCatching { ComicCache.import(this@OpenFileActivity, c) }
                        }
                        val e = res.getOrNull()
                        if (e == null) {
                            H.log("import failed: $uri -> ${res.exceptionOrNull()}")
                            failed.add(name)
                        } else {
                            H.log("imported: ${e.title} id=${e.id} bytes=${e.bytes}")
                            ok++
                            lastComic = e
                            lastNovel = null
                        }
                    }
                    IncomingFileRoute.Target.NOVEL -> {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                NovelImporter.import(this@OpenFileActivity, name, uri.toString()) {
                                    contentResolver.openInputStream(uri)
                                }
                            }
                        }
                        val novel = res.getOrNull()
                        if (novel == null) {
                            val t = res.exceptionOrNull()
                            val reason = if (t is NovelParseException && !t.message.isNullOrBlank()) {
                                t.message!!
                            } else {
                                "文件不可读或已损坏"
                            }
                            H.log("novel import failed: $uri -> $reason")
                            failed.add("$name：$reason")
                        } else {
                            H.log("imported novel: ${novel.title} id=${novel.id} bytes=${novel.sizeBytes}")
                            ok++
                            lastNovel = novel
                            lastComic = null
                        }
                    }
                    IncomingFileRoute.Target.UNSUPPORTED -> {}
                }
            }
            progress.visibility = View.GONE
            when {
                ok == 0 -> {
                    val first = failed.firstOrNull() ?: "文件"
                    showProblem(
                        "没能收进来",
                        if ('：' in first) first
                        else "$first\n可能是文件已被移走，或者没有读取权限。"
                    )
                }
                ok == 1 && items.size == 1 -> {
                    title.text = "已收进书架"
                    message.text = "现在离线也能读。"
                    actions.visibility = View.VISIBLE
                    findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_cancel)
                        .apply { text = "完成"; setOnClickListener { finish() } }
                    findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_ok)
                        .apply { text = "开始阅读"; setOnClickListener { openAndFinish() } }
                }
                else -> {
                    title.text = "已收进书架 $ok 个"
                    if (failed.isNotEmpty()) message.text = "${failed.size} 个没收进来"
                    actions.visibility = View.VISIBLE
                    findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_cancel)
                        .apply { text = "完成"; setOnClickListener { finish() } }
                    findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_ok)
                        .visibility = View.GONE
                }
            }
        }
    }

    private fun openAndFinish() {
        val ctx = this
        val novel = lastNovel
        if (novel != null) {
            startActivity(
                Intent(ctx, NovelReaderActivity::class.java)
                    .putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, novel.id)
            )
            finish()
            return
        }
        val e = lastComic ?: run { finish(); return }
        startActivity(Intent(ctx, ReaderActivity::class.java).apply {
            putExtra(ReaderActivity.EXTRA_URI, Uri.fromFile(ComicCache.localFile(ctx, e)).toString())
            putExtra(ReaderActivity.EXTRA_TITLE, e.title)
            putExtra(ReaderActivity.EXTRA_KIND, e.kind)
        })
        finish()
    }

    private fun showProblem(t: String, m: String) {
        H.log("problem: $t / $m")
        progress.visibility = View.GONE
        title.text = t
        message.text = m
        actions.visibility = View.VISIBLE
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_cancel)
            .apply { text = "关闭"; setOnClickListener { finish() } }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_ok)
            .visibility = View.GONE
    }

    /** 支持 VIEW（用其他应用打开）与 SEND / SEND_MULTIPLE（分享到） */
    private fun collectUris(intent: Intent?): List<Uri> {
        intent ?: return emptyList()
        return when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.toList() ?: emptyList()
            }
            else -> listOfNotNull(intent.data)
        }
    }

    /** 从 provider 查真实文件名；查不到就退回 URL 末段 */
    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) {
                    val n = c.getString(idx)
                    if (!n.isNullOrBlank()) return n
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    /**
     * 文件的字节数（拿不到就返 null）。
     *
     * 与 [displayName] 同一套 query 口径：`OpenableColumns.SIZE` 是 ContentProvider
     * 唯一承诺给出的体积字段。某些来源（个别下载器、部分网盘 App）会返 -1 或干脆不给，
     * 这时**必须返 null 让上层整句省略**，不能兜成 0 —— 用户会以为文件是空的。
     */
    private fun sizeOf(uri: Uri): Long? {
        val raw = if (uri.scheme == "file") {
            runCatching { java.io.File(uri.path ?: "").length() }.getOrNull()
        } else {
            runCatching {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) c.getLong(idx) else -1L
                }
            }.getOrNull()
        }
        return raw?.takeIf { it > 0 }
    }
}
