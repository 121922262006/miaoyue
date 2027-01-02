package com.dsh.comic

/**
 * R113：小说左右翻页模式的定时自动翻页判定（纯逻辑，可单测）。
 *
 * 延续 R104 漫画分页模式自动翻页（[AutoPageTurn]）的交互口径：间隔档位 / 合法档位 /
 * 下一轮间隔全部复用 [AutoPageTurn]（0 = 关闭，1~4 = 3/5/8/12 秒）；小说特有的三类
 * 「此刻不该翻」约束（弹窗打开、加载 / 失败占位页、已到本章最后一页）统一在这里判定，
 * 宿主只按结果计时与调用翻页。
 *
 * 与漫画的差异：小说翻页模式没有长按菜单，开关直接是阅读设置里的「自动翻页间隔」档位；
 * 到本章末页自动停止（不自动跨章），用户手动翻页 / 换章后再恢复计时。
 *
 * 纯 JVM：不碰 Android SDK，可直接单测。
 */
object NovelAutoTurn {

    /** 一次计时到点后的动作。 */
    enum class Act {
        /** 档位关闭 / 不在左右翻页模式：不续排计时器。 */
        IDLE,

        /** 暂时不能翻页（弹窗打开 / 占位页加载中或失败）：按间隔再判。 */
        WAIT,

        /** 翻到下一页。 */
        TURN,

        /** 已在本章最后一页：停止计时，等用户翻页 / 换章后再恢复。 */
        STOP,
    }

    /**
     * 计时到点时该做什么。
     *
     * @param level 小说自动翻页间隔档位（[AutoPageTurn.isValidLevel] 为假视为关闭）
     * @param pageMode 是否左右翻页模式（滚动模式有自己的滚动方式，不自动翻页）
     * @param modalOpen 弹窗 / 菜单是否打开（窗口失焦期间不翻页）
     * @param placeholder 当前是否处于「加载中 / 读取失败」占位页（占位页不是正文）
     * @param page 当前页下标（0 基；负数等非法值视为还没准备好）
     * @param totalPages 当前章总页数（<=0 视为还没准备好）
     */
    fun decide(
        level: Int,
        pageMode: Boolean,
        modalOpen: Boolean,
        placeholder: Boolean,
        page: Int,
        totalPages: Int,
    ): Act {
        if (!AutoPageTurn.isValidLevel(level)) return Act.IDLE
        if (!pageMode) return Act.IDLE
        if (modalOpen) return Act.WAIT
        if (placeholder) return Act.WAIT
        if (totalPages <= 0 || page < 0) return Act.WAIT
        return if (page >= totalPages - 1) Act.STOP else Act.TURN
    }

    /** 下一轮计时间隔（毫秒）；关闭 / 非法档位返回 0（不续排）。 */
    fun delayMs(level: Int): Long = AutoPageTurn.intervalMs(level)
}
