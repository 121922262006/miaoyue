package com.dsh.comic

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 网络来源：管理自己的 WebDAV / HTTP 服务器，浏览目录，把漫画下载到本地阅读。
 *
 * 设计取舍：**先下载再看**，不做边下边读。
 * 因为 cbz 阅读需要随机访问 zip 中央目录，走 HTTP 得实现 Range 请求 + 远端随机读，
 * 在网络盘上体验反而更差；下载到私有目录后同时获得了离线能力。
 */
class RemoteActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOURCE_ID = "remote_source_id"
    }

    private lateinit var list: RecyclerView
    private lateinit var loading: View
    private lateinit var empty: LinearLayout
    private lateinit var status: TextView
    private lateinit var titleView: TextView
    private lateinit var btnUp: ImageButton
    private lateinit var adapter: Adapter

    private var source: RemoteSource? = null
    private val stack = ArrayList<Pair<String, String>>()   // (url, 显示名)
    private var currentUrl = ""
    private var entries: List<RemoteClient.Entry> = emptyList()
    private var lastError: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote)

        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        empty = findViewById(R.id.empty)
        status = findViewById(R.id.status)
        titleView = findViewById(R.id.title)
        btnUp = findViewById(R.id.btn_up)

        adapter = Adapter()
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { onBack() }
        findViewById<ImageButton>(R.id.btn_add).setOnClickListener { showAddDialog() }
        findViewById<ImageButton>(R.id.btn_refresh).setOnClickListener {
            Feedback.pressEffect(it)
            if (source == null) showServers() else load(false)
        }
        btnUp.setOnClickListener { goUp() }

        val openId = intent.getStringExtra(EXTRA_SOURCE_ID)
        if (openId != null) {
            val s = Prefs.remoteSources(this).firstOrNull { it.id == openId }
            if (s != null) { enterSource(s); return }
        }
        showServers()
    }

    // 与 OnlineActivity.goBack 同一套写法：Android 13 起 onBackPressed 已废弃，
    // 但本项目**不引 androidx.activity**（引了就要把全部 Activity 改成 OnBackPressedDispatcher），
    // 所以继续覆写它，只做转发；顶栏的「返回」按钮直接调 onBack()。
    // 告警名是 OVERRIDE_DEPRECATION（管"覆写"），不是 DEPRECATION（管"调用"）。
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        onBack()
    }

    private fun onBack() {
        if (source != null) {
            if (stack.isNotEmpty()) goUp() else showServers()
        } else {
            finish()
        }
    }

    // ================= 服务器列表 =================

    private fun showServers() {
        source = null
        stack.clear()
        currentUrl = ""
        entries = emptyList()
        titleView.text = "网络来源"
        btnUp.visibility = View.GONE
        val srcs = Prefs.remoteSources(this)
        status.text = if (srcs.isEmpty()) "还没有添加服务器" else "${srcs.size} 个服务器"
        adapter.submit(listOf())
        adapter.serverMode = true
        adapter.submitServers(srcs)
        empty.visibility = if (srcs.isEmpty()) View.VISIBLE else View.GONE
        if (srcs.isEmpty()) {
            empty.removeAllViews()
            empty.addView(
                UiKit.stateCard(
                    this, R.drawable.ic_discover, "还没有网络来源",
                    "添加你自己的 WebDAV（群晖、威联通、Alist、坚果云…）或 HTTP 目录，\n" +
                        "就能直接从服务器上下载漫画看。",
                    "添加服务器", R.drawable.ic_add_folder
                ) { showAddDialog() }
            )
        }
    }

    private fun enterSource(s: RemoteSource) {
        source = s
        stack.clear()
        currentUrl = s.baseUrl
        titleView.text = s.name
        btnUp.visibility = View.VISIBLE
        load(false)
    }

    // ================= 目录浏览 =================

    private fun load(showLoader: Boolean = true) {
        val s = source ?: return
        if (showLoader) loading.visibility = View.VISIBLE
        empty.visibility = View.GONE
        status.text = "正在读取…"
        lifecycleScope.launch {
            val r = RemoteClient.list(s, currentUrl)
            loading.visibility = View.GONE
            lastError = r.error
            entries = r.entries
            adapter.serverMode = false
            adapter.submit(entries)
            updateStatus()
            when {
                entries.isEmpty() -> renderEmpty()
                else -> empty.visibility = View.GONE
            }
        }
    }

    private fun updateStatus() {
        val s = source ?: return
        val crumbs = buildList {
            add(s.name)
            stack.forEach { add(it.second) }
        }.joinToString(" / ")
        status.text = buildString {
            append(crumbs)
            if (entries.isNotEmpty()) {
                val dirs = entries.count { it.isDir }
                val files = entries.size - dirs
                append("  ·  ").append("$dirs 个文件夹 / $files 个文件")
            }
        }
    }

    private fun renderEmpty() {
        empty.removeAllViews()
        empty.visibility = View.VISIBLE
        val card = if (lastError != null) {
            UiKit.stateCard(
                this, R.drawable.ic_warn, "读不到这个目录",
                lastError!!,
                "重试", R.drawable.ic_scan
            ) { load() }
        } else {
            UiKit.stateCard(
                this, R.drawable.ic_folder, "这个目录是空的",
                "换个目录看看，或者确认服务器上确实有漫画文件（.cbz / .zip / .pdf）。",
                "上一级", R.drawable.ic_chevron
            ) { goUp() }
        }
        empty.addView(card)
        Feedback.swapIn(card)
    }

    private fun openDir(e: RemoteClient.Entry) {
        stack.add(currentUrl to (e.name))
        currentUrl = e.url
        load()
    }

    private fun goUp() {
        if (stack.isEmpty()) { showServers(); return }
        val last = stack.removeAt(stack.size - 1)
        currentUrl = last.first
        load()
    }

    // ================= 下载 =================

    private fun onEntry(e: RemoteClient.Entry) {
        if (e.isDir) { openDir(e); return }
        val kind = LibraryScanner.kindOf(e.name)
        if (kind == null) {
            Feedback.warn(this, "「${e.name}」不是漫画文件", bottomMarginDp = 20)
            return
        }
        val cached = ComicCache.list(this).firstOrNull { it.originUri == e.url }
        if (cached != null) {
            openLocal(ComicCache.localFile(this, cached), cached.title, kind)
        } else {
            download(e, kind, andOpen = true)
        }
    }

    private fun download(e: RemoteClient.Entry, kind: Comic.Kind, andOpen: Boolean) {
        val s = source ?: return
        val title = e.name.substringBeforeLast('.')
        val dest = ComicCache.remoteTarget(this, e.url, kind)
        val loader = Feedback.loading(this, "正在连接…")
        lifecycleScope.launch {
            try {
                val got = RemoteClient.download(s, e.url, dest) { done, total ->
                    val t = if (total > 0) total else e.size
                    runOnUiThread {
                        loader.setText(
                            if (t > 0) "正在下载\n${e.name}\n${done * 100 / t}%  ·  ${Pages.fmt(done)} / ${Pages.fmt(t)}"
                            else "正在下载\n${e.name}\n${Pages.fmt(done)}"
                        )
                    }
                }
                val pages = withContext(Dispatchers.IO) {
                    runCatching {
                        ComicSession.open(
                            this@RemoteActivity,
                            Comic(Uri.fromFile(dest), title, kind, 0, got)
                        ).use { it.pageCount }
                    }.getOrDefault(0)
                }
                ComicCache.registerRemote(this@RemoteActivity, title, kind, e.url, got, pages)
                // 顺手认一下旁边那张独立封面图（cover.jpg / 与书名同名的图）。
                // 目录列表里已经有了，不用再发请求；有就下下来，没有就留给「第一页兜底」。
                fetchSidecarCover(title, e)
                loader.dismiss()
                Feedback.ok(this@RemoteActivity, "已下载「$title」${Pages.fmt(got)}", bottomMarginDp = 20)
                adapter.notifyDataSetChanged()
                if (andOpen) openLocal(dest, title, kind)
            } catch (ex: Exception) {
                loader.dismiss()
                runCatching { dest.delete() }
                Feedback.err(this@RemoteActivity, "下载失败：${ex.message}", bottomMarginDp = 20)
            }
        }
    }

    /**
     * 在**当前目录的列表**里找这张漫画的独立封面图并下下来。
     *
     * 通用 WebDAV / HTTP 目录没有「封面」字段，能利用的信息只有「同目录里的其它文件名」。
     * 所以规则很朴素：优先 `cover.*` / `folder.*` / `封面.*`，其次与书名同名的图片。
     * 都没有就什么都不做 —— 加载封面时会回落到第 0 页。
     *
     * 已经在列表里的兄弟项，不用额外发 PROPFIND。
     */
    private suspend fun fetchSidecarCover(title: String, self: RemoteClient.Entry) {
        val s = source ?: return
        val sibling = entries.filter { it !== self && it.isComic.not() && it.isSidecarImage() }
        if (sibling.isEmpty()) return
        val pick = sibling.firstOrNull { it.stemLower() in setOf("cover", "folder", "封面") }
            ?: sibling.firstOrNull { it.stemLower() == title.trim().lowercase() }
            ?: return
        val comic = ComicCache.list(this).firstOrNull { it.originUri == self.url } ?: return
        withContext(Dispatchers.IO) {
            val tmp = java.io.File(cacheDir, "sidecar_" + System.nanoTime())
            runCatching {
                RemoteClient.download(s, pick.url, tmp) { _, _ -> }
                CoverLoader.putDisk(this@RemoteActivity, comic.id, tmp, CoverLoader.BANNER_COVER_SIZE)
            }
            tmp.delete()
        }
    }

    private fun RemoteClient.Entry.stemLower(): String =
        name.substringBeforeLast('.').lowercase()

    private fun RemoteClient.Entry.isSidecarImage(): Boolean =
        !isDir && CoverLoader.isCoverImageName(name)

    private fun openLocal(file: java.io.File, title: String, kind: Comic.Kind) {        startActivity(Intent(this, ReaderActivity::class.java).apply {
            putExtra(ReaderActivity.EXTRA_URI, Uri.fromFile(file).toString())
            putExtra(ReaderActivity.EXTRA_TITLE, title)
            putExtra(ReaderActivity.EXTRA_KIND, kind.name)
        })
    }

    // ================= 添加 / 管理服务器 =================

    private fun showAddDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_remote_source, null)
        val etName = view.findViewById<EditText>(R.id.et_name)
        val etUrl = view.findViewById<EditText>(R.id.et_url)
        val etUser = view.findViewById<EditText>(R.id.et_user)
        val etPass = view.findViewById<EditText>(R.id.et_pass)
        val group = view.findViewById<RadioGroup>(R.id.type_group)

        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("添加网络来源")
            .setView(view)
            .setPositiveButton("测试并保存", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = etName.text.toString().trim()
            var url = etUrl.text.toString().trim()
            if (url.isEmpty()) {
                Feedback.warn(this, "请填写服务器地址", bottomMarginPx())
                return@setOnClickListener
            }
            url = RemoteSources.normalize(url)
            val type = if (group.checkedRadioButtonId == R.id.type_http)
                RemoteSource.Type.HTTP_DIR else RemoteSource.Type.WEBDAV
            val s = RemoteSource(
                id = UUID.randomUUID().toString().take(8),
                name = name.ifEmpty { runCatching { java.net.URI(url).host ?: url }.getOrDefault(url) },
                type = type, baseUrl = url,
                user = etUser.text.toString().trim(),
                pass = etPass.text.toString()
            )
            // 先连一下，连不上就别存进去了
            val loader = Feedback.loading(this, "正在测试连接…")
            lifecycleScope.launch {
                val r = RemoteClient.list(s, url)
                loader.dismiss()
                if (r.ok) {
                    Prefs.addRemoteSource(this@RemoteActivity, s)
                    dlg.dismiss()
                    Feedback.ok(this@RemoteActivity,
                        "连接成功，找到 ${r.entries.size} 项", bottomMarginPx())
                    showServers()
                } else {
                    android.app.AlertDialog.Builder(this@RemoteActivity)
                        .setTitle("连不上")
                        .setMessage("${r.error}\n\n仍然保存这个服务器吗？")
                        .setPositiveButton("仍然保存") { _, _ ->
                            Prefs.addRemoteSource(this@RemoteActivity, s)
                            dlg.dismiss()
                            showServers()
                        }
                        .setNegativeButton("再改改", null)
                        .show()
                }
            }
        }
    }

    private fun showServerMenu(s: RemoteSource) {
        android.app.AlertDialog.Builder(this)
            .setTitle(s.name)
            .setItems(arrayOf("浏览", "切换协议类型", "删除")) { _, which ->
                when (which) {
                    0 -> enterSource(s)
                    1 -> {
                        val list = Prefs.remoteSources(this)
                        val i = list.indexOfFirst { it.id == s.id }
                        if (i >= 0) {
                            list[i] = list[i].copy(
                                type = if (s.type == RemoteSource.Type.WEBDAV)
                                    RemoteSource.Type.HTTP_DIR else RemoteSource.Type.WEBDAV
                            )
                            Prefs.saveRemoteSources(this, list)
                            Feedback.info(this, "已切换为 ${list[i].type}", bottomMarginPx())
                        }
                        showServers()
                    }
                    else -> {
                        Prefs.deleteRemoteSource(this, s.id)
                        Feedback.info(this, "已删除「${s.name}」", bottomMarginPx())
                        showServers()
                    }
                }
            }
            .show()
    }

    private fun bottomMarginPx(): Int = 20

    // ================= 列表适配 =================

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {

        var serverMode = false
        private val items = ArrayList<RemoteClient.Entry>()
        private var servers: List<RemoteSource> = emptyList()

        fun submit(e: List<RemoteClient.Entry>) {
            items.clear(); items.addAll(e); servers = emptyList(); notifyDataSetChanged()
        }

        fun submitServers(s: List<RemoteSource>) {
            servers = s; items.clear(); notifyDataSetChanged()
        }

        override fun getItemCount() = if (serverMode) servers.size else items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_remote, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val accent = ContextCompat.getColor(this@RemoteActivity, R.color.accent)
            val muted = ContextCompat.getColor(this@RemoteActivity, R.color.text_value)

            if (serverMode) {
                val s = servers[position]
                holder.icon.setImageResource(R.drawable.ic_discover)
                holder.icon.setColorFilter(accent)
                holder.name.text = s.name
                holder.meta.text = buildString {
                    append(if (s.type == RemoteSource.Type.WEBDAV) "WebDAV" else "HTTP 目录")
                    append("  ·  ").append(s.baseUrl)
                    if (s.user.isNotEmpty()) append("  ·  ").append(s.user)
                }
                holder.tag.visibility = View.GONE
                holder.itemView.setOnClickListener { enterSource(s) }
                holder.itemView.setOnLongClickListener { showServerMenu(s); true }
            } else {
                val e = items[position]
                holder.icon.setImageResource(if (e.isDir) R.drawable.ic_folder else R.drawable.ic_book)
                holder.icon.setColorFilter(if (e.isDir) accent else muted)
                holder.name.text = e.name
                holder.meta.text = when {
                    e.isDir -> "文件夹"
                    e.size > 0 -> Pages.fmt(e.size)
                    else -> ""
                }
                val cached = !e.isDir && ComicCache.list(this@RemoteActivity).any { it.originUri == e.url }
                holder.tag.visibility = if (cached) View.VISIBLE else View.GONE
                holder.tag.text = "已下载"
                holder.itemView.setOnClickListener { onEntry(e) }
                holder.itemView.setOnLongClickListener {
                    val kind = LibraryScanner.kindOf(e.name)
                    if (kind == null) {
                        Feedback.warn(this@RemoteActivity, "「${e.name}」不是漫画文件", bottomMarginPx())
                    } else if (cached) {
                        Feedback.info(this@RemoteActivity, "已经在本地了", bottomMarginPx())
                    } else {
                        download(e, kind, andOpen = false)
                    }
                    true
                }
            }
            Feedback.pressEffect(holder.itemView)
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.icon)
            val name: TextView = v.findViewById(R.id.name)
            val meta: TextView = v.findViewById(R.id.meta)
            val tag: TextView = v.findViewById(R.id.tag)
        }
    }
}
