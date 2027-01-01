package com.dsh.comic

/**
 * R92：翻页触感反馈判定（参考 TachiyomiSY / Yokai 阅读器开关清单中的翻页触感反馈）。
 *
 * 纯逻辑：只在「开关开启 + 上一次页号已知（>= 0）+ 当前页与上一次不同」时触发，
 * 避免首次进入页面或配置重建时误震。
 */
object PageHaptic {
    fun shouldFire(lastPage: Int, newPage: Int, enabled: Boolean): Boolean {
        if (!enabled) return false
        if (lastPage < 0) return false
        return newPage != lastPage
    }
}
