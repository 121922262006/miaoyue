package com.dsh.comic

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 自动备份的**纯逻辑**：文件名、保留策略、文案。与 Android 框架无关，可 JVM 单测。
 *
 * ## 为什么写在哪里（`filesDir/backups/`）
 * 自动备份的定位是「误操作/恢复失败时的安全网」，不是「给用户拉出去的文件"——
 * 真要导出到网盘/NAS 用手动「备份全部数据」（SAF）那条路，用户自己选目的地。
 * 写 App 内部目录：**永远可写、不需要任何权限、不会因外部存储被卸载而失败**，
 * 代价是取出来要走 adb 或手动导出。对一个"每天静默跑一次"的兜底功能，可靠 > 方便。
 *
 * ## 保留策略
 * 只留最近 [KEEP] 份（约一周），按文件名里的时间戳排序。
 * 多了没意义（恢复只要最新的一份），白占闪存。
 */
object AutoBackup {

    /** 自动备份文件名前缀 + 后缀（手动导出是 `miaoyue-backup-*.json`，不冲突）。 */
    const val PREFIX = "miaoyue-auto-"
    const val SUFFIX = ".json"

    /** 默认保留份数（约一周的日更）。 */
    const val KEEP = 7

    // R26：SimpleDateFormat 非线程安全，旧实现共享一个 FMT 在多线程格式化/解析时会互相污染；
// 改为每次新建，同时关闭宽松解析并按「解析结果再格式化必须等于原文」校验（拒绝 20261399 这类越界日期）。
    private fun newFormat(): SimpleDateFormat =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { isLenient = false }

    /** 这一时刻该用的文件名。毫秒级时间戳保证连写两次也不会重名。 */
    fun fileName(ts: Long): String = PREFIX + newFormat().format(Date(ts)) + SUFFIX

    /**
     * 从文件名解析时间戳；不是本 App 的自动备份文件返回 null。
     *
     * 保留策略只动**自己的**文件 —— 目录里万一有用户自己放的东西，绝不碰。
     */
    fun tsOfName(name: String): Long? {
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) return null
        val body = name.substring(PREFIX.length, name.length - SUFFIX.length)
        // 规范格式固定 15 字符 yyyyMMdd-HHmmss；不合规的文件名不当自动备份处理（宁可不删）
        if (body.length != 15 || body[8] != '-') return null
        val fmt = newFormat()
        val pos = java.text.ParsePosition(0)
        val date = runCatching { fmt.parse(body, pos) }.getOrNull() ?: return null
        if (pos.index != body.length) return null
        if (fmt.format(date) != body) return null
        return date.time
    }

    /**
     * 该删掉哪些文件（保留最新 [keep] 份）。
     *
     * @param files (文件名, 最后修改时间) 列表，通常来自 `dir.listFiles`
     * @return 要删除的文件名；解析不出时间的旧文件**不删**（保守，宁可攒着）
     */
    fun selectPrune(files: List<Pair<String, Long>>, keep: Int = KEEP): List<String> {
        // R26：keep<=0 也只返回可被识别为自动备份的文件；旧写法把用户放在目录里的其它文件也一并返回，
    // 与「保留策略只动自己的文件」约定矛盾。每个文件名只解析一次。
        val mine = files.mapNotNull { (name, _) -> tsOfName(name)?.let { name to it } }
        if (keep <= 0) return mine.map { it.first }
        return mine.sortedByDescending { it.second }
            .drop(keep)
            .map { it.first }
    }

    /**
     * 「上次备份」的用户可见文案。
     *
     * @param at 上次成功备份的时间戳；0 = 从来没有过
     * @param now 当前时间（单测要能钉死，所以当参数传进来）
     */
    fun describeLast(at: Long, now: Long): String {
        if (at <= 0L) return "从未备份"
        val delta = (now - at).coerceAtLeast(0L)
        val min = TimeUnit.MILLISECONDS.toMinutes(delta)
        val hour = TimeUnit.MILLISECONDS.toHours(delta)
        val day = TimeUnit.MILLISECONDS.toDays(delta)
        return when {
            min < 1 -> "刚刚"
            min < 60 -> "$min 分钟前"
            hour < 24 -> "$hour 小时前"
            else -> "$day 天前"
        }
    }
}
