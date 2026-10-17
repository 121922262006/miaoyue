package com.dsh.comic

/**
 * 阅读器屏幕方向偏好（纯逻辑，可单测）。
 *
 * 场景：躺着/侧卧看漫画时手机老是跟着重力翻来翻去，很烦；蹲马桶单手持机也一样。
 * 给一个"锁定方向"的选项，不必去改系统旋转锁定（那样会影响别的 App）。
 * Android 侧的取向常量在 Activity 里映射，这里只做取值归一化，保持可 JVM 单测。
 */
object OrientationLock {

    /** 跟随系统（默认，保持原有行为）。 */
    const val FOLLOW = 0
    /** 锁定竖屏。 */
    const val PORTRAIT = 1
    /** 锁定横屏（平板/双页阅读常用）。 */
    const val LANDSCAPE = 2

    /** 非法/越界值一律回落到「跟随系统」——坏偏好不该把界面锁死。 */
    fun sanitize(mode: Int): Int = if (mode in FOLLOW..LANDSCAPE) mode else FOLLOW

    /** 是否需要强制方向。 */
    fun isLocked(mode: Int): Boolean = sanitize(mode) != FOLLOW

    /** 设置项右摘要文案。 */
    fun label(mode: Int): String = when (sanitize(mode)) {
        PORTRAIT -> "锁定竖屏"
        LANDSCAPE -> "锁定横屏"
        else -> "跟随系统"
    }
}
