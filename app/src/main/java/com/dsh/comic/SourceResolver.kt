package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Book
import com.dsh.comic.source.ComicSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.Calendar

/**
 * 多源选源（发现页「点推荐书自动找可用源」的后端逻辑）。
 *
 * 流程：书名 → 并发搜索所有启用源 → 命中源再并发探测详情（章节数 / 最后更新 / 是否可读）
 * → 加权排序 → 调用方按序打开，失败自动降级到下一个。
 *
 * 排序权重（与产品口径一致：章节多、更新近的排首位）：
 * 0.45 × 章节数(归一) + 0.30 × 更新新鲜度 + 0.15 × 源健康分 + 0.10 × 本地热度
 *
 * 纯逻辑 + 网络，不碰 Android View，便于单测；超时/异常一律视为该源不可用，不拖垮整批。
 */
object SourceResolver {

    data class Candidate(
        val source: ComicSource,
        val book: Book,
        val chapterCount: Int,
        /** 最后更新时间戳（ms）；0 = 无法解析 */
        val updatedAtMs: Long,
        val score: Double,
    )

    private const val CONCURRENCY = 6
    private const val SEARCH_TIMEOUT_MS = 15_000L
    private const val DETAIL_TIMEOUT_MS = 15_000L

    /** 书名相似度：完全相同 1.0；互相包含 0.7；否则 0（过滤搜出来的不相干书）。 */
    fun nameMatch(a: String, b: String): Double {
        val x = a.trim().lowercase()
        val y = b.trim().lowercase()
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        return if (x.contains(y) || y.contains(x)) 0.7 else 0.0
    }

    /**
     * 容错解析源头五花八门的更新时间字符串："" / "10-17" / "3 小时前" / "昨天" / "前天" /
     * "1 周前" / "2 个月前"。
     * 解析不了返回 0（排序时当作最旧，不参与"新鲜"加分）。
     *
     * [now] 可注入以便确定性断言；默认当前时间，行为与原实现一致。
     */
    fun parseTimeMs(raw: String, now: Long = System.currentTimeMillis()): Long {
        val s = raw.trim()
        if (s.isEmpty()) return 0L
        Regex("(\\d+)\\s*(分钟|小时|天|周|个月)前").find(s)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: 0L
            val ms = when (m.groupValues[2]) {
                "分钟" -> 60_000L
                "小时" -> 3_600_000L
                "天" -> 86_400_000L
                "周" -> 7 * 86_400_000L
                else -> 30 * 86_400_000L // 月：按 30 天近似，与新鲜度的天粒度一致
            }
            return (now - n * ms).coerceAtLeast(0L)
        }
        if (s.contains("前天")) return now - 2 * 86_400_000L
        if (s.contains("昨天")) return now - 86_400_000L
        if (s.contains("今天") || s.contains("刚刚")) return now
        Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})").find(s)?.let { m ->
            return calTime(
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 1,
                m.groupValues[3].toIntOrNull() ?: 1
            )
        }
        Regex("(\\d{1,2})-(\\d{1,2})").find(s)?.let { m ->
            val year = Calendar.getInstance().get(Calendar.YEAR)
            return calTime(year, m.groupValues[1].toIntOrNull() ?: 1, m.groupValues[2].toIntOrNull() ?: 1)
        }
        return 0L
    }

    private fun calTime(year: Int, month: Int, day: Int): Long {
        if (year <= 0) return 0L
        return runCatching {
            Calendar.getInstance().apply {
                set(year, (month - 1).coerceIn(0, 11), day.coerceIn(1, 31), 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }.getOrDefault(0L)
    }

    /** 更新新鲜度：7 天内接近 1，越久越趋 0。 */
    internal fun freshness(ms: Long, now: Long): Double {
        if (ms <= 0) return 0.0
        val days = ((now - ms).coerceAtLeast(0L)) / 86_400_000.0
        return 1.0 / (1.0 + days / 7.0)
    }

    /**
     * 加权评分（口径与产品一致：章节多、更新近的排首位）：
     * 0.45 × 章节数(归一) + 0.30 × 更新新鲜度 + 0.15 × 源健康分 + 0.10 × 本地热度 × 匹配度。
     * [now] 可注入以便确定性断言；权重与归一上限未改。
     */
    internal fun score(
        chapterCount: Int,
        updatedAtMs: Long,
        healthScore: Int,
        hot: Int,
        match: Double,
        now: Long = System.currentTimeMillis(),
    ): Double =
        0.45 * (chapterCount.coerceAtMost(500) / 500.0) +
            0.30 * freshness(updatedAtMs, now) +
            0.15 * (healthScore.coerceIn(0, 100) / 100.0) +
            0.10 * (hot.coerceAtMost(50) / 50.0) * match

    /** 找候选：并发搜索 + 并发探详情，返回按加权分降序的可用源（失败/不匹配已剔除）。 */
    suspend fun resolve(
        ctx: Context,
        bookName: String,
        sources: List<ComicSource>,
    ): List<Candidate> = coroutineScope {
        if (bookName.isBlank() || sources.isEmpty()) return@coroutineScope emptyList()
        val gate = Semaphore(CONCURRENCY)
        val now = System.currentTimeMillis()

        val found = sources.map { s ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    runCatching {
                        withTimeout(SEARCH_TIMEOUT_MS) { SourceEngine.search(s, bookName) }
                    }.getOrNull()
                        ?.mapNotNull { b ->
                            val m = nameMatch(bookName, b.name)
                            if (m <= 0.0) null else Triple(s, b, m)
                        }
                        ?: emptyList()
                }
            }
        }.awaitAll().flatten()

        found.map { (s, b, m) ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    val detail = runCatching {
                        withTimeout(DETAIL_TIMEOUT_MS) { SourceEngine.detail(s, b) }
                    }.getOrNull() ?: return@withPermit null
                    val chapters = detail.second
                    if (chapters.isEmpty()) return@withPermit null
                    val updated = chapters.mapNotNull { c -> parseTimeMs(c.time).takeIf { it > 0 } }.maxOrNull()
                        ?: parseTimeMs(b.updateTime)
                    val finalScore = score(
                        chapterCount = chapters.size,
                        updatedAtMs = updated,
                        healthScore = s.healthScore,
                        hot = HotStats.hits(ctx, bookName),
                        match = m,
                        now = now,
                    )
                    Candidate(s, b, chapters.size, updated, finalScore)
                }
            }
        }.awaitAll().filterNotNull().sortedByDescending { it.score }
    }
}
