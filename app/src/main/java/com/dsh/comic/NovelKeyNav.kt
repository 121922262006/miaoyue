package com.dsh.comic

import android.view.KeyEvent

/**
 * R111：小说阅读器的按键行为判定（纯逻辑，可单测）。
 *
 * 延续 R69 参考 Tachiyomi 系阅读器「音量键 / 外接键盘 / DPad 翻页」的按键映射口径，
 * 补齐 `NovelReaderActivity` 此前只认音量键、不认翻页器的缺口：
 * - 音量键：沿用小说阅读器既有口径（下键下一页、上键上一页），需「正文已就绪 + 开关开启 +
 *   不在朗读中」，否则交回系统调音量；长按连发只消费不连翻；
 * - 外接键盘 / DPad / 蓝牙翻页器：与漫画阅读器共用 [VolumeKeyAction.resolveNavKey] 映射
 *   （左 / 上 / PageUp = 上一页，右 / 下 / PageDown / 空格 = 下一页）；连发只消费不连翻；
 * - 弹窗 / 菜单打开（窗口失焦，[modalOpen]）或正文尚未加载完成：一律不拦，交回原路径。
 *
 * 返回 [Act]：`PASS` 交回系统默认；`CONSUME` 已处理但不翻页（防连发 / 防 DPad 移走焦点）；
 * `PREV_PAGE` / `NEXT_PAGE` 翻页。
 */
object NovelKeyNav {

    enum class Act { PASS, CONSUME, PREV_PAGE, NEXT_PAGE }

    fun resolve(
        keyCode: Int,
        repeat: Boolean = false,
        modalOpen: Boolean = false,
        novelReady: Boolean,
        volKeyEnabled: Boolean,
        ttsPlaying: Boolean,
    ): Act {
        if (modalOpen) return Act.PASS
        if (!novelReady) return Act.PASS

        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            // 朗读中音量键让位给系统音量（与旧行为一致，避免与朗读冲突）
            if (!volKeyEnabled || ttsPlaying) return Act.PASS
            if (repeat) return Act.CONSUME
            return if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) Act.NEXT_PAGE else Act.PREV_PAGE
        }

        if (VolumeKeyAction.isNavKey(keyCode)) {
            return when (VolumeKeyAction.resolveNavKey(keyCode, modalOpen = false, repeat = repeat)) {
                VolumeKeyAction.NavAct.PREV_PAGE -> Act.PREV_PAGE
                VolumeKeyAction.NavAct.NEXT_PAGE -> Act.NEXT_PAGE
                // 连发忽略：仍然消费，免 DPad 把焦点移走（与漫画阅读器同口径）
                VolumeKeyAction.NavAct.NONE -> Act.CONSUME
            }
        }
        return Act.PASS
    }
}
