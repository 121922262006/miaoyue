package com.dsh.comic

/**
 * R99：批量入队去重与失败任务原地复活规划（纯逻辑，无 Android 依赖）。
 *
 * 参考 lanyeeee/copymanga-downloader（MIT）下载任务失败后释放许可、回到 Pending 即可重新排队的
 * 流程口径独立实现（不复制代码、不引入依赖）：
 * 只有「在途」任务（排队 / 下载中 / 手动暂停 / 等待 Wi-Fi）才算重复而跳过；
 * 已失败（FAILED）的同名任务不再挡住重新入队，而是原地复活为排队态（不新增第二条同章记录）。
 */
object DownloadEnqueuePlan {

    /** 队列里的一条既有任务摘要：key = "${sourceId}|${chapterUrl}"。 */
    data class Existing(
        val id: String,
        val key: String,
        val pending: Boolean,
        val failed: Boolean,
    )

    /**
     * 入队计划：
     * - [newKeys]：需要新建 Task 的 key（同批去重、保首次出现顺序，排除在途与可复活失败项）；
     * - [reviveIds]：需要原地复活的 FAILED 任务 id（同一 key 最多复活一条）；
     * - [skippedPending]：因在途（去重后口径）被跳过的 key 数。
     */
    data class Plan(
        val newKeys: List<String>,
        val reviveIds: List<String>,
        val skippedPending: Int,
    )

    fun plan(existing: List<Existing>, incomingKeys: List<String>): Plan {
        val pendingKeys = HashSet<String>()
        val firstFailedIdByKey = LinkedHashMap<String, String>()
        for (e in existing) {
            if (e.pending) {
                pendingKeys.add(e.key)
            } else if (e.failed && !firstFailedIdByKey.containsKey(e.key)) {
                firstFailedIdByKey[e.key] = e.id
            }
        }
        val seenIncoming = HashSet<String>()
        val newKeys = ArrayList<String>()
        val reviveIds = ArrayList<String>()
        var skippedPending = 0
        for (key in incomingKeys) {
            // 同批内重复章节只算一次，避免重复建任务或对同一失败任务重复计数
            if (!seenIncoming.add(key)) continue
            if (key in pendingKeys) {
                skippedPending++
                continue
            }
            val failedId = firstFailedIdByKey.remove(key)
            if (failedId != null) reviveIds.add(failedId) else newKeys.add(key)
        }
        return Plan(newKeys, reviveIds, skippedPending)
    }
}
