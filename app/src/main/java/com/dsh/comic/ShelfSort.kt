package com.dsh.comic

/**
 * 书架排序（纯逻辑，不碰 Context，便于 JVM 单测）。
 *
 * ★ 为什么值得单独抽出来：
 * 排序分支原来嵌在 `LibraryActivity.applyFilter()` 的 `sortedWith { }` 里，
 * 而那段同时掺着私密锁、合集筛选、关键词匹配、四个 tab 的过滤，
 * 整块进不了单测。排序写反的症状是「书架顺序不对」——**不崩、不报错**，
 * 只是用户觉得别扭，这类错几乎不会被当成 bug 报上来，也最容易在重构时被改错。
 *
 * ★ 为什么用 lambda 注入而不是直接读 Prefs：
 * `SORT_RECENT` 要读「最近打开时间」，那是 SharedPreferences（依赖 Context）。
 * 注入取值函数后，这一层就能在纯 JVM 里测，也能让调用方在排序期间缓存取值
 * （见 `applyFilter` 里的 openedAtCache）。
 */
object ShelfSort {

    /**
     * @param mode     `Prefs.SORT_*` 之一
     * @param title    取书名（走 `NaturalOrder`，让「第 2 卷」排在「第 10 卷」前面）
     * @param size     取字节数
     * @param key      取进度键（用于查最近打开时间/首见时间/置顶）
     * @param openedAt 取「最近打开时间戳」，0 表示没打开过
     * @param addedAt  取「首见时间戳」（ShelfMeta.firstSeen），0 表示未知（排最后）
     * @param progress 取阅读阶段：0 未读 / 1 进行中 / 2 已读（ReadProgress 归档）
     * @param pinned   是否置顶 —— **任何排序模式**下置顶书都压到最前
     */
    fun <T> comparator(
        mode: Int,
        title: (T) -> String,
        size: (T) -> Long,
        key: (T) -> String,
        openedAt: (String) -> Long,
        addedAt: (String) -> Long = { 0L },
        progress: (T) -> Int = { 0 },
        pinned: (T) -> Boolean = { false },
    ): Comparator<T> {
        val base = Comparator<T> { a, b ->
            when (mode) {
                // 倒序：用取负而不是交换参数，保持「相等时仍是 0」的语义
                Prefs.SORT_NAME_DESC -> -NaturalOrder.compare(title(a), title(b))
                // 最近打开的排前面：是 b 比 a，别写反
                Prefs.SORT_RECENT -> openedAt(key(b)).compareTo(openedAt(key(a)))
                Prefs.SORT_SIZE -> size(b).compareTo(size(a))
                // 新加入的排前面；没记录的（0）排最后
                Prefs.SORT_ADDED -> addedAt(key(b)).compareTo(addedAt(key(a)))
                // 未读 → 进行中 → 已读；组内按最近阅读（顺看"接下来读什么"）
                Prefs.SORT_UNREAD -> {
                    val byStage = progress(a).compareTo(progress(b))
                    if (byStage != 0) byStage
                    else openedAt(key(b)).compareTo(openedAt(key(a)))
                }
                else -> NaturalOrder.compare(title(a), title(b))
            }
        }
        // 置顶外套：只看 pinned，true 在前；其余交给 base
        return Comparator<T> { a, b ->
            val pa = if (pinned(a)) 0 else 1
            val pb = if (pinned(b)) 0 else 1
            if (pa != pb) pa - pb else base.compare(a, b)
        }
    }
}
