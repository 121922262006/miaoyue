package com.dsh.comic

/**
 * 订阅批量更新结果的分组展示（纯逻辑，可单测，不碰 Context）。
 *
 * 后台串行拉取每个订阅源，成功/失败逐条成行；对话框展示时把失败置顶分组、
 * 成功列在后面，避免失败源混在成功行里被淹没。
 */
internal object SubscriptionReport {

    private val WS = Regex("\\s+")

    /** 失败行前缀（与 `fetchSubCore` 的 catch 口径一致）。 */
    const val FAIL_PREFIX = "✗"

    /** 一条订阅更新结果。 */
    data class Line(
        /** 订阅源名（失败原因不带名，由调用方按 repo 填入）。 */
        val name: String,
        val ok: Boolean,
        /** 成功为原样结果行；失败为去掉 [FAIL_PREFIX] 后的原因。 */
        val detail: String,
    )

    /** 把后台结果行拆成结构化条目。源名与原因都去首尾空白，原因内部换行/连续空白折成单空格。 */
    fun parse(repo: String, line: String): Line =
        if (line.startsWith(FAIL_PREFIX)) {
            Line(repo.trim(), false, cleanDetail(line.removePrefix(FAIL_PREFIX)))
        } else {
            Line(repo.trim(), true, line.trim())
        }

    /**
     * 清理原因文案：去首尾空白，内部 `\r?\n` 与连续空白折叠为单个空格；全空白返回空串。
     */
    private fun cleanDetail(raw: String): String =
        raw.trim().replace(WS, " ")

    /**
     * 分组输出：失败段置顶（逐个列源名 + 原因），成功段在后（逐条列原样结果）。
     * 全成功时不出现失败段；全失败只列失败；空列表返回空串（调用方回退默认文案）。
     * 源名为空兜底「未命名源」；失败原因为空兜底「无原因」；成功详情为空白兜底「无详情」。
     */
    fun format(lines: List<Line>): String {
        val fails = lines.filter { !it.ok }
        val oks = lines.filter { it.ok }
        val sb = StringBuilder()
        if (fails.isNotEmpty()) {
            sb.append("失败 ${fails.size} 个：")
            for (f in fails) {
                sb.append("\n· ")
                    .append(f.name.trim().ifEmpty { "未命名源" })
                    .append("：")
                    .append(f.detail.ifBlank { "无原因" })
            }
        }
        if (oks.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append("成功 ${oks.size} 个：")
            for (o in oks) sb.append("\n· ").append(o.detail.ifBlank { "无详情" })
        }
        return sb.toString()
    }
}
