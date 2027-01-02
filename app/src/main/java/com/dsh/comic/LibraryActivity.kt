package com.dsh.comic

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.dsh.comic.source.Book
import com.dsh.comic.source.ComicSource
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.AppBarLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class LibraryActivity : AppCompatActivity() {

    companion object {
        const val TAB_SHELF = 0
        const val TAB_DISCOVER = 1
        const val TAB_CACHE = 2
        const val TAB_SETTINGS = 3

        /**
         * 第 5 项页签（小说书架）：底部导航「小说」不进入 LibraryActivity 的页面容器，
         * 而是启动独立 [NovelShelfActivity]。TAB_NOVEL 仅作导航模型里的稳定标识。
         */
        const val TAB_NOVEL = 4

        /** 从小说书架点前 4 项回到本页时指定要切换到的页签（缺省不切）。 */
        const val EXTRA_TAB = "extra_tab"

        private const val FILTER_ALL = 0
        private const val FILTER_RECENT = 1
        private const val FILTER_UNREAD = 2
        private const val FILTER_PRIVATE = 3
        /** R75 / E-01：「有更新」独立筛选（只对在线追更书：登记册里有新章的，显示其缓存章条目） */
        private const val FILTER_UPDATED = ShelfUpdates.TAB_UPDATED

        /** 多选模式：无 / 来源 / 漫画 */
        const val MODE_NONE = 0
        const val MODE_SOURCE = 1
        const val MODE_COMIC = 2

        /**
         * 搜索输入防抖（毫秒）。
         *
         * 为什么需要：`afterTextChanged` 每敲一个字符就 `applyFilter` 一次，
         * 而一次 applyFilter = 过滤 500 本 + 排序（n·log₂n ≈ 4500 次比较）+
         * `notifyDataSetChanged` 重绑整屏 + DefaultItemAnimator 给每行做一次淡入淡出。
         * 真机上连着打三四个字就是连续几次掉帧，肉眼看是"格子一闪一闪"。
         *
         * 120ms 的依据：中文输入法一次上屏的间隔通常在 150ms 以上，
         * 拼音逐字母输入时相邻按键也在 100ms 左右 —— 取 120 既能合并掉一次连打，
         * 又远低于人眼对"输入延迟"的感知阈值（~200ms）。
         */
        private const val SEARCH_DEBOUNCE_MS = 120L
    }

    private lateinit var grid: RecyclerView
    private lateinit var empty: LinearLayout
    private lateinit var appBar: AppBarLayout

    /**
     * 空状态的外层滚动容器。
     *
     * 空状态本身是 `wrap_content` 的垂直 LinearLayout + `gravity=center`：
     * 内容装得下时要垂直居中，装不下时（横屏矮屏）要能滚 —— 两件事只能靠
     * 「给它的 minimumHeight 跟着视口高度走」来同时满足（见 [syncEmptyMinHeight]）。
     * 显示/隐藏也切这个容器，不能只切 [empty] —— 只剩一个空的 ScrollView 在
     * 那里会照样吃掉屏幕下半部的滑动手势。
     */
    private lateinit var emptyScroll: ScrollView
    private lateinit var subtitle: TextView
    private lateinit var tabRow: View
    private lateinit var pageShelf: View
    private lateinit var pageScroll: View
    private lateinit var pageBox: LinearLayout

    /**
     * 设置页「本地翻译模型」那一行右侧的文案 TextView（`Pages.buildSettings` 每次
     * 重建时重新塞进来；页面没建过就是 null）。
     *
     * 这行的状态会**在没有用户操作的情况下变**——
     * - 切后台时 `App.onTrimMemory(UI_HIDDEN)` 把模型还给系统（1GB → 0）；
     * - 回到前台第一次翻译时 `MangaOcr` 就地 `prepare` 又把它加载回来。
     * 而 `buildSettings` 只在切页时跑，所以真机上看到过「内存里已经没有模型了，
     * 设置页还写着『已就绪』」—— 用户据此判断"模型还在"，或者反过来以为坏了。
     * 有了这个引用 + [llmStateListener]，状态一变就地改这一行（不重建整页）。
     */
    internal var llmRowValue: TextView? = null

    /**
     * 模型就绪状态变更的订阅回调。
     *
     * ⚠ 可能来自**任意线程**（`onTrimMemory` 不保证主线程），所以只做一件事：
     * `runOnUiThread` 切回主线程改一行字。
     * ⚠ 绝不能在这里同步调 `LlmRuntime.releaseIfIdle` / `reload` —— 发通知的
     * `close` 正持着 `loadMutex`，同步回头会自己等自己。
     */
    private val llmStateListener: () -> Unit = {
        runOnUiThread { refreshLlmRow() }
    }

    /** 只改「本地翻译模型」那一行的文案，不重建设置页（重建会丢滚动位置、也白算一遍别的行）。 */
    private fun refreshLlmRow() {
        val tv = llmRowValue ?: return
        if (isFinishing || isDestroyed) return
        runCatching { tv.text = Pages.llmModelSummary(this) }
    }

    /**
     * 三个非书架页各自的容器（下标 = tab 常量）。
     *
     * 原来四个页签**共用一个 `pageBox`**，每次 `switchTab` 都
     * `buildXxx(this, pageBox)`，而三个 build 方法第一句都是 `box.removeAllViews` ——
     * 等于每次切页都把整页拆掉重建。两个后果：
     * 1. **发现页每次切回都重新联网**：`buildDiscover` 会调 `loadRecommended`，
     * 最多 16 个书源、并发 4，页面先闪一句「正在从书源加载推荐…」再出内容。
     * 而源站按 IP 限速（本项目一直在刻意少打扰源站），切几次页签就白打几十个请求。
     * 2. 滚动位置归零：在设置页翻到「关于」再切走回来，又回到顶部。
     *
     * 现在每个页签一个常驻容器，只切 `visibility`。发现页**建一次就复用**
     * （数据由 `rebuildDiscover` 显式刷新）；缓存页与设置页每次都重建，
     * 因为它们显示的是会变的本地数字（占用、追更数量），重建比维护失效标记更省心。
     */
    private val tabBoxes = arrayOfNulls<LinearLayout>(4)
    /** 每个页签上次离开时的滚动位置（见 [tabBoxes] 的第 2 条理由）。 */
    private val tabScrollY = IntArray(4)
    private lateinit var adapter: LibraryAdapter
    private lateinit var navItems: List<LinearLayout>
    private lateinit var navTexts: List<TextView>
    private lateinit var navIcons: List<android.widget.ImageView>
    private lateinit var navInds: List<View>
    private lateinit var continueRow: View

    private val all = ArrayList<Comic>()

    /**
     * 当前书架上的书（扫描结果 + 离线副本合并后的全量）。
     *
     * 批量翻译队列的选书列表要它。
     * 之前选书用的是 `ComicCache.comics` —— 那只有「已缓存到本地」的书，
     * 而书架上的书大多是直接读外部存储的，于是列表全空、一本都加不进去。
     */
    fun shelfComics(): List<Comic> = all.toList()
    /** 上一次扫描到的原始条目（不含缓存副本），用于缓存后重新合并 */
    private var scannedComics: List<Comic> = emptyList()
    private var shelfTab = FILTER_ALL
    private var tab = TAB_SHELF
    private var scanning = false

    // ---- 发现页状态（来源管理） ----
    var discCat = "全部"
    var discQuery = ""

    // ---- 发现页「搜漫画」（用已导入的书源跨源搜索） ----
    // 状态挂在 Activity 上而不是 Pages 的闭包里：切 tab 会重建发现页，
    // 状态若只在闭包里，用户"搜完切走再切回来"结果就没了。
    /** 上次搜索的关键词（重进发现页要回填输入框）。 */
    var comicQuery = ""
    /** 搜索结果（书源 + 书）。搜索是异步的，结果到了再刷新列表。 */
    var comicResults: List<Pair<ComicSource, Book>> = emptyList()
    /** 是否正在搜索（决定是否显示"搜索中…"）。 */
    var comicSearching = false

    /** R67：聚合搜索的按源筛选；null = 按作品聚合，非 null = 只看该源原始结果。 */
    var comicFilterSource: String? = null

    // R66：上次构建发现页时的书源签名；从在线漫画/设置返回或切回发现页时
    // 若书源总数、启用集合或内置书源状态变化，则重建发现页（搜漫画 + 推荐区）。
    private var discoverSourceSig: String? = null

    // ---- 多选 / 批量：来源与漫画共用一条操作条（逻辑已抽到 ShelfBatch） ----
    lateinit var batch: ShelfBatch
        private set

    // ---- 导入子系统（扫本机 / 扫文件夹 / 一键离线缓存正文） ----
    private lateinit var imports: ImportController

    // ---- 元数据刮削子系统（批量自动匹配 / 单选手动挑 / 换关键词重搜） ----
    private lateinit var scrapes: ScrapeController

    // ---- 合集编辑子系统（归入/新建/移出、重命名/解散的对话框流程） ----
    private lateinit var collections: CollectionController
    /** 兼容旧的外部调用点（Pages.kt 等）：语义不变 */
    val selectMode: Boolean get() = batch.selectMode
    val batchMode: Int get() = batch.mode
    val selected: HashSet<String> get() = batch.selected
    val selectedComics: HashSet<String> get() = batch.selectedComics
    /** 当前书架筛选后可见的列表（全选要用） */
    private var visibleList: List<Comic> = emptyList()

    /**
     * 「阅读日期」格式化器（继续阅读横幅）。
     *
     * 原来每次渲染都 `new SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault)`。
     * 这个横幅在 `applyFilter` 里渲染，也就是**每敲一个字、每切一次标签**都要重建一次
     * 格式化器（连带 Locale 查表与 pattern 编译）。只在主线程用，复用一个实例是安全的。
     */
    private val headerDateFmt =
        java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", java.util.Locale.getDefault())

    // ---- 书架搜索 / 合集筛选（P1） ----
    private var searchQuery: String = ""

    /**
     * 搜索防抖句柄。
     *
     * 只给**输入路径**用（`afterTextChanged`）。切页签、改排序、导入完成这些
     * 仍然立即 `applyFilter` —— 那是"用户点了一下，必须马上有反馈"，
     * 延迟 120ms 反而像卡了。详见 [SEARCH_DEBOUNCE_MS]。
     */
    private var searchFilterJob: kotlinx.coroutines.Job? = null

    /** 当前选中的合集；空串 = 不按合集过滤 */
    private var shelfCollection: String = ""
    private lateinit var batchBar: View
    private lateinit var batchCount: TextView
    private lateinit var batchA: com.google.android.material.button.MaterialButton
    private lateinit var batchB: com.google.android.material.button.MaterialButton
    private lateinit var batchC: com.google.android.material.button.MaterialButton
    private lateinit var batchD: com.google.android.material.button.MaterialButton
    private lateinit var batchE: com.google.android.material.button.MaterialButton
    private lateinit var batchAll: com.google.android.material.button.MaterialButton
    // 取消改成 ✕ 图标按钮：文字「取消」在漫画模式下会被挤出屏幕（见布局注释）
    private lateinit var batchCancel: android.widget.ImageButton

    private fun warn78(msg: String) = Feedback.warn(this, msg, bottomMarginDp = 78)

    private val pickOpml = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importOpml(uri)
    }

    // ---- 导入本地 GGUF 模型 ----
    // 清单里只有 URL 下载这条路，而 Sakura-1.5B Q4 是本地自制量化（无直链），
    // 原本只能 adb push 进 files/llm/。设备上没有 adb（鸿蒙兼容层 / 普通用户）
    // 时那个模型就等于不存在 —— 这个入口就是补这条路。

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importModel(uri)
    }

    /** 供 Pages 调用：打开系统文件选择器挑 .gguf。 */
    fun pickModelFile() = pickModel.launch(arrayOf("*/*"))

    /**
     * 复制选中的文件到 files/llm/。
     *
     * 为什么不用 [Feedback.loading]：它是不可交互的遮罩，而 1 GB 复制要几十秒，
     * 用户看不到进度会以为卡死。这里用带实时百分比的对话框。
     */
    private fun importModel(uri: android.net.Uri) {
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("导入模型")
            .setMessage("正在读取文件…")
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dlg.show()
        val job = lifecycleScope.launch {
            val r = com.dsh.comic.llm.LlmModelManager.importFrom(this@LibraryActivity, uri) { done, total ->
                runOnUiThread {
                    val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                    dlg.setMessage(
                        "正在导入… $pct%\n" +
                            "${com.dsh.comic.llm.LlmModelManager.fmtBytes(done)} / " +
                            com.dsh.comic.llm.LlmModelManager.fmtBytes(total)
                    )
                }
            }
            runCatching { dlg.dismiss() }
            when (r) {
                is com.dsh.comic.llm.LlmModelManager.ImportResult.Ok -> {
                    Feedback.ok(this@LibraryActivity, "已导入：${r.model.name}", 24)
                    // 刷新设置页的模型摘要（「未下载」→「已下载，待加载」）
                    Pages.buildSettings(this@LibraryActivity, tabBox(TAB_SETTINGS))
                }
                is com.dsh.comic.llm.LlmModelManager.ImportResult.Failed ->
                    androidx.appcompat.app.AlertDialog.Builder(this@LibraryActivity)
                        .setTitle("导入失败")
                        .setMessage(r.reason)
                        .setPositiveButton("知道了", null)
                        .show()
            }
        }
        dlg.setOnCancelListener { job.cancel() }
    }

    // ---- 整库备份 / 恢复（SAF 存/取一个 JSON） ----

    /** R46 / A-09：上一次在导出弹窗里勾选的备份范围（默认全选）。 */
    @Volatile private var pendingExportScope: Backup.ExportScope = Backup.ExportScope()

    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        val loader = Feedback.loading(this, "正在导出…")
        val scope = pendingExportScope
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { Backup.exportJson(this@LibraryActivity, scope) }.getOrNull() }
            if (text == null) {
                loader.dismiss(); Feedback.err(this@LibraryActivity, "导出失败", 20); return@launch
            }
            val bytes = text.toByteArray(Charsets.UTF_8)
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    // `openOutputStream` 允许返回 null（provider 不可写 / 目标被回收）。
                    // 原来写成 `openOutputStream(uri)?.use { ... }` 后面无条件 `true`，
                    // 流是 null 时整行被跳过、照样返回 true → 弹「备份已保存」，
                    // 而磁盘上什么都没有。备份是"最后一根救命稻草"，不能假成功。
                    val os = contentResolver.openOutputStream(uri) ?: return@runCatching false
                    os.use { it.write(bytes) }
                    true
                }.getOrDefault(false)
            }
            loader.dismiss()
            if (ok) {
                Feedback.ok(this@LibraryActivity, Backup.savedMessage(bytes.size.toLong()), 24)
            } else {
                Feedback.err(this@LibraryActivity, "写入失败：这个位置不可写", 20)
            }
        }
    }

    /**
     * 追更通知权限（Android 13+ 必需）。
     *
     * 清单里声明了 POST_NOTIFICATIONS，但代码从不申请也不检查 ——
     * 13+ 上没授权时通知会被**静默丢弃**："追更"永远不提醒，用户只以为功能坏了。
     * 13 以下没有这个运行时权限，关掉通知只能去系统设置，所以走 [NotifyGate] 分流。
     */
    private val notifyPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Feedback.ok(this, "已开启通知：追更发现新章会提醒你", 22)
        } else {
            android.app.AlertDialog.Builder(this)
                .setTitle("通知还是关着的")
                .setMessage("不给通知权限的话，追更发现新章也不会提醒你。\n\n去系统设置的「应用 → 喵阅 → 通知」里打开。")
                .setPositiveButton("去设置") { _, _ -> openNotificationSettings() }
                .setNegativeButton("先不用", null)
                .show()
        }
    }

    /** 追更（或点「立即检查」）时调用：确保通知真的能发出来。 */
    fun ensureNotify() {
        val enabled = androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()
        when (NotifyGate.plan(android.os.Build.VERSION.SDK_INT, enabled, mayAsk = !Prefs.notifyAsked(this))) {
            NotifyGate.Action.NONE -> Feedback.ok(this, "通知正常：有新章会提醒你", 20)
            NotifyGate.Action.REQUEST -> {
                Prefs.setNotifyAsked(this, true)
                notifyPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
            NotifyGate.Action.OPEN_SETTINGS -> {
                Feedback.info(this, NotifyGate.hint(NotifyGate.Action.OPEN_SETTINGS), 78)
                openNotificationSettings()
            }
        }
    }

    /**
     * 跳去系统的通知开关。
     *
     * 原本用 `ACTION_APP_NOTIFICATION_SETTINGS`（直达通知页，主流 ROM 上最好）。
     * 实测 MuMu 的 Android 12 镜像上这个 action **能解析、却打不开**（点了没反应，也不报错）——
     * 用户以为"去设置"坏了。`ACTION_APPLICATION_DETAILS_SETTINGS`（应用详情页，通知开关就在里面）
     * 在各家 ROM 上都稳定可用，所以改用它：**多一次点击，换"一定打得开"**。
     * 同时把落点写进提示文案，用户知道该点哪里。
     */
    private fun openNotificationSettings() {
        val detail = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(android.net.Uri.fromParts("package", packageName, null))
        val ok = runCatching { startActivity(detail); true }.getOrDefault(false)
        if (!ok) {
            // 连应用详情页都打不开（极少数定制 ROM）：至少告诉用户手该往哪点
            Feedback.err(this, "打不开系统设置，请手动进 设置 → 应用 → 喵阅 → 通知", 30)
        }
    }
    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val loader = Feedback.loading(this, "正在恢复…")
        lifecycleScope.launch {
            var tooLarge = false
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { ins ->
                        Backup.readBackupText(ins).also { if (it == null) tooLarge = true }
                    }
                }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                loader.dismiss()
                Feedback.err(
                    this@LibraryActivity,
                    if (tooLarge) "这个文件太大了（超过 ${Backup.MAX_BACKUP_BYTES / 1024 / 1024} MB），不像是喵阅备份"
                    else "读不到备份文件",
                    24
                )
                return@launch
            }
            val res = withContext(Dispatchers.IO) { runCatching { Backup.importJson(this@LibraryActivity, text) }.getOrNull() }
            loader.dismiss()
            if (res == null) {
                Feedback.err(this@LibraryActivity, "恢复失败：文件不是喵阅备份或版本不兼容", 24)
            } else {
                refreshShelf()
                // 锁定态下不报"恢复了几本离线副本 / 几条下载待办"的数字：恢复内容里可能含私密书副本
                val unlocked = PrivateShelfLock.isUnlocked()
                android.app.AlertDialog.Builder(this@LibraryActivity)
                    .setTitle("恢复完成")
                    .setMessage(Backup.restoreSummaryText(res, unlocked))
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }
    }

    /** 设置页入口：导出备份（先勾选备份内容分类；凭据永不写入备份）。 */
    fun backupTo() {
        val cats = Backup.Category.values()
        val labels = cats.map { getString(catLabelRes(it)) }.toTypedArray()
        val checked = BooleanArray(cats.size) { true }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.backup_scope_title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setMessage(R.string.backup_scope_hint)
            .setPositiveButton(R.string.backup_scope_pick) { _, _ ->
                val picked = cats.filterIndexed { i, _ -> checked[i] }.toSet()
                if (picked.isEmpty()) {
                    Feedback.info(this, getString(R.string.backup_scope_empty), 20)
                    return@setPositiveButton
                }
                pendingExportScope = Backup.ExportScope(picked)
                val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
                createBackup.launch("miaoyue-backup-$day.json")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 备份分类 → 文案资源。 */
    private fun catLabelRes(c: Backup.Category): Int = when (c) {
        Backup.Category.READING -> R.string.backup_cat_reading
        Backup.Category.PROGRESS -> R.string.backup_cat_progress
        Backup.Category.BOOKMARKS -> R.string.backup_cat_bookmarks
        Backup.Category.STATS -> R.string.backup_cat_stats
        Backup.Category.SOURCES -> R.string.backup_cat_sources
        Backup.Category.SHELF -> R.string.backup_cat_shelf
    }

    /** 设置页入口：从备份恢复。 */
    fun restoreFrom() {
        android.app.AlertDialog.Builder(this)
            .setTitle("从备份恢复")
            .setMessage("会用备份里的内容覆盖当前书源、订阅与偏好（阅读进度也在偏好里）；备份里没有的本机新增设置会保留，不会被清掉。\n已下载的漫画文件不受影响。继续？")
            .setPositiveButton("选择备份文件") { _, _ -> openBackup.launch(arrayOf("application/json", "text/plain", "*/*")) }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 「换源」：挑一个新位置，把同名漫画的进度接过来 */
    private val pickSwap = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) doSwapSource(uri)
    }

    /** 「导入漫画文件」：把整个文件夹里的漫画一次性收进喵阅自己的书库 */
    private val pickImport = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) imports.importFolder(uri)
    }

    // ---- 导出（R59 / A-08：CBZ / 整书 ZIP / 原图文件夹 / 分享） ----
    // 单本走 CreateDocument（用户自己命名/选位置）；批量与文件夹走 OpenDocumentTree（选一个目录）。
    private var pendingCbzComic: Comic? = null
    private var pendingExportFormat: ComicExport.Format = ComicExport.Format.CBZ
    private var pendingFolderComic: Comic? = null
    private var pendingExportList: List<Comic> = emptyList()
    private var pendingBatchFormat: ComicExport.Format = ComicExport.Format.CBZ

    private val createCbz = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.comicbook+zip")
    ) { uri ->
        val c = pendingCbzComic
        pendingCbzComic = null
        if (uri != null && c != null) exportOne(c, uri, pendingExportFormat)
    }

    private val createZip = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val c = pendingCbzComic
        pendingCbzComic = null
        if (uri != null && c != null) exportOne(c, uri, ComicExport.Format.ZIP)
    }

    private val pickExportDir = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val single = pendingFolderComic
        pendingFolderComic = null
        val list = pendingExportList
        val fmt = pendingBatchFormat
        pendingExportList = emptyList()
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            if (single != null) exportFolderOne(single, uri)
            else if (list.isNotEmpty()) chooseBatchExistingMode(list, uri, fmt)
        }
    }

    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            // 用户刚重新选过：清掉"已提示过"的记号，万一这次仍然没拿到权限，
            // 下一轮扫描还要能再告诉他一次（而不是静默变成 0 本）
            regrantAskedFor = null
            Prefs.setTreeUri(this, uri)
            // 换了书架目录，上一份扫描快照说的是**另一个文件夹**的内容 —— 先清掉，
            // 否则扫描跑完之前会闪出一批"已经不在这台机器上"的书
            ShelfSnapshot.clear(this)
            switchTab(TAB_SHELF)
            startScan(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ⚠：暗黑模式的应用**已挪到 `App.onCreate`**。
        // 放在这里（super 之后）会让 Activity 先按旧 uiMode 把根布局 inflate 出来，
        // 背景被解析成日间色，而随后新建的文字用夜间色 —— 设置页因此几乎不可读。
        // Application 里一次定好，所有 Activity 从一开始就是正确配置。
        setContentView(R.layout.activity_library)

        // 按"自动清理图片缓存"策略清理封面缓存与正文缓存
        //
        // 这两行原来**同步跑在 onCreate 里**，而它们是纯目录遍历
        // （`listFiles` + 每个文件 stat/delete）。封面缓存按 320px 一档、
        // 一本一文件，用久了动辄几千个文件 —— 触发清理的那一次冷启动，
        // 第一帧就得等这几千次 stat，用户感受是"有时候点图标要愣一下"。
        //
        // 这与早前搬走的四件排期是同一类问题：产物首屏一个都用不到。
        // 现在挪到后台并稍作让路；`lastClean` 在**删完之后**才写，
        // 半路被系统杀掉只是下次重做一遍（删除是幂等的）。
        val days = Prefs.autoCleanDays(this)
        val now = System.currentTimeMillis()
        if (days > 0 && now - Prefs.lastClean(this) > days * 86_400_000L) {
            // ⚠ 协程跑在**进程级** scope 上，可能比 Activity 活得久（延迟 + 遍历最多两秒）。
            // 所以只捕获 applicationContext，绝不捕获 `this` —— 否则用户在这两秒里
            // 退出/旋屏，Activity 会被一个后台任务钉住（本项目其它 AppScope 任务同理）。
            val appCtx = applicationContext
            AppScope.io.launch {
                kotlinx.coroutines.delay(StartupTasks.DEFAULT_DELAY_MS)
                runCatching {
                    CoverLoader.deleteOlderThan(appCtx, days)
                    ArticleCache.deleteOlderThan(appCtx, days)
                    Prefs.setLastClean(appCtx, System.currentTimeMillis())
                }
            }
        }

        // 追更通知的可诊断状态：Android 13+ 没授权时通知会被静默丢弃，
        // 出了问题（"追更从不提醒"）总得有个地方能看出"App 认为通知是开还是关"。
        runCatching {
            val nm = androidx.core.app.NotificationManagerCompat.from(this)
            android.util.Log.i(
                "MiaoYue",
                "diag notify enabled=${nm.areNotificationsEnabled()} sdk=${android.os.Build.VERSION.SDK_INT} " +
                    "asked=${Prefs.notifyAsked(this)}"
            )
        }
        // 同步配置的可诊断状态：只在日志里记"是否配好 + 长度 + 密码能否解开"，
        // **绝不记地址/账号/密码本身**（日志会被分享出去）。
        runCatching {
            android.util.Log.i(
                "MiaoYue",
                "diag sync configured=${SyncEngine.configured(this)} " +
                    "urlLen=${Prefs.syncUrl(this).length} userLen=${Prefs.syncUser(this).length} " +
                    "passUnreadable=${Prefs.syncPassUnreadable(this)} auto=${Prefs.syncAuto(this)}"
            )
        }
        grid = findViewById(R.id.grid)
        empty = findViewById(R.id.empty)
        emptyScroll = findViewById(R.id.empty_scroll)
        appBar = findViewById(R.id.appbar)
        syncEmptyMinHeight()
        subtitle = findViewById(R.id.subtitle)
        tabRow = findViewById(R.id.tab_row)
        pageShelf = findViewById(R.id.page_shelf)
        pageScroll = findViewById(R.id.page_scroll)
        pageBox = findViewById(R.id.page_box)
        // page_box 在 XML 里写死 paddingBottom=88dp，
        // 那是「56dp 底栏 + 24dp 留白 + 8dp 阴影」，只覆盖了 App 自己的底栏。
        // 横屏时系统导航栏（虚拟按键/手势条）也在底部额外占一段，88dp 就不够了 ——
        // 实测「在线书更新」右侧的长文案上半截被遮住。
        // 这里在 88dp 之上再叠加运行时读到的 navigationBars inset，横竖屏都对。
        UiKit.padBottom(pageBox, this)
        continueRow = findViewById(R.id.continue_row)

        adapter = LibraryAdapter(
            this,
            onClick = { c ->
                if (batchMode == MODE_COMIC) toggleComicSelect(c.key) else openReader(c)
            },
            onLongClick = { c ->
                if (batchMode == MODE_COMIC) exitSelect() else showBookMenu(c)
            },
            selecting = { batchMode == MODE_COMIC },
            selectedKeys = { selectedComics },
            // 这四个 lambda 在 `onBindViewHolder` 里**每格各调一次**，
            // 而它们背后是三个 JSON store，每次读都要 stat 三遍（exists + mtime + size）
            // —— 一格 12 次 stat，全在主线程。这里统一传 `revalidate = false`：
            // 在 400ms 窗口内直接吃缓存。
            // 安全性：本进程内的写入（put/save/noteFirstSeen/restore…）都是**写完直接
            // 更新缓存**的，所以用户自己的操作立刻可见；被节流的只有"绕过 API 直接改文件"，
            // 那种改动晚 400ms 被发现没有任何可观察后果。
            titleOf = { c -> ShelfMeta.get(this, c.key, revalidate = false).title.ifEmpty { c.title } },
            privateOf = { c -> ShelfMeta.isPrivate(this, c.key, revalidate = false) },
            queryOf = { searchQuery },
            waterfall = { Prefs.waterfall(this) },
            ghostOf = { c -> ShelfGhosts.contains(this, c.key, revalidate = false) },
            isNewOf = { c ->
                Prefs.lastPage(this, c.key) <= 0 &&
                    System.currentTimeMillis() -
                    (ShelfMeta.firstSeen(this, revalidate = false)[c.key] ?: 0L) < 7L * 86_400_000
            },
        )
        grid.layoutManager = GridLayoutManager(this, Prefs.spanCount(this))
        // 关掉条目动画 + 声明固定尺寸。
        // 为什么关动画：这个列表每次筛选/搜索/换排序都走 `notifyDataSetChanged`，
        // 而 DefaultItemAnimator 会把它当成"全部条目都变了"，给每个可见格子做一遍
        // 淡出+淡入 —— 500 本的库里打字搜索，肉眼看到的是"格子一闪一闪"，
        // 而且每次淡入都要额外 bind 一遍（多一倍工作量）。
        // 阅读器那边的 pager 早就是这个配置（ReaderActivity:2029），这里对齐。
        // 代价：新增/删除书时没有淡入淡出。书架是"一屏很多格子"的列表，
        // 动画本来就看不清，换来的是筛选时的干脆。
        grid.itemAnimator = null
        // 高度不随内容变（网格撑满屏幕），adapter 变化时可以让 RecyclerView 跳过 requestLayout
        grid.setHasFixedSize(true)
        grid.adapter = adapter
        applySpan()

        findViewById<TextView>(R.id.app_title).text = getString(R.string.app_name)
        findViewById<ImageButton>(R.id.btn_scan).setOnClickListener {
            Feedback.pressEffect(it)
            Prefs.treeUri(this)?.let { startScan(it) } ?: pickTree.launch(null)
        }
        findViewById<ImageButton>(R.id.btn_scan).contentDescription = "重新扫描"

        findViewById<ImageButton>(R.id.btn_sort).setOnClickListener {
            Feedback.pressEffect(it); showSortDialog()
        }
        // 原来的 btn_view（切「每行几本」）已并入排序弹窗：两个入口做同一件事，还占掉 42dp。
        // 书源入口：从设置→更多里提出来，放在书架工具栏（把书源入口聚合到主界面的思路）
        findViewById<ImageButton>(R.id.btn_discover).setOnClickListener {
            Feedback.pressEffect(it)
            startActivity(android.content.Intent(this, OnlineActivity::class.java))
        }

        findViewById<View>(R.id.tab_all).setOnClickListener { setShelfTab(FILTER_ALL) }
        findViewById<View>(R.id.tab_recent).setOnClickListener { setShelfTab(FILTER_RECENT) }
        findViewById<View>(R.id.tab_unread).setOnClickListener { setShelfTab(FILTER_UNREAD) }
        // 「私密」入口挂在标签行（头图下方、吸顶固定）：未解锁先要 PIN，解锁后只看私密书
        findViewById<View>(R.id.tab_private).setOnClickListener {
            if (PrivateShelfLock.isUnlocked()) {
                setShelfTab(FILTER_PRIVATE)
            } else if (!PrivateShelfLock.isConfigured(this)) {
                Feedback.warn(this, "先到「设置 → 私密库」设置 PIN", 78)
            } else {
                requestPin("解锁私密库") { pin ->
                    if (PrivateShelfLock.verifyAndUnlock(this, pin)) {
                        setShelfTab(FILTER_PRIVATE)
                        Feedback.ok(this, "私密库已解锁", 78)
                    } else Feedback.err(this, "PIN 不正确", 78)
                }
            }
        }
        setupShelfFilter()

        // 导航项按 id 列表装配：item/text/icon/ind 四个平行 list 由同一组
        // NavModel.Entry 派生；第 5 项「小说」由 NavModel.EXTENSION_ENABLED=true 纳入，
        // 点击启动独立 NovelShelfActivity（不进入本 Activity 的 Tab 容器）。
        val navModel = NavModel.build(includeExtension = NavModel.EXTENSION_ENABLED)
        navItems = navModel.map { findViewById<LinearLayout>(it.itemId) }
        navTexts = navModel.map { findViewById<TextView>(it.textId) }
        navIcons = navModel.map { findViewById<ImageView>(it.iconId) }
        // 选中指示条。竖排后颜色 + 指示条双通道区分选中态，
        // 不再只靠颜色（色弱用户分不出）。
        navInds = navModel.map { findViewById<View>(it.indicatorId) }
        navItems.forEachIndexed { i, v ->
            v.setOnClickListener {
                val t = navModel[i].tab
                if (t == TAB_NOVEL) startActivity(Intent(this@LibraryActivity, NovelShelfActivity::class.java))
                else switchTab(t)
            }
        }
        // 空状态「顶栏该不该收」的监听要等 navItems 就绪才挂（判定里要读底栏坐标）
        watchEmptyFit()

        // ---- 批量操作条 ----
        batchBar = findViewById(R.id.batch_bar)
        batchCount = findViewById(R.id.batch_count)
        batchAll = findViewById(R.id.batch_all)
        batchA = findViewById(R.id.batch_a)
        batchB = findViewById(R.id.batch_b)
        batchC = findViewById(R.id.batch_c)
        batchD = findViewById(R.id.batch_d)
        batchE = findViewById(R.id.batch_e)
        batchCancel = findViewById(R.id.batch_cancel)
        setupBatch()
        setupImports()
        // 全局下载队列：挂上 applicationContext + 生命周期作用域，跨页面持续跑
        DownloadQueue.attach(this)
        // 跨设备进度同步（P2-⑯）：启动时静默同步一次。
        // 失败不打扰用户（多设备用户不上心手动点，但网络/网盘抽风也不该弹错）。

        if (Prefs.syncAuto(this) && SyncEngine.configured(this)) {
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    runCatching { SyncEngine.sync(this@LibraryActivity) }.getOrNull()
                }
                if (r != null && r.ok && (r.remoteWon + r.remoteOnly) > 0) {
                    refreshShelf()
                    Feedback.info(
                        this@LibraryActivity,
                        "已从其它设备同步 ${r.remoteWon + r.remoteOnly} 条阅读进度",
                        74
                    )
                }
            }
        }

        // 黑头图 = 继续阅读
        findViewById<View>(R.id.header).setOnClickListener { continueReading() }
        // 显式消费状态栏 inset：标题/扫描按钮不再压进状态栏区域（对照表 #1）
        applyHeaderInsets()

        // 这两句只负责把标签/导航的选中态摆正 —— 书架数据在**下面几行**
        // 才到位（快照 → `mergeLibrary` → `applyFilter`）。原来它们各自还会触发一次
        // `applyFilter`，用的是此刻还空着的 `all`：先建一屏空态视图、把横幅收起来、
        // 把表头压回 168dp，然后立刻被紧接着的那次过滤全部推翻。
        // 有书架目录的冷启动一共会撞上 **5 次**完整过滤：
        // ① 本行 setShelfTab ② 本行 switchTab ③ 快照那次（唯一有意义的）
        // ④ startScan 里的 switchTab ⑤ onResume
        // 其中 ①②④⑤ 用的都是同一份数据。①② 这里静默掉，④ 见 `startScan`，
        // ⑤ 见 `onResume` —— 冷启动的完整过滤从 5 次降到 1 次。
        // R75 / E-01：标签选择独立持久化 —— 冷启动先恢复上次看的标签（含「有更新」），
        // 脏值在 Prefs.shelfTab 里已钳位到 0..4，这里不用再兜。
        setShelfTab(Prefs.shelfTab(this), quiet = true)
        switchTab(TAB_SHELF, quiet = true)
        // 从独立小说书架点前 4 项回来：切到指定页签（只在合法 1..3 范围内生效）
        val requestedTab = intent?.getIntExtra(EXTRA_TAB, -1) ?: -1
        if (requestedTab in TAB_DISCOVER..TAB_SETTINGS) switchTab(requestedTab)

        val saved = Prefs.treeUri(this)
        if (saved != null) {
            // 先拿**上次扫描的快照**把书架画出来，再让真扫描在后台跑。
            // `LibraryScanner.scan` 是整棵 SAF 目录树遍历（每个 DocumentFile 的属性
            // 访问都是一次 ContentResolver 查询），500 本就是上千次查询 ——
            // 而原来这段跑完之前首屏是空的，用户看到「空白书架 + 正在扫描的模态框」。
            // 快照里的封面走 `CoverLoader` 的磁盘缓存，所以这一屏是"立刻有内容"。
            // 过期条目（书已被删）会在扫描完成后自动消失，最多多显示一两秒。
            val snap = ShelfSnapshot.load(this)
            if (snap.isNotEmpty()) {
                // 必须同时更新 scannedComics：导入/批量等流程会拿它 mergeLibrary，
                // 留空的话一次导入就会把这一屏快照书单清掉
                scannedComics = snap
                mergeLibrary(snap)
                applyFilter()
            }
            startScan(saved)
        } else {
            // 没有书架目录也要把「已收进喵阅」的书列出来 ——
            // 只导入、不设文件夹是完全正常的用法（网络来源下载、分享接收都是这样）
            mergeLibrary(emptyList())
            applyFilter()
        }
        // 上面这个分支已经用最终数据过滤过一次，紧接着的第一次 onResume 不必重算
        shelfBuiltOnCreate = true

        diagnoseStorageAccess()

        // 源订阅：启动时静默检查新版本（一天最多一次；只拉 meta、不自动应用）。
        // 放在页面就绪之后跑，失败静默，绝不阻塞启动。
        maybeCheckSourceRepos()

        // 检查更新：启动时静默查一次 GitHub Release（一天最多一次；有新版才轻提示）。
        maybeCheckUpdate()

        // 首次使用：三步引导
        if (!Prefs.onboarded(this)) {
            showOnboarding()
        }
    }

    /**
     * 源订阅启动检查：只拉 meta 比版本，发现更新就**提示用户去手动更新**。
     *
     * 刻意不自动应用：改源规则 = 改变抓取行为，得用户自己拍板（同 ruleAuto 语义）。
     */
    private fun maybeCheckSourceRepos() {
        if (!Prefs.repoAutoCheck(this)) return
        val subs = SourceSubs.all(this)
        val now = System.currentTimeMillis()
        if (!SourceRepoCheck.shouldRun(subs, Prefs.repoCheckAt(this), now)) return
        lifecycleScope.launch {
            val fresh = runCatching { SourceRepoCheck.run(this@LibraryActivity) }.getOrDefault(emptyList())
            if (fresh.isEmpty()) return@launch
            val n = fresh.size
            val names = fresh.take(3).joinToString("、") { it.repo }
            Feedback.info(
                this@LibraryActivity,
                "有 $n 个源订阅可更新（$names${if (n > 3) "…" else ""}）\n去 在线漫画 → ⋮ → 检查更新",
                32
            )
        }
    }

    /**
     * 启动静默检查更新：一天最多一次，只查 GitHub Release 的最新 tag。
     *
     * 与设置页「版本」的手动检查共用 [UpdateChecker]（直连失败自动走 gh-proxy）。
     * 发现新版时：把 tag 存进 Prefs（设置页「版本」行据此显示「有新版本 vX」），
     * 并弹一条**可点**的底部轻提示，点它直接打开更新弹窗（不打断启动）。
     * 失败静默，且无论成败都记下这次尝试的时间，避免断网时每次启动都重试。
     * 设置 → 关于 →「启动时检查更新」可关。
     */
    private fun maybeCheckUpdate() {
        if (!Prefs.updateAutoCheck(this)) return
        val now = System.currentTimeMillis()
        if (!UpdateChecker.shouldRunAutoCheck(Prefs.updateCheckAt(this), now)) return
        lifecycleScope.launch {
            val latest = withContext(Dispatchers.IO) {
                runCatching { UpdateChecker.fetchLatest() }.getOrNull()
            }
            Prefs.setUpdateCheckAt(this@LibraryActivity, now)
            if (latest == null) return@launch
            if (!UpdateChecker.isNewer(latest.tag, BuildConfig.VERSION_NAME)) {
                // 已经升上来了（或远端回退）：清掉上次留下的「有新版本」记录
                Prefs.setUpdateAvailableTag(this@LibraryActivity, "")
                return@launch
            }
            Prefs.setUpdateAvailableTag(this@LibraryActivity, latest.tag)
            Feedback.info(
                this@LibraryActivity,
                "有新版本 ${latest.tag}（当前 ${BuildConfig.VERSION_NAME}）· 点此查看",
                32
            ) { Pages.showUpdateDialog(this@LibraryActivity, latest) }
        }
    }

    /**
     * 诊断：确认拿到「所有文件访问」后，实际能读到哪些公共目录。
     *
     * 整段包 `runCatching`。原来这里是一串裸调用 ——
     * `Environment.isExternalStorageManager` 在某些 ROM / 影子环境下会抛
     * （Robolectric 里实测抛 `ArrayIndexOutOfBoundsException`），而这是
     * `lifecycleScope.launch` 里的**未捕获异常**，会直接冒到线程的
     * uncaught handler → **整 App 崩**。
     * 一段纯诊断代码不该有能力让 App 崩掉，哪怕只在个别设备上。
     */
    private fun diagnoseStorageAccess() {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val allowed = if (android.os.Build.VERSION.SDK_INT >= 30)
                    android.os.Environment.isExternalStorageManager() else true
                H.log("allFilesAccess=$allowed")

                listOf(
                    "/sdcard/Download"
                ).forEach { path ->
                    val f = java.io.File(path)
                    val r = runCatching { f.list()?.take(8)?.joinToString(",") }
                    H.log("diag $path exists=${f.exists()} canRead=${f.canRead()} " +
                        "list=${r.getOrElse { "ERR:" + it.javaClass.simpleName + ":" + it.message }}")
                }
            }.onFailure { H.log("diag storageAccess failed: ${it.javaClass.simpleName}:${it.message}") }
        }
    }

    /** 首启引导的三步引导：让用户一眼知道从哪开始 */
    private fun showOnboarding() {
        val view = layoutInflater.inflate(R.layout.dialog_onboarding, null)
        // v0.13.458：翻译能力与模型推荐，口径与设置页「本地翻译模型」清单同源（FirstUseCopy）
        view.findViewById<android.widget.TextView>(R.id.tv_translate_intro)?.text =
            FirstUseCopy.translateIntro()
        val dlg = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setView(view)
            .setCancelable(false)
            .setPositiveButton("开始使用", null)
            .setNeutralButton("先逛逛", null)
            .create()
        dlg.show()
        // 「先逛逛」：不强制立刻选文件夹（只想先看看界面/用网络来源的用户），下次启动不再弹。
        dlg.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            Prefs.setOnboarded(this, true)
            dlg.dismiss()
        }
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            Prefs.setOnboarded(this, true)
            dlg.dismiss()
            if (Prefs.treeUri(this) == null) {
                Feedback.info(this, "先选一个漫画文件夹吧", bottomMarginDp = 78)
                pickTree.launch(null)
            }
        }
    }

    /**
     * 冷启动时 `onCreate` 是否已经用快照把书架过滤过一遍。
     *
     * 只服务于 [onResume] 的"第一次别重复过滤"判断：`onCreate` 里 `mergeLibrary +
     * applyFilter` 跑完，紧接着系统就回调 `onResume`，那里又会用**同一份数据**过滤一次。
     */
    private var shelfBuiltOnCreate = false

    override fun onStart() {
        super.onStart()
        // 订阅模型状态变更（见 llmStateListener 的注释）。
        com.dsh.comic.llm.LlmRuntime.addStateListener(llmStateListener)
        // ★ 补一次"错过的通知"：`onTrimMemory(UI_HIDDEN)` 是在 `onStop` **之后**才到的，
        // 那时已经退订，所以「切后台 → 模型被释放」这条最常见路径收不到回调。
        // 每次回到前台无条件重算一次这行文案（纯字符串拼接，几十微秒）。
        refreshLlmRow()
    }

    override fun onStop() {
        // 必须退订：订阅表是进程级的（LlmRuntime 是 object），不退就是 Activity 泄漏，
        // 而且旧 Activity 会继续被回调（改一个已经不在屏幕上的 TextView）。
        com.dsh.comic.llm.LlmRuntime.removeStateListener(llmStateListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // 改：**不再冷启动主动弹 PIN**。
        // 原来这里是"配了 PIN 且未解锁就 requestPrivateUnlock"，而 privatePromptShown 是
        // Activity 字段、进程重建即归零 → 每次冷启动都盖一个 PIN 输入框，
        // 哪怕用户这次只想看普通书（MuMu 实测：启动第一屏就是弹窗）。
        // 解锁改为**按需**：点「设置 → 私密库（PIN）」→「解锁私密库」，或打开私密书时提示。
        // 安全上无变化：不输入 PIN，私密书始终是隐藏态。
        //
        // 后台 UI_HIDDEN 时进程解锁态已清空；回来刷新书架，先把私密书从显示/搜索/计数中移走。
        // 合集行也要重建 —— 冷启动的首帧加载路径不走 refreshShelf，
        // 以前没合集时该行恒隐藏、漏了没人发现；现在行尾常驻「＋ 新建合集」
        // 与「N 本有新章」，不重建就整行缺席（真机实测踩到）。
        if (tab == TAB_SHELF && all.isNotEmpty()) {
            val collectionBefore = shelfCollection
            runCatching { rebuildCollectionRow() }
            // 冷启动的第一次 onResume 不再重算一遍。
            // `onCreate` 刚刚用快照 `mergeLibrary + applyFilter` 建好这一屏，数据与
            // 现在要算的完全一致。**唯一的例外**是 `rebuildCollectionRow` 发现当前
            // 选中的合集已经不存在、把它清空了（`shelfCollection` 变了）—— 那过滤
            // 条件确实变了，必须重算。
            // 从后台回来（UI_HIDDEN 清掉了解锁态）时这个标志早已为 false，行为不变。
            val skip = shelfBuiltOnCreate && collectionBefore == shelfCollection
            shelfBuiltOnCreate = false
            if (!skip) {
                applyFilter()
            }
        } else {
            shelfBuiltOnCreate = false
        }
        // R66：从在线漫画（书源）页 / 设置页返回发现页时，若书源发生变化
        // （如首次导入 342 条内置书源、启用/禁用/删除书源），重建搜漫画与推荐区，
        // 避免页面停留在旧的“还没有书源 / 暂时没有推荐”空态。
        if (tab == TAB_DISCOVER) refreshDiscoverIfSourcesChanged()
    }

    /** R66：当前发现页书源签名（总数 + 已启用书源 id + 内置书源状态令牌）。 */
    private fun currentDiscoverSourceSig(): String {
        val all = SourceStore.list(this)
        val enabled = SourceStore.enabled(this)
        val state = runCatching {
            getSharedPreferences("builtin_sources_state", MODE_PRIVATE).all.entries
                .sortedBy { it.key }
                .joinToString("\u0001") { "${it.key}=${it.value}" }
        }.getOrDefault("")
        return DiscoverSourceSignature.of(
            totalCount = all.size,
            enabledIds = enabled.map { it.id },
            stateToken = state,
        )
    }

    /** R66：仅当发现页已构建且书源签名变化时重建（首次构建交给 switchTab）。 */
    private fun refreshDiscoverIfSourcesChanged() {
        val box = tabBoxes[TAB_DISCOVER] ?: return
        if (box.childCount == 0) return
        val now = currentDiscoverSourceSig()
        if (DiscoverSourceSignature.changed(discoverSourceSig, now)) {
            val y = pageScrollY()
            discoverSourceSig = now
            Pages.buildDiscover(this, box)
            restorePageScrollY(y)
        }
    }

    // ================= 页面切换 =================

    /**
     * 切换底部导航页。
     *
     * [quiet] 只对书架页有意义：只摆正头图/标签/导航的选中态，不重新过滤书架。
     * 用法与理由见 [setShelfTab]。
     */
    fun switchTab(t: Int, quiet: Boolean = false) {
        val changed = tab != t
        val prevTab = tab
        tab = t
        val isShelf = t == TAB_SHELF
        // 大黑头图只在第一个页面（书架）显示（滚动联动交给 CoordinatorLayout，平滑无抖）
        findViewById<View>(R.id.header).visibility = if (isShelf) View.VISIBLE else View.GONE
        pageShelf.visibility = if (isShelf) View.VISIBLE else View.GONE
        pageScroll.visibility = if (isShelf) View.GONE else View.VISIBLE
        tabRow.visibility = if (isShelf) View.VISIBLE else View.GONE
        // 书架专属的「搜索框 + 已保存搜索 + 合集行」整块。原来漏了这一句：
        // rebuildCollectionRow 把 collection_scroll 设成常 VISIBLE（行尾常驻「＋ 新建合集」），
        // 于是切到发现/缓存/设置页时，顶上照样挂着书架的「全部 ＋」筛选条 ——
        // 设置页第一屏就顶着一条跟设置毫无关系的胶囊，真机截图确认过。
        findViewById<View>(R.id.shelf_filter_row).visibility =
            if (isShelf) View.VISIBLE else View.GONE
        // 这里原来还会调一次 `lastRead` —— 那是**全库扫一遍**
        // （每本一次 `ShelfMeta.isPrivate` = 3 次 stat + 两次 `Prefs.openedAt`）。
        // 而紧接着下面 `TAB_SHELF` 分支的 `applyFilter` 里 `updateContinueHint`
        // 又要算一遍，切一次书架标签等于扫两遍全库。
        // 现在只收起非书架页，书架页交给 `applyFilter → updateContinueHint` 统一决定。
        if (!isShelf) continueRow.visibility = View.GONE
        // 头图高度跟着"有没有继续阅读"走（见 updateContinueHint 的注释）：
        // 这里不能只切 continueRow 的可见性，否则切页回来会出现
        // 「继续阅读横幅塞在短头图里」或「占位块占着高头图」。
        // 书架页这一步用的是上一帧的状态，紧接着的 applyFilter 会校正；
        // 两者在同一个消息里跑完，绘制前已经是最终值（setHeaderHeight 自身也做了等值早退）。
        setHeaderHeight(
            ShelfHeaderPolicy.headerHeightDp(
                hasRecord = continueRow.visibility == View.VISIBLE,
                hasBooks = all.isNotEmpty(),
            )
        )
        findViewById<ImageButton>(R.id.btn_scan).visibility = if (isShelf) View.VISIBLE else View.GONE

        for (i in navItems.indices) {
            val on = i == t
            // 标签常显（见布局里的注释）：选中态只靠颜色，不再靠显隐 ——
            // 显隐会让图标横向跳动，而且未选中项没标签等于让用户猜。
            navIcons[i].alpha = if (on) 1f else 0.62f
            navIcons[i].setColorFilter(
                androidx.core.content.ContextCompat.getColor(
                    this, if (on) R.color.accent else R.color.icon_tint
                )
            )
            navTexts[i].setTextColor(
                androidx.core.content.ContextCompat.getColor(
                    this, if (on) R.color.accent else R.color.text_value
                )
            )
            // 指示条用 INVISIBLE 而不是 GONE ——
            // GONE 会让未选中项少 5dp 高度，四项的图标基线就不齐了。
            navInds[i].visibility = if (on) View.VISIBLE else View.INVISIBLE
        }

        // 记下离开时的滚动位置（只有非书架页有 pageScroll）
        if (changed && prevTab != TAB_SHELF) tabScrollY[prevTab] = pageScroll.scrollY

        when (t) {
            TAB_SHELF -> { subtitle.text = ""; if (!quiet) applyFilter() }
            TAB_DISCOVER -> {
                val box = tabBox(TAB_DISCOVER)
                // 建过一次就复用：发现页会联网拉推荐，重建 = 重新打几十个源站请求。
                // R66：但若书源集合/内置书源状态变了（首次导入、启停、删除），
                // 必须重建搜漫画区块与推荐区，不能继续显示旧空态。
                val now = currentDiscoverSourceSig()
                if (box.childCount == 0) {
                    discoverSourceSig = now
                    Pages.buildDiscover(this, box)
                } else if (DiscoverSourceSignature.changed(discoverSourceSig, now)) {
                    discoverSourceSig = now
                    Pages.buildDiscover(this, box)
                }
            }
            // 缓存页 / 设置页每次重建：显示的是会变的本地数字（占用、追更数量），
            // 重建一次几十毫秒，比维护一堆失效标记可靠
            TAB_CACHE -> Pages.buildCache(this, tabBox(TAB_CACHE))
            TAB_SETTINGS -> Pages.buildSettings(this, tabBox(TAB_SETTINGS))
        }

        if (!isShelf) {
            // 四个容器叠在 pageBox 里，只显示当前这个
            for (i in TAB_DISCOVER..TAB_SETTINGS) {
                tabBoxes[i]?.visibility = if (i == t) View.VISIBLE else View.GONE
            }
            // 还原该页签的滚动位置。必须 post：刚切过来的内容还没测量，
            // 这时 scrollTo 会被旧的（更矮的）内容高度夹住，直接变成 0。
            // ⚠ post 出去之后要再验一次 `tab == t`：用户可能在回调执行前又切走了，
            // 否则会把「设置页的 800」滚到刚切过去的「缓存页」上（页面一进来就在半中间）。
            val y = tabScrollY[t]
            if (y > 0) pageScroll.post { if (tab == t) pageScroll.scrollTo(0, y) }
        }

        // 切页动画：内容淡入 + 按方向轻移，选中的图标弹一下。
        // 方向取「新页签在旧页签右边」= 从右边进；反之从左边进（两个方向对称）。
        if (changed) {
            Feedback.swapIn(
                if (isShelf) pageShelf else pageScroll,
                slideX = if (t > prevTab) Feedback.TAB_SLIDE_DP else -Feedback.TAB_SLIDE_DP,
                liftY = 6
            )
            Feedback.bump(navIcons[t])
        }
    }

    /** 从独立小说书架带 EXTRA_TAB 返回时（单实例复用）切到指定页签。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val requestedTab = intent.getIntExtra(EXTRA_TAB, -1)
        if (requestedTab in TAB_DISCOVER..TAB_SETTINGS) switchTab(requestedTab)
    }

    /**
     * 取某个非书架页的容器（首次调用时创建并挂进 [pageBox]）。
     *
     * 见 [tabBoxes] 的注释：四个页签各自一个常驻容器，切页只切 visibility。
     */
    private fun tabBox(t: Int): LinearLayout {
        tabBoxes[t]?.let { return it }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        pageBox.addView(box)
        tabBoxes[t] = box
        return box
    }

    /** 供 Pages 调用 */
    /** 供发现页过滤「已在书架的书」。 */
    fun shelfTitles(): Set<String> = all.map { it.title }.toHashSet()

    /**
     * 测试用：取某个非书架页的容器。
     *
     * 只为了让 `PagesSmokeTest` 能断言「切走再切回来复用同一个容器」——
     * 那正是"发现页不再重复联网"的判据。
     */
    internal fun tabBoxForTest(t: Int): LinearLayout = tabBox(t)

    fun refreshShelf() {
        // 「加入时间」排序的数据源：第一次见到这个 key 就记一笔（换机后从现在起算）
        runCatching { ShelfMeta.noteFirstSeen(this, all.map { it.key }) }
        rebuildCollectionRow()
        rebuildSearchChips()
        applyFilter()
    }
    fun refreshHeader() = updateContinueHint(lastRead())
    fun pickFolder() = pickTree.launch(null)

    /** 打开订阅源的文章列表；可带上初始筛选和"直接展开搜索框" */
    fun openFeed(
        s: RssSource,
        filter: Int = FeedActivity.FILTER_ALL,
        focusSearch: Boolean = false
    ) {
        startActivity(Intent(this, FeedActivity::class.java).apply {
            putExtra(FeedActivity.EXTRA_URL, s.url)
            putExtra(FeedActivity.EXTRA_NAME, s.name)
            putExtra(FeedActivity.EXTRA_FILTER, filter)
            putExtra(FeedActivity.EXTRA_SEARCH, focusSearch)
        })
    }

    // ================= 发现页：来源筛选 / 多选 / 批量 =================

    /** 当前分类 + 搜索词过滤后的来源 */
    fun discoverList(): List<RssSource> {
        val q = discQuery.trim()
        return Prefs.sources(this).filter { s ->
            (discCat == "全部" || s.category == discCat) &&
                (q.isEmpty() ||
                    s.name.contains(q, true) ||
                    s.url.contains(q, true) ||
                    s.desc.contains(q, true))
        }
    }

    fun rebuildDiscover() {
        val y = pageScrollY()
        discoverSourceSig = currentDiscoverSourceSig()
        Pages.buildDiscover(this, tabBox(TAB_DISCOVER))
        restorePageScrollY(y)
    }

    /**
     * 非书架页（发现/缓存/设置）的滚动位置。后台对账修正数字后会重建整页，
     * 不还原的话用户正看着下面几行、数字一改就被弹回顶部。
     */
    fun pageScrollY(): Int = pageScroll.scrollY

    fun restorePageScrollY(y: Int) {
        if (y > 0) pageScroll.scrollTo(0, y)
    }

    // ================= 多选 / 批量（逻辑在 ShelfBatch，这里只做转发）=================

    /** 建立批量子系统并与操作条控件、书架侧能力对接。onCreate 里调用一次。 */
    private fun setupBatch() {
        batch = ShelfBatch(this, lifecycleScope, object : ShelfBatch.Host {
            // 这里必须返回**筛选后**的列表（visibleList，applyFilter 里算好的）。
            // 原来返回的是全库 `all`，于是搜索/合集/「未读」过滤后点「全选」，
            // 选中数会大于屏幕上的数量，接着的「删缓存」会动到用户看不见的书。
            override fun visibleComics(): List<Comic> = visibleList
            override fun discoverUrls(): List<String> = discoverList().map { it.url }
            override fun mergeLibrary() = this@LibraryActivity.mergeLibrary(scannedComics)
            override fun applyFilter() = this@LibraryActivity.applyFilter()
            override fun rebuildDiscover() = this@LibraryActivity.rebuildDiscover()
            override fun currentTab(): Int = tab
            override fun tabDiscover(): Int = TAB_DISCOVER
            override fun assignCollection(keys: Collection<String>) =
                this@LibraryActivity.assignCollection(keys)
            override fun scrapeComics(keys: Collection<String>) =
                this@LibraryActivity.scrapes.scrapeComics(keys.toList())
            override fun moreComics(keys: Collection<String>) =
                this@LibraryActivity.showComicBatchMore(keys.toList())
            override fun toastOk(msg: String) = this@LibraryActivity.toastOk(msg)
            override fun toastErr(msg: String) = this@LibraryActivity.toastErr(msg)
            override fun warn(msg: String) = warn78(msg)
            override fun info(msg: String) = Feedback.info(this@LibraryActivity, msg, bottomMarginDp = 78)
            override fun startSwapPick() = pickSwap.launch(null)
        })
        batch.bindBar(batchBar, batchCount, batchAll, batchA, batchB, batchC, batchD, batchE, batchCancel)
    }

    /** 建立导入子系统并与书架侧的刷新能力对接。onCreate 里调用一次。 */
    private fun setupImports() {
        imports = ImportController(this, lifecycleScope, object : ImportController.Host {
            override fun mergeLibrary() = this@LibraryActivity.mergeLibrary(scannedComics)
            override fun applyFilter() = this@LibraryActivity.applyFilter()
            override fun applySpan() = this@LibraryActivity.applySpan()
            override fun toastOk(msg: String) = this@LibraryActivity.toastOk(msg)
            override fun toastErr(msg: String) = this@LibraryActivity.toastErr(msg)
            override fun warn(msg: String) = warn78(msg)
            override fun info(msg: String) = Feedback.info(this@LibraryActivity, msg, bottomMarginDp = 78)
            override fun onCacheTab(): Boolean = tab == TAB_CACHE
            override fun rebuildCachePage() = Pages.buildCache(this@LibraryActivity, tabBox(TAB_CACHE))
        })

        scrapes = ScrapeController(this, lifecycleScope, object : ScrapeController.Host {
            override fun books(): List<Comic> = all
            override fun mergeLibrary() = this@LibraryActivity.mergeLibrary(scannedComics)
            override fun refreshShelf() = this@LibraryActivity.refreshShelf()
            override fun focusInput(input: android.widget.EditText) =
                this@LibraryActivity.focusInput(input)
        })

        collections = CollectionController(this, object : CollectionController.Host {
            override fun collectionsChanged() {
                rebuildCollectionRow()
                applyFilter()
            }

            override fun focusInput(input: android.widget.EditText) =
                this@LibraryActivity.focusInput(input)
        })
    }

    fun enterSelect(url: String? = null) = batch.enterSource(url)
    fun enterComicSelect(key: String? = null) = batch.enterComic(key)
    fun exitSelect() = batch.exit()
    fun toggleSelect(url: String) = batch.toggleSource(url)
    fun toggleComicSelect(key: String) = batch.toggleComic(key)
    fun selectAllVisible() = batch.selectAllVisible()

    /**
     * 多选操作条「更多」：低频书籍动作集中在这里，避免按钮继续挤窄。
     * 标私密前必须已经设置 PIN，避免用户点了隐藏后没有任何解锁方法。
     */
    private fun showComicBatchMore(keys: List<String>) {
        if (keys.isEmpty()) {
            Feedback.warn(this, "先选择至少一本漫画", 78)
            return
        }
        val privateCount = keys.count { ShelfMeta.isPrivate(this, it) }
        val willHide = privateCount < keys.size     // 混合状态统一为全私密；全私密则全解除
        val privacyLabel = if (willHide) "移入私密库" else "移出私密库"
        // 第一条是「归入合集」——它原来是操作条上的独立按钮，
        // 但在 1080px 机器上操作条装不下（见 ShelfBatch.configureBar 的注释），
        // 合集属于低频动作，挪进这里。菜单项顺序变了，下面的 when 分支跟着改。
        val actions = arrayOf("归入合集", privacyLabel, "刮削元数据", "导出为 CBZ（批量）")
        val batchOptions = actions.mapIndexed { index, label ->
            UiKit.OptionRowData(
                label = label,
                iconRes = shelfOptionIconRes(OptionDialogVisualSpec.batchMoreIconKey(index, willHide)),
            )
        }
        lateinit var moreDlg: androidx.appcompat.app.AlertDialog
        val moreView = UiKit.optionCardView(this, batchOptions) { which ->
            moreDlg.dismiss()
            when (which) {
                0 -> assignCollection(keys.toList())
                1 -> {
                    if (willHide && !PrivateShelfLock.isConfigured(this)) {
                        androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle("先设置 PIN")
                            .setMessage("私密书架需要 PIN 才能解锁。标记只隐藏书架条目，不加密漫画文件。")
                            .setPositiveButton("设置 PIN") { _, _ -> managePrivacy() }
                            .setNegativeButton("取消", null)
                            .show()
                    } else {
                        ShelfMeta.setPrivate(this, keys, willHide)
                        applyFilter()
                        Feedback.ok(this, if (willHide) "已移入私密库" else "已移出私密库", 78)
                        exitSelect()
                    }
                }
                2 -> scrapes.scrapeComics(keys)
                3 -> {
                    // PDF 没有原始图片字节：先剔掉再问格式/目录；全被剔光就直说
                    val chosen = all.filter { it.key in keys && it.kind != Comic.Kind.PDF }
                    if (chosen.isEmpty()) {
                        toastErr(getString(R.string.export_pdf_unsupported))
                    } else {
                        val fmts = arrayOf(
                            getString(R.string.export_fmt_cbz),
                            getString(R.string.export_fmt_zip),
                            getString(R.string.export_fmt_folder),
                        )
                        val fmtOptions = fmts.mapIndexed { index, fmt ->
                            UiKit.OptionRowData(
                                label = fmt,
                                iconRes = shelfOptionIconRes(OptionDialogVisualSpec.exportFormatIconKey(index)),
                            )
                        }
                        lateinit var fmtDlg: androidx.appcompat.app.AlertDialog
                        val fmtView = UiKit.optionCardView(this@LibraryActivity, fmtOptions) { fmtWhich ->
                            fmtDlg.dismiss()
                            pendingExportList = chosen
                            pendingBatchFormat = when (fmtWhich) {
                                0 -> ComicExport.Format.CBZ
                                1 -> ComicExport.Format.ZIP
                                else -> ComicExport.Format.FOLDER
                            }
                            pickExportDir.launch(null)
                        }
                        fmtDlg = androidx.appcompat.app.AlertDialog.Builder(this@LibraryActivity)
                            .setTitle(R.string.export_batch_format_title)
                            .setView(fmtView)
                            .setNegativeButton("取消", null)
                            .create()
                        fmtDlg.show()
                        UiKit.padBottom(fmtView, this@LibraryActivity)
                    }
                }
            }
        }
        moreDlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("已选 ${keys.size} 本")
            .setView(moreView)
            .setNegativeButton("取消", null)
            .create()
        moreDlg.show()
        UiKit.padBottom(moreView, this)
    }

    private fun shelfOptionIconRes(key: String): Int = when (key) {
        OptionDialogVisualSpec.ICON_COLLECTION -> R.drawable.ic_folder
        OptionDialogVisualSpec.ICON_LOCK -> R.drawable.ic_lock
        OptionDialogVisualSpec.ICON_LOCK_OPEN -> R.drawable.ic_lock_open
        OptionDialogVisualSpec.ICON_SCRAPE -> R.drawable.ic_search
        OptionDialogVisualSpec.ICON_EXPORT, OptionDialogVisualSpec.ICON_ARCHIVE -> R.drawable.ic_archive
        OptionDialogVisualSpec.ICON_FOLDER -> R.drawable.ic_folder
        OptionDialogVisualSpec.ICON_SHARE -> R.drawable.ic_open_in_browser
        else -> R.drawable.ic_more
    }

    /** 私密库设置入口：设置/修改 PIN、解锁、手动上锁。 */
    fun managePrivacy() {
        if (!PrivateShelfLock.isConfigured(this)) {
            showSetPrivatePin(confirmChange = false) {
                applyFilter()
                Feedback.ok(this, "PIN 已设置；私密库现在已解锁", 78)
            }
            return
        }
        // ⚠ 不能用 setItems + setMessage：Android 的 AlertDialog 一旦设了 message，
        // items 列表会被整个丢掉——真机实测只剩说明与「取消」，
        // 「锁定私密库 / 修改 PIN」两个动作根本没渲染，用户因此**无法上锁**。
        // 改成正/中/负三个按钮：说明文字与动作都在，而且同一个对话框就能完成全部操作。
        val unlocked = PrivateShelfLock.isUnlocked()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("私密库")
            .setMessage("私密项仅从喵阅书架、搜索和统计中隐藏，不加密原漫画文件。App 进入后台后会自动上锁。")
            .setPositiveButton(if (unlocked) "锁定私密库" else "解锁私密库") { _, _ ->
                if (unlocked) {
                    PrivateShelfLock.lock()
                    applyFilter()
                    Feedback.info(this, "私密库已锁定", 78)
                } else {
                    requestPrivateUnlock()
                }
            }
            .setNeutralButton("修改 PIN") { _, _ ->
                requestPin("输入当前 PIN") { currentPin ->
                    if (!PrivateShelfLock.verifyAndUnlock(this, currentPin)) {
                        Feedback.err(this, "PIN 不正确", 78)
                        return@requestPin
                    }
                    showSetPrivatePin(confirmChange = true) {
                        applyFilter()
                        Feedback.ok(this, "PIN 已更新", 78)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun requestPrivateUnlock() {
        requestPin("解锁私密库") { pin ->
            if (PrivateShelfLock.verifyAndUnlock(this, pin)) {
                applyFilter()
                Feedback.ok(this, "私密库已解锁", 78)
            } else {
                Feedback.err(this, "PIN 不正确；私密项仍保持隐藏", 78)
            }
        }
    }

    private fun requestPin(title: String, onSubmit: (String) -> Unit) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "4–12 位数字"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("确认") { _, _ -> onSubmit(input.text.toString()) }
            .setNegativeButton("暂不解锁", null)
            .show()
    }

    private fun showSetPrivatePin(confirmChange: Boolean, onDone: () -> Unit) {
        requestPin(if (confirmChange) "输入新 PIN" else "设置 PIN") { first ->
            if (!PrivateShelfLock.validPin(first)) {
                Feedback.err(this, "PIN 必须是 4–12 位数字", 78)
                return@requestPin
            }
            requestPin("再输入一次确认") { second ->
                if (first != second) {
                    Feedback.err(this, "两次 PIN 不一致", 78)
                    return@requestPin
                }
                if (!PrivateShelfLock.setPin(this, first)) {
                    Feedback.err(this, "PIN 设置失败", 78)
                    return@requestPin
                }
                onDone()
            }
        }
    }

    // 原来的 `shelfTotalVisible` 已删：唯一调用点是 applyFilter，
    // 而那里现在用同一份元数据快照就地算（`totalVisible`），不再单独遍历一遍全库
    // —— 500 本的书架上，那一次多余遍历等于 1500 次 stat。

    private fun doSwapSource(tree: Uri) {
        batch.doSwapSource(tree) { askSwitchRoot(tree) }
    }

    /** 换源之后，问一句要不要把书架目录也切过去 */
    private fun askSwitchRoot(tree: Uri) {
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

    /** 弹系统文件选择器挑 OPML */
    fun importOpml() = pickOpml.launch(arrayOf("*/*"))

    // ================= 批量导入（实现已抽到 ImportController）=================

    /** 从设置页调用：选一个文件夹，把里面所有漫画收进喵阅书库 */
    fun importFolderPick() = pickImport.launch(null)

    /** 扫描本机下载目录 / SD 卡（设置页入口） */
    fun scanDeviceForComics() = imports.scanDevice()

    /** 一键把全部已启用订阅源的文章正文存到本地（设置页入口） */
    fun cacheAllOffline() = imports.cacheAllOffline()

    private fun importOpml(uri: Uri) {
        val loader = Feedback.loading(this, "正在读取 OPML…")
        lifecycleScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { OpmlParser.parse(it) } ?: emptyList()
                }
            }
            loader.dismiss()
            val list = parsed.getOrNull()
            if (list == null) {
                toastErr("读不了这个文件：${parsed.exceptionOrNull()?.message ?: "格式不对"}")
                return@launch
            }
            if (list.isEmpty()) {
                Feedback.warn(this@LibraryActivity, "这个文件里没有订阅源（需要标准 OPML）", bottomMarginDp = 78)
                return@launch
            }
            val n = Prefs.addSources(this@LibraryActivity, list)
            when {
                n == 0 -> Feedback.info(this@LibraryActivity, "这 ${list.size} 个源都已经有了", bottomMarginDp = 78)
                n < list.size -> toastOk("导入 $n 个，跳过 ${list.size - n} 个重复的")
                else -> toastOk("导入成功，共 $n 个订阅源")
            }
            exitSelect()
        }
    }

    /** 轻提示：走统一反馈条，位置抬到底部导航之上 */
    fun flash(msg: String) = Feedback.info(this, msg, bottomMarginDp = 78)
    fun toastOk(msg: String) = Feedback.ok(this, msg, bottomMarginDp = 78)
    fun toastErr(msg: String) = Feedback.err(this, msg, bottomMarginDp = 78)

    fun applySpan() {
        // 瀑布流 = 两列、封面按原图比例错落（StaggeredGrid）；关 = 普通等宽网格。
        // 换 LayoutManager 后必须 notifyDataSetChanged：复用 View 的高度要在重新 bind 时复位。
        if (Prefs.waterfall(this)) {
            if (grid.layoutManager !is StaggeredGridLayoutManager) {
                grid.layoutManager = StaggeredGridLayoutManager(
                    2, StaggeredGridLayoutManager.VERTICAL
                ).apply {
                    // 不让系统为了填洞把 item 在列间搬来搬去，滚动时更稳
                    setGapStrategy(StaggeredGridLayoutManager.GAP_HANDLING_NONE)
                }
            }
        } else {
            val span = Prefs.spanCount(this)
            val lm = grid.layoutManager
            if (lm is StaggeredGridLayoutManager) {
                grid.layoutManager = GridLayoutManager(this, span)
            } else {
                (lm as? GridLayoutManager)?.spanCount = span
            }
        }
        if (::adapter.isInitialized) adapter.notifyDataSetChanged()
    }

    /** 有阅读位置的书数；锁定态下私密书不计入（设置页「清除进度」的报数口径）。 */
    fun progressCount(): Int = all.count {
        Prefs.lastPage(this, it.key) > 0 && !PrivateShelf.isHidden(this, it.key)
    }

    /**
     * 「封面缓存」一行的摘要（锁定态口径）。
     *
     * 张数若全量统计，锁定态会比可见书架多出来 —— 用户数一数书就知道"还有看不见的书"。
     * 锁定态按**可见书 key** 反查磁盘封面（[CoverLoader.diskStatsFor]）；
     * 解锁态照旧全量（口径同以前）。
     */
    fun coverCacheSummary(): String {
        if (PrivateShelfLock.isUnlocked()) {
            return "${CoverLoader.diskCount(this)} 张 · ${Fmt.bytes(CoverLoader.bytes(this))}"
        }
        val keys = all.filter { !PrivateShelf.isHidden(this, it.key) }.map { it.key }
        val (n, b) = CoverLoader.diskStatsFor(this, keys)
        return "$n 张 · ${Fmt.bytes(b)}"
    }

    /**
     * 「清空封面缓存？」确认文案。锁定态不写张数（见 [coverCacheSummary]）。
     *
     * 清空动作本身两种状态都清**全部**：删封面是安全动作（会重新解码），
     * 且对隐私更有利——没必要留"删不掉的隐藏封面"。
     */
    fun coverCacheClearPrompt(): String {
        val head = if (PrivateShelfLock.isUnlocked()) "将删除 ${CoverLoader.diskCount(this)} 张已缓存的封面。"
        else "将删除已缓存的全部封面。"
        return head + "\n\n书架会重新解码封面（大库会慢一会儿）；源文件夹不在线时，这些封面暂时显示不出来。"
    }

    fun emptyRow(box: LinearLayout, title: String, sub: String) {
        val card = UiKit.card(this)
        card.addView(UiKit.text(this, title, 15f, UiKit.cTitle(this), true))
        card.addView(UiKit.text(this, sub, 12.5f, UiKit.cValue(this)).apply {
            setPadding(0, UiKit.dp(this@LibraryActivity, 6), 0, 0)
        })
        box.addView(card)
    }

    // ================= 扫描 / 书架 =================

    /**
     * 空状态：不同原因给不同的插画、文案和一个明确的下一步按钮。
     * 比一句干巴巴的「暂无内容」有用得多。
     */
    private fun showEmpty(isEmpty: Boolean) {
        emptyScroll.visibility = if (isEmpty) View.VISIBLE else View.GONE
        grid.visibility = if (isEmpty) View.GONE else View.VISIBLE
    }

    /**
     * 空状态的最小高度跟着滚动容器走。
     *
     * 为什么不用 fillViewport：见 activity_library.xml 里 `empty_scroll` 的注释 ——
     * fillViewport 会在「内容比视口矮」时把子视图重新量成 EXACTLY 视口高，而一旦
     * 子视图是 EXACTLY，`gravity=center` 遇上「内容比视口高」就会把卡片顶出可见区
     * （横屏实测图标只剩 7px 高，两版都翻车）。minimumHeight 只是「至少这么高」：
     * 内容更矮时它把子视图撑到视口高（center 生效，和以前完全一样），
     * 内容更高时它被忽略（子视图取自然高，变可滚动）。全程没有 EXACTLY 约束。
     *
     * 为什么用 onLayout 而不是在 [showEmpty] 里算一次：横竖屏切换、底栏避让之后的
     * 视口高度都会变，而那时 showEmpty 很可能一次都不会再被调用。
     * 高度相等就 return —— 否则 setMinimumHeight 自己会触发 requestLayout，反复空转。
     */
    private fun syncEmptyMinHeight() {
        emptyScroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 0 && empty.minimumHeight != h) empty.minimumHeight = h
        }
    }

    private enum class EmptyKind { NO_FOLDER, NOT_FOUND, FAILED, FILTERED }

    /**
     * （横屏）：空状态卡片放不进「顶栏展开时露出的那段可见区」就把顶栏收起来。
     *
     * 为什么必须做这件事：内容区的实际高度不是屏幕高，而是
     * 「折叠后整屏 - 顶栏最小高」—— `HeaderScrollingViewBehavior` 按
     * 「头图可以滚上去」的设计算的，顶栏展开时只露出其中
     * 屏幕高 - 顶栏高 那一段。横屏 2560x1080 实测：内容区 842px，展开时只露 464px，
     * 底栏再吃掉 126px，**净剩 338px**；而空状态卡片（76dp 圆 + 标题 + 两行说明 +
     * 46dp 按钮 + 44dp 上下留白）约 300dp，必然有一截压在底栏下面 —— 实测
     * 「选择漫画文件夹」按钮整个看不见。真机（1080x2388 @480dpi）转横屏更极端：
     * 原 250dp 头图在 1080px 高的窗口里几乎吃满，内容区只剩 20 多 px。
     *
     * 而且这条路径不会自愈：空状态内容比视口矮，ScrollView 没有可滚的距离，
     * 拖拽产生的 nested scroll 没有 delta 可派发，顶栏也就永远不会自己收起来。
     *
     * 所以：卡片高度 > 可见高度，就 setExpanded(false) 把顶栏收掉（收起后内容区
     * 拿到整段高度，卡片完整可见且居中）。放得下就什么都不做 ——
     * 竖屏首次启动仍然保留那颗大封面头图，不会被这段逻辑顺手收掉。
     *
     * ★ 为什么监听 [empty] 的 layout 变化、而不是渲染完量一次：
     * ① 卡片是后 addView 进去的，加进去那一刻 `empty` 的高度才变；
     * ② 横竖屏切换不重建 Activity（manifest 声明了 configChanges），视口高度变了
     * 但 renderEmpty 不会重跑 —— 只在渲染时量一次的话，转屏后又会被底栏盖住；
     * ③ `empty` 被 syncEmptyMinHeight 跟着视口改 minimumHeight，转屏时它自己
     * 一定会重新布局，正好是这个监听的触发点。
     * 用 OnPreDraw 只量一次踩过坑（转屏后量到的还是旧坐标，判定失效），所以改成常驻监听。
     */
    private fun watchEmptyFit() {
        // 空状态可能在 navItems 挂好之前就渲染出来（onCreate 里先铺快照、后绑导航），
        // 那两个 lateinit 还没初始化时先不挂 —— 挂上也会在 navItems 就绪前被回调。
        if (!::emptyScroll.isInitialized || !::navItems.isInitialized) return
        empty.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // ★ 不能在布局回调里直接量：底栏在 XML 里排在内容区**后面**，
            // 这一帧排到 empty 时底栏还是上一帧的坐标 —— 转屏那一帧直接量，
            // 算出来的「可见高度」是竖屏的旧值，判定必然错（实测：转横屏后卡片
            // 依旧被底栏盖着，一点都不收）。post 出去等整趟 layout 跑完再量。
            empty.post { checkEmptyFit() }
        }
    }

    private fun checkEmptyFit() {
        if (emptyScroll.visibility != View.VISIBLE) return
        // ⚠ 量的是**卡片**的自然高度，不是 empty 的高度：
        // empty 被 syncEmptyMinHeight 撑到了视口高，拿它跟可见高度比永远约等于
        // 相等 —— 竖屏首次启动会被判成「放不下」，把顶栏白白收掉（真机踩过）。
        val cardHeight = empty.getChildAt(0)?.height ?: 0
        if (cardHeight <= 0) return
        val here = IntArray(2)
        val navTop = IntArray(2)
        emptyScroll.getLocationOnScreen(here)
        navItems[0].getLocationOnScreen(navTop)
        val visible = navTop[1] - here[1]
        if (visible > 0 && cardHeight > visible) appBar.setExpanded(false, true)
    }

    private fun renderEmpty(kind: EmptyKind, detail: String = "") {
        if (empty.childCount > 0 && empty.getTag(R.id.empty) == kind) return
        empty.removeAllViews()
        empty.setTag(R.id.empty, kind)
        val card = when (kind) {
            EmptyKind.NO_FOLDER -> UiKit.stateCard(
                this, R.drawable.ic_add_folder, "还没有漫画",
                // UI P1（v0.13.462）：首屏只留一行「怎么开始」；翻译模型 / 云端配置那几句
                // 收进「了解更多」展开区（原来三句全堆在 13sp 灰字里）。
                "选漫画文件夹开始（支持 .cbz / .zip / .pdf 或图片）",
                "选择漫画文件夹", R.drawable.ic_add_folder,
                onAction = { pickTree.launch(null) },
                // 2026-12-19：没现成文件的人也能先看阅读器长什么样（内置 5 页演示）
                secondaryText = "看示例漫画",
                onSecondary = { openDemoComic() },
                verticalPaddingDp = 16,
                moreText = FirstUseCopy.emptyShelfHint()
            )

            EmptyKind.NOT_FOUND -> UiKit.stateCard(
                this, R.drawable.ic_scan, "这个文件夹里没有漫画",
                "换一个文件夹试试，或者确认里面的文件是 .cbz / .zip / .pdf 或图片。",
                "重新选择", R.drawable.ic_add_folder
            ) { pickTree.launch(null) }

            EmptyKind.FAILED -> UiKit.stateCard(
                this, R.drawable.ic_warn, "扫描失败了",
                detail.ifEmpty { "可能是文件夹权限没了，或者文件被移动过。" },
                "重试", R.drawable.ic_scan
            ) { Prefs.treeUri(this)?.let { startScan(it) } ?: pickTree.launch(null) }

            EmptyKind.FILTERED -> UiKit.stateCard(
                this, R.drawable.ic_shelf, "这里没有漫画",
                "换个标签看看。", "看全部", R.drawable.ic_shelf
            ) { setShelfTab(FILTER_ALL) }
        }
        empty.addView(card)
        Feedback.swapIn(card)
    }

    /**
     * 看示例漫画（2026-12-19）：把内置的 5 页演示图复制到私有目录，直接用阅读器打开。
     * 不进书架、不碰外部存储；用来让新用户不准备文件也能先看到阅读器长什么样。
     */
    private fun openDemoComic() {
        lifecycleScope.launch {
            val dir = withContext(Dispatchers.IO) {
                runCatching { DemoComic.ensure(this@LibraryActivity) }.getOrNull()
            }
            if (dir == null) {
                Feedback.err(this@LibraryActivity, "示例漫画准备失败", 24)
                return@launch
            }
            val intent = android.content.Intent(this@LibraryActivity, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_URI, Uri.fromFile(dir).toString())
                putExtra(ReaderActivity.EXTRA_TITLE, DemoComic.TITLE)
                putExtra(ReaderActivity.EXTRA_KIND, Comic.Kind.FOLDER.name)
            }
            startActivity(intent)
        }
    }

    private fun startScan(tree: Uri) {
        if (scanning) return
        // ★ 授权失效就别扫了。
        // 实测（Huawei JLN-AL00）：重装 / 清除数据 / 撤销授权之后，`Prefs.treeUri`
        // 还留着，但系统的持久化 URI 授权已经没了 —— 扫描**不报错**、老老实实返回
        // 0 本，界面只弹一句「找到 0 本漫画」。而书架此时还摆着 25 本"已收进喵阅"的
        // 缓存书，用户看到的是"我的书都在啊，为什么扫不出新的" —— 完全无从判断。
        // 更隐蔽的是：这条路径下**任何**新推进来的文件都不会出现，看起来就像
        // "扫描器不认某个文件"（这个误判排查了三轮才定位）。
        if (!hasTreeGrant(tree)) {
            askRegrant(tree)
            return
        }
        scanning = true
        // 已经停在书架页时，这次 switchTab 只是为了摆正选中态 ——
        // 它内部的 `applyFilter` 会把**当前这份**书单再完整过滤一遍，而扫描
        // 结果回来后（几百毫秒到几秒）马上就要用新书单再过滤一次。冷启动路径上
        // 更是刚刚由 `onCreate` 用快照铺好，等于同一份数据连算两遍。
        // 从别的页切过来时才需要它：那时书架的可见性/滚动状态都要重新摆正。
        switchTab(TAB_SHELF, quiet = tab == TAB_SHELF)
        // **屏幕上已经有内容时不弹模态框**。
        // 启动路径现在会先铺快照（见 onCreate），此时再挡一个"正在扫描漫画…"
        // 等于让用户盯着一份已经能看、但点不动的书架。改成只把标题栏那行字
        // 换成「正在扫描…」，扫完自动消失。
        // 只有"什么都没有"（首次选目录、快照丢了）时才值得用模态框占住屏幕。
        val blocking = all.isEmpty()
        if (blocking) showEmpty(false)
        subtitle.text = "正在扫描…"
        val loader = if (blocking) Feedback.loading(this, "正在扫描漫画…") else null
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { LibraryScanner.scan(this@LibraryActivity, tree) }
                    // 扫描成功就落一份快照，供下次冷启动秒开（写盘也在 IO 线程）
                    .onSuccess { ShelfSnapshot.save(this@LibraryActivity, it) }
            }
            loader?.dismiss()
            scanning = false

            val list = result.getOrNull()
            if (list == null) {
                subtitle.text = ""
                mergeLibrary(scannedComics)
                applyFilter()
                // 目录打不开 = 授权问题，单独引导；其它异常照旧报错并**带上原因**
                // （原来只说"扫描失败，显示的是已有内容"，用户永远不知道是为什么）
                if (!hasTreeGrant(tree)) {
                    askRegrant(tree)
                } else if (all.isEmpty()) {
                    showEmpty(true)
                    renderEmpty(EmptyKind.FAILED, result.exceptionOrNull()?.message ?: "")
                } else {
                    toastErr("扫描失败：${result.exceptionOrNull()?.message ?: "未知错误"}")
                }
                return@launch
            }

            mergeLibrary(list)
            scannedComics = list
            applyFilter()
            if (all.isEmpty()) {
                showEmpty(true)
                renderEmpty(EmptyKind.NOT_FOUND)
                subtitle.text = ""
            } else {
                toastOk("找到 ${list.size} 本漫画")
            }
        }
    }

    /**
     * 书架目录的**持久化授权**还在不在。
     *
     * `Prefs.treeUri` 只记了个字符串，不代表系统还给权限 —— 重装、清除数据、
     * 用户在系统设置里撤销，都会让 URI 留着而授权没了。此时
     * `DocumentFile.listFiles` 返回 null，扫描老老实实返回 0 本，
     * 界面上却只表现为"扫不出书"，和"文件夹是空的"完全分不开。
     *
     * 查不出来（个别 ROM 的 ContentResolver 会抛）时返回 true：宁可多扫一次，
     * 也别把权限正常的人挡在门外 —— 那种情况下 [LibraryScanner.scan] 抛的
     * IOException 会带着原因走到失败分支，用户仍然看得到。
     */
    private fun hasTreeGrant(tree: Uri): Boolean = runCatching {
        contentResolver.persistedUriPermissions.any {
            it.isReadPermission && it.uri.toString() == tree.toString()
        }
    }.getOrDefault(true)

    /** 同一次运行里，同一个失效目录只提示一次（用户点"以后再说"就别再烦他）。 */
    private var regrantAskedFor: String? = null

    /**
     * 告诉用户"书架目录的授权失效了"，并给一键重选的入口。
     *
     * 为什么值得一个对话框：这条路径下**任何**新推进来的漫画都不会出现在书架上，
     * 而书架因为"已收进喵阅"的缓存副本仍然显示得满满当当 —— 用户只会得出
     * "这个 App 扫不出新书"的结论。实测这条误判排查了三轮才查清。
     */
    private fun askRegrant(tree: Uri) {
        val key = tree.toString()
        if (regrantAskedFor == key) return
        regrantAskedFor = key
        subtitle.text = ""
        val name = runCatching { tree.lastPathSegment?.substringAfterLast(':') }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "书架目录"
        android.app.AlertDialog.Builder(this)
            .setTitle("书架目录打不开了")
            .setMessage(
                "系统已经收回了对「$name」的访问权限。\n\n" +
                    "重装 App、清除数据、或者在系统设置里撤销授权之后会这样。" +
                    "重新选一次同一个文件夹就好 —— 已经下载到本机的书不受影响，" +
                    "但这个目录里新放进去的书扫不出来。"
            )
            .setPositiveButton("重新选择文件夹") { _, _ ->
                regrantAskedFor = null
                pickTree.launch(null)
            }
            .setNegativeButton("以后再说", null)
            .show()
    }

    /**
     * 把「扫描到的」和「已下载到本地的离线副本」合并成一本书架。
     * 离线副本即使原目录打不开也能列出来 —— 这就是离线可读的关键。
     */
    private fun mergeLibrary(scanned: List<Comic>) {
        val cached = runCatching { ComicCache.list(this) }.getOrDefault(emptyList())
        val byOrigin = cached.filter { it.originUri.isNotEmpty() }.associateBy { it.originUri }
        val used = HashSet<String>()
        val merged = ArrayList<Comic>()
        for (c in scanned) {
            val e = byOrigin[c.uri.toString()]
            if (e == null) {
                merged.add(c)
                continue
            }
            used.add(e.originUri)
            // ⚠️ 有离线副本时，**用副本的 Comic**，不要留扫描到的那个。
            // 两者的 key 不一样：扫描到的是 SAF 的 documentId（`primary:Comics/xxx`），
            // 副本的是 files/comics 下的 id。而封面缓存和阅读进度**都按 key 存**，
            // 留扫描那个就会出现「明明收进来了，封面/进度却对不上」。
            // 副本优先也更稳：原目录被移走之后照样能开。
            merged.add(ComicCache.toComic(this, e).copy(cached = true))
        }
        // 只在缓存里存在（原目录已不可用）的，照样列出来
        for (e in cached) {
            if (e.originUri in used) continue
            if (e.originUri.isNotEmpty() && scanned.any { it.uri.toString() == e.originUri }) continue
            merged.add(ComicCache.toComic(this, e).copy(cached = true))
        }
        // 收藏位（删了离线副本但保留的书）：活内容（扫描 ∪ 缓存）里都没有才合成 ——
        // 重新缓存/重新扫描后收藏位自动让位给真身，无需手动清理。
        // ⚠ 判"活"必须同时看**键**和**来源 uri**：扫描书的扫描键（SAF id）与
        // 收藏位键（旧缓存键 <md5>.cbz）不同源，只看键会合成出重复条目。
        val liveKeys = merged.map { it.key }.toHashSet()
        val liveOrigins = (merged.map { it.uri.toString() } + scanned.map { it.uri.toString() } +
            cached.map { it.originUri }).toHashSet()
        for ((key, g) in ShelfGhosts.all(this)) {
            if (key in liveKeys || g.originUri in liveOrigins) continue
            merged.add(g.toComic(this))
        }
        all.clear()
        all.addAll(merged)
        // 顺手同步一份可见列表。
        // setupBatch 在 applyFilter 之前调用，「全选」读的就是 visibleList ——
        // 若这里不更新，mergeLibrary 之后但 applyFilter 之前那段时间点全选会是空的。
        // （正常流程紧接着就会 applyFilter，这里只是消掉那个时间窗）
        visibleList = merged
        // 书架数据的唯一汇合点 —— 首见时间与合集行都在这里兜底。
        // 冷启动的加载完成不走 refreshShell/onResume（异步回来时两者都已跑过），
        // 不挂这里「＋ 新建合集」行在冷启动首帧就是缺席的（真机实测踩到）。
        runCatching { ShelfMeta.noteFirstSeen(this, merged.map { it.key }) }
        runCatching { rebuildCollectionRow() }
    }

    private fun importComic(comic: Comic) {
        val loader = Feedback.loading(this, "正在缓存「${comic.title}」…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { ComicCache.import(this@LibraryActivity, comic) }
            }
            loader.dismiss()
            val e = res.getOrNull()
            if (e == null) {
                toastErr("缓存失败：${res.exceptionOrNull()?.message ?: "文件可能已不可读"}")
            } else {
                toastOk("已缓存到本地 ${Pages.fmt(e.bytes)}，现在离线也能看")
                mergeLibrary(scannedComics)
                applyFilter()
            }
        }
    }

    private fun removeOffline(comic: Comic) {
        // 这里原来自己算 id（先按 originUri 找、找不到再 idOf(comic)），
        // 但书架上的缓存书 comic.uri 是 `file://…/<md5>.cbz`，两种算法都**对不上**
        // 索引里的 Entry.id（= idOf(来源 comic)）→ ComicCache.remove 静默返回，
        // 书没删掉、提示却照样弹「已删除」。改用 removeFor（内部走 entryFor，
        // 同时认来源 uri 和本地文件 uri），并**按真实结果给反馈**。
        // 删副本 = 默认保留「收藏位」（进度/合集/置顶全保留），
        // 对话框里可选「删除并取消收藏」（书架也移除）。
        // 扫描书（来源文件夹还在书架上）只有一个「删除」动作 —— 书反正由
        // 文件夹继续提供，收藏位会被 mergeLibrary 的来源判重抑制。
        val entry = ComicCache.entryFor(this, comic)
        if (entry == null) {
            Feedback.warn(this, "没找到这本书的离线副本，可能已经被删过了", bottomMarginDp = 78)
            return
        }
        val scannedBacked = scannedComics.any { it.uri.toString() == entry.originUri }
        fun doRemove(keepGhost: Boolean) {
            if (keepGhost) ShelfGhosts.keepFromEntry(this, entry)
            val removed = ComicCache.removeFor(this, comic)
            // 翻译队列条目与离线增强产物已由 ComicCache.remove 统一联动清理，这里不再重复。
            Feedback.info(
                this,
                when {
                    removed && keepGhost -> "已删除离线副本，书架上保留收藏位"
                    removed -> "已删除离线副本并从书架移除"
                    else -> "没找到这本书的离线副本，可能已经被删过了"
                },
                bottomMarginDp = 78,
            )
            if (removed && !keepGhost) {
                ShelfMeta.put(this, comic.key, ShelfMeta.Meta())   // 书没了，元数据一并清
            }
            mergeLibrary(scannedComics)
            applyFilter()
        }
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("删除离线副本？")
            .setMessage(
                "「${ChapterNav.ellipsis(comic.title, 14)}」的缓存将删除（原文件不受影响）。\n\n" +
                    if (scannedBacked) "这本书来自本地文件夹，删缓存后书架上仍在（由文件夹提供）。"
                    else "删除后书架上怎么处理？"
            )
            .setPositiveButton(if (scannedBacked) "删除" else "删除并保留收藏位") { _, _ ->
                doRemove(keepGhost = !scannedBacked)
            }
        if (!scannedBacked) {
            dlg.setNeutralButton("删除并取消收藏（书架也移除）") { _, _ -> doRemove(keepGhost = false) }
        }
        dlg.setNegativeButton("取消", null).show()
    }

    // ================= 导出（CBZ / ZIP / 原图文件夹 / 分享） =================

    /** R105：导出命名用日期戳（仅依赖当天，按本地时区）。 */
    private fun exportDateStamp(): String =
        java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

    /** R105：按当前导出命名模板拼单本目标名（默认 `{title}` 与旧版一致）。 */
    private fun exportName(comic: Comic, format: ComicExport.Format): String =
        ComicExport.fileName(
            title = comic.title,
            format = format,
            template = Prefs.exportNameTemplate(this),
            author = ShelfMeta.get(this, comic.key).author,
            date = exportDateStamp(),
        )

    /** R105：批量导出命名：一次读取模板/日期/元数据表，避免每本重复读盘。 */
    private fun exportNames(comics: List<Comic>, format: ComicExport.Format): List<String> {
        val template = Prefs.exportNameTemplate(this)
        val date = exportDateStamp()
        val metas = ShelfMeta.all(this)
        return comics.map {
            ComicExport.fileName(it.title, format, template, metas[it.key]?.author.orEmpty(), date)
        }
    }

    /** 单本导出入口：先选目标（分享 / CBZ 文件 / ZIP 文件 / 原图文件夹）；PDF 没有原始页字节，直接拒绝 */
    private fun startExportCbz(comic: Comic) {
        if (comic.kind == Comic.Kind.PDF) {
            toastErr(getString(R.string.export_pdf_unsupported))
            return
        }
        val opts = arrayOf(
            getString(R.string.export_opt_share),
            getString(R.string.export_opt_cbz),
            getString(R.string.export_opt_zip),
            getString(R.string.export_opt_folder),
        )
        val exportOptions = opts.mapIndexed { index, label ->
            UiKit.OptionRowData(
                label = label,
                iconRes = shelfOptionIconRes(OptionDialogVisualSpec.exportTargetIconKey(index)),
            )
        }
        lateinit var exportDlg: androidx.appcompat.app.AlertDialog
        val exportView = UiKit.optionCardView(this, exportOptions) { which ->
            exportDlg.dismiss()
            when (which) {
                0 -> exportShareTemp(comic)
                1 -> {
                    pendingCbzComic = comic
                    pendingExportFormat = ComicExport.Format.CBZ
                    createCbz.launch(exportName(comic, ComicExport.Format.CBZ))
                }
                2 -> {
                    pendingCbzComic = comic
                    createZip.launch(exportName(comic, ComicExport.Format.ZIP))
                }
                else -> {
                    pendingFolderComic = comic
                    pickExportDir.launch(null)
                }
        }
    }
        exportDlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.export_title, comic.title.take(16)))
            .setView(exportView)
            .setNegativeButton("取消", null)
            .create()
        exportDlg.show()
        UiKit.padBottom(exportView, this)
    }

    /** 单本写到 SAF 目标（CBZ / ZIP 同一包结构，仅后缀 / MIME 不同）。 */
    private fun exportOne(comic: Comic, uri: Uri, format: ComicExport.Format) {
        val loader = Feedback.loading(this, getString(R.string.export_processing, comic.title))
        lifecycleScope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    // R6：长书导出可能几十秒——报页级进度，别让用户看着静止的圈以为卡死
                    writeArchive(comic, uri) { done, total ->
                        runOnUiThread { loader.setText(getString(R.string.export_processing_pages, comic.title, done, total)) }
                    }
                }.exceptionOrNull()
            }
            loader.dismiss()
            if (err == null) {
                toastOk(getString(R.string.export_done, comic.title))
            } else {
                // R59 / A-08：失败只清本次写了一半的目标文件；删不掉给出手动清理提示
                val cleanup = ComicExport.cleanupOnFailure(uri.toString()) {
                    contentResolver.delete(uri, null, null) > 0
                }
                toastErr(ComicExport.failureMessage(err.message, cleanup))
            }
        }
    }

    /**
     * 真打包：一页一页读、一页一页写（不整包进内存）；ComicInfo.xml 带上书架上的显示信息。
     * R59 / A-08：整次写出包在按书 key 的租约里——同一本书并发发起的两笔导出排队，不并发写同一输出；
     * 只锁导出侧，不占书架读副本的路径。
     */
    private fun writeArchive(comic: Comic, uri: Uri, onProgress: ((Int, Int) -> Unit)? = null): Int =
        ComicExport.withLease(comic.key) {
            ComicSession.open(this, comic).use { session ->
                val out = contentResolver.openOutputStream(uri) ?: throw java.io.IOException(getString(R.string.export_target_unavailable))
                out.use {
                    CbzExport.write(
                        out, session.pageCount, { i -> session.imageBytes(i) }, comicInfoFor(comic, session.pageCount),
                        onPage = { done -> onProgress?.invoke(done, session.pageCount) },
                    )
                }
            }
        }

    /** 单本 → 应用缓存临时包 → FileProvider uri → 系统分享（失败只动本次临时文件）。 */
    private fun exportShareTemp(comic: Comic) {
        val loader = Feedback.loading(this, getString(R.string.export_processing, comic.title))
        lifecycleScope.launch {
            var err: Throwable? = null
            var tmp: File? = null
            val uri = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(cacheDir, ComicExport.SHARE_DIR).apply { mkdirs() }
                    val f = File(dir, exportName(comic, ComicExport.Format.CBZ))
                    tmp = f
                    ComicExport.withLease(comic.key) {
                        ComicSession.open(this@LibraryActivity, comic).use { session ->
                            FileOutputStream(f).use { out ->
                                CbzExport.write(
                                    out, session.pageCount, { i -> session.imageBytes(i) }, comicInfoFor(comic, session.pageCount),
                                    onPage = { done ->
                                        runOnUiThread {
                                            loader.setText(getString(R.string.export_processing_pages, comic.title, done, session.pageCount))
                                        }
                                    },
                                )
                            }
                        }
                    }
                    FileProvider.getUriForFile(this@LibraryActivity, packageName + ".files", f)
                }.onFailure { err = it }.getOrNull()
            }
            loader.dismiss()
            if (err == null && uri != null) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = ComicExport.Format.CBZ.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching { startActivity(Intent.createChooser(send, getString(R.string.export_share_title, comic.title))) }
                    .onFailure { err = it }
            }
            if (err != null) {
                val f = tmp
                val cleanup = ComicExport.cleanupOnFailure(f?.absolutePath) { f == null || !f.exists() || f.delete() }
                toastErr(ComicExport.failureMessage(err?.message, cleanup))
            }
        }
    }

    private fun comicInfoFor(comic: Comic, pageCount: Int): String {
        val meta = ShelfMeta.get(this, comic.key)
        val title = meta.title.ifEmpty { comic.title }
        return ComicInfoFile.toXml(
            ComicInfo(
                title = title,
                series = title,
                writer = meta.author,
                pageCount = pageCount,
                tags = meta.tags.joinToString(", "),
            )
        )
    }

    /** 原图文件夹：在选中的目录下建同名子目录，逐页写原始图片字节（零填充页名，扩展名按字节嗅探）。 */
    private fun exportFolderOne(comic: Comic, tree: Uri) {
        val parent = androidx.documentfile.provider.DocumentFile.fromTreeUri(this, tree)
        if (parent == null) {
            toastErr("打不开目标文件夹")
            return
        }
        val loader = Feedback.loading(this, getString(R.string.export_processing, comic.title))
        lifecycleScope.launch {
            var err: Throwable? = null
            var sub: androidx.documentfile.provider.DocumentFile? = null
            val pages = withContext(Dispatchers.IO) {
                runCatching {
                    ComicExport.withLease(comic.key) {
                        ComicSession.open(this@LibraryActivity, comic).use { session ->
                            val dir = parent.createDirectory(exportName(comic, ComicExport.Format.FOLDER))
                                ?: throw java.io.IOException(getString(R.string.export_target_unavailable))
                            sub = dir
                            writeFolderPages(session, dir) { done, total ->
                                runOnUiThread { loader.setText(getString(R.string.export_processing_pages, comic.title, done, total)) }
                            }
                        }
                    }
                }.onFailure { err = it }.getOrDefault(0)
            }
            loader.dismiss()
            if (err == null) {
                toastOk(getString(R.string.export_folder_done, pages))
            } else {
                val d = sub
                val cleanup = ComicExport.cleanupOnFailure(d?.uri?.toString()) { d == null || d.delete() }
                toastErr(ComicExport.failureMessage(err?.message, cleanup))
            }
        }
    }

    private fun writeFolderPages(
        session: ComicSession,
        dir: androidx.documentfile.provider.DocumentFile,
        onProgress: ((Int, Int) -> Unit)? = null,
    ): Int {
        val total = session.pageCount
        var written = 0
        for (i in 0 until total) {
            val bytes = session.imageBytes(i)
            val name = CbzExport.pageName(i + 1, total, CbzExport.extOf(bytes))
            val doc = dir.createFile("image/*", name) ?: throw java.io.IOException(getString(R.string.export_target_unavailable))
            val out = contentResolver.openOutputStream(doc.uri) ?: throw java.io.IOException(getString(R.string.export_target_unavailable))
            out.use { it.write(bytes) }
            written++
            onProgress?.invoke(written, total)
        }
        return written
    }

    /** R94：批量导出前查目标目录同名项；有同名时让用户选「跳过已存在」或「加序号全部导出」，不静默覆盖。 */
    private fun chooseBatchExistingMode(comics: List<Comic>, tree: Uri, format: ComicExport.Format) {
        lifecycleScope.launch {
            val dir = withContext(Dispatchers.IO) {
                runCatching { androidx.documentfile.provider.DocumentFile.fromTreeUri(this@LibraryActivity, tree) }.getOrNull()
            }
            if (dir == null) {
                toastErr("打不开目标文件夹")
                return@launch
            }
            val conflicts = withContext(Dispatchers.IO) {
                val existing = runCatching { dir.listFiles().mapNotNull { it.name } }.getOrDefault(emptyList())
                ExportBatchPlan.conflictCount(exportNames(comics, format), existing)
            }
            if (conflicts == 0 || isFinishing || isDestroyed) {
                runBatchExport(comics, tree, format, skipExisting = false)
                return@launch
            }
            androidx.appcompat.app.AlertDialog.Builder(this@LibraryActivity)
                .setTitle("目标目录已有 $conflicts 本同名导出")
                .setMessage("跳过已存在的项可只补导缺少的；选择全部导出则同名项自动加 (2) 序号，不覆盖旧文件。")
                .setPositiveButton("跳过已存在") { _, _ ->
                    runBatchExport(comics, tree, format, skipExisting = true)
                }
                .setNeutralButton("全部导出（加序号）") { _, _ ->
                    runBatchExport(comics, tree, format, skipExisting = false)
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun runBatchExport(comics: List<Comic>, tree: Uri, format: ComicExport.Format, skipExisting: Boolean) {
        if (format == ComicExport.Format.FOLDER) exportFolderBatch(comics, tree, skipExisting)
        else exportCbzBatch(comics, tree, format, skipExisting)
    }

    /** 批量导出结果汇总：无失败给 toast；有失败给可「一键重试失败项」的结果框（复用已选目录，无需重选）。 */
    private fun showBatchExportResult(
        format: ComicExport.Format,
        ok: Int,
        skipped: Int,
        failed: List<String>,
        failedComics: List<Comic>,
        tree: Uri,
    ) {
        val parts = ArrayList<String>()
        if (ok > 0) parts.add("已导出 $ok 本")
        if (skipped > 0) parts.add("跳过已存在 $skipped 本")
        if (failed.isNotEmpty()) parts.add("失败 ${failed.size} 本")
        val summary = parts.joinToString("；").ifEmpty { "没有可导出的书" }
        if (failed.isEmpty()) {
            if (ok > 0) toastOk(summary) else warn78(summary)
            return
        }
        if (isFinishing || isDestroyed) {
            warn78("$summary：" + failed.take(3).joinToString("、"))
            return
        }
        val detail = summary + "\n\n" + failed.take(4).joinToString("\n") + (if (failed.size > 4) "\n…" else "")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("批量导出结果")
            .setMessage(detail)
            .setPositiveButton("重试失败 ${failedComics.size} 本") { _, _ ->
                runBatchExport(failedComics, tree, format, skipExisting = false)
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 批量导出单文件包（CBZ / ZIP 共用）：同名自动加序号或按 skipExisting 跳过（单本失败不中断，最后可重试失败项） */
    private fun exportCbzBatch(
        comics: List<Comic>,
        tree: Uri,
        format: ComicExport.Format = ComicExport.Format.CBZ,
        skipExisting: Boolean = false,
    ) {
        val dir = androidx.documentfile.provider.DocumentFile.fromTreeUri(this, tree)
        if (dir == null) {
            toastErr("打不开目标文件夹")
            return
        }
        val loader = Feedback.loading(this, "正在导出 0/${comics.size}…")
        lifecycleScope.launch {
            val plan = withContext(Dispatchers.IO) {
                val existing = runCatching { dir.listFiles().mapNotNull { it.name } }.getOrDefault(emptyList())
                ExportBatchPlan.plan(
                    bases = exportNames(comics, format),
                    existingNames = existing,
                    skipExisting = skipExisting,
                    extSuffix = if (format.ext.isEmpty()) "" else ".${format.ext}",
                    maxLength = CbzExport.TITLE_SAFE_MAX + 4,
                )
            }
            val tasks = comics.zip(plan.targets).mapNotNull { (c, name) -> name?.let { c to it } }
            var ok = 0
            val failed = ArrayList<String>()
            val failedComics = ArrayList<Comic>()
            for ((i, entry) in tasks.withIndex()) {
                val (c, targetName) = entry
                loader.setText("正在导出 ${i + 1}/${tasks.size}：${c.title.take(16)}")
                var docUri: Uri? = null
                val err = withContext(Dispatchers.IO) {
                    runCatching {
                        val doc = dir.createFile(format.mime, targetName)
                            ?: throw java.io.IOException("在目标目录建文件失败")
                        docUri = doc.uri
                        // R6：每本内部也报页级进度（大书才看得出在动）
                        writeArchive(c, doc.uri) { done, total ->
                            runOnUiThread {
                                loader.setText("正在导出 ${i + 1}/${tasks.size}：${c.title.take(16)} $done/$total 页")
                            }
                        }
                    }.exceptionOrNull()
                }
                // R59 / A-08：失败只清本次建的半成品文件，删不掉给路径提示
                if (err == null) ok++
                else {
                    failedComics.add(c)
                    val u = docUri
                    val cleanup = ComicExport.cleanupOnFailure(u?.toString()) { u == null || contentResolver.delete(u, null, null) > 0 }
                    val base = "${c.title}（${err.message?.take(24) ?: "文件不可读"}）"
                    failed.add(if (cleanup.deleted) base else "$base〔半成品删不掉：${cleanup.leftoverPath}〕")
                }
            }
            loader.dismiss()
            showBatchExportResult(format, ok, plan.skippedCount, failed, failedComics, tree)
            exitSelect()
        }
    }

    /** 批量导出原图文件夹：每本建子目录（同名加序号或跳过已存在），逐页写原始图片字节 */
    private fun exportFolderBatch(comics: List<Comic>, tree: Uri, skipExisting: Boolean = false) {
        val dir = androidx.documentfile.provider.DocumentFile.fromTreeUri(this, tree)
        if (dir == null) {
            toastErr("打不开目标文件夹")
            return
        }
        val loader = Feedback.loading(this, "正在导出 0/${comics.size}…")
        lifecycleScope.launch {
            val plan = withContext(Dispatchers.IO) {
                val existing = runCatching { dir.listFiles().mapNotNull { it.name } }.getOrDefault(emptyList())
                ExportBatchPlan.plan(
                    bases = exportNames(comics, ComicExport.Format.FOLDER),
                    existingNames = existing,
                    skipExisting = skipExisting,
                    extSuffix = "",
                    maxLength = CbzExport.TITLE_SAFE_MAX,
                )
            }
            val tasks = comics.zip(plan.targets).mapNotNull { (c, name) -> name?.let { c to it } }
            var ok = 0
            val failed = ArrayList<String>()
            val failedComics = ArrayList<Comic>()
            for ((i, entry) in tasks.withIndex()) {
                val (c, targetName) = entry
                loader.setText("正在导出 ${i + 1}/${tasks.size}：${c.title.take(16)}")
                var sub: androidx.documentfile.provider.DocumentFile? = null
                val err = withContext(Dispatchers.IO) {
                    runCatching {
                        ComicExport.withLease(c.key) {
                            ComicSession.open(this@LibraryActivity, c).use { session ->
                                val d = dir.createDirectory(targetName)
                                    ?: throw java.io.IOException("在目标目录建文件夹失败")
                                sub = d
                                writeFolderPages(session, d) { done, total ->
                                    runOnUiThread {
                                        loader.setText("正在导出 ${i + 1}/${tasks.size}：${c.title.take(16)} $done/$total 页")
                                    }
                                }
                            }
                        }
                    }.exceptionOrNull()
                }
                if (err == null) ok++
                else {
                    failedComics.add(c)
                    val d = sub
                    val cleanup = ComicExport.cleanupOnFailure(d?.uri?.toString()) { d == null || d.delete() }
                    val base = "${c.title}（${err.message?.take(24) ?: "文件不可读"}）"
                    failed.add(if (cleanup.deleted) base else "$base〔半成品删不掉：${cleanup.leftoverPath}〕")
                }
            }
            loader.dismiss()
            showBatchExportResult(ComicExport.Format.FOLDER, ok, plan.skippedCount, failed, failedComics, tree)
            exitSelect()
        }
    }

    // ================= 书架搜索 / 合集（P1） =================

    /**
     * 关键词匹配：书名 / 显示标题 / 作者 / 标签 / 合集名，支持 `"精确短语"` 与 `-排除词`。
     *
     * 解析在 [applyFilter] 里做一次（[ShelfSearch.parse]），这里只拿着 [ShelfSearch.Spec] 做匹配；
     * 归一化（大小写/全角空格/空白折叠）由 [ShelfSearch] 统一处理，别在两边各写一套。
     */
    private fun matches(c: Comic, spec: ShelfSearch.Spec, entryAuthor: String): Boolean {
        val meta = ShelfMeta.get(this, c.key)
        return ShelfSearch.shelfMatch(
            title = c.title,
            displayTitle = meta.title,
            author = meta.author,
            entryAuthor = entryAuthor,
            collection = meta.collection,
            tags = meta.tags,
            uriSegment = c.uri.lastPathSegment ?: "",
            spec = spec,
        )
    }

    /** 搜索框 + 合集筛选行 */
    private fun setupShelfFilter() {
        val box = findViewById<android.widget.EditText>(R.id.shelf_search)
        val clear = findViewById<android.widget.ImageButton>(R.id.shelf_search_clear)
        val searchBox = findViewById<View>(R.id.shelf_search_box)
        // 搜索框**默认收起**：矮屏/横屏上常驻会挤掉整个书架区（实测 1280×720 只剩百来像素高）
        findViewById<View>(R.id.btn_search).setOnClickListener {
            val show = searchBox.visibility != View.VISIBLE
            searchBox.visibility = if (show) View.VISIBLE else View.GONE
            if (show) {
                box.requestFocus()
                runCatching {
                    (getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                        as android.view.inputmethod.InputMethodManager)
                        .showSoftInput(box, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            } else {
                box.setText("")
                searchQuery = ""
                clear.visibility = View.GONE
                applyFilter()
                Feedback.hideKeyboard(this)
            }
        }
        box.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                searchQuery = s?.toString() ?: ""
                clear.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                // 原来这里是 `applyFilter` —— 每敲一个字符就全量过滤
                // + 排序 + notifyDataSetChanged，500 本的库里连着打三四个字就掉帧。
                // 改成防抖 120ms（见 SEARCH_DEBOUNCE_MS）。输入框本身的回显不受影响，
                // 只有"下面的书架格子"晚 120ms 刷新。
                applyFilterDebounced()
            }
        })
        clear.setOnClickListener {
            box.setText("")
            searchQuery = ""
            clear.visibility = View.GONE
            searchFilterJob?.cancel()
            applyFilter()
            Feedback.hideKeyboard(this)
        }
        // 长按放大镜 = 保存当前搜索 / 管理已保存。
        // 不挂在 EditText 上：那儿的长按是系统文本选择，抢了只会让用户没法选词。
        findViewById<View>(R.id.shelf_search_icon).setOnLongClickListener {
            showSearchMenu(box)
            true
        }
        rebuildSearchChips()
    }

    // ---- 已保存的搜索 ----

    /** 长按放大镜弹出的菜单：保存当前查询 / 管理已保存。 */
    private fun showSearchMenu(box: android.widget.EditText) {
        val items = arrayOf("保存当前搜索", "管理已保存搜索")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("搜索")
            .setItems(items) { _, which ->
                if (which == 0) saveCurrentSearch()
                else manageSavedSearches()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun saveCurrentSearch() {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            Feedback.warn(this, "搜索框是空的，先输入要保存的搜索", 78)
            return
        }
        val added = Prefs.addSavedSearch(this, q)
        rebuildSearchChips()
        if (added) Feedback.ok(this, "已保存搜索「$q」", 78)
        else Feedback.info(this, "这条搜索已经保存过了", 78)
    }

    /** 管理已保存搜索：点一条 → 应用/删除；列表为空就直说。 */
    private fun manageSavedSearches() {
        val list = Prefs.savedSearches(this)
        if (list.isEmpty()) {
            Feedback.info(this, "还没有保存的搜索（长按放大镜保存）", 78)
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("已保存搜索")
            .setItems(list.toTypedArray()) { _, which ->
                val q = list[which]
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(q)
                    .setItems(arrayOf("应用到搜索框", "删除")) { _, act ->
                        if (act == 0) applySavedSearch(q) else {
                            Prefs.removeSavedSearch(this, q)
                            rebuildSearchChips()
                            Feedback.info(this, "已删除「$q」", 78)
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 点 chip / 菜单「应用」：展开搜索框、填入查询、立即过滤。 */
    private fun applySavedSearch(q: String) {
        val box = findViewById<android.widget.EditText>(R.id.shelf_search)
        val searchBox = findViewById<View>(R.id.shelf_search_box)
        searchBox.visibility = View.VISIBLE
        box.setText(q)
        box.setSelection(q.length)
    }

    /** 重建已保存搜索 chips；没有保存项时整行隐藏（不白占高度）。 */
    private fun rebuildSearchChips() {
        val scroll = findViewById<android.widget.HorizontalScrollView>(R.id.saved_search_scroll)
        val row = findViewById<LinearLayout>(R.id.saved_search_row)
        val saves = Prefs.savedSearches(this)
        if (saves.isEmpty()) {
            scroll.visibility = View.GONE
            return
        }
        scroll.visibility = View.VISIBLE
        row.removeAllViews()
        for (q in saves) {
            val chip = com.google.android.material.button.MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = q
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(14), 0, dp(14), 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.text_title))
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
                ).apply { marginEnd = dp(8) }
                setOnClickListener { applySavedSearch(q) }
                setOnLongClickListener {
                    Prefs.removeSavedSearch(this@LibraryActivity, q)
                    rebuildSearchChips()
                    Feedback.info(this@LibraryActivity, "已删除「$q」", 78)
                    true
                }
            }
            row.addView(chip)
        }
    }

    /** 「N 本有新章」长按：书名 + 新章数列表（顺序走 [ShelfUpdates.pick]）；去「在线漫画」页打开对应书。 */
    private fun showUpdatedBooks(items: List<OnlineBooks.Item>) {
        val labels = items.map { ShelfUpdates.rowLabel(it) }.toTypedArray()
        val d = android.app.AlertDialog.Builder(this)
            .setTitle("有新章的在线书（${items.size} 本）")
            .setItems(labels) { _, _ ->
                Feedback.info(this, "去「在线漫画」页打开对应书即可续读新章", 78)
                startActivity(android.content.Intent(this, OnlineActivity::class.java))
            }
            .setNegativeButton("关闭", null)
            .show()
        UiKit.padBottom(d.listView, this)
    }

    /**
     * 重建合集筛选条。
     *
     * 只在**确实有合集**时显示整行（没合集时不白占高度）；选中的合集若被删掉，
     * 自动退回「全部」，否则用户会看到一个空书架还不知道为什么。
     */
    private fun rebuildCollectionRow() {
        val scroll = findViewById<android.widget.HorizontalScrollView>(R.id.collection_scroll)
        val row = findViewById<LinearLayout>(R.id.collection_row)
        // 锁定态下「只含私密书」的合集名不出现（合集名常常就是书名缩写）
        val cols = PrivateShelf.visibleCollections(this)
        if (shelfCollection.isNotEmpty() && shelfCollection !in cols) shelfCollection = ""
        // 「＋ 新建合集」常驻：空合集（手动建的）与派生合集共用这行，行永远可见
        scroll.visibility = View.VISIBLE
        row.removeAllViews()
        // 原来 names = listOf("") + cols，第一个是「全部」chip。
        // 但上面 tab 行已经有一个「全部」（书架分类 = 不限），这里又一个「全部」
        // （合集筛选 = 不限）—— 同名同色紧挨着，用户只会当成重复渲染。
        // 去掉后**退回「不限」的方式改为：再点一次已选中的合集 = 取消筛选**（见 onClick）。
        // ⚠ 「＋」按钮必须留着：它是新建合集的唯一入口，tab 行 360dp 屏宽已经装不下
        // 第四个图标按钮（注释），所以这行不能整体删掉。
        for (name in cols) {
            val chip = com.google.android.material.button.MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = name
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(14), 0, dp(14), 0)
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
                ).apply { marginEnd = dp(8) }
                if (name == shelfCollection) {
                    setBackgroundColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.accent))
                    setTextColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.on_accent))
                } else {
                    setTextColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.text_title))
                }
                setOnClickListener {
                    // 再点一次已选中的合集 = 取消筛选（原来靠「全部」chip 退回，它已删）
                    shelfCollection = if (shelfCollection == name) "" else name
                    rebuildCollectionRow()
                    applyFilter()
                }
            }
            row.addView(chip)
        }
        // 行尾固定：「＋ 新建合集」（手动建空合集，不用先拿一本书归入）
        row.addView(com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "＋"
            textSize = 14f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(14), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
            ).apply { marginEnd = dp(8) }
            setTextColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.accent))
            setOnClickListener { collections.createEmpty() }
        })
        // 「有更新」筛选 chip（在线书）：OnlineBooks 里 lastCount > cachedCount = 已知有新章没抓。
        // R75 / E-01：点一下 = 切到「有更新」独立筛选（选中时高亮），再点一下回「全部」；
        // 长按仍可看「哪几本、各新几章」的名单（原点击动作降级为长按）。
        runCatching {
            val allOnline = OnlineBooks.list(this)
            val updated = ShelfUpdates.pick(allOnline)
            val badge = ShelfUpdates.badge(allOnline)
            if (badge.isNotEmpty()) {
                val active = shelfTab == FILTER_UPDATED
                row.addView(com.google.android.material.button.MaterialButton(
                    this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = if (active) "$badge · 已筛选" else badge
                    textSize = 12f
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(14), 0, dp(14), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
                    )
                    if (active) {
                        setBackgroundColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.accent))
                        setTextColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.on_accent))
                    } else {
                        setTextColor(androidx.core.content.ContextCompat.getColor(this@LibraryActivity, R.color.accent))
                    }
                    setOnClickListener {
                        setShelfTab(if (shelfTab == FILTER_UPDATED) FILTER_ALL else FILTER_UPDATED)
                    }
                    setOnLongClickListener {
                        showUpdatedBooks(updated)
                        true
                    }
                })
            }
        }
    }

    /** 把选中的书归入合集（1 本或多本都走这里） */
    fun assignCollection(keys: Collection<String>) = collections.assign(keys)

    /** 设置页入口：管理合集（重命名 / 解散） */
    fun manageCollections() = collections.manage()

    /**
     * 单本书的长按快捷菜单。
     *
     * 原来：长按 = 直接进多选 —— 想删一本/标私密/改名，得进多选再找顶部按钮，路径深。
     * 现在：长按弹常用动作；「多选管理」降级为菜单里的一项（批量仍是它的主场）。
     * 所有动作复用既有实现（ShelfMeta / CollectionController / ScrapeController）。
     */
    private fun showBookMenu(c: Comic) {
        val meta = ShelfMeta.get(this, c.key)
        val displayTitle = meta.title.ifEmpty { c.title }
        val pinned = meta.pinned
        val priv = meta.privateBook
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "继续阅读" to { openReader(c) }
        items += (if (pinned) "取消置顶" else "置顶") to {
            ShelfMeta.setPinned(this, c.key, !pinned)
            Feedback.ok(this, if (!pinned) "已置顶「${ChapterNav.ellipsis(displayTitle, 12)}」" else "已取消置顶", 78)
            applyFilter()
        }
        items += "重命名（只改显示名）" to {
            val input = android.widget.EditText(this).apply { setText(displayTitle) }
            val dlg = android.app.AlertDialog.Builder(this)
                .setTitle("显示名")
                .setView(input)
                .setPositiveButton("保存") { _, _ ->
                    ShelfMeta.setTitle(this, c.key, input.text.toString())
                    Feedback.ok(this, "已改显示名", 78)
                    refreshShelf()
                }
                .setNegativeButton("取消", null)
                .create()
            dlg.setOnShowListener { focusInput(input) }
            dlg.show()
        }
        items += "编辑标签" to {
            val input = android.widget.EditText(this).apply {
                setText(meta.tags.joinToString("、"))
                hint = "多个标签用逗号、顿号或竖线分隔；留空则清空标签"
            }
            val dlg = android.app.AlertDialog.Builder(this)
                .setTitle("编辑标签")
                .setView(input)
                .setPositiveButton("保存") { _, _ ->
                    val tags = ComicMeta.parseManualTags(input.text.toString())
                    ShelfMeta.setTags(this, c.key, tags)
                    Feedback.ok(this, if (tags.isEmpty()) "已清空标签" else "已保存标签", 78)
                    refreshShelf()
                }
                .setNegativeButton("取消", null)
                .create()
            dlg.setOnShowListener { focusInput(input) }
            dlg.show()
        }
        items += "归入合集" to { collections.assign(listOf(c.key)) }
        items += (if (priv) "取消私密标记" else "标为私密") to {
            ShelfMeta.setPrivate(this, listOf(c.key), !priv)
            Feedback.ok(this, if (!priv) "已标为私密（需 PIN 解锁后可见）" else "已取消私密标记", 78)
            refreshShelf()
        }
        items += "刮削补信息" to { scrapes.scrapeComics(listOf(c.key)) }
        // 离线管理：收藏位（无本地内容）与普通书的菜单不同
        val ghost = ShelfGhosts.get(this, c.key)
        if (ghost != null) {
            if (ghost.originOpenable) {
                items += "缓存到本地（离线可读）" to {
                    importComic(Comic(android.net.Uri.parse(ghost.originUri), ghost.title,
                        runCatching { Comic.Kind.valueOf(ghost.kind) }.getOrDefault(Comic.Kind.ZIP),
                        ghost.pageCount, ghost.bytes))
                }
            } else {
                items += "去在线漫画重新获取" to {
                    Feedback.info(this, "这本书来自在线书源，去「在线漫画」页重新打开/下载", 78)
                    startActivity(android.content.Intent(this, OnlineActivity::class.java))
                }
            }
            items += "取消收藏（从书架移除）" to {
                android.app.AlertDialog.Builder(this)
                    .setTitle("从书架移除？")
                    .setMessage("「${ChapterNav.ellipsis(displayTitle, 14)}」的收藏位会被删掉；书上的合集/置顶等标记一并清除。")
                    .setPositiveButton("移除") { _, _ ->
                        ShelfGhosts.remove(this, c.key)
                        ShelfMeta.put(this, c.key, ShelfMeta.Meta())
                        Feedback.ok(this, "已从书架移除", 78)
                        mergeLibrary(scannedComics)
                        applyFilter()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        } else {
            val isCached = c.cached || ComicCache.contains(this, c)
            items += (if (isCached) "删除离线副本（清这本书的缓存）" else "缓存到本地（离线可读）") to {
                if (isCached) removeOffline(c) else importComic(c)
            }
            items += "导出…" to { startExportCbz(c) }
        }
        items += "多选管理" to { enterComicSelect(c.key) }
        // R126：裸 setItems 改为圆角分组卡选项列表（≥48dp 标准行 + 图标 + 涟漪），回调与「取消」不变。
        val optionData = items.map { (label, _) ->
            val icon = when (label) {
                "继续阅读" -> R.drawable.ic_play
                "置顶" -> R.drawable.ic_bookmark
                "取消置顶" -> R.drawable.ic_bookmark_on
                "重命名（只改显示名）" -> R.drawable.ic_book
                "编辑标签" -> R.drawable.ic_tag
                "归入合集" -> R.drawable.ic_folder
                "标为私密" -> R.drawable.ic_lock
                "取消私密标记" -> R.drawable.ic_lock_open
                "刮削补信息" -> R.drawable.ic_search
                "缓存到本地（离线可读）" -> R.drawable.ic_download
                "删除离线副本（清这本书的缓存）" -> R.drawable.ic_cache
                "去在线漫画重新获取" -> R.drawable.ic_source
                "取消收藏（从书架移除）" -> R.drawable.ic_close
                "导出…" -> R.drawable.ic_archive
                else -> R.drawable.ic_check_all
            }
            UiKit.OptionRowData(label = label, iconRes = icon)
        }
        lateinit var menu: android.app.AlertDialog
        val optionView = UiKit.optionCardView(this, optionData) { which ->
            menu.dismiss()
            items[which].second()
        }
        menu = android.app.AlertDialog.Builder(this)
            .setTitle(ChapterNav.ellipsis(displayTitle, 18))
            .setView(optionView)
            .setNegativeButton("取消", null)
            .create()
        menu.show()
        UiKit.padBottom(optionView, this)
    }

    /** 让对话框里的输入框一出现就聚焦并弹键盘 */
    private fun focusInput(input: android.widget.EditText) {
        input.requestFocus()
        input.setSelection(input.text.length)
        runCatching {
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 调头图高度（dp）。
     *
     * 只在**真的变了**的时候改 LayoutParams：`updateContinueHint` 每次
     * `refreshHeader` 都会调，无脑赋值会让 CoordinatorLayout 每帧重排。
     */
    private fun setHeaderHeight(dpValue: Int) {
        val header: View = findViewById(R.id.header)
        val lp = header.layoutParams ?: return
        val target = dp(dpValue)
        if (lp.height == target) return
        lp.height = target
        header.layoutParams = lp
    }

    /**
     * 显式消费状态栏 inset：头图根节点原来从 y=0 起铺，左上标题与扫描按钮落在状态栏
     * 区域内被压住（对照表 #1）。这里把 statusBars 顶部高度换算成 dp 内边距，垫到
     * 标题块与扫描按钮顶部；头图背景仍满铺到状态栏下沿（沉浸式封面观感），只把文字
     * 内容让进安全区。
     *
     * 取不到 inset 时（视图尚未挂窗口 / 横屏手势条 / Robolectric 环境）padding 保持 0，
     * 不凭空留白；不改动原有 marginTop 间距。
     */
    private fun applyHeaderInsets() {
        val header = findViewById<View>(R.id.header)
        val titleBlock = findViewById<View>(R.id.header_title_block)
        val scanBtn = findViewById<ImageButton>(R.id.btn_scan)
        ViewCompat.setOnApplyWindowInsetsListener(header) { _, insets ->
            val topPx = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val topPad = UiKit.dp(this, ShelfHeaderPolicy.topPaddingDp(topPx, resources.displayMetrics.density))
            titleBlock.setPadding(
                titleBlock.paddingLeft, topPad, titleBlock.paddingRight, titleBlock.paddingBottom,
            )
            scanBtn.setPadding(
                scanBtn.paddingLeft, topPad, scanBtn.paddingRight, scanBtn.paddingBottom,
            )
            insets
        }
    }

    // ================= 重复书检测（P1-⑬） =================

    /**
     * 扫描离线副本的首图指纹并列出重复组。
     *
     * 首次运行要给每本补算指纹（要解一次首图），所以给进度提示；算过的不重复算。
     */
    fun findDuplicates() {
        val loader = Feedback.loading(this, "正在比对首图指纹…")
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) {
                runCatching {
                    // 锁定态只给可见副本补指纹：进度 done/total 与结尾的"新算 N 本"
                    // 都不能把隐藏副本算进去（否则报数与可见书架对不上，侧面泄露存在性）。
                    Dedup.ensureHashes(this@LibraryActivity, PrivateShelf.visibleEntries(this@LibraryActivity)) { done, total ->
                        runOnUiThread { loader.setText("正在算指纹 $done/$total") }
                    }
                }.getOrDefault(0)
            }
            val groups = withContext(Dispatchers.IO) { runCatching { Dedup.findGroups(this@LibraryActivity) }.getOrDefault(emptyList()) }
                // 锁定态下：私密书既不当"保留项"也不当"重复项"露出来（对话框会写书名），
                // 后面的删除也只作用在过滤后的组上，不会碰到隐藏副本。
                .let { PrivateShelf.visibleGroups(this@LibraryActivity, it) }
            loader.dismiss()
            if (groups.isEmpty()) {
                Feedback.ok(this@LibraryActivity, "没找到重复书（本次新算 $n 本指纹）", 24)
                return@launch
            }
            // ⚠ 不能"一键全删"：首图指纹会把**共用封面/扉页的不同书**也判成重复，
            // 而删掉的是应用私有目录里的**离线副本** —— 原来源不在线时就是永久丢失。
            // 所以逐个组让用户勾选，且**只默认勾选高置信度**（组内页数都接近）的组。
            val labels = groups.map { g ->
                val sure = Dedup.confidentDups(g).size
                val unsure = g.dups.size - sure
                val tail = if (unsure > 0) "（另有 $unsure 本页数差很多，不会删）" else ""
                "保留「${g.keep.title}」→ 删 $sure 本$tail"
            }.toTypedArray()
            // 默认勾选"至少有一本页数接近"的组；组内页数差很多的那些**不会被删**（见 deleteDuplicates）
            val checked = BooleanArray(groups.size) { Dedup.confidentDups(groups[it]).isNotEmpty() }
            fun detailText(): String =
                groups.take(10).joinToString("\n\n") { Dedup.describe(it) } +
                    if (groups.size > 10) "\n\n…还有 ${groups.size - 10} 组" else ""
            android.app.AlertDialog.Builder(this@LibraryActivity)
                .setTitle("发现 ${groups.size} 组重复（默认只勾选页数接近的）")
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("删除勾选的") { _, _ ->
                    val chosen = groups.filterIndexed { i, _ -> checked.getOrElse(i) { false } }
                    if (chosen.isEmpty()) {
                        Feedback.info(this@LibraryActivity, "没有勾选任何一组", 22)
                    } else {
                        deleteDuplicates(chosen)
                    }
                }
                .setNeutralButton("看详情") { _, _ ->
                    android.app.AlertDialog.Builder(this@LibraryActivity)
                        .setTitle("重复详情（页数差很多的多半是假重复）")
                        .setMessage(detailText())
                        .setPositiveButton("知道了", null)
                        .show()
                }
                .setNegativeButton("先留着", null)
                .show()
        }
    }

    private fun deleteDuplicates(groups: List<Dedup.Group>) {
        // ⚠ 只删**页数接近**的那些：首图指纹会把共用封面/扉页的不同书判成一对，
        // 而删掉的是应用私有目录里的离线副本 —— 原来源不在线时就是永久丢失。
        // 低置信度的留给用户自己去书架核对（我们用文案明确告知"不会删"）。
        val doomed = groups.flatMap { g -> Dedup.confidentDups(g).map { it.first } }
        if (doomed.isEmpty()) {
            Feedback.info(this, "这些组里没有把握确认的重复（页数差太多）", 26)
            return
        }
        val loader = Feedback.loading(this, "正在删除…")
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) {
                // 原来写的是 `runCatching { remove(...) }.isSuccess`。
                // `remove` 失败时是**静默返回**（不抛异常），所以 isSuccess **恒为 true**
                // → 弹窗里的「已删除 N 本重复」永远等于"打算删的数量"，即使一本都没删掉。
                // 现在 remove 返回 Boolean，直接用它计数。
                doomed.count { ComicCache.remove(this@LibraryActivity, it.id) }
            }
            loader.dismiss()
            mergeLibrary(scannedComics)
            applyFilter()
            Feedback.ok(this@LibraryActivity, "已删除 $n 本重复", 24)
        }
    }

    /** 写 ComicInfo.xml（给 Komga 之类的库管理工具读） */
    fun exportComicInfo(comic: Comic) {
        val loader = Feedback.loading(this, "正在写元数据…")
        lifecycleScope.launch {
            val where = withContext(Dispatchers.IO) {
                runCatching {
                    val e = ComicCache.list(this@LibraryActivity)
                        .firstOrNull { it.id == ComicCache.idOf(comic) } ?: return@runCatching null
                    ComicMeta.writeComicInfo(this@LibraryActivity, comic, ComicMeta.buildFor(this@LibraryActivity, e))
                }.getOrNull()
            }
            loader.dismiss()
            if (where == null) Feedback.err(this@LibraryActivity, "写不了：来源目录只读，且这本没有离线副本", 24)
            else Feedback.ok(this@LibraryActivity, "已写入 $where", 24)
        }
    }

    // ================= 下载队列（P1-⑪） =================

    /**
     * 全局下载队列：列出排队/进行/完成/失败的任务，支持取消、重试、清理。
     *
     * 用对话框而不是新页面：队列大多时候是「瞄一眼 + 偶尔点两下」，
     * 单独开一个页面反而增加导航成本。
     */
    fun showDownloadQueue() {
        val all = DownloadQueue.snapshot()
        if (all.isEmpty()) {
            Feedback.info(this, "队列是空的。在漫画详情页点「批量缓存」就能排进来", 26)
            return
        }
        //）：任务现在带**书架同口径的 key**，锁定态按 key 精确过滤；
        // 只有 key 缺失的任务（理论上不该再有）才退回"隐藏书名集合"兜底。
        val hidden = PrivateShelf.hiddenTitles(this)
        val tasks = all.filter { t ->
            if (t.comicKey.isNotEmpty()) !PrivateShelf.isHidden(this, t.comicKey)
            else t.bookTitle !in hidden
        }
        if (tasks.isEmpty()) {
            Feedback.info(this, "队列里的任务都属于私密书；解锁私密库后才能查看", 26)
            return
        }
        val labels = tasks.map { t ->
            val mark = when (t.state) {
                DownloadQueue.State.DONE -> "✓"
                DownloadQueue.State.FAILED -> "✗"
                DownloadQueue.State.RUNNING -> "↓"
                DownloadQueue.State.CANCELED -> "—"
                DownloadQueue.State.PAUSED -> "⏸"
                DownloadQueue.State.WAITING_FOR_WIFI -> "⏳"
                else -> "…"
            }
            "$mark ${DownloadQueue.failureBookTitle(t.bookTitle)} · ${DownloadQueue.failureChapterTitle(t.title)}\n     ${DownloadQueue.describe(t)}"
        }.toTypedArray()
        val hasActive = tasks.any { it.state == DownloadQueue.State.QUEUED || it.state == DownloadQueue.State.RUNNING }
        val hasPaused = tasks.any { it.state == DownloadQueue.State.PAUSED }

        android.app.AlertDialog.Builder(this)
            .setTitle("下载队列")
            .setItems(labels) { _, which ->
                val t = tasks[which]
                when (t.state) {
                    DownloadQueue.State.FAILED, DownloadQueue.State.CANCELED ->
                        android.app.AlertDialog.Builder(this)
                            .setTitle(DownloadQueue.failureChapterTitle(t.title))
                            .setMessage(DownloadQueue.describe(t))
                            .setPositiveButton("重试") { _, _ -> DownloadQueue.retry(t.id); showDownloadQueue() }
                            .setNeutralButton("移除") { _, _ -> DownloadQueue.remove(t.id); showDownloadQueue() }
                            .setNegativeButton("关闭", null).show()

                    DownloadQueue.State.QUEUED, DownloadQueue.State.RUNNING ->
                        android.app.AlertDialog.Builder(this)
                            .setTitle(DownloadQueue.failureChapterTitle(t.title))
                            .setMessage(DownloadQueue.describe(t))
                            .setPositiveButton(getString(R.string.dq_pause)) { _, _ -> DownloadQueue.pause(t.id); showDownloadQueue() }
                            .setNeutralButton("取消这个") { _, _ -> DownloadQueue.cancel(t.id); showDownloadQueue() }
                            .setNegativeButton("返回", null).show()

                    DownloadQueue.State.PAUSED ->
                        android.app.AlertDialog.Builder(this)
                            .setTitle(DownloadQueue.failureChapterTitle(t.title))
                            .setMessage(getString(R.string.dq_paused_tip))
                            .setPositiveButton(getString(R.string.dq_resume)) { _, _ -> DownloadQueue.resume(t.id); showDownloadQueue() }
                            .setNeutralButton("取消这个") { _, _ -> DownloadQueue.cancel(t.id); showDownloadQueue() }
                            .setNegativeButton("返回", null).show()

                    DownloadQueue.State.WAITING_FOR_WIFI ->
                        android.app.AlertDialog.Builder(this)
                            .setTitle(DownloadQueue.failureChapterTitle(t.title))
                            .setMessage(getString(R.string.dq_wifi_only_hint))
                            .setPositiveButton(getString(R.string.dq_check_now)) { _, _ ->
                                DownloadQueue.onNetworkChanged(); showDownloadQueue()
                            }
                            .setNeutralButton("取消这个") { _, _ -> DownloadQueue.cancel(t.id); showDownloadQueue() }
                            .setNegativeButton("返回", null).show()

                    else -> Feedback.info(this, "${DownloadQueue.failureChapterTitle(t.title)}：${DownloadQueue.describe(t)}", 20)
                }
            }
            .setPositiveButton("清理已完成") { _, _ ->
                DownloadQueue.clearFinished(); showDownloadQueue()
            }
            .setNeutralButton(
                if (hasActive || hasPaused) getString(if (hasActive) R.string.dq_pause_all else R.string.dq_resume_all) else "关闭",
                { _, _ ->
                    if (hasActive) DownloadQueue.pauseAll() else DownloadQueue.resumeAll()
                    showDownloadQueue()
                },
            )
            .setNegativeButton(getString(R.string.dq_more)) { _, _ -> showDownloadQueueMore() }
            .show()
    }

    /** 下载队列的「更多」子菜单：批量取消 / 仅 Wi-Fi / 并发 / 限速 / 代理（A-01 / A-03 / A-04 / B-01）。 */
    private fun showDownloadQueueMore() {
        val wifiOnly = Prefs.downloadWifiOnly(this)
        val conc = Prefs.downloadConcurrency(this)
        val limitKib = Prefs.downloadLimitKib(this)
        val limitLabel = if (limitKib <= 0) getString(R.string.limit_none)
        else com.dsh.comic.source.DownloadTuning.formatMibPerSec(limitKib) + " MiB/s"
        val proxyLabel = if (Prefs.proxyMode(this) == "http" && Prefs.proxyHost(this).isNotEmpty()) {
            "${Prefs.proxyHost(this)}:${Prefs.proxyPort(this)}"
        } else {
            getString(R.string.proxy_direct)
        }
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        val failedCount = DownloadQueue.counts()[DownloadQueue.State.FAILED.ordinal]
        if (failedCount > 0) {
            labels.add("重试全部失败（$failedCount）")
            actions.add {
                val n = DownloadQueue.retryFailed()
                Feedback.ok(this@LibraryActivity, "已重新排队 $n 项失败任务", 20)
                showDownloadQueue()
            }
        }
        labels.add(getString(R.string.dq_cancel_all))
        actions.add { DownloadQueue.cancelAll(); showDownloadQueue() }
        labels.add(getString(if (wifiOnly) R.string.dq_wifi_only_on else R.string.dq_wifi_only_off))
        actions.add {
            Prefs.setDownloadWifiOnly(this, !wifiOnly)
            DownloadQueue.onNetworkChanged()
            showDownloadQueue()
        }
        labels.add(getString(R.string.dq_concurrency, conc))
        actions.add { showDownloadConcurrencyDialog() }
        labels.add(getString(R.string.dq_limit, limitLabel))
        actions.add { showDownloadLimitDialog() }
        labels.add(getString(R.string.dq_proxy, proxyLabel))
        actions.add { showProxyDialog() }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.dq_more)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 下载并发度选择（1–10，跨源并行上限；同源仍串行）。 */
    private fun showDownloadConcurrencyDialog() {
        val cur = Prefs.downloadConcurrency(this)
        val labels = Array(10) { (it + 1).toString() }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.dq_concurrency_title)
            .setSingleChoiceItems(labels, cur - 1) { d, which ->
                Prefs.setDownloadConcurrency(this, which + 1)
                DownloadQueue.onNetworkChanged()
                d.dismiss()
                showDownloadQueue()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 总带宽限速输入（MiB/s，空 / 0 = 不限；非法输入保留旧值）。 */
    private fun showDownloadLimitDialog() {
        val cur = Prefs.downloadLimitKib(this)
        val et = android.widget.EditText(this).apply {
            setText(if (cur <= 0) "" else com.dsh.comic.source.DownloadTuning.formatMibPerSec(cur))
            hint = getString(R.string.dq_limit_hint)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setPadding(48, 24, 48, 24)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.dq_limit_title)
            .setMessage(R.string.dq_limit_hint)
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val kib = com.dsh.comic.source.DownloadTuning.parseLimitKib(et.text?.toString().orEmpty())
                if (kib == null) {
                    Feedback.info(this, getString(R.string.dq_limit_invalid), 20)
                } else {
                    Prefs.setDownloadLimitKib(this, kib)
                    DownloadQueue.onNetworkChanged()
                }
                showDownloadQueue()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** HTTP 代理设置：地址 host:port、绕过列表、可选用户名/密码（密码加密存储）。 */
    private fun showProxyDialog() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val hostEt = android.widget.EditText(this).apply {
            setText(if (Prefs.proxyMode(this@LibraryActivity) == "http" && Prefs.proxyHost(this@LibraryActivity).isNotEmpty())
                "${Prefs.proxyHost(this@LibraryActivity)}:${Prefs.proxyPort(this@LibraryActivity)}" else "")
            hint = getString(R.string.proxy_hint_host)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val bypassEt = android.widget.EditText(this).apply {
            setText(Prefs.proxyBypass(this@LibraryActivity))
            hint = getString(R.string.proxy_hint_bypass)
        }
        val userEt = android.widget.EditText(this).apply {
            setText(Prefs.proxyUser(this@LibraryActivity))
            hint = getString(R.string.proxy_hint_user)
        }
        val passEt = android.widget.EditText(this).apply {
            setText(Prefs.proxyPass(this@LibraryActivity))
            hint = getString(R.string.proxy_hint_pass)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(hostEt)
            addView(bypassEt)
            addView(userEt)
            addView(passEt)
        }
        val intro = if (com.dsh.comic.source.ProxyConfig.unsupportedHint) getString(R.string.proxy_unsupported) else getString(R.string.proxy_tip)
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.dq_proxy_title)
            .setMessage(intro)
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                val raw = hostEt.text?.toString().orEmpty().trim()
                if (raw.isEmpty()) {
                    Prefs.setProxyMode(this, "direct")
                    Prefs.setProxyHost(this, "")
                    Prefs.setProxyPort(this, 0)
                } else {
                    val hp = com.dsh.comic.source.ProxyConfig.parseHostPort(raw)
                    if (hp == null) {
                        Feedback.info(this, getString(R.string.dq_proxy_invalid), 20)
                        return@setPositiveButton
                    }
                    Prefs.setProxyMode(this, "http")
                    Prefs.setProxyHost(this, hp.first)
                    Prefs.setProxyPort(this, hp.second)
                }
                Prefs.setProxyBypass(this, bypassEt.text?.toString().orEmpty())
                Prefs.setProxyUser(this, userEt.text?.toString().orEmpty())
                Prefs.setProxyPass(this, passEt.text?.toString().orEmpty())
                com.dsh.comic.source.ProxyConfig.refresh(this)
                DownloadQueue.onNetworkChanged()
                showDownloadQueue()
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /**
     * 切换书架标签（全部/最近/未读/私密）。
     *
     * [quiet] = 只摆正标签的选中态、**不重新过滤书架**。给「调用方紧接着就会自己
     * 用新数据调一次 `applyFilter`」的场景用 —— 否则那一次过滤的结果会被立刻覆盖，
     * 白算一遍全库（冷启动时这条路径会连撞两次，见 `onCreate` 里的注释）。
     */
    private fun setShelfTab(t: Int, quiet: Boolean = false) {
        shelfTab = t
        // R75 / E-01：标签选择独立持久化（重启后回到上次看的标签）
        Prefs.setShelfTab(this, t)
        val texts = intArrayOf(R.id.tab_all_text, R.id.tab_recent_text, R.id.tab_unread_text, R.id.tab_private_text)
        val inds = intArrayOf(R.id.ind_all, R.id.ind_recent, R.id.ind_unread, R.id.ind_private)
        for (i in texts.indices) {
            // 颜色必须走资源，否则暗黑模式下选中项会变成"深色文字压深色背景"
            findViewById<TextView>(texts[i]).setTextColor(
                androidx.core.content.ContextCompat.getColor(
                    this, if (i == t) R.color.accent_deep else R.color.text_value
                )
            )
            findViewById<View>(inds[i]).visibility = if (i == t) View.VISIBLE else View.INVISIBLE
        }
        // 「有更新」没有自己的文字 tab（标签行 360dp 屏已被 4 tab + 3 图标占满），
        // 选中态由合集行尾的「🌐 N 本有新章」chip 高亮表示 —— 切换后要重建那一行。
        if (!quiet) runCatching { rebuildCollectionRow() }
        if (t == FILTER_UPDATED) kickOnlineRefreshIfDue()
        if (!quiet) applyFilter()
    }

    /**
     * R75 / E-01 最小刷新策略：切到「有更新」筛选时，若在线书检查开着、且距上次检查已满间隔
     * （`online_update_interval_hours`），静默入队一次 OneTimeWork（无提示、不阻塞）。
     * 判定见 [ShelfUpdates.shouldKickRefresh]；入队失败静默忽略（不影响筛选展示）。
     */
    private fun kickOnlineRefreshIfDue() {
        runCatching {
            val items = OnlineBooks.list(this)
            val due = ShelfUpdates.shouldKickRefresh(
                lastCheckAt = ShelfUpdates.latestCheckAt(items),
                now = System.currentTimeMillis(),
                intervalHours = Prefs.onlineUpdateIntervalHours(this),
                enabled = Prefs.onlineUpdateEnabled(this),
            )
            if (due) {
                val req = androidx.work.OneTimeWorkRequest.Builder(OnlineUpdateWorker::class.java).build()
                androidx.work.WorkManager.getInstance(this).enqueue(req)
            }
        }
    }

    /** 排序：给个弹窗选，别再用「点一下换一种」那种猜谜式交互 */
    private fun showSortDialog() {
        val labels = arrayOf("名称 ↑", "名称 ↓", "最近阅读", "文件大小", "加入时间", "未读优先")
        val modes = intArrayOf(
            Prefs.SORT_NAME_ASC, Prefs.SORT_NAME_DESC, Prefs.SORT_RECENT, Prefs.SORT_SIZE,
            Prefs.SORT_ADDED, Prefs.SORT_UNREAD
        )
        val cur = Prefs.sortMode(this).coerceIn(0, modes.size - 1)
        val curIdx = modes.indexOf(cur).coerceAtLeast(0)
        val accentSoft = androidx.core.content.ContextCompat.getColor(this, R.color.accent_soft)
        val accentDeep = androidx.core.content.ContextCompat.getColor(this, R.color.accent_deep)
        val titleColor = androidx.core.content.ContextCompat.getColor(this, R.color.text_title)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(SettingsVisualSpec.SORT_ROOT_H_PAD_DP), dp(SettingsVisualSpec.SORT_ROOT_TOP_PAD_DP),
                dp(SettingsVisualSpec.SORT_ROOT_H_PAD_DP), dp(SettingsVisualSpec.SORT_ROOT_BOTTOM_PAD_DP),
            )
        }

        // R125：排序选项由裸 simple_list_item_single_choice 改为 16dp 圆角分组卡 +
        // 选中浅珊瑚高亮行（accent_soft 底 + accent_deep 加粗 ✓），相邻选中色带之间不画分隔线。
        val optionCard = UiKit.cardGroupContainer(
            this, marginHDp = 0, bottomMarginDp = SettingsVisualSpec.SORT_CARD_GAP_DP
        )
        labels.forEachIndexed { index, label ->
            val selected = index == curIdx
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = dp(SettingsVisualSpec.SORT_OPTION_MIN_H_DP)
                setPadding(
                    dp(SettingsVisualSpec.SORT_OPTION_H_PAD_DP), dp(SettingsVisualSpec.SORT_OPTION_V_PAD_DP),
                    dp(SettingsVisualSpec.SORT_OPTION_H_PAD_DP), dp(SettingsVisualSpec.SORT_OPTION_V_PAD_DP),
                )
            }
            UiKit.styleCardRow(row)
            if (selected) row.setBackgroundColor(accentSoft)
            row.isSelected = selected
            row.contentDescription = SettingsVisualSpec.sortOptionContentDescription(label, selected)
            row.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(if (selected) accentDeep else titleColor)
                if (selected) setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            if (selected) {
                row.addView(TextView(this).apply {
                    text = "✓"
                    textSize = 16f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(accentDeep)
                    setPadding(dp(8), 0, 0, 0)
                    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            }
            row.setOnClickListener {
                Prefs.setSortMode(this@LibraryActivity, modes[index])
                applyFilter()
                sortDialog?.dismiss()
            }
            Feedback.pressEffect(row)
            optionCard.addView(row)
            if (index < labels.lastIndex &&
                SettingsVisualSpec.showSortDivider(selected, index + 1 == curIdx)
            ) {
                UiKit.addCardDivider(optionCard)
            }
        }
        box.addView(optionCard)

        // 底部偏好与列数合成第二张圆角分组卡：自动置顶改标准开关副标题行，每行本数改右侧值胶囊。
        val prefCard = UiKit.cardGroupContainer(this, marginHDp = 0, bottomMarginDp = 0)
        val pinRow = UiKit.rowSwitchSub(
            this, R.drawable.ic_recent, "最近阅读自动置顶", "72 小时内看过的书排在前面",
            Prefs.autoPinRecent(this),
        ) { v ->
            Prefs.setAutoPinRecent(this@LibraryActivity, v)
            applyFilter()
        }.first
        UiKit.styleCardRow(pinRow)
        prefCard.addView(pinRow)
        UiKit.addCardDivider(prefCard)

        // 每行本数：沿用原瀑布流 / 列数切换口径（cycleSpan 内会同步书架 subtitle），整行可点。
        val spanText = {
            SettingsVisualSpec.spanSummaryText(Prefs.waterfall(this), Prefs.spanCount(this))
        }
        val spanRow = LinearLayout(this)
        spanRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = resources.getDimensionPixelSize(R.dimen.row_height)
            setPadding(dp(SettingsVisualSpec.ROW_START_PAD_DP), dp(8), dp(14), dp(8))
        }
        UiKit.styleCardRow(spanRow)
        spanRow.addView(TextView(this).apply {
            text = "每行本数"
            textSize = 16f
            setTextColor(titleColor)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        val spanValue = TextView(this).apply {
            text = spanText()
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            minimumHeight = dp(SettingsVisualSpec.SORT_VALUE_PILL_MIN_H_DP)
            setTextColor(accentDeep)
            setPadding(
                dp(SettingsVisualSpec.SORT_VALUE_PILL_H_PAD_DP), dp(SettingsVisualSpec.SORT_VALUE_PILL_V_PAD_DP),
                dp(SettingsVisualSpec.SORT_VALUE_PILL_H_PAD_DP), dp(SettingsVisualSpec.SORT_VALUE_PILL_V_PAD_DP),
            )
            background = androidx.core.content.ContextCompat.getDrawable(
                this@LibraryActivity, R.drawable.bg_chip_on
            )
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(SettingsVisualSpec.SORT_VALUE_PILL_MARGIN_START_DP) }
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        spanRow.addView(spanValue)
        spanRow.contentDescription = LibraryA11y.rowDescription("每行本数", spanValue.text.toString())
        spanRow.setOnClickListener {
            cycleSpan()
            spanValue.text = spanText()
            spanRow.contentDescription = LibraryA11y.rowDescription("每行本数", spanValue.text.toString())
        }
        Feedback.pressEffect(spanRow)
        prefCard.addView(spanRow)
        box.addView(prefCard)

        sortDialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("排序")
            .setView(box)
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 当前排序对话框（点了排序项后要关掉它） */
    private var sortDialog: androidx.appcompat.app.AlertDialog? = null

    /** 「最近看过自动置顶」的时间窗：72 小时。刻意定死（再加一层窗口设置=选择过载） */
    private val AUTO_PIN_WINDOW_MS = 72L * 3600_000

    private fun cycleSpan() {
        // 瀑布流开启时列数固定 2；此时点「列数切换」先退出瀑布流，
        // 否则副标题会显示「每行 3 本」而实际仍是 2 列。
        if (Prefs.waterfall(this)) {
            Prefs.setWaterfall(this, false)
            applySpan()
            subtitle.text = "每行 ${Prefs.spanCount(this)} 本"
            return
        }
        val next = if (Prefs.spanCount(this) == 3) 2 else 3
        Prefs.setSpanCount(this, next)
        applySpan()
        subtitle.text = "每行 $next 本"
    }

    /**
     * 防抖版 [applyFilter]：只给搜索输入用。
     *
     * 连打时后一次会 `cancel` 掉前一次 —— 协程还没执行到 `applyFilter` 就被取消，
     * 等于一次输入只算最后那一下。停止输入 120ms 后必定执行一次（不会漏刷新）。
     */
    private fun applyFilterDebounced() {
        searchFilterJob?.cancel()
        searchFilterJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(SEARCH_DEBOUNCE_MS)
            applyFilter()
        }
    }

    private fun applyFilter() {
        val sort = Prefs.sortMode(this)
        val q = searchQuery.trim()
        // 查询解析只做一次：过滤循环里每本都 parse 的话，"字 幕" 这种查询会被重复拆几百遍
        val spec = ShelfSearch.parse(q)
        // 元数据快照只取一次。
        // `ShelfMeta.get/isPrivate` 每次调用都会走 `all`，而 `all` 靠
        // (mtime,size) 校验缓存 —— **一次 3 个 stat**。原来过滤循环里每本调 1~2 次、
        // 报数时又遍历一遍全库，500 本的书架一次 applyFilter 要打约 1500 次 stat。
        // 这里取一份快照给「过滤 + 排序 + 报数」共用，stat 降到 3 次。
        // （快照只在本次调用内有效，不跨帧持有 —— 所以不存在"改了元数据书架不刷新"。）
        val metaMap = ShelfMeta.all(this)
        // R75 / E-01：「有更新」键集合（在线登记册里有新章的书的缓存章条目键）。
        // 与 entryAuthorByKey 共用同一次 ComicCache.list 快照（上面那句），不额外读盘。
        val cacheEntries = ComicCache.list(this)
        // 索引条目作者兜底：ShelfMeta 没回填作者时，搜索仍能按 ComicInfo 落在索引里的作者命中。
        val entryAuthorByKey = cacheEntries
            .associateBy({ ComicCache.keyOfEntry(it) }, { it.author })
        val updatedKeys: Set<String> = runCatching {
            ShelfUpdates.updatedKeys(
                OnlineBooks.list(this),
                cacheEntries.map {
                    ShelfUpdates.EntryRef(it.originUri, it.bookTitle, it.title, ComicCache.keyOfEntry(it))
                },
            )
        }.getOrDefault(emptySet())
        val unlocked = PrivateShelfLock.isUnlocked()
        // 两个高频键（最近打开时间、读到第几页）**一次读完**，
        // 每本各 1 次 SP 读，之后全是内存查表。共用方有五处：
        // ① 「最近」/「未读」标签的过滤；② 排序比较器（n·log₂n 次比较，500 本约 4500 次）；
        // ③ 「最近看过自动置顶」的判定；④ 阅读阶段（`stageOf`）；
        // ⑤ 「继续阅读」横幅的挑选（它本来就要扫一遍全库）。
        // 原来这五处各读各的，其中 ②④ 一直漏在缓存外面 ——
        // 500 本的书架一次 applyFilter 要读 2000+ 次 SharedPreferences。
        val openedAtCache = HashMap<String, Long>(all.size * 2)
        val lastPageCache = HashMap<String, Int>(all.size * 2)
        for (c in all) {
            openedAtCache[c.key] = Prefs.openedAt(this, c.key)
            lastPageCache[c.key] = Prefs.lastPage(this, c.key)
        }
        val openedAt: (String) -> Long = { openedAtCache[it] ?: 0L }
        val lastPageOf: (String) -> Int = { lastPageCache[it] ?: 0 }
        // 锁定态下"可见书数"要排除私密项；用同一份快照算，别再去遍历第二遍
        val totalVisible =
            if (unlocked) all.size
            else all.count { metaMap[it.key]?.privateBook != true }
        val filtered = all.filter { c ->
            val meta = metaMap[c.key]
            // 锁住时在进入搜索/合集/最近/未读条件前先排除私密项，确保标题、命中数和排序都不泄露。
            if (!unlocked && meta?.privateBook == true) return@filter false
            // 标签/合集筛选（先过一遍，避免后面排序白算）
            if (shelfCollection.isNotEmpty() && meta?.collection != shelfCollection) {
                return@filter false
            }
            // 关键词：书名 / 显示标题 / 作者（ShelfMeta 优先，缺省兜底索引作者）/ 标签 / 合集名
            if (!spec.isEmpty && !matches(c, spec, entryAuthorByKey[c.key].orEmpty())) return@filter false
            // 标签：唯一口径走 ShelfUpdates.tabHit（「未读」与「有更新」取并集，R75 / E-01）
            ShelfUpdates.tabHit(
                tab = shelfTab,
                opened = openedAt(c.key) > 0,
                unread = lastPageOf(c.key) == 0,
                isPrivate = meta?.privateBook == true,
                updated = c.key in updatedKeys,
            )
        }
        // 排序键原来靠 getOrPut 懒加载，只覆盖"真正比较到"的书，
        // 现在改成上面那次预读，比较器里全是内存查表。
        // 「继续阅读」候选：全库最近打开、且当前可显示的一本。
        // 元数据用上面的快照（0 次 stat）、时间戳用上面的缓存（0 次 SP 读），一次遍历。
        // ⚠ 必须用**全库** `all` 而不是 `filtered`：搜索时横幅仍要显示上次读到哪，
        // 换成筛选结果会突然跳成"搜索命中的那本"。
        val continueComic = ContinueRead.pick(
            all,
            hidden = { c -> !unlocked && metaMap[c.key]?.privateBook == true },
            openedAt = { c -> openedAt(c.key) },
        )
        // 首见同样是逐 key 查询（ShelfMeta 有 mtime 缓存，这里再缓存一层引用）
        val firstSeenMap = ShelfMeta.firstSeen(this)
        val addedAt: (String) -> Long = { k -> firstSeenMap[k] ?: 0L }
        // 阅读阶段也走 lastPageCache。
        // 比较器会被调用 n·log₂n 次（500 本 ≈ 4500 次），原来每次比较都
        // `Prefs.lastPage` 一次 —— 上面那句"缓存后每本只读一次"其实**不成立**，
        // progress 这个键一直漏在外面。
        val stageCache = HashMap<String, Int>()
        val stageOf: (Comic) -> Int = { c ->
            stageCache.getOrPut(c.key) {
                val last = lastPageOf(c.key)
                when {
                    ReadProgress.isFinished(last, c.pageCount) -> 2
                    last > 0 -> 1
                    else -> 0
                }
            }
        }
        // ★ 「最近看过自动置顶」的两个输入必须提到排序外，原因有两个：
        // ① `Prefs.autoPinRecent` 是 SharedPreferences 读，原来每次比较读一次；
        // ② `System.currentTimeMillis` 原来每次比较都取一次 —— 排序过程中时间在走，
        // 正好卡在窗口边界的那本书可能"前半段算窗口内、后半段算窗口外"，
        // 比较器于是**不满足传递性**，TimSort 有概率直接抛
        // `IllegalArgumentException: Comparison method violates its general contract!`。
        // 提到外面同时解决"慢"和"可能崩"（窗口 72 小时，撞上的概率极低但确实存在）。
        val autoPin = Prefs.autoPinRecent(this)
        val pinCutoff = System.currentTimeMillis() - AUTO_PIN_WINDOW_MS
        val list = filtered.sortedWith(
            ShelfSort.comparator(
                mode = sort,
                title = { it.title },
                size = { it.sizeBytes },
                key = { it.key },
                openedAt = openedAt,
                addedAt = addedAt,
                progress = stageOf,
                pinned = { c -> metaMap[c.key]?.pinned == true },
                recentTop = { c -> autoPin && openedAt(c.key) >= pinCutoff },
            )
        )
        visibleList = list
        adapter.submit(list)
        if (::batch.isInitialized && batch.selectMode) batch.syncFilterView()
        showEmpty(list.isEmpty())
        if (list.isNotEmpty()) {
            // 合集筛选时标题要显示合集名，否则用户看到「全部 1 本」会以为书丢了
            val label = when {
                shelfCollection.isNotEmpty() -> shelfCollection
                else -> ShelfUpdates.tabLabel(shelfTab)
            }
            subtitle.text = "$label ${list.size} 本 / 共 $totalVisible 本"
            if (q.isNotEmpty()) subtitle.text = "${subtitle.text} · 搜「$q」"
        } else if (totalVisible > 0) {
            // 书架里可见的书存在，只是当前筛选没命中；私密书数量不参与此判断。
            subtitle.text = ""
            renderEmptyFiltered()
        } else {
            renderEmpty(if (Prefs.treeUri(this) == null) EmptyKind.NO_FOLDER else EmptyKind.NOT_FOUND)
        }
        updateContinueHint(continueComic)
    }

    /** 筛选后为空：说清是哪些条件没命中，并给一个真正清掉全部筛选的出口（R116）。 */
    private fun renderEmptyFiltered() {
        val state = ShelfFilterEmpty.filteredCopy(shelfTab, searchQuery, shelfCollection)
        if (empty.childCount > 0 && empty.getTag(R.id.empty) == state.renderKey) return
        empty.removeAllViews()
        empty.setTag(R.id.empty, state.renderKey)
        val card = UiKit.stateCard(
            this, R.drawable.ic_shelf, state.title,
            state.subtitle,
            state.actionLabel, R.drawable.ic_shelf
        ) { clearShelfFilters() }
        empty.addView(card)
        Feedback.swapIn(card)
    }

    /** 一键清除搜索词、合集筛选与标签筛选，回到「全部」（R116）。 */
    private fun clearShelfFilters() {
        val target = ShelfFilterEmpty.resetTarget()
        val box = findViewById<android.widget.EditText>(R.id.shelf_search)
        val clear = findViewById<android.widget.ImageButton>(R.id.shelf_search_clear)
        box.setText(target.query)
        searchFilterJob?.cancel()
        searchQuery = target.query
        clear.visibility = View.GONE
        shelfCollection = target.collection
        Feedback.hideKeyboard(this)
        setShelfTab(target.tab)
    }

    // ================= 继续阅读 =================

    /**
     * 全库最近打开的一本（锁定时跳过私密书）。
     *
     * ⚠ 每调一次都会走 `ShelfMeta.all` 的 `(mtime, size)` 校验，**不要放进循环或按键路径**。
     * 书架筛选那条热路径请用 [ContinueRead.pick] 配合已经算好的快照（见 [applyFilter]）；
     * 这里只服务两个低频入口：点「继续阅读」、以及外部主动刷新头图。
     */
    private fun lastRead(): Comic? {
        val metaMap = ShelfMeta.all(this)
        val unlocked = PrivateShelfLock.isUnlocked()
        return ContinueRead.pick(
            all,
            hidden = { c -> !unlocked && metaMap[c.key]?.privateBook == true },
            openedAt = { c -> Prefs.openedAt(this, c.key) },
        )
    }

    /**
     * 渲染「继续阅读」横幅。
     *
     * @param c0 候选（[ContinueRead.pick] 的结果）；null = 没有可显示的阅读记录。
     * 候选改由调用方传入。原来这里自己调 `lastRead`，
     * 而 `applyFilter` 每敲一个字、每切一次标签都会走到这里 ——
     * 等于每次都在主线程上扫一遍全库（500 本 ≈ 1500 次 stat + 1000 次 SP 读）。
     */
    private fun updateContinueHint(c0: Comic?) {
        val placeholder = findViewById<View>(R.id.header_placeholder)
        val c = if (Prefs.showHeaderCover(this)) c0 else null
        if (c == null || tab != TAB_SHELF) {
            continueRow.visibility = View.GONE
            // 书架为空时整块隐藏头图占位。
            // 原来这里会写「选一个漫画文件夹，或导入漫画」，而下面空状态卡片
            // 已经写着「选一个装着漫画的文件夹就能开始了」—— 同一句话说两遍。
            // 头图里那个 30sp 的 app_name 也一并删了（见 activity_library.xml）。
            val noBooks = all.isEmpty()
            placeholder.visibility = if (noBooks) View.GONE else View.VISIBLE
            findViewById<TextView>(R.id.header_hint).text = "点一本书开始读，这里会显示上次看到哪"
            // 没有"继续阅读"时把头图**收短**：头图高度按"里面放没放东西"分三档，
            // 具体数值见 [ShelfHeaderPolicy]（有记录 / 有书无记录 / 空书架）。
            // 原来的 250dp 头图 + 标签行 + 搜索框会把首屏封面挤到一行多；收口档位后
            // 给首屏两行封面让出空间。
            setHeaderHeight(ShelfHeaderPolicy.headerHeightDp(hasRecord = false, hasBooks = !noBooks))
            return
        }
        continueRow.visibility = View.VISIBLE
        placeholder.visibility = View.GONE
        setHeaderHeight(ShelfHeaderPolicy.HEIGHT_WITH_RECORD)

        findViewById<TextView>(R.id.continue_hint).text = c.title
        // `lastPage` 只读一次。原来这里读了两次（页码文案 + 进度百分比），
        // 每次都是一次 SP 读 + 一次键名拼接，而这段代码每次按键都会重跑。
        val lastPage = Prefs.lastPage(this, c.key)
        // 页码 + 百分比合并成一行（UI P1 / v0.13.462）：百分比与卡片细进度条同源
        // （ShelfCardProgress.percent），第一页读完不会再显示「进度 0%」。
        findViewById<TextView>(R.id.continue_page).text =
            ContinueCopy.progressLine(lastPage + 1, c.pageCount)

        // 阅读日期降为副行（12sp 弱化色），不再和「进度 xx%」胶囊混排
        val at = Prefs.openedAt(this, c.key)
        findViewById<TextView>(R.id.continue_date).text = if (at > 0)
            getString(R.string.shelf_continue_date, headerDateFmt.format(java.util.Date(at)))
        else ""

        // 整幅封面铺满
        val iv = findViewById<ImageView>(R.id.continue_cover)
        iv.tag = c.key
        // 尺寸档必须与下面 load 的 480 一致（内存键 = "key@sizePx"）。
        val cached = CoverLoader.cached(c.key, CoverLoader.BANNER_COVER_SIZE)
        if (cached != null) {
            iv.setImageBitmap(cached)
        } else {
            iv.setImageDrawable(null)
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching { CoverLoader.load(this@LibraryActivity, c, CoverLoader.BANNER_COVER_SIZE) }.getOrNull()
                }
                if (iv.tag == c.key && bmp != null) iv.setImageBitmap(bmp)
            }
        }
    }

    private fun continueReading() {
        val c = lastRead()
        if (c == null) { flash(getString(R.string.shelf_no_history_hint)); return }
        openReader(c)
    }

    /**
     * 打开阅读器：书架、继续阅读、缓存页共用这一条路径。
     *
     * 为什么不是 private：缓存页（`Pages.buildCache`）也要能"点一本就读"，
     * 而它必须走**同一个**入口 —— 打开时间 `openedAt` 的写入、Intent 三个 extra
     * 的约定都在这里，复制一份到 Pages 里迟早会漂。
     */
    internal fun openReader(comic: Comic) {
        Prefs.setOpenedAt(this, comic.key, System.currentTimeMillis())
        startActivity(Intent(this, ReaderActivity::class.java).apply {
            putExtra(ReaderActivity.EXTRA_URI, comic.uri.toString())
            putExtra(ReaderActivity.EXTRA_TITLE, comic.title)
            putExtra(ReaderActivity.EXTRA_KIND, comic.kind.name)
        })
    }
}

/**
 * 底部导航装配模型（纯逻辑，可单测）。
 *
 * 四个常驻页签（书架 / 发现 / 缓存 / 设置）按 [NavModel.Entry] 列表装配；第 5 项扩展槽
 * （小说）由 [EXTENSION_ENABLED] 控制是否纳入。后续加第 5 项时：打开开关 → 补 TAB 常量
 * 与页面容器即可，不需要再对齐 Activity 里四个平行 list 的下标。
 */
internal object NavModel {
    /** 扩展项（第 5 项「小说」）是否纳入装配。true = 布局里的 nav_novel_* 显示并参与高亮循环。 */
    const val EXTENSION_ENABLED = true

    data class Entry(
        val tab: Int,
        val itemId: Int,
        val textId: Int,
        val iconId: Int,
        val indicatorId: Int,
    )

    private val baseEntries: List<Entry> = listOf(
        Entry(
            LibraryActivity.TAB_SHELF,
            R.id.nav_shelf, R.id.nav_shelf_text, R.id.nav_shelf_icon, R.id.nav_shelf_ind,
        ),
        Entry(
            LibraryActivity.TAB_DISCOVER,
            R.id.nav_discover, R.id.nav_discover_text, R.id.nav_discover_icon, R.id.nav_discover_ind,
        ),
        Entry(
            LibraryActivity.TAB_CACHE,
            R.id.nav_cache, R.id.nav_cache_text, R.id.nav_cache_icon, R.id.nav_cache_ind,
        ),
        Entry(
            LibraryActivity.TAB_SETTINGS,
            R.id.nav_settings, R.id.nav_settings_text, R.id.nav_settings_icon, R.id.nav_settings_ind,
        ),
    )

    /** 预留的第 5 项扩展槽（id 见 view_bottom_nav.xml）；本轮不装配、不可见。 */
    val extensionEntry: Entry = Entry(
        tab = LibraryActivity.TAB_NOVEL,
        itemId = R.id.nav_novel_item,
        textId = R.id.nav_novel_text,
        iconId = R.id.nav_novel_icon,
        indicatorId = R.id.nav_novel_ind,
    )

    fun build(includeExtension: Boolean): List<Entry> =
        if (includeExtension) baseEntries + extensionEntry else baseEntries
}

/**
 * 书架头图高度 / 顶部 inset 策略（纯逻辑，可单测）。
 *
 * 三档高度（dp）：有继续阅读记录 / 有书但无记录 / 空书架。原实现为 250 / 168 / 124，
 * 头图 + 标签行 + 搜索框把首屏封面挤到一行多；本轮收口到下面三档，给首屏两行封面让出空间。
 * 数值若继续调整，只改这里的常量。
 */
internal object ShelfHeaderPolicy {
    const val HEIGHT_WITH_RECORD = 188
    const val HEIGHT_BOOKS_ONLY = 120
    const val HEIGHT_EMPTY = 96

    fun headerHeightDp(hasRecord: Boolean, hasBooks: Boolean): Int = when {
        hasRecord -> HEIGHT_WITH_RECORD
        hasBooks -> HEIGHT_BOOKS_ONLY
        else -> HEIGHT_EMPTY
    }

    /**
     * 状态栏 inset（px）换算成 dp 顶部内边距；inset 非正或密度非法时返回 0（不凭空留白）。
     */
    fun topPaddingDp(statusBarInsetPx: Int, density: Float): Int =
        if (statusBarInsetPx <= 0 || density <= 0f) 0
        else (statusBarInsetPx / density).toInt()
}

/**
 * 「继续阅读」横幅的文案口径（UI P1 / v0.13.462）。
 *
 * 纯函数、不碰视图，单测见 `ShelfCardStyleTest`。百分比复用
 * [ShelfCardProgress.percent]（以「已读页数 = last + 1」计），
 * 与书架卡片细进度条、角标页码保持同一口径。
 */
internal object ContinueCopy {

    /** 「上次读到 第 12 / 40 页 · 30%」；总页数未知（<=0）时只显示页码。 */
    fun progressLine(page: Int, total: Int): String {
        val p = page.coerceAtLeast(1)
        return if (total > 0) {
            "上次读到 第 $p / $total 页 · ${ShelfCardProgress.percent(p - 1, total)}%"
        } else {
            "上次读到 第 $p 页"
        }
    }
}
