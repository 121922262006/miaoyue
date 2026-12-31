package com.dsh.comic

import android.view.KeyEvent

/**
 * 音量键动作判定（纯逻辑，可单测）。
 *
 * 用户调研（venera#250）：『点按和按键（音量键之类的）没法在看完上一话时自动跳转下一话……
 * 我认为按键是很难误触的』。所以在既有「音量键翻页」之上补一档：
 * **到本章第一页/最后一页时，音量键顺势跳到上/下一章**，不用回详情页点。
 */
object VolumeKeyAction {

    enum class Act { IGNORE, PREV_PAGE, NEXT_PAGE, PREV_CHAPTER, NEXT_CHAPTER }

    /** R69 / C-09：外接键盘 / DPad 翻页动作。 */
    enum class NavAct { NONE, PREV_PAGE, NEXT_PAGE }

    /**
     * R69 / C-09：键盘 / DPad 翻页映射。
     *
     * - 左 / 上 / PageUp → 上一页；右 / 下 / PageDown / 空格 → 下一页；
     * - [modalOpen]（弹窗 / 菜单 / 目录 / 设置打开中，或窗口失焦）→ 一律不响应，把按键让给弹窗；
     * - [repeat]（长按连发）→ 不连翻，避免一按住就飞十几页；
     * - 其余键（返回、音量、字母、回车等）→ NONE，交回原路径。
     */
    fun resolveNavKey(keyCode: Int, modalOpen: Boolean, repeat: Boolean = false): NavAct {
        if (modalOpen || repeat) return NavAct.NONE
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> NavAct.PREV_PAGE
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> NavAct.NEXT_PAGE
            else -> NavAct.NONE
        }
    }

    /** [resolveNavKey] 对应的键是否属于「翻页键」（用于决定是否消费事件，含弹窗 / 连发时）。 */
    fun isNavKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_SPACE -> true
        else -> false
    }

    /**
     * @param volumeUp 是否音量上键
     * @param atFirstPage 是否在本章第一页
     * @param atLastPage 是否在本章最后一页
     * @param hasPrevChapter 本章之前还有章（有目录信息才可能为真）
     * @param hasNextChapter 本章之后还有章
     * @param chapterJump 用户是否开启「到章末跳章」
     */
    fun resolve(
        volumeUp: Boolean,
        atFirstPage: Boolean,
        atLastPage: Boolean,
        hasPrevChapter: Boolean,
        hasNextChapter: Boolean,
        chapterJump: Boolean,
    ): Act = if (volumeUp) {
        when {
            !atFirstPage -> Act.PREV_PAGE
            chapterJump && hasPrevChapter -> Act.PREV_CHAPTER
            else -> Act.IGNORE      // 已在第一页又没有上一章：什么都不做（别弹无谓提示）
        }
    } else {
        when {
            !atLastPage -> Act.NEXT_PAGE
            chapterJump && hasNextChapter -> Act.NEXT_CHAPTER
            else -> Act.IGNORE
        }
    }
}
