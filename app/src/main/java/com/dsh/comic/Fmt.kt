package com.dsh.comic

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * UI 上重复出现的**格式化逻辑**，从 [Pages] 抽出来的纯函数。
 *
 * 抽（`Pages.kt` 数据准备逻辑外抽）。
 * 抽出的动机不是"文件太长"，而是**这些函数原本无法单测** ——
 * 它们嵌在有 `Activity` 依赖的 [Pages] 里，只能靠肉眼看。
 *
 * 纯函数带来的直接收益：边界值（0、负数、进位）可以一次性钉死，
 * 而这类"差一/进位"错误正是历史上反复出现的那类。
 */
object Fmt {

    /**
     * 字节数 → 人类可读。
     *
     * 边界约定（测试钉死）：
     * - `< 1024` → `"N B"`
     * - `[1024, 1MB)` → `"N KB"`（**整数，不保留小数**）
     * - `>= 1MB` → `"N.N MB"`（一位小数）
     */
    fun bytes(bytes: Long): String = when {
        // R28：固定 Locale.US —— 旧写法用默认 Locale，德语/法语等区域会显示 "1,5 MB"，
// 与中文界面和其它文案（"N KB" / "N 小时 M 分"）不一致。
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    /**
     * 秒数 → 时长文案。
     *
     * 边界约定（测试钉死）：
     * - `<= 0` → `"0 分钟"`（**含负数**，不能出现"-5 秒"）
     * - `[1, 60)` → `"N 秒"`
     * - `[60, 3600)` → `"N 分钟"`（取整，不四舍五入）
     * - `>= 3600` → `"N 小时 M 分"`
     */
    fun duration(seconds: Long): String = when {
        seconds <= 0 -> "0 分钟"
        seconds < 60 -> "$seconds 秒"
        seconds < 3600 -> "${seconds / 60} 分钟"
        else -> "${seconds / 3600} 小时 ${(seconds % 3600) / 60} 分"
    }

    /**
     * 生成 `yyyyMMdd` 形式的日期键（用于按天读阅读统计）。
     *
     * @param offsetDays 相对今天的天偏移，`0` = 今天，`-1` = 昨天
     *
     * 注：这里用 `Locale.US` 是刻意的 —— `yyyyMMdd` 是**机器键**，
     * 不能让地区设置影响数字形式（某些地区会输出非公历年份）。
     */
    fun dayKey(offsetDays: Int = 0): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, offsetDays)
        return SimpleDateFormat("yyyyMMdd", Locale.US).format(cal.time)
    }

    /**
     * 下载队列的摘要文案。
     *
     * @param running 进行中的数量
     * @param queued 排队中的数量
     * @param failed 失败的数量
     */
    fun queueBrief(running: Int, queued: Int, failed: Int): String {
        if (running == 0 && queued == 0 && failed == 0) return "空闲"
        return buildString {
            if (running > 0) append("进行 $running")
            if (queued > 0) { if (isNotEmpty()) append(" · "); append("排队 $queued") }
            if (failed > 0) { if (isNotEmpty()) append(" · "); append("失败 $failed") }
        }
    }
}
