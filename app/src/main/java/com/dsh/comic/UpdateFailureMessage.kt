package com.dsh.comic

/**
 * 追更/在线更新失败留痕的消息格式（纯逻辑，不碰 Context）。
 *
 * 形如 `《书名》：原因`；原因取异常消息，空白/缺失时退回异常类名，再兜底「请求失败」。
 * 书名空白/纯空白时兜底「未命名」，与全站书名口径一致，避免留痕渲染成「《》：原因」。
 * `FailureLog.record` 内部已 runCatching，留痕失败不会把 worker 带走。
 */
internal object UpdateFailureMessage {

    fun format(title: String, error: Throwable?): String {
        val reason = error?.message?.trim()?.ifEmpty { null }
            ?: error?.javaClass?.simpleName
            ?: "请求失败"
        return "《${title.trim().ifBlank { "未命名" }}》：$reason"
    }
}
