package com.dsh.comic

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

        /** 添加来源表单的请求码 */
        private const val REQ_ADD = 601

        /**
         * 每进一层目录，最多为多少个文件夹去探「里面有多少东西」。
         *
         * 这个数字是一次**额外的**网络请求。一屏能看到的文件夹通常不超过 8 个，
         * 24 够覆盖首屏 + 一次下滑，再往上翻也不会把服务器打进限流。
         */
        private const val DIR_PROBE_BUDGET = 24

        /** 下载进度百分比（纯函数）：Content-Length 与实际写入有出入时钳到 0..100，避免显示 >100%。 */
        internal fun progressPercent(done: Long, total: Long): Int =
            if (total <= 0) 0 else ((done * 100) / total).toInt().coerceIn(0, 100)
    }

    private lateinit var list: RecyclerView
    private lateinit var loading: View
    private lateinit var empty: LinearLayout
    private lateinit var status: TextView
    private lateinit var titleView: TextView
    private lateinit var subtitle: TextView
    private lateinit var btnUp: ImageButton
    private lateinit var crumbsBar: android.widget.HorizontalScrollView
    private lateinit var crumbs: LinearLayout
    private lateinit var btnSort: TextView
    private lateinit var adapter: Adapter

    private var source: RemoteSource? = null
    private val stack = ArrayList<Pair<String, String>>()   // (url, 显示名)
    private var currentUrl = ""
    private var entries: List<RemoteClient.Entry> = emptyList()
    private var lastError: String? = null

    /** 0 = 名称，1 = 最近修改。见 [Prefs.remoteSort] */
    private var sort = 0

    /**
     * 文件夹副行（`24 个文件 · 8.1 GB`）的缓存，key = 目录 url。
     *
     * 这个数字服务器**不会**在列目录时一起给 —— PROPFIND Depth:1 只返回"这一层有哪些项"，
     * 想知道某个子文件夹里有多少东西、有多大，必须对它再发一次请求。
     * 所以这是**懒加载 + 串行 + 限量**的：只见哪个探哪个，一次只发一个，
     * 每进一层最多探 [DIR_PROBE_BUDGET] 个，探过的进缓存不再重复问。
     */
    private val dirInfo = HashMap<String, String>()
    private val dirProbeQueue = ArrayDeque<String>()
    private val dirProbeQueued = HashSet<String>()
    private var dirProbeBudget = 0

    /** 当前在跑的那条串行探测链；换目录不取消它，只作废它这一代的结果（见 [startDirProbe]） */
    private var probeJob: kotlinx.coroutines.Job? = null

    /**
     * 每次 [load] 递增。探测是串行的、可能跨越用户的一次翻目录，
     * 回来时先比对这一代还在不在 —— 否则用户已经进了另一个目录，
     * 结果会 `notifyItemChanged` 到别人的行上。
     */
    private var probeGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote)

        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        empty = findViewById(R.id.empty)
        status = findViewById(R.id.status)
        titleView = findViewById(R.id.title)
        subtitle = findViewById(R.id.subtitle)
        btnUp = findViewById(R.id.btn_up)
        crumbsBar = findViewById(R.id.crumbs_bar)
        crumbs = findViewById(R.id.crumbs)
        btnSort = findViewById(R.id.btn_sort)
        sort = Prefs.remoteSort(this)
        btnSort.setOnClickListener { showSortMenu(it) }

        adapter = Adapter()
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { onBack() }
        findViewById<ImageButton>(R.id.btn_add).setOnClickListener { openAdd() }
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
    // 所以继续覆写它，只做转发；顶栏的「返回」按钮直接调 onBack。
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
        subtitle.text = ""
        btnUp.visibility = View.GONE
        btnSort.visibility = View.GONE
        // 回到服务器列表：正在排队的文件夹探测全部作废（见 startDirProbe 的 gen）
        probeGen++
        dirProbeQueue.clear()
        dirProbeQueued.clear()
        crumbsBar.visibility = View.GONE
        crumbs.removeAllViews()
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
                ) { openAdd() }
            )
        }
    }

    private fun enterSource(s: RemoteSource) {
        source = s
        stack.clear()
        currentUrl = s.baseUrl
        titleView.text = s.name
        // 顶栏副行：协议 + 主机。只写服务器名的话，用户分不清这份内容是
        // 从群晖还是从坚果云来的（两个都叫「漫画」是常事）
        subtitle.text = buildString {
            append(if (s.type == RemoteSource.Type.WEBDAV) "WebDAV" else "HTTP 目录")
            val host = runCatching { Uri.parse(s.baseUrl).authority }.getOrNull()
            if (!host.isNullOrEmpty()) append("  ·  ").append(host)
        }
        btnUp.visibility = View.VISIBLE
        load(false)
    }

    // ================= 目录浏览 =================

    private fun load(showLoader: Boolean = true) {
        // 守卫必须在函数开头就把非空实例取出来：函数体里的 RemoteClient.list(s, …)
        // 用的是这个 `s`，写成 `if (source == null) return` 编译器会报 unresolved reference。
        // （renderCrumbs 里自己也有一份 null 分支，不需要这里替它判空。）
        val s = source ?: return
        renderCrumbs()
        renderSort()
        if (showLoader) loading.visibility = View.VISIBLE
        empty.visibility = View.GONE
        status.text = "正在读取…"
        lifecycleScope.launch {
            val r = RemoteClient.list(s, currentUrl)
            loading.visibility = View.GONE
            lastError = r.error
            entries = r.entries
            adapter.serverMode = false
            adapter.sortMode = effectiveSort()
            adapter.submit(entries)
            updateStatus()
            when {
                entries.isEmpty() -> renderEmpty()
                else -> empty.visibility = View.GONE
            }
            startDirProbe()
        }
    }

    // ================= 排序 =================

    /**
     * 「最近修改」这一档只在 WebDAV 下成立。
     *
     * HTTP 目录读的是服务器自动生成的 index 页面，里面**没有 mtime**，
     * [RemoteClient.Entry.modified] 恒为 0 —— 按它排等于随机，比不排更糟。
     */
    private fun sortAvailable(): Boolean = source?.type == RemoteSource.Type.WEBDAV

    /** 当前真正生效的档位：HTTP 目录下强制回落到名称档 */
    private fun effectiveSort(): Int = if (sortAvailable()) sort else 0

    /** 统计行右侧的排序按钮：服务器列表没有可排的维度，HTTP 目录排不出差别，两者都隐藏 */
    private fun renderSort() {
        val show = source != null && sortAvailable()
        btnSort.visibility = if (show) View.VISIBLE else View.GONE
        btnSort.text = if (sort == 1) "最近修改" else "名称"
    }

    private fun showSortMenu(anchor: View) {
        if (!sortAvailable()) return
        // 与 ReaderActivity.pickFromMenu 同一套写法：groupId 0 + itemId = 档位序号
        val p = android.widget.PopupMenu(this, anchor)
        p.menu.setGroupCheckable(0, true, true)
        arrayOf("名称", "最近修改").forEachIndexed { i, label ->
            p.menu.add(0, i, i, label).isChecked = i == sort
        }
        p.setOnMenuItemClickListener { item ->
            if (item.itemId != sort) {
                sort = item.itemId
                Prefs.setRemoteSort(this, sort)
                renderSort()
                adapter.sortMode = effectiveSort()
                adapter.submit(entries)
            }
            true
        }
        p.show()
    }

    /**
     * 面包屑：`服务器 › 卷1 › 第 12 话`，**每一段都能点，点哪级回哪级**。
     *
     * 之前这里只有一行 `"服务器 / a / b / c"` 的纯文字，还带着 `ellipsize=middle`：
     * 进到三四层就显示成 `群晖 … 第 12 卷`，中间的层级连名字都看不见，
     * 想回第二层只能一格一格点「上一级」。
     *
     * 层级与 url 的对应关系（`stack` 里存的是"父 url + 本层名字"）：
     * 第 0 层是服务器根，第 j 层（j ≥ 1）的地址是 `stack[j].first`，
     * 最深一层就是当前 `currentUrl` —— 所以最后一段要单独取，不能用 stack 索引。
     */
    private fun renderCrumbs() {
        val s = source
        crumbs.removeAllViews()
        if (s == null) {
            crumbsBar.visibility = View.GONE
            return
        }
        crumbsBar.visibility = View.VISIBLE

        fun crumb(label: String, isCur: Boolean, jump: () -> Unit) {
            if (crumbs.childCount > 0) {
                crumbs.addView(TextView(this).apply {
                    text = "›"
                    textSize = 13f
                    setTextColor(UiKit.cValue(this@RemoteActivity))
                    setPadding(UiKit.dp(this@RemoteActivity, 5), 0, UiKit.dp(this@RemoteActivity, 5), 0)
                })
            }
            crumbs.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(
                    if (isCur) UiKit.cTitle(this@RemoteActivity) else UiKit.cValue(this@RemoteActivity)
                )
                paint.isFakeBoldText = isCur
                val ph = UiKit.dp(this@RemoteActivity, 4)
                val pv = UiKit.dp(this@RemoteActivity, 2)
                setPadding(ph, pv, ph, pv)
                isClickable = true
                setOnClickListener { v ->
                    if (isCur) return@setOnClickListener
                    Feedback.pressEffect(v)
                    jump()
                }
            })
        }

        // 服务器根
        crumb(s.name, stack.isEmpty()) {
            stack.clear()
            currentUrl = s.baseUrl
            load()
        }
        // 每一级子目录（最后一段 = 当前所在层）
        stack.forEachIndexed { idx, pair ->
            val level = idx + 1
            val isCur = level == stack.size
            crumb(pair.second, isCur) {
                // 第 level 层的地址记在**下一项**的 first 里（stack 存的是"父 url + 本层名字"），
                // 最深一层没有下一项，它的地址就是 currentUrl。取错一层会跳到上一级去。
                val target = if (level < stack.size) stack[level].first else currentUrl
                while (stack.size > level) stack.removeAt(stack.size - 1)
                currentUrl = target
                load()
            }
        }
        // 路径一长，当前层可能被推到屏幕外，进来先滚到最右
        crumbsBar.post { crumbsBar.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun updateStatus() {
        if (source == null) return
        status.text = when {
            // 错误由空态卡完整说明，这里不重复一遍（也没地方放）
            lastError != null -> ""
            entries.isEmpty() -> "空目录"
            else -> {
                val dirs = entries.count { it.isDir }
                val files = entries.size - dirs
                buildString {
                    if (dirs > 0) append("$dirs 个文件夹")
                    if (files > 0) {
                        if (isNotEmpty()) append("  ·  ")
                        append("$files 个文件")
                    }
                    // "已下载 N"：这个目录里有多少已经搬回本地了。
                    // 只有存在已下载文件时才说 —— 否则每个目录都挂个"已下载 0"是噪音。
                    val got = runCatching {
                        val have = ComicCache.list(this@RemoteActivity).mapTo(HashSet()) { it.originUri }
                        entries.count { !it.isDir && have.contains(it.url) }
                    }.getOrDefault(0)
                    if (got > 0) append("  ·  已下载 $got")
                }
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

    // ================= 文件夹副行（懒探测） =================

    /**
     * 为当前这一层的文件夹排队探测「里面有多少东西」。
     *
     * 服务器列目录时**不会**给这个数字：PROPFIND Depth:1 只返回"这一层有哪些项"，
     * 想知道某个子文件夹里的文件数和总体积，必须对它单独再发一次请求。
     * 所以策略是：只见哪个探哪个、**串行**（一次只发一个，别把家里的 NAS 打进限流）、
     * 每进一层最多 [DIR_PROBE_BUDGET] 个、探过的进 [dirInfo] 缓存不再重复问。
     *
     * 只对 WebDAV 做：HTTP 目录要抓一整页 autoindex HTML 才能数出来，代价和收益不成比例。
     */
    private fun startDirProbe() {
        probeGen++
        dirProbeQueue.clear()
        dirProbeQueued.clear()
        dirProbeBudget = DIR_PROBE_BUDGET
        val s = source ?: return
        if (s.type != RemoteSource.Type.WEBDAV) return

        for (d in entries) {
            if (!d.isDir) continue
            if (dirInfo.containsKey(d.url)) continue
            if (dirProbeBudget <= 0) break
            if (dirProbeQueued.add(d.url)) {
                dirProbeQueue.addLast(d.url)
                dirProbeBudget--
            }
        }
        if (dirProbeQueue.isEmpty()) return
        // 同一个 pump 一直干到队列空为止：换目录时不清队列、不取消协程，
        // 只把 probeGen 加一 —— 正在飞的那个请求回来后发现自己过期就丢掉结果，
        // 接着处理新队列。这样「串行」这件事在任何时刻都成立，不会因为
        // 快速连点几个目录而并发发出一堆 PROPFIND。
        if (probeJob?.isActive == true) return
        probeJob = lifecycleScope.launch { pumpProbes() }
    }

    private suspend fun pumpProbes() {
        while (true) {
            val gen = probeGen
            val url = dirProbeQueue.removeFirstOrNull() ?: break
            val s = source ?: break
            val r = RemoteClient.list(s, url)
            // 换代了：这条结果对应的是用户已经离开的那一层，丢掉，接着处理新队列
            if (gen != probeGen) continue
            val info = dirSummary(r) ?: continue
            dirInfo[url] = info
            // 只刷那一行。notifyDataSetChanged 会把正在滑的列表整片重绑，
            // 探测结果是"边滑边补"的，抖一下很明显。
            val idx = adapter.indexOfUrl(url)
            if (idx >= 0) adapter.notifyItemChanged(idx)
        }
        probeJob = null
    }

    /** `24 个文件 · 8.1 GB`；探不动（出错）时返 null，宁可什么都不显示也不显示错的 */
    private fun dirSummary(r: RemoteClient.Listing): String? {
        if (!r.ok) return null
        val files = r.entries.filter { !it.isDir }
        if (files.isEmpty()) {
            return if (r.entries.isEmpty()) "空文件夹" else "${r.entries.size} 个文件夹"
        }
        val bytes = files.sumOf { it.size }
        return if (bytes > 0) "${files.size} 个文件 · ${Pages.fmt(bytes)}" else "${files.size} 个文件"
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
                            if (t > 0) "正在下载\n${e.name}\n${progressPercent(done, t)}%  ·  ${Pages.fmt(done)} / ${Pages.fmt(t)}"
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

    /**
     * 添加来源走独立的全屏表单（[RemoteAddActivity]）。
     *
     * 原来这里是 AlertDialog：四个裸输入框 + 一组 RadioButton + 三段说明塞进 360dp 宽的弹窗，
     * 键盘一弹「测试并保存」就被顶出可视区；连不上时只会问一句「仍然保存吗？」，
     * 用户既不知道错在哪，也没有任何排查线索。
     */
    @Suppress("DEPRECATION")
    private fun openAdd() {
        startActivityForResult(Intent(this, RemoteAddActivity::class.java), REQ_ADD)
    }

    /**
     * 保存成功就直接进这本服务器的目录：既然按钮写的是「保存并浏览」，
     * 回来还要在列表里再点一次就太蠢了。
     */
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_ADD) return
        if (resultCode != RESULT_OK) { showServers(); return }
        val id = data?.getStringExtra(RemoteAddActivity.RESULT_SOURCE_ID)
        val s = id?.let { it1 -> Prefs.remoteSources(this).firstOrNull { it.id == it1 } }
        if (s != null) enterSource(s) else showServers()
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

        /**
         * 已缓存地址的快照。
         *
         * 原来是在 onBindViewHolder 里直接 `ComicCache.list(...).any { ... }` ——
         * 那是**每次绑定都读一遍 index.json 并解析整份 JSON**，滑一屏就解析几十次，
         * 列表越长越卡。索引在浏览期间不会变（下载完会走 submit 重建），
         * 所以进列表时算一次哈希集合就够了。
         */
        private var cachedOrigins: Set<String> = emptySet()

        /**
         * 当前排序档位（0 = 名称，1 = 最近修改）。由 Activity 在 [submit] 前写。
         *
         * HTTP 目录那一档不成立，Activity 会用 [effectiveSort] 先回落成 0 再写进来，
         * 所以这里不用再判协议。
         */
        var sortMode = 0

        fun submit(e: List<RemoteClient.Entry>) {
            items.clear()
            // 文件夹永远在前，组内按 [sortMode] 排。
            // 名称档用「数字感知」比较：漫画文件名多是「第 2 话 / 第 10 话」，
            // 直接按字符比会把 10 排到 2 前面 —— 上一轮因此宁可不排序，这次把它修掉。
            val cmp: Comparator<RemoteClient.Entry> = if (sortMode == 1) {
                // 新的在前。mtime 相同（或都是 0）时退回名称，别让顺序随服务器返回漂
                Comparator { a, b ->
                    val byTime = b.modified.compareTo(a.modified)
                    if (byTime != 0) byTime else NaturalOrder.compare(a.name, b.name)
                }
            } else {
                Comparator { a, b -> NaturalOrder.compare(a.name, b.name) }
            }
            items.addAll(e.filter { it.isDir }.sortedWith(cmp))
            items.addAll(e.filter { !it.isDir }.sortedWith(cmp))
            servers = emptyList()
            cachedOrigins = runCatching {
                ComicCache.list(this@RemoteActivity).mapTo(HashSet()) { it.originUri }
            }.getOrDefault(emptySet())
            notifyDataSetChanged()
        }

        /** 探测结果回来时定位到那一行；列表已被换掉（找不到）就返 -1，让调用方跳过 */
        fun indexOfUrl(url: String): Int = items.indexOfFirst { it.url == url }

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
                    // 文件夹副行是懒探测出来的：没探到之前只写「文件夹」，探到后换成
                    // 「24 个文件 · 8.1 GB」（见 startDirProbe）。探测结果回来会单独刷这一行。
                    e.isDir -> dirInfo[e.url] ?: "文件夹"
                    e.size > 0 -> Pages.fmt(e.size)
                    else -> ""
                }
                val cached = !e.isDir && cachedOrigins.contains(e.url)
                holder.tag.visibility = if (cached) View.VISIBLE else View.GONE
                holder.tag.text = "✓ 已在书架"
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
