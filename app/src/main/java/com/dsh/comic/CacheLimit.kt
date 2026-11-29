package com.dsh.comic

/**
 * 离线缓存上限的**纯计算**（2026-10-20 从 [Pages.buildCache] 外抽，#6 工程债切片）。
 *
 * 抽出动机与 [Fmt] 相同：这三行逻辑原本嵌在设置页 UI 组装里无法单测，
 * 而它们恰好属于「档位越界 / 边界差一」这一历史上反复出错的家系 ——
 * `RES_LABELS` 少写一项导致档位跳变（见 `SettingsDomainConsistencyTest` 的注释）
 * 就是同一类问题。
 *
 * 边界约定（测试钉死）：
 * - 档位表以 `0`（不限制）开头、严格递增；
 * - `nextMb` 对**不在表里的值**（手工改过 prefs / 旧版本遗留）也能给出下一个合法档位；
 * - 轮转到表尾后回到 `0`（不限制）；
 * - `isOver`：上限为 0（不限制）时永不超限；恰好等于上限不算超。
 */
object CacheLimit {

    /** 可选上限档位（MB），`0` = 不限制。必须严格递增且以 0 开头（测试钉住）。 */
    val STEPS_MB = intArrayOf(0, 512, 1024, 2048, 5120, 10240)

    /** 点一下「切换」后的下一个档位：表外值从 0 起算，表尾轮转回 0。 */
    fun nextMb(currentMb: Int): Int {
        val idx = STEPS_MB.indexOf(currentMb).coerceAtLeast(0)
        return STEPS_MB[(idx + 1) % STEPS_MB.size]
    }

    /** 档位（MB）→ 字节数。 */
    fun limitBytes(currentMb: Int): Long = currentMb.toLong() * 1024 * 1024

    /**
     * 是否超出上限。
     * `currentMb <= 0` 表示「不限制」，永不超；恰好等于上限不算超（`>` 而不是 `>=`）。
     */
    fun isOver(usedBytes: Long, currentMb: Int): Boolean =
        currentMb > 0 && usedBytes > limitBytes(currentMb)
}
