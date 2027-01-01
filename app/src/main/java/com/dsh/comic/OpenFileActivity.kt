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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 接住「用其他应用打开 / 分享到喵阅」的文件。
 *
 * 落点设计：**先收进喵阅自己的书库**（filesDir/comics）再打开。
 * 因为系统给的 content:// 授权是临时的，活动一结束就失效；
 * 收进来之后才真正属于喵阅，断源也能读——这正是「把漫画下到喵阅里」的做法。
 *
 * 界面做成一张可见的卡片（而不是透明页）：一是误分享时能取消，二是出问题时看得见。
 */
class OpenFileActivity : AppCompatActivity() {

    private lateinit var icon: ImageView
    private lateinit var title: TextView
    private lateinit var message: TextView
    private lateinit var progress: ProgressBar
    private lateinit var actions: LinearLayout

    private var items: List<Triple<Uri, String, Comic.Kind>> = emptyList()
    private var lastImported: ComicCache.Entry? = null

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
            val extKind = LibraryScanner.kindOf(name)
            // 网盘 / 下载器常给无扩展名或 .bin 的通用文件名，补一次文件头魔数识别（只读前 16 字节）
            val head = runCatching {
                contentResolver.openInputStream(u)?.use { ArchiveSniff.readHead(it) }
            }.getOrNull()
            val kind = ArchiveSniff.resolve(head, extKind)
            H.log("uri=$u name=$name kind=$kind")
            if (kind == null) null else Triple(u, name, kind)
        }

        if (items.isEmpty()) {
            showProblem(
                "这个文件喵阅读不了",
                "支持 .cbz / .zip / .cbr / .rar / .pdf（也按文件内容识别）。收到的可能是别的类型，或者没有读取权限。"
            )
            return
        }

        val first = items.first().second
        icon.setImageResource(R.drawable.ic_book)
        title.text = if (items.size == 1) first else "收到 ${items.size} 个文件"
        // 体积要写进确认文案：142 MB 和 1.2 GB 的用户，决定不一样。
        // 拿不到 SIZE 就整句不出现，不补一个「未知大小」——那句话没有信息量，只是噪声。
        val totalBytes = items.mapNotNull { (u, _, _) -> sizeOf(u) }.takeIf { it.isNotEmpty() }?.sum()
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

    private fun doImport() {
        actions.visibility = View.GONE
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            var ok = 0
            val failed = ArrayList<String>()
            for ((i, item) in items.withIndex()) {
                val (uri, name, kind) = item
                title.text = "正在收进书架"
                message.text = "${i + 1}/${items.size}  $name"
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
                    lastImported = e
                }
            }
            progress.visibility = View.GONE
            when {
                ok == 0 -> showProblem(
                    "没能收进来",
                    (failed.firstOrNull() ?: "文件") + "\n可能是文件已被移走，或者没有读取权限。"
                )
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
        val e = lastImported ?: run { finish(); return }
        val ctx = this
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
