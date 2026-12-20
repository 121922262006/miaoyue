package com.dsh.comic.tasks

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 多本翻译的**串行队列**。
 *
 * ## 为什么要队列
 *
 * 原来的整本翻译只能在阅读器里跑，一次一本；用户想「睡前把 5 本都翻好」是做不到的 ——
 * 得一本一本打开、点、等，人得守着。
 *
 * ## 为什么是串行
 *
 * 整条链路的瓶颈在服务端：OCR 服务有全局锁、Ollama 限并发 1。
 * 并行只会互相抢锁、把内存（每页位图几十 MB）翻倍，
 * **串行既更快也更省内存**。
 *
 * ## 状态存哪
 *
 * 独立 SharedPreferences（不塞进 Prefs 的大杂烩），存一个 JSON 数组：
 * 书 key、标题、总页数、已完成页数、状态。进程被杀后重进 App 还能接着跑。
 */
object TranslateQueue {

    private const val SP = "translate_queue"
    private const val KEY_ITEMS = "items"

    /**
     * 进程内读-改-写串行锁。队列 SP 同时被主线程（构建设置页/对话框）和
     * [TranslateQueueRunner] 的 IO 协程读写；没有锁时两边 load→modify→save 会互相
     * 覆盖丢更新。所有读-改-写入口都在这把锁内完成，load/save 作为锁内复用的辅助。
     */
    private val lock = Any()

    /** 队列里的一本书。 */
    data class Item(
        /** 书 key（= Comic.key，也就是章节 key / 术语表 key） */
        val bookKey: String,
        val title: String,
        /** 这本书总页数（入队时读一次，UI 用来显示 3/158） */
        val total: Int,
        /** 已完成页数（每本跑完写回，中断后 UI 能显示真实进度） */
        val done: Int = 0,
        /** [WAITING] / [RUNNING] / [DONE] / [FAILED] */
        val status: String = WAITING,
        /** 失败原因（给用户看的一句话） */
        val message: String? = null,
        /**
         * 书的原始 uri / 类型 / 大小。
         *
         * ★ 为什么必须存：书架上大部分书是**直接读外部存储（SAF）**的，
         * `ComicCache.comics` 只返回「已缓存到本地」的那些 —— 只按 key 去缓存里找，
         * 会得到「书架有书但一本都加不进来」。存下这三样就能把 Comic 完整重建出来。
         */
        val uri: String = "",
        val kind: String = "ZIP",
        val sizeBytes: Long = 0L,
    ) {
        val isTerminal: Boolean get() = status == DONE || status == FAILED
    }

    const val WAITING = "waiting"
    const val RUNNING = "running"
    const val DONE = "done"
    const val FAILED = "failed"

    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(SP, Context.MODE_PRIVATE)

    internal fun load(ctx: Context): MutableList<Item> {
        val raw = sp(ctx).getString(KEY_ITEMS, "").orEmpty()
        if (raw.isEmpty()) return ArrayList()
        val out = ArrayList<Item>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += Item(
                    bookKey = o.optString("bookKey"),
                    title = o.optString("title"),
                    total = o.optInt("total"),
                    done = o.optInt("done"),
                    status = o.optString("status", WAITING),
                    message = o.optString("message").takeIf { it.isNotEmpty() },
                    uri = o.optString("uri"),
                    kind = o.optString("kind", "ZIP"),
                    sizeBytes = o.optLong("sizeBytes"),
                )
            }
        }
        return out
    }

    internal fun save(ctx: Context, items: List<Item>) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(JSONObject().apply {
                put("bookKey", it.bookKey)
                put("title", it.title)
                put("total", it.total)
                put("done", it.done)
                put("status", it.status)
                put("message", it.message.orEmpty())
                put("uri", it.uri)
                put("kind", it.kind)
                put("sizeBytes", it.sizeBytes)
            })
        }
        sp(ctx).edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    /** 更新队列里的某一本（按 bookKey），并把整表写回。 */
    fun update(ctx: Context, bookKey: String, block: (Item) -> Item) {
        synchronized(lock) {
            val list = load(ctx)
            // 队列已被整体清空（「清除全部译文」）：收尾的取消/完成回写不得把条目重建出来。
            if (list.isEmpty()) return
            var changed = false
            for (i in list.indices) {
                if (list[i].bookKey == bookKey) {
                    val next = block(list[i])
                    if (next != list[i]) {
                        list[i] = next
                        changed = true
                    }
                }
            }
            if (changed) save(ctx, list)
        }
    }

    /**
     * 入队：已存在（未完成）的书不重复加；已完成的再加会**重置**为等待，
     * 语义是「再翻一遍」。
     */
    fun enqueue(ctx: Context, newItems: List<Item>) {
        synchronized(lock) {
            val list = load(ctx)
            var changed = false
            for (n in newItems) {
                val idx = list.indexOfFirst { it.bookKey == n.bookKey }
                if (idx >= 0) {
                    if (list[idx].isTerminal) {
                        list[idx] = n
                        changed = true
                    }
                } else {
                    list += n
                    changed = true
                }
            }
            if (changed) save(ctx, list)
        }
    }

    fun clearFinished(ctx: Context) {
        synchronized(lock) {
            val current = load(ctx)
            val kept = current.filter { !it.isTerminal }
            if (kept != current) save(ctx, kept)
        }
    }

    fun clearAll(ctx: Context) {
        synchronized(lock) {
            sp(ctx).edit().remove(KEY_ITEMS).apply()
        }
    }

    /** 还没跑到终态的条目数（UI 用来决定要不要显示「开始」）。 */
    fun pending(ctx: Context): Int = synchronized(lock) {
        load(ctx).count { !it.isTerminal }
    }

    /** 队列是否还在推进（有没有 RUNNING 的条目）。 */
    fun hasRunning(ctx: Context): Boolean = synchronized(lock) {
        load(ctx).any { it.status == RUNNING }
    }

    /** 加锁的只读快照：Runner/UI 读队列走这里，不绕 [lock] 直读 SP。 */
    fun snapshot(ctx: Context): List<Item> = synchronized(lock) {
        load(ctx)
    }

    /**
     * 按 bookKey 删掉队列条目（书架删书 / 书源重建失败时联动）。
     * 找不到条目则不写盘；队列已被清空或被新任务接管时调用也无害。
     */
    fun remove(ctx: Context, bookKey: String) {
        synchronized(lock) {
            val list = load(ctx)
            val idx = list.indexOfFirst { it.bookKey == bookKey }
            if (idx < 0) return
            list.removeAt(idx)
            save(ctx, list)
        }
    }

    /**
     * 队列条目的状态副标题（纯函数，便于单测）。
     *
     * WAITING 且带 message 时，把「自己停的」一句人话显示出来：done>0 再带上已翻进度，
     * done==0 只显示 message；message 为空才退回「等待中 · N 页」。
     */
    internal fun statusTail(it: Item): String = when (it.status) {
        DONE -> "完成 ${it.done}/${it.total}"
        FAILED -> "失败：${it.message ?: ""}"
        RUNNING -> "运行中 ${it.done}/${it.total}"
        else -> {
            val msg = it.message?.takeIf { m -> m.isNotBlank() }
            when {
                msg == null -> "等待中 · ${it.total} 页"
                it.done > 0 -> "$msg · 已翻 ${it.done}/${it.total} 页"
                else -> msg
            }
        }
    }

    /**
     * 进程被杀/被系统回收后，SP 里可能残留 `running` 条目，重启后实际没有任何执行器在跑。
     *
     * 对账口径：`runningNow == false`（执行器当前未运行）时，把残留 RUNNING 条目回落为
     * WAITING 并留「已停止（可继续）」一句，done/total 原样保留；`runningNow == true`
     * 时原样返回 —— 避免把正在跑的条目在 UI 上闪成「已停止」。
     */
    internal fun reconcileStaleRunning(items: List<Item>, runningNow: Boolean): List<Item> =
        if (runningNow) items
        else items.map {
            if (it.status == RUNNING) it.copy(status = WAITING, message = "已停止（可继续）") else it
        }

    /**
     * 对账并落盘：读 [load] → [reconcileStaleRunning] → 仅在有变化时 [save]，返回对账后的条目供 UI 使用。
     * 执行器在跑或没有残留 running 时结果与原样一致，不重复写 SP。
     */
    fun reconcile(ctx: Context, runningNow: Boolean): List<Item> {
        synchronized(lock) {
            val original = load(ctx)
            val reconciled = reconcileStaleRunning(original, runningNow)
            if (reconciled != original) save(ctx, reconciled)
            return reconciled
        }
    }
}
