package com.dsh.comic.translate

import android.graphics.Rect

/**
 * 一页里「一个识别单元」的结构化结果 —— 通常对应一个气泡。
 *
 * ## 为什么要结构化（而不只是返回文本）
 * 译文要**覆盖回原气泡**（而不是浮在页外），就必须知道三件事：
 * 气泡在哪（[rect]）、原文是怎么排的（[vertical]）、断行在哪（[lines]）。
 * 少了任何一个，排版就只能"猜"，必然出现溢出或截断。
 *
 * @param rect     文本框（页面像素坐标，左上原点）
 * @param text     整块的原文（日语）
 * @param lines    逐行/逐列原文；竖排时每个元素是一"列"
 * @param vertical true = 竖排（日语漫画最常见的对白排法）
 */
data class Bubble(
    val rect: Rect,
    val text: String,
    val lines: List<String>,
    val vertical: Boolean,
)
