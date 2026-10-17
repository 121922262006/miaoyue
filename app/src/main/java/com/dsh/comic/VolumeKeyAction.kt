package com.dsh.comic

/**
 * 音量键动作判定（纯逻辑，可单测）。
 *
 * 用户调研（venera#250）：『点按和按键（音量键之类的）没法在看完上一话时自动跳转下一话……
 * 我认为按键是很难误触的』。所以在既有「音量键翻页」之上补一档：
 * **到本章第一页/最后一页时，音量键顺势跳到上/下一章**，不用回详情页点。
 */
object VolumeKeyAction {

    enum class Act { IGNORE, PREV_PAGE, NEXT_PAGE, PREV_CHAPTER, NEXT_CHAPTER }

    /**
     * @param volumeUp         是否音量上键
     * @param atFirstPage      是否在本章第一页
     * @param atLastPage       是否在本章最后一页
     * @param hasPrevChapter   本章之前还有章（有目录信息才可能为真）
     * @param hasNextChapter   本章之后还有章
     * @param chapterJump      用户是否开启「到章末跳章」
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
