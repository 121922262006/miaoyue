package com.dsh.comic.translate

/** 术语类型：影响提示词措辞与是否强制统一。 */
enum class TermType {
    /** 人物姓名（含称谓） */
    NAME,

    /** 地名 / 组织名 */
    PLACE,

    /** 设定术语（招式、道具、专有概念等） */
    TERM,
}

/**
 * 术语表条目：**一个日文形式 → 唯一一个中文译法**。
 *
 * 这是「全书译法统一」的最小约束单元。掩码阶段会把 [ja] 换成占位符，
 * 译完再用 [zh] 换回来 —— 机器翻译引擎根本"看不到"这些词，
 * 也就没有机会把它翻成别的样子。
 *
 * @param ja   日文原文形式（可带称谓，如「佐藤さん」）
 * @param zh   规范中文译法
 * @param type 类型
 * @param note 备注（如「统一用『魔法师』而非『魔导士』）
 */
data class GlossaryEntry(
    val ja: String,
    val zh: String,
    val type: TermType = TermType.TERM,
    val note: String = "",
) {
    init {
        require(ja.isNotBlank()) { "术语日文形式不能为空" }
    }
}
