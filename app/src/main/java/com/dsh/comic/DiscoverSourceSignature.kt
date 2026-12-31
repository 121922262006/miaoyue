package com.dsh.comic

/**
 * R66：发现页「搜漫画 / 为你推荐」书源变更刷新签名（纯逻辑，可单测）。
 *
 * 发现页建一次就复用；若用户从引导去在线漫画页导入 / 启停 / 删除书源后再回来，
 * 需要比较「书源总数 + 已启用书源 id 集合 + 内置书源状态令牌」判断是否重建。
 */
object DiscoverSourceSignature {

    data class Parts(
        val totalCount: Int,
        val enabledIds: List<String>,
        val stateToken: String = "",
    )

    fun of(totalCount: Int, enabledIds: List<String>, stateToken: String = ""): String {
        val ids = enabledIds.distinct().sorted()
        val hash = ids.joinToString("\u0001").hashCode()
        return "$totalCount|${ids.size}|$hash|$stateToken"
    }

    fun of(parts: Parts): String = of(parts.totalCount, parts.enabledIds, parts.stateToken)

    /** 首次构建（prev 为 null）或任意部分变化都需要重建；相同返回 false。 */
    fun changed(prev: String?, now: String): Boolean = prev != now
}
