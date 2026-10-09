package com.dsh.comic

/**
 * 条漫自动切换的**决策逻辑**（纯函数，可单测）。
 *
 * 为什么值得单独抽出来：自动改用户的阅读模式是有打扰的操作，
 * 什么情况下该做、什么情况下绝不该做，必须能被逐条断言，
 * 而不是散落在 Activity 的一堆 if 里。
 *
 * 三条"不打扰"规则：
 * 1. 用户关掉了自动识别 → 不做；
 * 2. 这本书已经有**书籍级覆盖**（说明用户为它专门调过设置）→ 不做；
 * 3. 这本书之前已经自动切过一次（或用户手动改过模式）→ 不做。
 * 三条都过、并且判定确实是条漫，才切。
 */
object WebtoonAuto {

    /**
     * @param autoEnabled 全局「自动识别条漫」开关
     * @param bookOverrideOn 本书是否已有书籍级设置覆盖
     * @param alreadyApplied 本书是否已经自动切过/用户手动改过
     * @param isLongStrip 尺寸判定结果
     */
    fun shouldSwitch(
        autoEnabled: Boolean,
        bookOverrideOn: Boolean,
        alreadyApplied: Boolean,
        isLongStrip: Boolean,
    ): Boolean = autoEnabled && isLongStrip && !bookOverrideOn && !alreadyApplied
}
