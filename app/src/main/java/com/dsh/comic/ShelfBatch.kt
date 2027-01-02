package com.dsh.comic

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书架「多选 / 批量操作」子系统（从 LibraryActivity 拆出）。
 *
 * 来源（RSS 订阅）与漫画**共用同一条操作条**：进入哪种模式决定按钮标签与动作。
 * 这里只放批量的**状态与逻辑**，UI 控件由 Activity 注入，需要回读书架的
 * 部分（可见列表、合并、刷新）走 [Host] 回调，避免反向依赖整个 Activity。
 */
class ShelfBatch(
    private val ctx: Activity,
    private val scope: LifecycleCoroutineScope,
    private val host: Host
) {

    /** 由宿主（LibraryActivity）提供书架侧的只读数据与刷新动作 */
    interface Host {
        /** 当前书架筛选后可见的列表（全选用） */
        fun visibleComics(): List<Comic>
        /** 当前「发现」页可见来源的 url（来源模式全选用） */
        fun discoverUrls(): List<String>
        /** 以新的扫描结果重建书架（缓存/换源后要用） */
        fun mergeLibrary()
        fun applyFilter()
        fun rebuildDiscover()
        fun currentTab(): Int
        fun tabDiscover(): Int
        /** 把选中的书归入合集（漫画模式第 4 个按钮） */
        fun assignCollection(keys: Collection<String>)
        /** 刮削元数据（漫画模式第 5 个按钮） */
        fun scrapeComics(keys: Collection<String>)
        /** 漫画模式第 5 个按钮：更多（私密标记 / 刮削等） */
        fun moreComics(keys: Collection<String>)
        fun toastOk(msg: String)
        fun toastErr(msg: String)
        fun warn(msg: String)
        fun info(msg: String)
        fun startSwapPick()
    }

    // ---- 状态 ----
    var mode = MODE_NONE
        private set

    val selectMode: Boolean get() = mode != MODE_NONE
    val selected = HashSet<String>()          // 来源 url
    val selectedComics = HashSet<String>()    // Comic.key

    // ---- 注入的控件 ----
    lateinit var bar: View
        private set
    lateinit var countText: TextView
        private set
    private lateinit var btnA: MaterialButton
    private lateinit var btnB: MaterialButton
    private lateinit var btnC: MaterialButton
    private lateinit var btnD: MaterialButton
    private lateinit var btnE: MaterialButton
    private lateinit var btnAll: MaterialButton

    /** Activity 在 onCreate 里调一次，绑定操作条的 5 个按钮 */
    fun bindBar(
        bar: View, count: TextView, all: MaterialButton,
        a: MaterialButton, b: MaterialButton, c: MaterialButton, d: MaterialButton,
        e: MaterialButton, cancel: View
    ) {
        this.bar = bar
        this.countText = count
        btnAll = all
        all.setOnClickListener { toggleAllVisible() }
        all.setOnLongClickListener { invertVisible(); true }
        androidx.appcompat.widget.TooltipCompat.setTooltipText(all, "点按全选/取消全选，长按反选")
        cancel.setOnClickListener { exit() }
        btnA = a; btnB = b; btnC = c; btnD = d; btnE = e
    }

    // ================= 进入 / 退出 =================

    fun enterSource(url: String? = null) {
        val next = BatchState(mode, selected, selectedComics).enterSource(url)
        applyState(next)
        refreshUi()
    }

    fun enterComic(key: String? = null) {
        val next = BatchState(mode, selected, selectedComics).enterComic(key)
        applyState(next)
        refreshUi()
    }

    fun exit() {
        val wasComic = mode == MODE_COMIC
        applyState(BatchState(mode, selected, selectedComics).exit())
        refreshUi()
        // `refreshUi` 里判断的是 `mode == MODE_COMIC`，
        // 而这里 mode 已经被置成 NONE，于是那个分支不会走 —— 书架列表不重刷，
        // 封面上的「✓ 已选」角标**留在屏幕上**（操作条都消失了、角标还在）。
        // 点 ✕ / 按返回 / 批量动作完成后退出，全都会留下这个残影。
        // 退出后补一次列表刷新（来源模式由 refreshUi 里的 rebuildDiscover 负责）。
        if (wasComic) host.applyFilter()
    }

    /** 把纯状态结果同步回存活的两套选中集（外部仍持有同一 HashSet 引用）。 */
    private fun applyState(next: BatchState) {
        mode = next.mode
        selected.clear()
        selected.addAll(next.sourceUrls)
        selectedComics.clear()
        selectedComics.addAll(next.comicKeys)
    }

    fun toggleSource(url: String) {
        if (!selected.remove(url)) selected.add(url)
        refreshUi()
    }

    fun toggleComic(key: String) {
        if (!selectedComics.remove(key)) selectedComics.add(key)
        refreshUi()
    }

    private fun refreshUi() {
        bar.visibility = if (selectMode) View.VISIBLE else View.GONE
        syncSelectionLabels()
        configureBar()
        if (mode == MODE_COMIC) host.applyFilter()
        else if (host.currentTab() == host.tabDiscover()) host.rebuildDiscover()
    }

    /** 书架筛选变化时只同步计数与全选按钮文案，不触发列表重刷或改动作绑定。 */
    fun syncFilterView() {
        if (!selectMode || !::countText.isInitialized) return
        syncSelectionLabels()
    }

    private fun syncSelectionLabels() {
        val vis = currentVisibleKeys()
        val sel = currentSelectedSet()
        countText.text = ShelfSelection.countLabel(ShelfSelection.activeSelected(sel, vis).size)
        if (::btnAll.isInitialized) {
            btnAll.text = ShelfSelection.selectAllLabel(ShelfSelection.allVisibleSelected(sel, vis))
        }
    }

    private fun currentVisibleKeys(): List<String> = when (mode) {
        MODE_COMIC -> host.visibleComics().map { it.key }
        MODE_SOURCE -> host.discoverUrls()
        else -> emptyList()
    }

    private fun currentSelectedSet(): Set<String> = when (mode) {
        MODE_COMIC -> selectedComics
        MODE_SOURCE -> selected
        else -> emptySet()
    }

    private fun activeComicKeys(): Set<String> =
        ShelfSelection.activeSelected(selectedComics, host.visibleComics().map { it.key })

    private fun activeSourceUrls(): Set<String> =
        ShelfSelection.activeSelected(selected, host.discoverUrls())

    /** 同一条操作条，按当前模式换标签和动作 */
    private fun configureBar() {
        val comic = mode == MODE_COMIC
        // 漫画模式原来有 5 个动作（缓存/删缓存/换源/合集/更多），
        // 加上「全选」「取消」「已选 N」在 1080px 宽的机器上**装不下**：
        // 实测溢出约 240px —— 最后一项「更多」被挤成 92px（文字裁成「更」），
        // 「取消」整个被推出屏幕（多选模式下没有可见的取消入口）。
        // 把「合集」并进「更多」：那里本来就是「低频动作集中区」（原注释的原话），
        // 合集通常一本书只归一次，放菜单里多一次点击，换来操作条不再溢出。
        val labels = if (comic) arrayOf("缓存", "删缓存", "换源", "更多")
        else arrayOf("启用", "禁用", "锁定", "删除")
        val btns = listOf(btnA, btnB, btnC, btnD, btnE)
        for (i in btns.indices) {
            val has = i < labels.size
            btns[i].visibility = if (has) View.VISIBLE else View.GONE
            if (has) btns[i].text = labels[i]
        }
        if (comic) {
            btnA.setOnClickListener { batchCacheComics(true) }
            btnB.setOnClickListener { batchCacheComics(false) }
            btnC.setOnClickListener { batchSwapSource() }
            btnD.setOnClickListener { host.moreComics(activeComicKeys().toList()) }
            btnE.setOnClickListener { host.moreComics(activeComicKeys().toList()) }
        } else {
            btnA.setOnClickListener { batchSetEnabled(true) }
            btnB.setOnClickListener { batchSetEnabled(false) }
            btnC.setOnClickListener { batchToggleLock() }
            btnD.setOnClickListener { batchDelete() }
        }
    }

    /** 兼容入口：与点按「全选」一致，已全选当前可见项时切换为取消全选。 */
    fun selectAllVisible() = toggleAllVisible()

    /** 全选 / 取消全选切换：只动当前可见项，屏外已选项保留。 */
    fun toggleAllVisible() {
        if (!selectMode) return
        applyKeys(ShelfSelection.toggleAllVisible(currentSelectedSet(), currentVisibleKeys()))
        refreshUi()
    }

    /** 反选当前可见项（长按「全选」入口）；屏外已选项保留。 */
    fun invertVisible() {
        if (!selectMode) return
        applyKeys(ShelfSelection.invertVisible(currentSelectedSet(), currentVisibleKeys()))
        refreshUi()
    }

    private fun applyKeys(next: Set<String>) {
        if (mode == MODE_COMIC) {
            selectedComics.clear()
            selectedComics.addAll(next)
        } else if (mode == MODE_SOURCE) {
            selected.clear()
            selected.addAll(next)
        }
    }

    // - ----- ---- 来源模式 - ----- ----

    private fun batchSetEnabled(on: Boolean) {
        val targets = activeSourceUrls()
        if (targets.isEmpty()) { host.warn("还没选中任何来源"); return }
        val n = Prefs.setEnabled(ctx, targets.toList(), on)
        host.toastOk(if (on) "已批量启用 $n 个" else "已批量禁用 $n 个")
        exit()
    }

    private fun batchToggleLock() {
        val targets = activeSourceUrls()
        if (targets.isEmpty()) { host.warn("还没选中任何来源"); return }
        val list = Prefs.sources(ctx)
        val lockedNow = targets.count { u -> list.firstOrNull { it.url == u }?.locked == true }
        val target = lockedNow != targets.size      // 没全锁 -> 全锁；全锁 -> 解锁
        val n = Prefs.setLock(ctx, targets.toList(), target)
        host.toastOk(if (target) "已锁定 $n 个来源（批量删除会跳过）" else "已解锁 $n 个来源")
        exit()
    }

    private fun batchDelete() {
        val targets = activeSourceUrls()
        if (targets.isEmpty()) { host.warn("还没选中任何来源"); return }
        val locked = Prefs.lockedAmong(ctx, targets)
        val deletable = targets.size - locked
        if (deletable == 0) {
            host.warn("选中的 ${targets.size} 个来源都被锁定了，先解锁再删")
            return
        }
        val msg = buildString {
            append("确定删除选中的 $deletable 个来源吗？")
            if (locked > 0) append("\n\n有 $locked 个已锁定，会自动跳过。")
            append("\n内置源之后可用「恢复内置」找回。")
        }
        AlertDialog.Builder(ctx)
            .setTitle("批量删除")
            .setMessage(msg)
            .setPositiveButton("删除") { _, _ ->
                val n = Prefs.deleteSources(ctx, targets.toList())
                host.toastOk("已删除 $n 个来源" + if (locked > 0) "，跳过 $locked 个锁定的" else "")
                exit()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // - ----- ---- 漫画模式 - ----- ----

    private fun chosenComics(): List<Comic> = host.visibleComics().filter { it.key in selectedComics }

    private fun batchCacheComics(on: Boolean) {
        val chosen = chosenComics()
        if (chosen.isEmpty()) { host.warn("还没选中任何漫画"); return }
        if (!on) {
            val n = chosen.count { ComicCache.entryFor(ctx, it) != null }
            if (n == 0) { host.warn("选中的漫画都还没有离线副本"); return }
            AlertDialog.Builder(ctx)
                .setTitle("删除离线副本")
                .setMessage("确定删除这 $n 本的离线副本吗？\n原文件夹里的漫画不受影响；删掉后书上会保留收藏位。")
                .setPositiveButton("删除") { _, _ ->
                    var done = 0
                    chosen.forEach { c ->
                        ComicCache.entryFor(ctx, c)?.let {
                            ShelfGhosts.keepFromEntry(ctx, it)   // 收藏位：删缓存后书仍留书架
                            // v0.13.466：走 removeFor 而不是 remove(id) —— 扫描态书的标签/合集/置顶
                            // 存在副本 key 下，删副本后要搬回扫描 key（见 ComicCache.removeFor 的说明）；
                            // 直接 remove(id) 会让批量删副本比单本删多丢一份分组。
                            if (ComicCache.removeFor(ctx, ComicCache.toComic(ctx, it))) done++
                        }
                    }
                    host.toastOk("已删除 $done 个离线副本（书架保留收藏位）")
                    host.mergeLibrary(); host.applyFilter(); exit()
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        val loader = Feedback.loading(ctx, "正在缓存 0/${chosen.size}…")
        scope.launch {
            var ok = 0
            val failed = ArrayList<String>()
            for ((i, c) in chosen.withIndex()) {
                loader.setText("正在缓存 ${i + 1}/${chosen.size}：${c.title}")
                val e = withContext(Dispatchers.IO) {
                    runCatching { ComicCache.import(ctx, c) }.getOrNull()
                }
                if (e == null) failed.add(c.title) else ok++
            }
            loader.dismiss()
            when {
                ok > 0 && failed.isEmpty() -> host.toastOk("已缓存 $ok 本，离线可读")
                ok > 0 -> host.warn("已缓存 $ok 本，${failed.size} 本失败（文件可能已不可读）")
                else -> host.toastErr("缓存失败：文件可能已不可读或来源已断开")
            }
            host.mergeLibrary(); host.applyFilter(); exit()
        }
    }

    /**
     * 「换源」：漫画换了位置后，documentId 会变、进度就对不上了。
     * 这里让用户指定新位置，按**标题（文件名）**找同名漫画，
     * 把阅读进度双向合并过去，并把离线副本的关联也迁到新地址。
     */
    private fun batchSwapSource() {
        if (selectedComics.isEmpty()) { host.warn("还没选中任何漫画"); return }
        host.info("选一个放着同名漫画的文件夹")
        host.startSwapPick()
    }

    /**
     * 用户已选好新位置，执行换源。
     * @param onAfter 全部完成后回调（宿主用来问「要不要切换书架目录」）
     */
    fun doSwapSource(tree: Uri, onAfter: () -> Unit) {
        val chosen = chosenComics()
        if (chosen.isEmpty()) { host.warn("还没选中任何漫画"); return }
        val loader = Feedback.loading(ctx, "正在新位置里找同名漫画…")
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                // 同名文件可能不止一个（不同子目录下的 `vol01.cbz`）：保留全部候选，
                // 匹配时挑**体积最接近**的那个 —— 随口取第一个可能把进度接到另一本书上。
                val index = HashMap<String, MutableList<Comic>>()
                runCatching { LibraryScanner.scan(ctx, tree) }
                    .getOrDefault(emptyList())
                    .forEach { index.getOrPut(it.title.trim().lowercase()) { ArrayList() }.add(it) }
                var moved = 0
                val missing = ArrayList<String>()
                for (c in chosen) {
                    val cands = index[c.title.trim().lowercase()]
                    val n = cands?.minByOrNull { kotlin.math.abs(it.sizeBytes - c.sizeBytes) }
                    if (n == null) { missing.add(c.title); continue }
                    if (n.uri == c.uri) continue
                    if (Prefs.mergeProgress(ctx, c.key, n.key)) moved++
                    ComicCache.relink(ctx, c.uri.toString(), n.uri.toString())
                }
                Pair(moved, missing)
            }
            loader.dismiss()
            val (moved, missing) = res
            when {
                moved > 0 && missing.isEmpty() -> host.toastOk("换源完成：$moved 本进度已接过来")
                moved > 0 -> host.warn("换源完成：$moved 本；${missing.size} 本在新位置没找到同名文件")
                missing.isNotEmpty() && missing.size == chosen.size ->
                    host.toastErr("新位置里没找到这 ${missing.size} 本的对应文件")
                else -> host.info("这些漫画本来就指向这个位置，不用换")
            }
            if (missing.isNotEmpty() && missing.size < chosen.size) {
                AlertDialog.Builder(ctx)
                    .setTitle("这些没找到同名文件")
                    .setMessage(missing.take(20).joinToString("\n"))
                    .setPositiveButton("知道了", null)
                    .show()
            }
            host.mergeLibrary()
            host.applyFilter()
            exit()
            onAfter()
        }
    }

    companion object {
        const val MODE_NONE = 0
        const val MODE_SOURCE = 1
        const val MODE_COMIC = 2

        /**
         * 批量选择纯状态：模式与两套选中集的转换规则，不绑 UI / Host，便于 JVM 单测。
         * 互切模式时另一套选中集必须清空 —— 否则从发现页进来源多选、切到书架再进漫画多选，
         * 来源集里的残留 url 会跟着带回去（残影选中）。
         */
        internal data class BatchState(
            val mode: Int,
            val sourceUrls: Set<String>,
            val comicKeys: Set<String>
        ) {
            /** 进入来源模式：清空漫画选中集；url 非空则并入来源集。 */
            fun enterSource(url: String?): BatchState = copy(
                mode = MODE_SOURCE,
                comicKeys = emptySet(),
                sourceUrls = if (url == null) sourceUrls else sourceUrls + url
            )

            /** 进入漫画模式：清空来源选中集；key 非空则并入漫画集。 */
            fun enterComic(key: String?): BatchState = copy(
                mode = MODE_COMIC,
                sourceUrls = emptySet(),
                comicKeys = if (key == null) comicKeys else comicKeys + key
            )

            /** 退出批量模式：两套选中集全部清空。 */
            fun exit(): BatchState = BatchState(MODE_NONE, emptySet(), emptySet())
        }
    }
}
