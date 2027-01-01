package com.dsh.comic

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dsh.comic.novel.Novel
import com.dsh.comic.novel.NovelReaderPrefs
import com.dsh.comic.novel.NovelShelfFilter
import com.dsh.comic.novel.NovelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 独立小说书架（N1 / v0.13.461）：底部导航第 5 项「小说」进入。
 *
 * 与漫画书架完全隔离：数据只读 [NovelStore]，不调用 `mergeLibrary` / `ComicCache` /
 * `ShelfMeta` / `Dedup`；底栏复用共享 `view_bottom_nav.xml`，本页高亮第 5 项，
 * 点前 4 项带 `EXTRA_TAB` 回到 [LibraryActivity]。
 */
class NovelShelfActivity : AppCompatActivity() {

    private lateinit var header: LinearLayout
    private lateinit var subtitle: TextView
    private lateinit var search: EditText
    private lateinit var grid: RecyclerView
    private lateinit var emptyScroll: ScrollView
    private lateinit var emptyTitle: TextView
    private lateinit var emptyHint: TextView
    private lateinit var btnEmptyImport: TextView
    private lateinit var btnFilter: ImageButton
    private lateinit var batchBar: LinearLayout
    private lateinit var batchCount: TextView
    private lateinit var adapter: NovelShelfAdapter

    /** 全量小说（未过滤） */
    private var all: List<Novel> = emptyList()

    /** id → (进度百分比, 最近打开时间) */
    private var progressMap: Map<String, Pair<Int, Long>> = emptyMap()

    /** R10：冷启动时 onCreate 已发起一次加载，首个 onResume 不重复触发。 */
    private var coldStart = true

    /** R10：reload 请求序号；只采纳最新一次回包，避免旧 IO 晚到覆盖新结果。 */
    private var reloadSeq = 0

    /** 测试与诊断用：reload() 被调用的次数（冷启动应为 1）。 */
    internal var reloadCount = 0
        private set

    /** R10：弹窗统一持有，重建前先关旧窗，Activity 销毁时兜底关闭防 WindowLeaked。 */
    private var sortDialog: AlertDialog? = null
    private var filterDialog: AlertDialog? = null
    private var deleteDialog: AlertDialog? = null

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            NovelImportController(this, lifecycleScope) { reload() }.importUris(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_novel_shelf)

        header = findViewById(R.id.novel_header)
        subtitle = findViewById(R.id.novel_subtitle)
        search = findViewById(R.id.novel_search)
        grid = findViewById(R.id.novel_grid)
        emptyScroll = findViewById(R.id.novel_empty_scroll)
        emptyTitle = findViewById(R.id.novel_empty_title)
        emptyHint = findViewById(R.id.novel_empty_hint)
        btnEmptyImport = findViewById(R.id.btn_novel_empty_import)
        btnFilter = findViewById(R.id.btn_novel_filter)
        batchBar = findViewById(R.id.novel_batch_bar)
        batchCount = findViewById(R.id.novel_batch_count)

        applyHeaderInset()
        setupGrid()
        setupBottomNav()
        setupSearch()
        setupActions()

        grid.adapter = adapter
        reload()
    }

    override fun onResume() {
        super.onResume()
        // 冷启动的 onCreate 已经发起过一次加载；首次 onResume 跳过，避免重复读盘与回包乱序。
        if (coldStart) {
            coldStart = false
            return
        }
        reload()
    }

    override fun onDestroy() {
        runCatching { sortDialog?.dismiss() }
        runCatching { filterDialog?.dismiss() }
        runCatching { deleteDialog?.dismiss() }
        sortDialog = null
        filterDialog = null
        deleteDialog = null
        super.onDestroy()
    }

    /** 头图区避开状态栏（与 P0 书架同一套 inset 消费方式）。 */
    private fun applyHeaderInset() {
        val baseTop = header.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(header) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            v.updatePadding(top = baseTop + top)
            insets
        }
        ViewCompat.requestApplyInsets(header)
    }

    private fun setupGrid() {
        val dm = resources.displayMetrics
        val span = if (dm.widthPixels / dm.density >= 600f) 4 else 3
        grid.layoutManager = GridLayoutManager(this, span)
        val sidePad = (8 * dm.density).toInt()
        val itemWidth = ((dm.widthPixels - sidePad) / span).coerceAtLeast(1)
        val coverH = (itemWidth * 4 / 3).coerceAtLeast(1)
        adapter = NovelShelfAdapter(
            onClick = { n ->
                if (adapter.selectionMode) {
                    adapter.toggle(n.id)
                    syncBatchUi()
                } else openReader(n)
            },
            onLongClick = { n ->
                if (!adapter.selectionMode) {
                    adapter.setSelectionMode(true)
                    adapter.toggle(n.id)
                    syncBatchUi()
                }
            },
        )
        adapter.coverHeightPx = coverH
    }

    private fun openReader(n: Novel) {
        NovelStore.markOpened(this, n.id)
        startActivity(Intent(this, NovelReaderActivity::class.java).putExtra(NovelReaderActivity.EXTRA_NOVEL_ID, n.id))
    }

    private fun setupSearch() {
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })
        // R9：布局里写了 imeOptions=actionSearch，但此前没接键盘搜索键 —— 按搜索既不刷新也不收键盘。
        search.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                applyFilter()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                true
            } else {
                false
            }
        }
    }

    private fun setupActions() {
        findViewById<ImageButton>(R.id.btn_novel_import).setOnClickListener { openPicker() }
        btnEmptyImport.setOnClickListener { openPicker() }
        findViewById<ImageButton>(R.id.btn_novel_sort).setOnClickListener { showSortDialog() }
        btnFilter.setOnClickListener { showFilterDialog() }

        findViewById<TextView>(R.id.novel_batch_all).setOnClickListener {
            adapter.toggleAll()
            syncBatchUi()
        }
        findViewById<TextView>(R.id.novel_batch_cancel).setOnClickListener { exitSelection() }
        findViewById<TextView>(R.id.novel_batch_delete).setOnClickListener { confirmDeleteSelected() }
    }

    private fun openPicker() {
        runCatching { importLauncher.launch(arrayOf("*/*")) }
    }

    private fun showSortDialog() {
        val labels = arrayOf(
            getString(R.string.novel_sort_by_added),
            getString(R.string.novel_sort_by_title),
            getString(R.string.novel_sort_by_recent),
            getString(R.string.novel_sort_by_progress),
        )
        val cur = NovelReaderPrefs.shelfSort(this)
        runCatching { sortDialog?.dismiss() }
        val dlg = AlertDialog.Builder(this)
            .setTitle(R.string.novel_shelf_sort_title)
            .setSingleChoiceItems(labels, cur) { d, which ->
                NovelReaderPrefs.setShelfSort(this, which)
                d.dismiss()
                applyFilter()
            }
            .setNegativeButton(R.string.novel_shelf_batch_cancel, null)
            .show()
        sortDialog = dlg
    }


    private fun showFilterDialog() {
        val labels = arrayOf(
            getString(R.string.novel_filter_all),
            getString(R.string.novel_filter_unread),
            getString(R.string.novel_filter_reading),
            getString(R.string.novel_filter_finished),
        )
        val cur = NovelReaderPrefs.shelfFilter(this)
        runCatching { filterDialog?.dismiss() }
        val dlg = AlertDialog.Builder(this)
            .setTitle(R.string.novel_shelf_filter_title)
            .setSingleChoiceItems(labels, cur) { d, which ->
                NovelReaderPrefs.setShelfFilter(this, which)
                d.dismiss()
                applyFilter()
            }
            .setNegativeButton(R.string.novel_shelf_batch_cancel, null)
            .show()
        filterDialog = dlg
    }

    /** 重新读索引与进度（IO），回主线程刷新；只采纳最新一次请求的回包。 */
    private fun reload() {
        reloadCount++
        val seq = ++reloadSeq
        lifecycleScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val list = NovelStore.list(this@NovelShelfActivity)
                val map = HashMap<String, Pair<Int, Long>>()
                for (n in list) {
                    val p = NovelStore.progress(this@NovelShelfActivity, n.id)?.percent ?: 0
                    val opened = NovelStore.openedAt(this@NovelShelfActivity, n.id)
                    map[n.id] = p to opened
                }
                list to map
            }
            if (seq != reloadSeq || isFinishing || isDestroyed) return@launch
            all = pair.first
            progressMap = pair.second
            if (all.isEmpty() && adapter.selectionMode) exitSelection()
            else if (adapter.selectionMode) syncBatchUi()
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = search.text?.toString().orEmpty()
        val filter = NovelReaderPrefs.shelfFilter(this)
        val sorted = NovelShelfFilter.filterAndSort(
            items = all,
            progressOf = { id -> progressMap[id]?.first ?: 0 },
            openedAtOf = { id -> progressMap[id]?.second ?: 0L },
            query = q,
            filter = filter,
            sortMode = NovelReaderPrefs.shelfSort(this),
        )
        adapter.progressOf = { id -> progressMap[id]?.first ?: 0 }
        adapter.submit(sorted)
        subtitle.text = when {
            filter == NovelShelfFilter.FILTER_ALL && q.trim().isEmpty() ->
                getString(R.string.novel_shelf_subtitle, all.size)
            filter != NovelShelfFilter.FILTER_ALL -> {
                val labelRes = when (filter) {
                    NovelShelfFilter.FILTER_UNREAD -> R.string.novel_filter_unread
                    NovelShelfFilter.FILTER_READING -> R.string.novel_filter_reading
                    else -> R.string.novel_filter_finished
                }
                getString(R.string.novel_shelf_subtitle_status, getString(labelRes), sorted.size, all.size)
            }
            else -> getString(R.string.novel_shelf_subtitle_filtered, sorted.size, all.size)
        }
        btnFilter.alpha = if (filter == NovelShelfFilter.FILTER_ALL) 1f else 0.62f
        syncEmpty(sorted.size, q.trim().isNotEmpty())
    }

    private fun syncEmpty(shown: Int, searching: Boolean) {
        if (shown > 0) {
            grid.visibility = View.VISIBLE
            emptyScroll.visibility = View.GONE
            return
        }
        grid.visibility = View.GONE
        emptyScroll.visibility = View.VISIBLE
        if (all.isEmpty()) {
            emptyTitle.setText(R.string.novel_shelf_empty_title)
            emptyHint.setText(R.string.novel_shelf_empty_hint)
            btnEmptyImport.visibility = View.VISIBLE
        } else {
            emptyTitle.setText(if (searching) R.string.novel_shelf_empty_search_title else R.string.novel_shelf_empty_filter_title)
            emptyHint.setText(R.string.novel_shelf_empty_search_hint)
            btnEmptyImport.visibility = if (searching) View.GONE else View.VISIBLE
        }
    }

    private fun syncBatchUi() {
        if (!adapter.selectionMode) {
            batchBar.visibility = View.GONE
            return
        }
        batchBar.visibility = View.VISIBLE
        batchCount.text = getString(R.string.novel_shelf_batch_count, adapter.selected.size)
    }

    private fun exitSelection() {
        adapter.setSelectionMode(false)
        batchBar.visibility = View.GONE
    }

    private fun confirmDeleteSelected() {
        val targets = adapter.selectedNovels()
        if (targets.isEmpty()) {
            Feedback.info(this, getString(R.string.novel_delete_empty))
            return
        }
        runCatching { deleteDialog?.dismiss() }
        val count = targets.size
        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.novel_delete_title, count))
            .setMessage(R.string.novel_delete_message)
            .setPositiveButton(R.string.novel_shelf_batch_delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        for (n in targets) NovelStore.remove(this@NovelShelfActivity, n)
                    }
                    exitSelection()
                    reload()
                    Feedback.ok(this@NovelShelfActivity, getString(R.string.novel_deleted, count))
                }
            }
            .setNegativeButton(R.string.novel_shelf_batch_cancel, null)
            .show()
        deleteDialog = dlg
    }

    // ------------------------------------------------------------------
    // 共享底栏：本页高亮「小说」，其余 4 项带 EXTRA_TAB 回 LibraryActivity
    // ------------------------------------------------------------------

    private fun setupBottomNav() {
        // 每项：[itemId, iconId, textId, indId, tab]
        val tabs = listOf(
            intArrayOf(R.id.nav_shelf, R.id.nav_shelf_icon, R.id.nav_shelf_text, R.id.nav_shelf_ind, LibraryActivity.TAB_SHELF),
            intArrayOf(R.id.nav_discover, R.id.nav_discover_icon, R.id.nav_discover_text, R.id.nav_discover_ind, LibraryActivity.TAB_DISCOVER),
            intArrayOf(R.id.nav_cache, R.id.nav_cache_icon, R.id.nav_cache_text, R.id.nav_cache_ind, LibraryActivity.TAB_CACHE),
            intArrayOf(R.id.nav_settings, R.id.nav_settings_icon, R.id.nav_settings_text, R.id.nav_settings_ind, LibraryActivity.TAB_SETTINGS),
        )
        for (t in tabs) {
            val tab = t[4]
            findViewById<View>(t[0]).setOnClickListener { openLibraryTab(tab) }
            val icon = findViewById<ImageView>(t[1])
            icon.alpha = 0.62f
            icon.setColorFilter(ContextCompat.getColor(this, R.color.icon_tint))
            findViewById<TextView>(t[2]).setTextColor(ContextCompat.getColor(this, R.color.text_value))
            findViewById<View>(t[3]).visibility = View.INVISIBLE
        }
        // 第 5 项：当前页
        val novelIcon = findViewById<ImageView>(R.id.nav_novel_icon)
        novelIcon.alpha = 1f
        novelIcon.setColorFilter(ContextCompat.getColor(this, R.color.accent))
        findViewById<TextView>(R.id.nav_novel_text).setTextColor(ContextCompat.getColor(this, R.color.accent))
        findViewById<View>(R.id.nav_novel_ind).visibility = View.VISIBLE
        findViewById<View>(R.id.nav_novel_item).setOnClickListener {
            grid.smoothScrollToPosition(0)
        }
    }

    private fun openLibraryTab(tab: Int) {
        startActivity(
            Intent(this, LibraryActivity::class.java)
                .putExtra(LibraryActivity.EXTRA_TAB, tab)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }
}
