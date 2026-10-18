package com.dsh.comic.tasks

import org.json.JSONObject

/** 任务状态机：`QUEUED → RUNNING ⇄ PAUSED`，以及三个终态。 */
enum class TaskStatus {
    QUEUED,
    RUNNING,
    PAUSED,
    CANCELLED,
    DONE,
    FAILED;

    val isTerminal: Boolean get() = this == CANCELLED || this == DONE || this == FAILED
}

/**
 * 一次「整本/区间翻译」任务。
 *
 * ## 为什么要落盘
 * 全书翻译在弱机上可能跑几小时。进程被系统杀掉是常态，不能每次都从头再来 ——
 * 所以 [cursor] 每翻完一页就原子写一次，重启后从断点继续。
 *
 * ## 为什么保留 skipped / failed 分开计
 * "跳过"（该页没日文、或是彩页）与"失败"（网络/模型出错）是两件事：
 * 前者是正常结果，后者要提示用户重试。混在一起会让用户以为功能坏了。
 */
data class TranslateTask(
    val id: String,
    val bookKey: String,
    val start: Int,
    val end: Int,
    val status: TaskStatus = TaskStatus.QUEUED,
    /** 下一页要处理的索引（断点） */
    val cursor: Int = start,
    val done: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val message: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
) {
    val total: Int get() = (end - start + 1).coerceAtLeast(0)
    val processed: Int get() = done + skipped + failed
    val progress: Float
        get() = if (total <= 0) 0f else processed.toFloat() / total

    /**
     * ★ T4 新增：序列化到 `task.json`（断点档）。
     *
     * 为什么放这里而不是执行器里：落盘的是任务自身的状态，序列化格式跟着
     * 数据类走最不容易漂移 —— 字段改了，这两个方法就在同一个文件里，一眼能看到要同步改。
     *
     * 不用 java.io.Serializable / kotlinx.serialization：
     * 前者跨版本兼容性差，后者要加依赖（硬约束 3 禁止），org.json 项目里已在用。
     */
    fun toJson(): String = JSONObject().apply {
        put("id", id)
        put("bookKey", bookKey)
        put("start", start)
        put("end", end)
        put("status", status.name)
        put("cursor", cursor)
        put("done", done)
        put("skipped", skipped)
        put("failed", failed)
        // message 可为 null，JSONObject.put(key, null) 会**删键**，所以统一存空串
        put("message", message.orEmpty())
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
    }.toString()

    companion object {
        /**
         * ★ T4 新增：从 `task.json` 恢复。损坏/缺字段返回 null（上层当作没有断点，从头建新任务）。
         * cursor 等字段缺省时按 data class 默认值回退，老版本档也能读。
         */
        fun fromJson(text: String): TranslateTask? = runCatching {
            val o = JSONObject(text)
            TranslateTask(
                id = o.getString("id"),
                bookKey = o.getString("bookKey"),
                start = o.getInt("start"),
                end = o.getInt("end"),
                status = runCatching { TaskStatus.valueOf(o.getString("status")) }
                    .getOrDefault(TaskStatus.QUEUED),
                cursor = o.optInt("cursor", o.getInt("start")),
                done = o.optInt("done", 0),
                skipped = o.optInt("skipped", 0),
                failed = o.optInt("failed", 0),
                message = o.optString("message").takeIf { it.isNotEmpty() },
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = o.optLong("updatedAt", o.optLong("createdAt")),
            )
        }.getOrNull()
    }
}
