package com.dsh.comic

/**
 * R119：漫画阅读器系统返回键的分层动作判定（纯逻辑，零 Android import）。
 *
 * 参考 `mihonapp/mihon` / `komikku-app/komikku`（Apache-2.0，只借「返回先收面板再退出」的交互口径，
 * 独立实现、不复制代码）：返回一次只退一步，不连跳两层，也避免菜单还开着就直接退出阅读。
 *
 * 层级顺序：
 * 1. 顶/底栏展开（[barsShown]）→ [Act.CLOSE_BARS] 收起工具栏回到沉浸阅读；
 * 2. 自动翻页运行中（[autoTurnOn]）→ [Act.STOP_AUTO_TURN] 先停自动翻页（不停留在翻页失控状态）；
 * 3. 当前已挂载页面有放大（[zoomed]）→ [Act.RESET_ZOOM] 还原适配缩放；
 * 4. 以上皆无 → [Act.EXIT] 正常退出阅读器。
 *
 * 弹窗/菜单窗口持有焦点时，系统返回事件优先派发给弹窗本身；若仍回调到 Activity，
 * 由调用方（`ReaderActivity` 检查 `windowHasFocus`）直接转交 `super.onBackPressed()`。
 */
object ReaderBackPolicy {

    enum class Act { CLOSE_BARS, STOP_AUTO_TURN, RESET_ZOOM, EXIT }

    /** 按当前会话与视图状态求本次返回键应执行的单一动作。 */
    fun resolve(barsShown: Boolean, autoTurnOn: Boolean, zoomed: Boolean): Act = when {
        barsShown -> Act.CLOSE_BARS
        autoTurnOn -> Act.STOP_AUTO_TURN
        zoomed -> Act.RESET_ZOOM
        else -> Act.EXIT
    }
}
