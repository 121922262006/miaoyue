package com.dsh.comic

/**
 * R116：书架批量多选「全选 / 取消全选 / 反选 / 有效选中集」纯规则（纯 Kotlin，不碰 Android SDK）。
 *
 * 口径：批量计数与批量动作统一作用于「当前可见列表里的已选项」（activeSelected），
 * 屏外（被搜索 / 标签 / 合集筛掉的）已选项保留在选中集里但既不展示计数、也不被批量动作误伤；
 * 全选切换与反选也只动当前可见项。
 */
object ShelfSelection {

    /** 当前可见项非空且全部已选。 */
    fun allVisibleSelected(selected: Set<String>, visibleKeys: Collection<String>): Boolean {
        if (visibleKeys.isEmpty()) return false
        return selected.containsAll(visibleKeys.toSet())
    }

    /** 全选切换：已全选可见项则取消可见项，否则把可见项全部并入；非可见已选项不动。 */
    fun toggleAllVisible(selected: Set<String>, visibleKeys: Collection<String>): Set<String> {
        if (visibleKeys.isEmpty()) return selected
        val visible = visibleKeys.toSet()
        return if (allVisibleSelected(selected, visible)) selected - visible else selected + visible
    }

    /** 反选：只翻转当前可见项的选中状态；空可见列表不改选择；连续两次调用还原。 */
    fun invertVisible(selected: Set<String>, visibleKeys: Collection<String>): Set<String> {
        if (visibleKeys.isEmpty()) return selected
        val out = selected.toMutableSet()
        for (key in visibleKeys.toSet()) {
            if (!out.remove(key)) out.add(key)
        }
        return out
    }

    /** 有效选中集 = 已选 ∩ 当前可见（批量计数与所有批量动作的作用范围）。 */
    fun activeSelected(selected: Set<String>, visibleKeys: Collection<String>): Set<String> {
        if (selected.isEmpty() || visibleKeys.isEmpty()) return emptySet()
        val visible = visibleKeys.toSet()
        return selected.filterTo(LinkedHashSet()) { it in visible }
    }

    fun countLabel(activeCount: Int): String = "已选 ${activeCount.coerceAtLeast(0)}"

    fun selectAllLabel(allSelected: Boolean): String = if (allSelected) "取消全选" else "全选"
}
