# -*- coding: utf-8 -*-
"""多选/批量：来源与漫画两种模式复用同一条操作条。"""
p = r'app\src\main\java\com\dsh\comic\LibraryActivity.kt'
t = open(p, encoding='utf-8').read()
orig = t

def rep(a, b, cnt=1):
    global t
    assert a in t, 'NOT FOUND: ' + a[:70]
    t = t.replace(a, b, cnt)

# ---------- 1) 字段 ----------
rep('''    // ---- 发现页状态（来源管理）----
    var discCat = "全部"
    var discQuery = ""
    var selectMode = false
    val selected = HashSet<String>()
    private lateinit var batchBar: View
    private lateinit var batchCount: TextView

    private val pickOpml = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importOpml(uri)
    }
''','''    // ---- 发现页状态（来源管理）----
    var discCat = "全部"
    var discQuery = ""

    // ---- 多选 / 批量：来源与漫画共用一条操作条 ----
    var batchMode = MODE_NONE
    val selectMode: Boolean get() = batchMode != MODE_NONE
    val selected = HashSet<String>()          // 来源 url
    val selectedComics = HashSet<String>()    // Comic.key
    /** 当前书架筛选后可见的列表（全选要用） */
    private var visibleList: List<Comic> = emptyList()
    private lateinit var batchBar: View
    private lateinit var batchCount: TextView
    private lateinit var batchA: com.google.android.material.button.MaterialButton
    private lateinit var batchB: com.google.android.material.button.MaterialButton
    private lateinit var batchC: com.google.android.material.button.MaterialButton
    private lateinit var batchD: com.google.android.material.button.MaterialButton
    private lateinit var batchAll: com.google.android.material.button.MaterialButton

    private val pickOpml = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importOpml(uri)
    }

    /** 「换源」：挑一个新位置，把同名漫画的进度接过来 */
    private val pickSwap = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) doSwapSource(uri)
    }
''')

# ---------- 2) onCreate 里的操作条接线 ----------
rep('''        batchBar = findViewById(R.id.batch_bar)
        batchCount = findViewById(R.id.batch_count)
        findViewById<com.google.android.material.button.MaterialButton>(R.id.batch_all)
            .setOnClickListener { selectAllVisible() }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.batch_on)
            .setOnClickListener { batchSetEnabled(true) }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.batch_off)
            .setOnClickListener { batchSetEnabled(false) }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.batch_del)
            .setOnClickListener { batchDelete() }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.batch_cancel)
            .setOnClickListener { exitSelect() }
''','''        batchBar = findViewById(R.id.batch_bar)
        batchCount = findViewById(R.id.batch_count)
        batchAll = findViewById(R.id.batch_all)
        batchA = findViewById(R.id.batch_a)
        batchB = findViewById(R.id.batch_b)
        batchC = findViewById(R.id.batch_c)
        batchD = findViewById(R.id.batch_d)
        batchAll.setOnClickListener { selectAllVisible() }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.batch_cancel)
            .setOnClickListener { exitSelect() }
''')

# ---------- 3) 替换整个多选/批量区段 ----------
start = t.index('    fun enterSelect(url: String? = null) {')
end = t.index('    /** 弹系统文件选择器挑 OPML */')
NEW = '''    // ================= 多选 / 批量（来源 + 漫画 复用同一条操作条）=================

    fun enterSelect(url: String? = null) {
        batchMode = MODE_SOURCE
        if (url != null) selected.add(url)
        refreshSelectUi()
    }

    fun enterComicSelect(key: String? = null) {
        batchMode = MODE_COMIC
        if (key != null) selectedComics.add(key)
        refreshSelectUi()
    }

    fun exitSelect() {
        batchMode = MODE_NONE
        selected.clear()
        selectedComics.clear()
        refreshSelectUi()
    }

    fun toggleSelect(url: String) {
        if (!selected.remove(url)) selected.add(url)
        refreshSelectUi()
    }

    fun toggleComicSelect(key: String) {
        if (!selectedComics.remove(key)) selectedComics.add(key)
        refreshSelectUi()
    }

    private fun refreshSelectUi() {
        batchBar.visibility = if (selectMode) View.VISIBLE else View.GONE
        val n = if (batchMode == MODE_COMIC) selectedComics.size else selected.size
        batchCount.text = "已选 $n"
        configureBatchBar()
        if (batchMode == MODE_COMIC) applyFilter() else if (tab == TAB_DISCOVER) rebuildDiscover()
    }

    /** 同一条操作条，按当前模式换标签和动作 */
    private fun configureBatchBar() {
        val comic = batchMode == MODE_COMIC
        val labels = if (comic) arrayOf("缓存", "删缓存", "换源")
        else arrayOf("启用", "禁用", "锁定", "删除")
        val btns = listOf(batchA, batchB, batchC, batchD)
        for (i in btns.indices) {
            val has = i < labels.size
            btns[i].visibility = if (has) View.VISIBLE else View.GONE
            if (has) btns[i].text = labels[i]
        }
        if (comic) {
            batchA.setOnClickListener { batchCacheComics(true) }
            batchB.setOnClickListener { batchCacheComics(false) }
            batchC.setOnClickListener { batchSwapSource() }
        } else {
            batchA.setOnClickListener { batchSetEnabled(true) }
            batchB.setOnClickListener { batchSetEnabled(false) }
            batchC.setOnClickListener { batchToggleLock() }
            batchD.setOnClickListener { batchDelete() }
        }
    }

    private fun selectAllVisible() {
        if (batchMode == MODE_COMIC) selectedComics.addAll(visibleList.map { it.key })
        else selected.addAll(discoverList().map { it.url })
        refreshSelectUi()
    }

    private fun warn78(msg: String) = Feedback.warn(this, msg, bottomMarginDp = 78)

    // ---------- 来源模式 ----------

    private fun batchSetEnabled(on: Boolean) {
        if (selected.isEmpty()) { warn78("还没选中任何来源"); return }
        val n = Prefs.setEnabled(this, selected.toList(), on)
        toastOk(if (on) "已批量启用 $n 个" else "已批量禁用 $n 个")
        exitSelect()
    }

    private fun batchToggleLock() {
        if (selected.isEmpty()) { warn78("还没选中任何来源"); return }
        val list = Prefs.sources(this)
        val lockedNow = selected.count { u -> list.firstOrNull { it.url == u }?.locked == true }
        val target = lockedNow != selected.size      // 没全锁 -> 全锁；全锁 -> 解锁
        val n = Prefs.setLock(this, selected.toList(), target)
        toastOk(if (target) "已锁定 $n 个来源（批量删除会跳过）" else "已解锁 $n 个来源")
        exitSelect()
    }

    private fun batchDelete() {
        if (selected.isEmpty()) { warn78("还没选中任何来源"); return }
        val locked = Prefs.lockedAmong(this, selected)
        val deletable = selected.size - locked
        if (deletable == 0) {
            warn78("选中的 ${selected.size} 个来源都被锁定了，先解锁再删")
            return
        }
        val msg = buildString {
            append("确定删除选中的 $deletable 个来源吗？")
            if (locked > 0) append("\\n\\n有 $locked 个已锁定，会自动跳过。")
            append("\\n内置源之后可用「恢复内置」找回。")
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("批量删除")
            .setMessage(msg)
            .setPositiveButton("删除") { _, _ ->
                val n = Prefs.deleteSources(this, selected.toList())
                toastOk("已删除 $n 个来源" + if (locked > 0) "，跳过 $locked 个锁定的" else "")
                exitSelect()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 漫画模式 ----------

    private fun chosenComics(): List<Comic> = all.filter { it.key in selectedComics }

    private fun batchCacheComics(on: Boolean) {
        val chosen = chosenComics()
        if (chosen.isEmpty()) { warn78("还没选中任何漫画"); return }
        if (!on) {
            val n = chosen.count { ComicCache.entryFor(this, it) != null }
            if (n == 0) { warn78("选中的漫画都还没有离线副本"); return }
            android.app.AlertDialog.Builder(this)
                .setTitle("删除离线副本")
                .setMessage("确定删除这 $n 本的离线副本吗？\\n原文件夹里的漫画不受影响。")
                .setPositiveButton("删除") { _, _ ->
                    var done = 0
                    chosen.forEach { c ->
                        ComicCache.entryFor(this, c)?.let { ComicCache.remove(this, it.id); done++ }
                    }
                    toastOk("已删除 $done 个离线副本")
                    mergeLibrary(scannedComics); applyFilter(); exitSelect()
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        val loader = Feedback.loading(this, "正在缓存 0/${chosen.size}…")
        lifecycleScope.launch {
            var ok = 0
            val failed = ArrayList<String>()
            for ((i, c) in chosen.withIndex()) {
                loader.setText("正在缓存 ${i + 1}/${chosen.size}：${c.title}")
                val e = withContext(Dispatchers.IO) {
                    runCatching { ComicCache.import(this@LibraryActivity, c) }.getOrNull()
                }
                if (e == null) failed.add(c.title) else ok++
            }
            loader.dismiss()
            when {
                ok > 0 && failed.isEmpty() -> toastOk("已缓存 $ok 本，离线可读")
                ok > 0 -> Feedback.warn(this@LibraryActivity,
                    "已缓存 $ok 本，${failed.size} 本失败（文件可能已不可读）", bottomMarginDp = 78)
                else -> toastErr("缓存失败：文件可能已不可读或来源已断开")
            }
            mergeLibrary(scannedComics); applyFilter(); exitSelect()
        }
    }

    /**
     * 「换源」：漫画换了位置后，documentId 会变、进度就对不上了。
     * 这里让用户指定新位置，按**标题（文件名）**找同名漫画，
     * 把阅读进度双向合并过去，并把离线副本的关联也迁到新地址。
     */
    private fun batchSwapSource() {
        if (selectedComics.isEmpty()) { warn78("还没选中任何漫画"); return }
        Feedback.info(this, "选一个放着同名漫画的文件夹", bottomMarginDp = 78)
        pickSwap.launch(null)
    }

    private fun doSwapSource(tree: Uri) {
        val chosen = chosenComics()
        if (chosen.isEmpty()) { warn78("还没选中任何漫画"); return }
        val loader = Feedback.loading(this, "正在新位置里找同名漫画…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                val index = HashMap<String, Comic>()
                runCatching { LibraryScanner.scan(this@LibraryActivity, tree) }
                    .getOrDefault(emptyList())
                    .forEach { index.putIfAbsent(it.title.trim().lowercase(), it) }
                var moved = 0
                var same = 0
                val missing = ArrayList<String>()
                for (c in chosen) {
                    val n = index[c.title.trim().lowercase()]
                    if (n == null) { missing.add(c.title); continue }
                    if (n.uri == c.uri) { same++; continue }
                    if (Prefs.mergeProgress(this@LibraryActivity, c.key, n.key)) moved++ else same++
                    ComicCache.relink(this@LibraryActivity, c.uri.toString(), n.uri.toString())
                }
                Triple(moved, same, missing)
            }
            loader.dismiss()
            val (moved, same, missing) = res
            when {
                moved > 0 && missing.isEmpty() -> toastOk("换源完成：$moved 本进度已接过来")
                moved > 0 -> Feedback.warn(this@LibraryActivity,
                    "换源完成：$moved 本；${missing.size} 本在新位置没找到同名文件", bottomMarginDp = 78)
                missing.isNotEmpty() && missing.size == chosen.size ->
                    toastErr("新位置里没找到这 ${missing.size} 本的对应文件")
                else -> Feedback.info(this@LibraryActivity,
                    "这些漫画本来就指向这个位置，不用换", bottomMarginDp = 78)
            }
            if (missing.isNotEmpty() && missing.size < chosen.size) {
                android.app.AlertDialog.Builder(this@LibraryActivity)
                    .setTitle("这些没找到同名文件")
                    .setMessage(missing.take(20).joinToString("\\n"))
                    .setPositiveButton("知道了", null)
                    .show()
            }
            mergeLibrary(scannedComics)
            applyFilter()
            exitSelect()
            askSwitchRoot(tree, chosen.size)
        }
    }

    /** 换源之后，问一句要不要把书架目录也切过去 */
    private fun askSwitchRoot(tree: Uri, count: Int) {
        if (Prefs.treeUri(this) == tree) return
        android.app.AlertDialog.Builder(this)
            .setTitle("要切换书架目录吗？")
            .setMessage("新位置看起来是你漫画的新家。切过去之后，书架就会从那里扫描。")
            .setPositiveButton("切换并重新扫描") { _, _ ->
                runCatching {
                    contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Prefs.setTreeUri(this, tree)
                startScan(tree)
            }
            .setNegativeButton("只接进度", null)
            .show()
    }

'''
t = t[:start] + NEW + t[end:]

# ---------- 4) adapter 构造：加入多选态 ----------
rep('''        adapter = LibraryAdapter(this, { comic -> openReader(comic) }, { comic -> showComicMenu(comic) })''',
'''        adapter = LibraryAdapter(
            this,
            onClick = { c ->
                if (batchMode == MODE_COMIC) toggleComicSelect(c.key) else openReader(c)
            },
            onLongClick = { c ->
                if (batchMode == MODE_COMIC) exitSelect() else enterComicSelect(c.key)
            },
            selecting = { batchMode == MODE_COMIC },
            selectedKeys = { selectedComics }
        )''')

# ---------- 5) applyFilter 记录可见列表 ----------
rep('''        adapter.submit(list)
        showEmpty(list.isEmpty())''','''        visibleList = list
        adapter.submit(list)
        showEmpty(list.isEmpty())''')

open(p, 'w', encoding='utf-8', newline='').write(t)
print('LibraryActivity patched, %d -> %d chars' % (len(orig), len(t)))
