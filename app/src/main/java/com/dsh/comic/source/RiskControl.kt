package com.dsh.comic.source

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * R47 / A-07：站点风控门控（429 / 业务码 210）。
 *
 * - 纯函数判定：命中 429 或业务码 210 时，若能拿到 1–60s 的短等待（`Retry-After` 头 /
 *   限流提示文本秒数）→ [Hit.ShortWait]（短等待后重试，不进冷却）；
 *   否则 → [Hit.Block]（冷却 [COOLDOWN_MS] 1 小时）。
 * - 403 不纳入风控闸门（与参考实现一致，留给真机实测后再定）。
 * - 命中结果编码进 `FetchException` 消息前缀（`RISK_WAIT:<ms>` / `RISK_BLOCK:<ms>`），
 *   由 [com.dsh.comic.DownloadQueue] 解码后执行：同源在途任务全部停排、任务写 `nextRetryAt=until`，
 *   到点由队列定时器自动恢复；手动重试立即解除该源冷却。
 * - 冷却状态仅进程内内存（进程重启即解除；回前台不主动解除，等冷却到期）。
 */
object RiskControl {

    /** 风控冷却时长：1 小时。 */
    const val COOLDOWN_MS = 60 * 60 * 1000L
    /** 短等待重试区间：1–60 秒。 */
    const val SHORT_WAIT_MIN_MS = 1_000L
    const val SHORT_WAIT_MAX_MS = 60_000L
    /** 业务风控码。 */
    const val BUSINESS_CODE = 210

    internal const val SIGNAL_WAIT = "RISK_WAIT:"
    internal const val SIGNAL_BLOCK = "RISK_BLOCK:"

    /** 命中判定结果。 */
    sealed class Hit {
        /** 短等待后重试（不进入 1h 冷却）。 */
        data class ShortWait(val waitMs: Long) : Hit()
        /** 进入冷却（通常 1h），同源在途任务全部停排。 */
        data class Block(val waitMs: Long) : Hit()
        object None : Hit()
    }

    /** 解析 `Retry-After`（秒数或 HTTP-date）为等待毫秒；无法解析返回 null。 */
    fun parseRetryAfter(value: String?, nowMs: Long): Long? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        raw.toLongOrNull()?.let { secs ->
            if (secs < 0) return null
            return secs * 1000L
        }
        val dateMs = parseHttpDateMs(raw) ?: return null
        return (dateMs - nowMs).coerceAtLeast(0L)
    }

    private fun parseHttpDateMs(s: String): Long? = runCatching {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        fmt.isLenient = false
        fmt.parse(s)?.time
    }.getOrNull()

    /** 从限流提示文本里提取等待秒数（钳位 1–60s）；提取不到返回 null。 */
    fun parseWaitFromText(body: String?): Long? {
        if (body.isNullOrEmpty()) return null
        val zh = Regex("(?:等待|稍后|冷却|请)[^0-9]{0,6}?(\\d{1,3})\\s*(?:秒|s\\b|sec)", RegexOption.IGNORE_CASE)
            .find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val en = zh ?: Regex("(?:wait|retry)[^0-9]{0,8}?(\\d{1,3})\\s*(?:s\\b|sec|second)", RegexOption.IGNORE_CASE)
            .find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val sec = en ?: return null
        return (sec * 1000L).coerceIn(SHORT_WAIT_MIN_MS, SHORT_WAIT_MAX_MS)
    }

    /** 响应体是否是业务风控码（JSON 中 `"code":210`）；只对短文本判断避免误伤大正文。 */
    fun isBusinessRiskCode(body: String?): Boolean {
        if (body == null || body.isEmpty() || body.length > 2048) return false
        return Regex("\"code\"\\s*:\\s*$BUSINESS_CODE\\b").containsMatchIn(body)
    }

    /**
     * 命中判定（纯函数）：
     * - 仅 429 或业务码 210 视为风控命中；403 / 404 / 5xx 等一律 [Hit.None]；
     * - 有 1–60s 的 `Retry-After` 或提示文本秒数 → [Hit.ShortWait]；
     * - 否则 → [Hit.Block]（[COOLDOWN_MS]）。
     */
    fun classify(code: Int, retryAfter: String?, body: String?, nowMs: Long): Hit {
        val risk = code == 429 || isBusinessRiskCode(body)
        if (!risk) return Hit.None
        val headerWait = parseRetryAfter(retryAfter, nowMs)
            ?.takeIf { it in SHORT_WAIT_MIN_MS..SHORT_WAIT_MAX_MS }
        val wait = headerWait ?: parseWaitFromText(body)
        return if (wait != null) Hit.ShortWait(wait) else Hit.Block(COOLDOWN_MS)
    }

    /** 把命中结果编码成异常消息前缀；无需信号返回 null。 */
    fun signal(hit: Hit): String? = when (hit) {
        is Hit.ShortWait -> "$SIGNAL_WAIT${hit.waitMs}"
        is Hit.Block -> "$SIGNAL_BLOCK${hit.waitMs}"
        Hit.None -> null
    }

    /** 从异常消息里解码风控信号；没有或格式不合法返回 null。 */
    fun decodeSignal(message: String?): Hit? {
        if (message.isNullOrEmpty()) return null
        val trimmed = message.trim()
        val wait = trimmed.startsWith(SIGNAL_WAIT)
        val block = trimmed.startsWith(SIGNAL_BLOCK)
        if (!wait && !block) return null
        val prefix = if (wait) SIGNAL_WAIT else SIGNAL_BLOCK
        val num = trimmed.removePrefix(prefix).substringBefore(' ').toLongOrNull() ?: return null
        if (num <= 0) return null
        return if (wait) Hit.ShortWait(num) else Hit.Block(num)
    }

    // - ----- ----- ----- 在内存里的源级冷却闸门 ----- ----- -----

    private val blockedUntil = ConcurrentHashMap<String, Long>()
    private val blockReason = ConcurrentHashMap<String, String>()

    /** 让某个源进入冷却，返回冷却截止时间戳（已有更长冷却则保留更长的）。 */
    fun block(key: String, waitMs: Long, nowMs: Long = System.currentTimeMillis(), why: String = "触发网站风控"): Long {
        val until = nowMs + waitMs.coerceAtLeast(SHORT_WAIT_MIN_MS)
        val merged = blockedUntil.compute(key) { _, old -> if (old != null && old > until) old else until } ?: until
        blockReason[key] = why
        return merged
    }

    fun blockedUntil(key: String): Long = blockedUntil[key] ?: 0L

    fun isBlocked(key: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        blockedUntil(key) > nowMs

    fun remainingMs(key: String, nowMs: Long = System.currentTimeMillis()): Long =
        (blockedUntil(key) - nowMs).coerceAtLeast(0L)

    fun reason(key: String): String = blockReason[key].orEmpty()

    /** 手动重试 / 解除冷却。 */
    fun clear(key: String) {
        blockedUntil.remove(key)
        blockReason.remove(key)
    }

    fun clearAll() {
        blockedUntil.clear()
        blockReason.clear()
    }

    /** 冷却剩余时长的人类可读文案（用于队列任务备注）。 */
    fun describeRemaining(remainingMs: Long): String {
        if (remainingMs <= 0L) return ""
        val minutes = (remainingMs + 59_999L) / 60_000L
        return if (minutes >= 60L) "${minutes / 60} 小时 ${minutes % 60} 分钟" else "$minutes 分钟"
    }
}