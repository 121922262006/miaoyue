package com.dsh.comic

/**
 * 书架格子封面的无障碍描述组装（纯逻辑，便于单测）。
 *
 * 封面图在布局里是零描述（`contentDescription=@null`），读屏用户只能听到书名 TextView；
 * 私密 / 新书 / 收藏位 / 进度角标这些状态也需要在描述里带上。装饰性子树（虚线空框、
 * 新书圆点）由绑定代码标为 `IMPORTANT_FOR_ACCESSIBILITY_NO`，不重复播报。
 */
internal object LibraryA11y {

    /**
     * 书架展示标题：空白 / 纯空白兜底「未命名」。
     *
     * 与通知、失败留痕、Pages 列表的全站书名口径一致；源章节名 / 书名都缺失，
     * 或备份索引里带着空标题时，书架卡片不该渲染成空白标题。
     */
    internal fun displayTitle(title: String): String = title.trim().ifBlank { "未命名" }

    /**
     * 在线更新名单弹窗里的单行文案：书名兜底「未命名」，有预测节奏标签时括注在书名后。
     *
     * 在线登记册可能带着空标题（源章节名 / 书名都缺失，或旧 JSON 里就是空串），
     * 不能在弹窗里列出「《》」；标签为空白时也不挂空括号。
     */
    internal fun formatUpdateLine(title: String, label: String?): String {
        val t = displayTitle(title)
        return if (label.isNullOrBlank()) "《$t》" else "《$t》（$label）"
    }

    /**
     * 自定义设置行（[UiKit.rowChevronPair] / [UiKit.rowActionPair] / [UiKit.rowValue]）的读屏描述：
     * 标题 + 可选当前值，用中文逗号连接；右侧值为空白时不挂多余逗号。
     *
     * 这些行是自己拼的 LinearLayout（不是原生列表项），不设 contentDescription 时
     * TalkBack 只能逐个念子 View，读不出「这一行是干什么的、现在是什么值」。
     */
    fun rowDescription(title: String, value: String?): String {
        val t = displayTitle(title)
        val v = value?.trim().orEmpty()
        return if (v.isEmpty()) t else "$t，$v"
    }

    /**
     * 组装封面内容描述。
     *
     * @param title 书名（空串兜底「未命名」）
     * @param isPrivate 是否私密书
     * @param isNew 是否「新书」标记（7 天内加入且未读）
     * @param badgeText 右下角进度角标文案（已读 / 12/40 / 已选 等；空白则不带）
     * @param isGhost 是否收藏位（无离线副本）
     */
    fun coverDescription(
        title: String,
        isPrivate: Boolean,
        isNew: Boolean,
        badgeText: String,
        isGhost: Boolean,
    ): String {
        val base = displayTitle(title)
        val parts = ArrayList<String>(5)
        parts += base
        if (isPrivate) parts += "私密"
        if (isNew) parts += "新书"
        if (isGhost) parts += "无离线副本"
        if (badgeText.isNotBlank()) parts += badgeText.trim()
        return parts.joinToString("，")
    }
}
