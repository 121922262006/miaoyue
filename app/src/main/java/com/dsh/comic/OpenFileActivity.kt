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
            val name = displayName(u)
            val kind = name?.let { LibraryScanner.kindOf(it) }
            H.log("uri=$u name=$name kind=$kind")
            if (name == null || kind == null) null else Triple(u, name, kind)
        }

        if (items.isEmpty()) {
            showProblem(
                "这个文件喵阅读不了",
                "只支持 .cbz / .zip / .pdf。收到的可能是别的类型，或者没拿到文件名。"
            )
            return
        }

        val first = items.first().second
        icon.setImageResource(R.drawable.ic_book)
        title.text = if (items.size == 1) first else "收到 ${items.size} 个文件"
        message.text = if (items.size == 1)
            "要把这本收进喵阅 吗？\n收进来后离线也能读，不再依赖原来的 App。"
        else
            "要把这 ${items.size} 个文件都收进喵阅 吗？"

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
                title.text = "正在收进喵阅"
                message.text = "${i + 1}/${items.size}  $name"
                val c = Comic(uri, name.substringBeforeLast('.'), kind, 0, 0)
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
                    title.text = "已收进喵阅"
                    message.text = "现在离线也能读。"
                    actions.visibility = View.VISIBLE
                    findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_cancel)
                        .apply { text = "完成"; setOnClickListener { finish() } }
                    findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_ok)
                        .apply { text = "开始阅读"; setOnClickListener { openAndFinish() } }
                }
                else -> {
                    title.text = "已收进喵阅 $ok 个"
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
}
