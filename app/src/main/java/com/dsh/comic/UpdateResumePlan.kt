package com.dsh.comic

/**
 * R103：更新包下载的「断点续传 / 换源重来」判定（纯 Kotlin，无 Android 依赖）。
 *
 * 对照 EasyCopy（GPL-3.0，只看行为与流程）「下载失败自动切换节点 + 断点续传」的
 * 下载器口径，把 [UpdateDownloader] 里散在换源循环与流写入之间的续传判定抽成纯函数：
 * - 非 2xx（镜像限流 / 拦截等）→ [Action.SWITCH_SOURCE]，丢弃该源产生的半截数据换下一个源；
 * - 206 Partial Content 且 `Content-Range` 起点恰好等于本地半截长度 → [Action.APPEND] 接着写；
 * - 206 但起点对不上（服务端忽略 Range、经镜像改写区间、缺 `Content-Range`）→ [Action.RESTART]，
 *   半截数据不可信必须丢弃从 0 重写。旧实现只要看到 206 就无条件 append，错位字节会被拼进
 *   文件，只能等末尾大小 / sha256 校验才发现并整包重下；
 * - 200 OK → [Action.RESTART]（丢弃已有半截从头写）。
 */
internal object UpdateResumePlan {

    enum class Action { SWITCH_SOURCE, RESTART, APPEND }

    /** [action] 对应动作；[resumeFrom] 为写入起始偏移（仅 APPEND 为半截长度，其余为 0）。 */
    data class Plan(val action: Action, val resumeFrom: Long)

    /**
     * 解析 `Content-Range` 响应头的起始字节：`bytes <start>-<end>/<total|*>` → start。
     * 缺省 / 不是 bytes 单位 / 缺 start-end / 负数 / 非数字 → null（按不可信处理）。
     */
    fun parseContentRangeStart(header: String?): Long? {
        val h = header?.trim() ?: return null
        if (!h.startsWith("bytes ", ignoreCase = true)) return null
        val spec = h.substring(6).trim().substringBefore('/')
        val dash = spec.indexOf('-')
        if (dash <= 0 || dash >= spec.length - 1) return null
        val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = spec.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (start < 0 || end < start) return null
        return start
    }

    /**
     * 根据本地半截状态与响应判定动作：
     * - 响应码不在 200..299 → [Action.SWITCH_SOURCE]；
     * - 206：期望起点 = 已有半截长度（无半截时 0），`Content-Range` 起点一致才可信；
     *   起点 > 0 → [Action.APPEND]，起点 0 → [Action.RESTART]；不一致 → [Action.RESTART]；
     * - 其余 2xx（200 等）→ [Action.RESTART]。
     */
    fun plan(
        hasPartial: Boolean,
        partialLength: Long,
        responseCode: Int,
        contentRangeStart: Long?,
    ): Plan {
        if (responseCode !in 200..299) return Plan(Action.SWITCH_SOURCE, 0)
        val expected = if (hasPartial && partialLength > 0) partialLength else 0
        if (responseCode == 206) {
            if (contentRangeStart == expected) {
                return if (expected > 0) Plan(Action.APPEND, expected) else Plan(Action.RESTART, 0)
            }
            return Plan(Action.RESTART, 0)
        }
        return Plan(Action.RESTART, 0)
    }
}
