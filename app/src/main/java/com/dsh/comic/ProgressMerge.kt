package com.dsh.comic

/**
 * 阅读进度合并（换源、以及任何"同一个书换了 key"的场景）。
 *
 * 背景：一本书在旧位置读到第 50 页，换到新位置后 key 变了；新 key 下可能也有历史进度
 * （比如以前在新位置读过第 3 页）。这时候必须决定"以哪边为准"，否则用户会莫名其妙
 * **回到更早的一页** —— 这也是跨设备同步里同样的规则（按"最后阅读时间"取新）。
 *
 * 规则（与 `ProgressSync.merge` 一致，避免两处各写一套）：
 * 1. 一边有进度、另一边没有 → 用有的那边；
 * 2. 两边都有 → **时间新的赢**；
 * 3. 时间相同 → 取页码大的（同样时间下"读得更远"更可能是当前真实位置）。
 *
 * 纯逻辑，可单测。
 */
object ProgressMerge {

    data class Decision(
        /** 两边最终都该用的页码 */
        val page: Int,
        /** 两边最终都该用的时间戳 */
        val at: Long,
        /** 是否发生了实际迁移（false 表示两边本来就一致，不用写盘） */
        val changed: Boolean,
    )

    /**
     * @param pageA/atA 旧 key 的进度（at 为 0 表示没有阅读记录）
     * @param pageB/atB 新 key 的进度
     */
    fun decide(pageA: Int, atA: Long, pageB: Int, atB: Long): Decision {
        val a = pageA.coerceAtLeast(0)
        val b = pageB.coerceAtLeast(0)

        // 只有一边读过：把那一侧的值给两边
        if (atA <= 0L && atB > 0L) return Decision(b, atB, a != b || atA != atB)
        if (atB <= 0L && atA > 0L) return Decision(a, atA, a != b || atA != atB)

        // 两边都没读过：什么都不用做
        if (atA <= 0L && atB <= 0L) return Decision(0, 0L, false)

        // 两边都读过：时间新的赢；时间相同取页码大的
        val page = when {
            atA > atB -> a
            atB > atA -> b
            else -> maxOf(a, b)
        }
        val at = maxOf(atA, atB)
        return Decision(page, at, page != a || page != b || atA != at || atB != at)
    }
}
