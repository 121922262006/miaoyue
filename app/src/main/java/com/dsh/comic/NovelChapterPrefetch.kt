package com.dsh.comic

/**
 * R112：小说左右翻页模式的「邻章预读窗口」判定（纯逻辑，可单测）。
 *
 * 参考 Tachiyomi 系阅读器「预加载窗口」思路（只借交互口径、不复制代码、不引依赖）：
 * 此前 `NovelReaderActivity` 只在真的翻到章末 / 章首时才去异步读下一章，左右翻页模式会先停在
 * 一页「正在载入…」占位等 IO 返回。这里把「该不该预读、预读哪一章」抽成纯判断：
 * - 距章末 [AHEAD_PAGES] 页内 → 预读下一章；
 * - 距章首 [AHEAD_PAGES] 页内 → 预读上一章（往回翻同样不卡）；
 * - 两头都满足（短章）时优先下一章（阅读主方向）；
 * - 目标不存在 / 已缓存 / 已在加载 / 已失败 / 本会话已试过 → 不重复发起。
 *
 * 与漫画 `ChapterPrefetch`（跨章连续滚动按页距预取下一章会话）分工不同：
 * 这里服务小说翻页模式的单章正文缓存，不改任何翻页 / 进度口径。
 */
object NovelChapterPrefetch {

    /** 距章界多少页开始预读邻章。 */
    const val AHEAD_PAGES = 2

    enum class Target { NONE, NEXT, PREV }

    /**
     * @param pageIndex 当前页（0 基，章节内）
     * @param pageCount 当前章总页数（<=0 或占位页不预读）
     * @param hasNext 目录里还有下一章
     * @param hasPrev 目录里还有上一章
     * @param nextReady 下一章已缓存 / 正在加载 / 已失败 / 本会话已预读尝试过（不必也不该再发起预读）
     * @param prevReady 同上（上一章）
     * @param ahead 预读窗口（页），非正数视为关闭
     */
    fun decide(
        pageIndex: Int,
        pageCount: Int,
        hasNext: Boolean,
        hasPrev: Boolean,
        nextReady: Boolean = false,
        prevReady: Boolean = false,
        ahead: Int = AHEAD_PAGES,
    ): Target {
        if (ahead <= 0) return Target.NONE
        if (pageCount <= 0) return Target.NONE
        if (pageIndex < 0 || pageIndex >= pageCount) return Target.NONE
        val nearStart = pageIndex < ahead
        val nearEnd = pageIndex >= pageCount - ahead
        // 阅读主方向优先：章末预读下一章压过章首预读上一章
        if (nearEnd && hasNext && !nextReady) return Target.NEXT
        if (nearStart && hasPrev && !prevReady) return Target.PREV
        return Target.NONE
    }
}
