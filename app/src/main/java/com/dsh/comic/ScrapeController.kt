package com.dsh.comic

import android.app.Activity
import android.app.AlertDialog
import android.widget.EditText
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书架「元数据刮削」子系统（从 LibraryActivity 拆出）。
 *
 * 拆出前这块占了 LibraryActivity ~170 行：批量自动匹配、单选手动挑、
 * 换关键词重搜三条路径，全靠 `Metadata` / `Scraper` / `Scrape` 三个独立模块，
 * 与书架渲染、状态机的耦合只有四点 —— 书单、合并、刷新、输入框聚焦。
 * 耦合面窄、外部入口只有两个（批量菜单 + ShelfBatch 转发），是最安全的一刀。
 *
 * 与 [ImportController] 同构：**流程在这，书架侧能力由 Activity 注入**，
 * 需要回读书架的部分走 [Host] 回调，避免反向依赖整个 Activity。
 *
 * 纯行为搬移：不改任何判据、阈值、文案与持久化格式，`git revert` 可整步撤销。
 */
class ScrapeController(
    private val ctx: Activity,
    private val scope: LifecycleCoroutineScope,
    private val host: Host,
) {
    interface Host {
        /** 当前书目（含扫描合并结果），刮削目标从这里按 key 过滤。 */
        fun books(): List<Comic>

        /** 元数据写入后回读书架：合并扫描结果。 */
        fun mergeLibrary()

        /** 元数据写入后刷新书架 UI。 */
        fun refreshShelf()

        /** 手动关键词弹窗里把焦点和光标交给输入框（软键盘弹出策略在 Activity 侧）。 */
        fun focusInput(input: EditText)
    }

    companion object {
        /** 自动匹配的接受阈值：低于它宁可让用户手动挑，也别写错元数据 */
        private const val ACCEPT = 70

        /** 节流被拦时的统一提示尾注（对话框正文用）。 */
        private fun throttleHint(): String =
            "已暂停自动请求（约 15 分钟后自动恢复），也可以点「强制重试」立即清除退避/熔断再试一次。"

        /** 从某一变体的**全部命中**里挑相似度最高且达 [ACCEPT] 的候选；并列取先出现者。
         * 纯函数，不碰网络/UI。外层「变体依次尝试、某变体有达标即停」仍在 [bestMatch]。
         */
        internal fun pickBest(query: String, hits: List<Metadata.Candidate>): Metadata.Candidate? {
            var best: Metadata.Candidate? = null
            var bestScore = ACCEPT - 1
            for (h in hits) {
                val score = maxOf(
                    Metadata.similarity(query, h.title),
                    Metadata.similarity(query, h.originalTitle),
                )
                if (score > bestScore) {
                    bestScore = score
                    best = h
                }
            }
            return best
        }
    }

    /**
     * 刮削选中的书。
     *
     * - **单选**：直接把候选列出来让用户挑（最准，也最省事）；
     * - **多选**：自动匹配（相似度 ≥ [ACCEPT] 才写），只把"没把握的"列出来让用户再过一遍。
     *
     * 每本书依次尝试 [Metadata.queryVariants] 给出的多个关键词变体（去括号版 → 保留括号版 →
     * 括号里的系列名），命中即停——专治 "[系列名] 副标题" 这种乱文件名。
     */
    fun scrapeComics(keys: List<String>) {
        val targets = host.books().filter { it.key in keys }
        if (targets.isEmpty()) return
        if (targets.size == 1) {
            scrapeOne(targets.first())
            return
        }
        syncThrottle()
        val loader = Feedback.loading(ctx, "正在刮削 ${targets.size} 本…")
        scope.launch {
            var done = 0
            var ok = 0
            val unsure = ArrayList<Comic>()
            for (c in targets) {
                loader.setText("(${done + 1}/${targets.size})  ${c.title.take(18)}")
                val cand = withContext(Dispatchers.IO) { bestMatch(c) }
                if (cand == null) {
                    unsure.add(c)
                } else {
                    // Scrape.apply 自带 Dispatchers.IO，这里不必再包 withContext
                    val applied = runCatching { Scrape.apply(ctx, c, cand) }.getOrNull()
                    if (applied != null) ok++ else unsure.add(c)
                }
                done++
            }
            loader.dismiss()
            host.mergeLibrary()
            host.refreshShelf()
            val blocked = Scraper.throttle.isBlocked()
            val dlg = AlertDialog.Builder(ctx)
                .setTitle("刮削完成")
                .setMessage(
                    "已写入 $ok / ${targets.size} 本。" +
                        if (unsure.isEmpty()) "" else "\n\n这些没找到或没把握（可以逐本手动挑）：\n" +
                        unsure.take(12).joinToString("\n") { "　• ${it.title}" } +
                        if (blocked) "\n\n元数据接口被节流：\n" + Scraper.throttle.blockedSummary() + "\n" + throttleHint() else ""
                )
                .setPositiveButton("知道了", null)
            if (blocked && unsure.isNotEmpty()) {
                dlg.setNeutralButton("强制重试") { _, _ ->
                    Scraper.throttle.reset()
                    scrapeComics(unsure.map { it.key })
                }
            }
            dlg.show()
        }
    }

    /** 把设置页的「元数据并发 / 请求间隔」同步给节流调度器（每次刮削入口兜底调用一次）。 */
    private fun syncThrottle() {
        Scraper.configureThrottle(Prefs.metaThrottleConcurrency(ctx), Prefs.metaThrottleIntervalMs(ctx))
    }

    /** 多选时的自动匹配：按变体依次搜，取全部命中里相似度最高且达标的候选 */
    private suspend fun bestMatch(c: Comic): Metadata.Candidate? {
        for (q in Metadata.queryVariants(c.title)) {
            val hits = runCatching { Scraper.search(q) }.getOrNull() ?: continue
            pickBest(q, hits)?.let { return it }
        }
        return null
    }

    /** 单选：搜出候选让用户挑（带年份/评分/作者，便于判断） */
    fun scrapeOne(c: Comic) {
        syncThrottle()
        val loader = Feedback.loading(ctx, "正在搜索…")
        scope.launch {
            val variants = Metadata.queryVariants(c.title)
            val hits = withContext(Dispatchers.IO) {
                val acc = LinkedHashMap<String, Metadata.Candidate>()
                for (q in variants.take(2)) {                       // 手动挑时试两个变体就够
                    runCatching { Scraper.search(q) }.getOrNull()?.forEach { cand ->
                        acc.putIfAbsent(cand.source + cand.id, cand)
                    }
                    if (acc.size >= 5) break
                }
                acc.values.toList()
            }
            loader.dismiss()
            if (hits.isEmpty()) {
                if (Scraper.throttle.isBlocked()) {
                    AlertDialog.Builder(ctx)
                        .setTitle("元数据接口被节流")
                        .setMessage(Scraper.throttle.blockedSummary() + "\n\n" + throttleHint())
                        .setPositiveButton("强制重试") { _, _ ->
                            Scraper.throttle.reset()
                            scrapeOne(c)
                        }
                        .setNegativeButton("知道了", null)
                        .show()
                } else {
                    Feedback.err(ctx, "没搜到「${Metadata.cleanTitle(c.title)}」", 24)
                }
                return@launch
            }
            val labels = hits.map { cand ->
                buildString {
                    append(cand.title)
                    if (cand.year > 0) append("（${cand.year}）")
                    if (cand.score > 0) append(" ★${"%.1f".format(cand.score)}")
                    append("\n　${cand.source}")
                    if (cand.author.isNotEmpty()) append(" · ${cand.author}")
                }
            }.toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle("选一个匹配：${c.title.take(24)}")
                .setItems(labels) { _, which ->
                    val cand = hits[which]
                    scope.launch {
                        val loader2 = Feedback.loading(ctx, "正在写入…")
                        // Scrape.apply 自带 Dispatchers.IO
                        val applied = runCatching { Scrape.apply(ctx, c, cand) }.getOrNull()
                        loader2.dismiss()
                        if (applied == null) {
                            Feedback.err(ctx, "写入失败", 20)
                        } else {
                            host.mergeLibrary()
                            host.refreshShelf()
                            Feedback.ok(
                                ctx,
                                "已写入「${applied.title}」" + if (applied.gotCover) "（含封面）" else "",
                                24
                            )
                        }
                    }
                }
                .setNeutralButton("换关键词") { _, _ -> scrapeManual(c) }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /** 手动输入关键词再搜（自动清洗搜不到时的兜底） */
    private fun scrapeManual(c: Comic) {
        val input = EditText(ctx).apply {
            setText(Metadata.cleanTitle(c.title))
            setSelection(text.length)
        }
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("搜索关键词")
            .setView(input)
            .setPositiveButton("搜索") { _, _ -> scrapeByKeyword(c, input.text.toString()) }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener { host.focusInput(input) }
        dlg.show()
    }

    private fun scrapeByKeyword(c: Comic, keyword: String) {
        val q = keyword.trim()
        if (q.isEmpty()) return
        syncThrottle()
        val loader = Feedback.loading(ctx, "正在搜索…")
        scope.launch {
            val hits = withContext(Dispatchers.IO) {
                runCatching { Scraper.search(q) }.getOrNull() ?: emptyList()
            }
            loader.dismiss()
            if (hits.isEmpty()) {
                if (Scraper.throttle.isBlocked()) {
                    AlertDialog.Builder(ctx)
                        .setTitle("元数据接口被节流")
                        .setMessage(Scraper.throttle.blockedSummary() + "\n\n" + throttleHint())
                        .setPositiveButton("强制重试") { _, _ ->
                            Scraper.throttle.reset()
                            scrapeByKeyword(c, keyword)
                        }
                        .setNegativeButton("知道了", null)
                        .show()
                } else {
                    Feedback.err(ctx, "「$q」没搜到结果", 22)
                }
                return@launch
            }
            val labels = hits.map { it.title + if (it.year > 0) "（${it.year}）" else "" }.toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle("搜索结果")
                .setItems(labels) { _, which ->
                    scope.launch {
                        // Scrape.apply 自带 Dispatchers.IO
                        val applied = runCatching { Scrape.apply(ctx, c, hits[which]) }.getOrNull()
                        host.mergeLibrary()
                        host.refreshShelf()
                        Feedback.ok(ctx, if (applied != null) "已写入元数据" else "写入失败", 22)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }
}
