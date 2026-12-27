package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Json
import java.io.File

/**
 * 下载队列的待办持久化（进程被回收 / 重启后恢复排队任务）。
 *
 * 只落盘**未完成**任务（QUEUED / RUNNING）；终态（DONE / FAILED / CANCELED）不写。
 * 存储：`filesDir/download_queue.json`，`{"version":1,"items":[...]}`，
 * 沿用 [OnlineBooks] / [SourceStore] 的「JSON + [AtomicWrite] + 对象锁」惯例。
 *
 * 落盘的是最小可重建字段：sourceId 用于在 [SourceStore] 里找回书源；
 * 不整对象拷 [DownloadQueue.Task]（它带 Job 句柄与易变态，不可序列化）。
 */
object DownloadQueuePersist {

    private const val FILE = "download_queue.json"
    private const val VERSION = 1

    /**
     * 一条待办的精简记录。
     *
     * R42 / A-06：增 `retries`（已自动重试次数）与 `nextRetryAt`（下次重试时间戳，毫秒，0=立即）；
     * 旧记录缺这两个字段时按 0 兜底。
     */
    data class Record(
        val sourceId: String,
        val bookTitle: String,
        val chapterUrl: String,
        val chapterTitle: String,
        val state: DownloadQueue.State,
        val retries: Int = 0,
        val nextRetryAt: Long = 0L,
    )

    fun file(ctx: Context): File = File(ctx.filesDir, FILE)

    /** 任务在途状态：排队 / 下载中 / 手动暂停 / 等待 Wi-Fi 都需要重启后恢复。 */
    fun isPending(state: DownloadQueue.State): Boolean =
        state == DownloadQueue.State.QUEUED || state == DownloadQueue.State.RUNNING ||
            state == DownloadQueue.State.PAUSED || state == DownloadQueue.State.WAITING_FOR_WIFI

    /**
     * 重启恢复时把在途状态归一到可排队状态：
     * 原 RUNNING（中断在途）重置为 QUEUED 重新排队；不标失败、不重复留痕。
     */
    /**
     * 重启恢复时把在途状态归一到可排队状态：
     * 原 RUNNING（中断在途）重置为 QUEUED 重新排队；原 PAUSED 保持 PAUSED（重启后仍暂停，A-01）；
     * 原 WAITING_FOR_WIFI 回到 QUEUED 由网络判定重新评估；不标失败、不重复留痕。
     */
    fun restoreState(state: DownloadQueue.State): DownloadQueue.State = when (state) {
        DownloadQueue.State.RUNNING -> DownloadQueue.State.QUEUED
        DownloadQueue.State.WAITING_FOR_WIFI -> DownloadQueue.State.QUEUED
        else -> state
    }

    /** 按（sourceId + chapterUrl）去重，保留首条。 */
    internal fun dedupe(records: List<Record>): List<Record> {
        val seen = HashSet<String>()
        val out = ArrayList<Record>()
        for (r in records) {
            val k = "${r.sourceId}|${r.chapterUrl}"
            if (seen.add(k)) out.add(r)
        }
        return out
    }

    /**
     * 合并本机现有待办与备份待办：按 sourceId+chapterUrl 去重，本机已有优先（不覆盖）；
     * 入参里缺源/章 url、非在途状态的脏记录先过滤。返回合并后的去重清单（不落盘）。
     */
    internal fun merge(local: List<Record>, incoming: List<Record>): List<Record> {
        val out = ArrayList(local)
        val seen = HashSet(local.map { "${it.sourceId}|${it.chapterUrl}" })
        for (r in incoming) {
            if (r.sourceId.isEmpty() || r.chapterUrl.isEmpty()) continue
            if (!isPending(r.state)) continue
            val k = "${r.sourceId}|${r.chapterUrl}"
            if (seen.add(k)) out.add(r)
        }
        return dedupe(out)
    }

    fun encode(records: List<Record>): String {
        val items = records.map {
            mapOf(
                "sourceId" to it.sourceId,
                "bookTitle" to it.bookTitle,
                "chapterUrl" to it.chapterUrl,
                "chapterTitle" to it.chapterTitle,
                "state" to it.state.name,
                "retries" to it.retries,
                "nextRetryAt" to it.nextRetryAt,
            )
        }
        return Json.encode(mapOf("version" to VERSION, "items" to items))
    }

    /** 解析落盘文本；坏 JSON / 缺字段 / 未知状态一律丢弃，绝不抛。 */
    fun decode(json: String): List<Record> {
        val root = Json.decodeMap(json) ?: return emptyList()
        val arr = root["items"] as? List<*> ?: return emptyList()
        val out = ArrayList<Record>()
        for (v in arr) {
            val m = v as? Map<*, *> ?: continue
            val sid = m["sourceId"]?.toString().orEmpty()
            val url = m["chapterUrl"]?.toString().orEmpty()
            if (sid.isEmpty() || url.isEmpty()) continue
            val state = runCatching {
                DownloadQueue.State.valueOf(m["state"]?.toString().orEmpty())
            }.getOrNull() ?: continue
            if (!isPending(state)) continue
            out.add(
                Record(
                    sourceId = sid,
                    bookTitle = m["bookTitle"]?.toString().orEmpty(),
                    chapterUrl = url,
                    chapterTitle = m["chapterTitle"]?.toString().orEmpty(),
                    state = state,
                    retries = (m["retries"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
                    nextRetryAt = (m["nextRetryAt"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L,
                )
            )
        }
        return dedupe(out)
    }

    /** 读盘；文件缺失 / 损坏都返回空列表。 */
    fun load(ctx: Context): List<Record> = runCatching {
        val f = file(ctx)
        if (!f.exists()) return@runCatching emptyList()
        decode(f.readText())
    }.getOrDefault(emptyList())

    /** 写盘；失败静默（留痕本身失败不能把队列带走）。 */
    fun save(ctx: Context, records: List<Record>) {
        runCatching { AtomicWrite.write(file(ctx), encode(records)) }
    }
}
