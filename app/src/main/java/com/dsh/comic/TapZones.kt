package com.dsh.comic

/**
 * 点击翻页区的动作判定（纯逻辑，可单测）。
 *
 * 起因：重构点击区时把左右两侧的动作**写反了**（左→右阅读时左侧本该后退、却变成了前进），
 * 而这类错误在真机上要「按一下看看到第几页」才发现。抽出来用一个矩阵把六种预设 ×
 * 阅读方向 × 反转全部锁死。
 */
object TapZones {

    enum class Action { PREV, NEXT, MENU, NONE }

    /**
     * @param zone    预设（见 [Prefs.tapZone]）
     * @param fx      点击位置（0..1，**已应用左右反转**）
     * @param fy      点击位置（0..1，**已应用上下反转**）
     * @param rtl     是否右→左阅读
     */
    fun resolve(zone: Int, rtl: Boolean, fx: Float, fy: Float): Action {
        // 左侧/右侧各自代表什么，只由阅读方向决定
        val left = if (rtl) Action.NEXT else Action.PREV
        val right = if (rtl) Action.PREV else Action.NEXT

        return when (zone) {
            Prefs.TAP_ZONE_L -> if (fy > 0.75f) (if (fx < 0.5f) left else right) else Action.MENU
            Prefs.TAP_ZONE_KINDLE -> when {
                fx < 0.15f -> left
                fx > 0.85f -> right
                else -> Action.MENU
            }
            Prefs.TAP_ZONE_EDGE -> when {
                fx < 0.12f -> left
                fx > 0.88f -> right
                else -> Action.NONE      // 纯阅读预设：中间连工具栏都不弹
            }
            Prefs.TAP_ZONE_HALF -> if (fx < 0.5f) left else right
            // 上下半区：竖切，**不看阅读方向**。上=上一页、下=下一页（拇指够得着），
            // 中间 45%~55% 这条窄带唤工具栏——否则单手方案就没有入口打开工具栏了。
            Prefs.TAP_ZONE_VHALF -> when {
                fy < 0.45f -> Action.PREV
                fy > 0.55f -> Action.NEXT
                else -> Action.MENU
            }
            Prefs.TAP_ZONE_OFF -> Action.NONE
            else -> {
                val third = 1f / 3f
                when {
                    fx < third -> left
                    fx > 2 * third -> right
                    else -> Action.MENU
                }
            }
        }
    }

    /** 归一化坐标 + 反转偏好 → 最终动作（ReaderActivity 用的入口）。 */
    fun resolveRaw(
        zone: Int,
        invertH: Boolean,
        invertV: Boolean,
        rtl: Boolean,
        fx: Float,
        fy: Float,
    ): Action = resolve(
        zone = zone,
        rtl = rtl,
        fx = if (invertH) 1f - fx else fx,
        fy = if (invertV) 1f - fy else fy,
    )
}
