package com.dsh.comic

/**
 * 单页翻译失败的页内重试状态（v0.13.459）。
 *
 * 只保存「哪一页失败了、失败文案是什么」，由 [ReaderActivity] 负责画浮层。
 * 抽成纯状态类是为了钉住三条容易写坏的规则：
 * 1. 同一页正在翻译（job 活跃）时**不叠加**第二次重试；
 * 2. 翻到别的页，旧页的失败提示自动清掉（提示只属于它那一页）；
 * 3. 该页翻译成功即清除失败态。
 */
internal class TranslateFailureState {

    var page: Int = -1
        private set

    var message: String = ""
        private set

    val showing: Boolean get() = page >= 0

    /** 记录某一页翻译失败；随后 UI 应画出「失败文案 + 重试」。 */
    fun onFailure(page: Int, message: String) {
        this.page = page
        this.message = message
    }

    /** 用户点「重试」：仅当失败的就是当前页且没有任务在跑时才允许。 */
    fun onRetryRequested(page: Int, jobActive: Boolean): Boolean =
        showing && this.page == page && !jobActive

    /** 翻页回调：翻到别的页时清掉旧提示。 */
    fun onPageChanged(page: Int) {
        if (this.page >= 0 && this.page != page) clear()
    }

    /** 该页翻译成功：清掉失败态（成功覆盖原文后不该还挂着「翻译失败」）。 */
    fun onSuccess(page: Int) {
        if (this.page == page) clear()
    }

    fun clear() {
        page = -1
        message = ""
    }
}