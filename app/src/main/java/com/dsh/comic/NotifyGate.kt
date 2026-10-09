package com.dsh.comic

/**
 * 通知可用性判断。
 *
 * ★ 2026-10-10（钉子）：`AndroidManifest` 里声明了 `POST_NOTIFICATIONS`，
 *   但代码**从不申请、也不检查** —— Android 13+（API 33）上没授权的通知会被**静默丢弃**，
 *   于是"追更"永远不会提醒，用户只会觉得"这功能坏了"（而且没有任何报错）。
 *   本机是 Android 12，测不出来，属于最难发现的那类问题。
 *
 * 纯逻辑，便于单测（真机上 Android 13 的行为不好造）。
 */
object NotifyGate {

    const val SDK_TIRAMISU = 33

    enum class Action {
        /** 通知可用，什么都不用做 */
        NONE,

        /** 还没授权且系统还愿意弹窗 → 直接申请 */
        REQUEST,

        /** 系统不会再弹窗（13 以下没有运行时权限 / 已被永久拒绝）→ 引导去系统设置 */
        OPEN_SETTINGS,
    }

    /**
     * @param sdkInt  Build.VERSION.SDK_INT
     * @param enabled 系统里这个 App 的通知当前是否开启（areNotificationsEnabled）
     * @param mayAsk  系统是否还愿意弹权限窗（shouldShowRequestPermissionRationale 的反面；
     *                13 以下没有这个权限，传 false 即可）
     */
    fun plan(sdkInt: Int, enabled: Boolean, mayAsk: Boolean = true): Action = when {
        enabled -> Action.NONE
        sdkInt >= SDK_TIRAMISU && mayAsk -> Action.REQUEST
        else -> Action.OPEN_SETTINGS
    }

    /** 给用户看的一句话（说明"为什么没提醒"）。 */
    fun hint(action: Action): String = when (action) {
        Action.NONE -> ""
        Action.REQUEST -> "通知权限还没给：不给的话，追更发现新章也不会提醒你。"
        Action.OPEN_SETTINGS -> "系统里这个 App 的通知是关着的，追更发现新章不会提醒。点这里去打开。"
    }
}
