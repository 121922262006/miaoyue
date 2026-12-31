package com.dsh.comic.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * R74 / B-05：网络诊断探针（图片级，参考 EasyCopy `lib/services/network_diagnostics.dart:16-69`）。
 *
 * 要回答的问题：一张抓不到的图，到底是「站点防盗链（必须带 Referer）」「连图片地址都 404」
 * 「被站拒绝（403）」「返回的不是图片（验证码 / 错误页）」还是「网络到不了」。
 *
 * 做法：
 * - `Range: bytes=0-31` 只要首包 32 字节（**绝不触发整图下载**）；服务端不支持 Range 时以 200 整份返回，
 *   这里也只读前 32 字节就关连接，并在结果里标注「Range 不支持，已退化整取首包」；
 * - 双探：第一次按正常取图头（`ImageHeaders.merge` 结果，含 Referer）；第二次**去掉 Referer** 再发一次。
 *   两次结果对比即可区分「可访问 / 仅带 Referer 可用（防盗链）/ 不带 Referer 反而可用 / 都被拒 / 网络不可达」；
 * - 统计计时、状态码、`Content-Type`、`Content-Range` / `Accept-Ranges`、首 16 字节 hex；错误也留痕
 *   （`FailureLog`，area = `probe`）。
 * - 判定 / 描述 / 记录行都是纯函数（[Attempt] → 文本），单测不碰网络；真实发请求只有 [run]。
 */
object ImageProbe {

    const val RANGE_HEADER = "bytes=0-31"

    /** 报告里展示的首包 hex 字节数。 */
    const val HEAD_BYTES = 16

    /** 实际最多读的字节数（= Range 请求长度）。 */
    const val MAX_READ = 32

    const val AREA = "probe"

    /** 单次探测的结论分类。 */
    enum class Verdict {
        /** 带（不带也会）Referer 都能取到。 */
        OK,
        /** 只有带 Referer 能取到 —— 典型防盗链。 */
        REFERER_REQUIRED,
        /** 带 Referer 反而被拒 / 出错，不带却能取到（Referer 写错？）。 */
        NO_REFERER_ONLY,
        /** 两次都拿到 HTTP 响应但都不是可用的图（403 / 404 / 非图片内容…）。 */
        BLOCKED,
        /** 两次都没拿到 HTTP 响应（超时 / DNS / TLS）。 */
        NETWORK_ERROR,
    }

    /** 一次 Range 探测的结果。 */
    data class Attempt(
        val withReferer: Boolean,
        /** HTTP 状态码；0 = 没拿到响应（见 [error]）。 */
        val code: Int,
        val error: String? = null,
        val contentType: String? = null,
        val contentRange: String? = null,
        val acceptRanges: String? = null,
        /** 首 [HEAD_BYTES] 字节的 hex（不足则全给）。 */
        val headHex: String = "",
        /** 实际读到的字节数（≤ [MAX_READ]）。 */
        val headLen: Int = 0,
        val ms: Long = 0,
    ) {
        val ok: Boolean get() = error == null && code in 200..299
    }

    /** 一次完整诊断（带 / 不带 Referer 各一次；没有 Referer 可对比时第二次为 null）。 */
    data class Report(
        val url: String,
        val withReferer: Attempt,
        val withoutReferer: Attempt?,
        val verdict: Verdict,
        val rangeNote: String,
        val text: String,
        /** 给 FailureLog 的单行（≤200 字）。 */
        val logLine: String,
    )

    // ---------------------------------------------------------------- 纯函数

    fun hexHead(bytes: ByteArray, max: Int = HEAD_BYTES): String {
        val n = minOf(bytes.size, max.coerceAtLeast(0))
        val sb = StringBuilder(n * 2)
        for (i in 0 until n) sb.append(String.format(Locale.ROOT, "%02x", bytes[i].toInt() and 0xFF))
        return sb.toString()
    }

    /** 仅凭响应头判断是不是图片：Content-Type 以 image/ 开头，或首字节命中常见图片魔数。 */
    fun looksLikeImage(contentType: String?, headHex: String): Boolean {
        val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
        if (ct.startsWith("image/")) return true
        val h = headHex.lowercase(Locale.ROOT)
        return h.startsWith("ffd8ff") ||          // JPEG
            h.startsWith("89504e47") ||           // PNG
            h.startsWith("474946") ||             // GIF
            h.startsWith("52494646") ||           // RIFF（WebP）
            h.startsWith("424d") ||               // BMP
            h.startsWith("1a45dfa3")              // WebM / AVIF 容器头
    }

    /** 这次响应是否真的按 Range 返回（206，或 200 但带 `Content-Range: bytes 0-..`）。 */
    fun rangeHonored(code: Int, contentRange: String?): Boolean =
        code == 206 && contentRange?.lowercase(Locale.ROOT).orEmpty().startsWith("bytes ")

    /**
     * Range 退化说明（空串 = 正常按 Range 返回）：
     * - 416：服务器明确拒绝该区间；
     * - 200：服务器忽略 Range，整份返回（我们只读了首包就关）；
     * - 206 但缺 Content-Range：不规范，按不规范记。
     */
    fun rangeNote(code: Int, contentRange: String?): String = when {
        code == 0 -> ""
        rangeHonored(code, contentRange) -> ""
        code == 416 -> "服务端不支持 Range（HTTP 416），已退化整取首包"
        code == 200 -> "服务端忽略 Range，整份返回（仅读首 32 字节即断开，未下载整图）"
        code in 200..299 -> "HTTP $code 但缺 Content-Range，Range 状态不明"
        else -> ""
    }

    /** 单次探测的中文结论。 */
    fun classify(a: Attempt): String {
        if (a.error != null) return "请求失败：${a.error.take(60)}"
        if (a.code == 0) return "无响应"
        return when {
            a.code == 403 -> "被拒（HTTP 403，疑似防盗链 / 需 Cookie）"
            a.code == 404 || a.code == 410 -> "图片不存在（HTTP ${a.code}）"
            a.code == 416 -> "Range 被拒（HTTP 416）"
            a.code !in 200..299 -> "HTTP ${a.code}"
            a.headLen == 0 -> "响应为空（HTTP ${a.code}）"
            !looksLikeImage(a.contentType, a.headHex) ->
                "返回了非图片内容（${a.contentType ?: "无 Content-Type"}）"
            else -> "可访问（HTTP ${a.code}）"
        }
    }

    /** 这次探测是否「真取到了可用的图片首包」（2xx + 有字节 + 看着像图片）。 */
    fun usable(a: Attempt): Boolean =
        a.ok && a.headLen > 0 && looksLikeImage(a.contentType, a.headHex)

    /** 两次探测对比出总判定（纯函数）。 */
    fun verdict(withRef: Attempt, noRef: Attempt?): Verdict {
        val a = usable(withRef)
        val b = noRef != null && usable(noRef)
        if (a && (noRef == null || b)) return Verdict.OK
        if (a && noRef != null && !b) return Verdict.REFERER_REQUIRED
        if (!a && b) return Verdict.NO_REFERER_ONLY
        val netA = withRef.code == 0 && withRef.error != null
        val netB = noRef == null || (noRef.code == 0 && noRef.error != null)
        return if (netA && netB) Verdict.NETWORK_ERROR else Verdict.BLOCKED
    }

    fun verdictLabel(v: Verdict): String = when (v) {
        Verdict.OK -> "可访问"
        Verdict.REFERER_REQUIRED -> "防盗链：仅带 Referer 能取到"
        Verdict.NO_REFERER_ONLY -> "带 Referer 被拒：不带 Referer 反而能取到（检查 Referer 是否写错）"
        Verdict.BLOCKED -> "取不到（看两次探测的 HTTP 状态）"
        Verdict.NETWORK_ERROR -> "网络不可达（超时 / DNS / TLS）"
    }

    private fun describeOne(title: String, a: Attempt, note: String): String = buildString {
        append(title).append("：").append(classify(a))
        if (a.ms > 0) append(" · ${a.ms}ms")
        if (a.contentType != null) append(" · ").append(a.contentType)
        if (a.contentRange != null) append(" · Content-Range=").append(a.contentRange)
        if (a.acceptRanges != null) append(" · Accept-Ranges=").append(a.acceptRanges)
        if (a.headHex.isNotEmpty()) append(" · 首字节=").append(a.headHex).append("（共读 ${a.headLen} 字节）")
        if (note.isNotEmpty()) append(" · ").append(note)
    }

    /** 多行报告（弹窗展示用）。 */
    fun describe(url: String, withRef: Attempt, noRef: Attempt?): String {
        val v = verdict(withRef, noRef)
        return buildString {
            append("判定：").append(verdictLabel(v)).append("\n")
            append("地址：").append(url.take(120)).append("\n")
            append(describeOne("带 Referer", withRef, rangeNote(withRef.code, withRef.contentRange))).append("\n")
            if (noRef != null) {
                append(describeOne("不带 Referer", noRef, rangeNote(noRef.code, noRef.contentRange)))
            } else {
                append("不带 Referer：未探测（正常取图头里本来就没有 Referer）")
            }
        }
    }

    /** 给 FailureLog 的单行留痕（≤200 字，不含换行）。 */
    fun logLine(url: String, withRef: Attempt, noRef: Attempt?): String {
        val v = verdict(withRef, noRef)
        val sb = StringBuilder()
        sb.append("[").append(v.name).append("] ")
        sb.append("带Ref=").append(withRef.code).append("/").append(withRef.ms).append("ms")
        if (noRef != null) sb.append(" 无Ref=").append(noRef.code).append("/").append(noRef.ms).append("ms")
        sb.append(" · ").append(verdictLabel(v))
        sb.append(" · ").append(url.take(90))
        return sb.toString().take(200)
    }

    /** 正常取图头里的 Referer（大小写不敏感）；没有则 null。 */
    fun refererOf(headers: Map<String, String>): String? =
        headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }

    /** 去掉所有 Referer（大小写不敏感）。 */
    fun stripReferer(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { !it.equals("Referer", ignoreCase = true) }

    // ---------------------------------------------------------------- 真实探测

    private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /**
     * 对 [url] 做双探（带参考头一次；若参考头里有 Referer 再去掉 Referer 探一次）。
     * 不抛异常 —— 网络错误也变成 [Attempt.error] 留在报告里。
     */
    suspend fun run(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient = defaultClient(),
    ): Report = withContext(Dispatchers.IO) {
        val withRef = once(url, headers, client, withReferer = true)
        val hasRef = refererOf(headers) != null
        val noRef = if (hasRef) once(url, stripReferer(headers), client, withReferer = false) else null
        Report(
            url = url,
            withReferer = withRef,
            withoutReferer = noRef,
            verdict = verdict(withRef, noRef),
            rangeNote = rangeNote(withRef.code, withRef.contentRange),
            text = describe(url, withRef, noRef),
            logLine = logLine(url, withRef, noRef),
        )
    }

    private fun once(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient,
        withReferer: Boolean,
    ): Attempt {
        val t0 = System.nanoTime()
        return try {
            val b = Request.Builder().url(url).header("Range", RANGE_HEADER)
            for ((k, v) in headers) {
                if (k.isNotBlank() && v.isNotBlank()) b.header(k, v)
            }
            client.newCall(b.build()).execute().use { resp ->
                val body = resp.body
                val buf = ByteArray(MAX_READ)
                var n = 0
                if (body != null) {
                    runCatching {
                        body.byteStream().use { ins ->
                            while (n < MAX_READ) {
                                val r = ins.read(buf, n, MAX_READ - n)
                                if (r < 0) break
                                n += r
                            }
                        }
                    }
                }
                val ms = (System.nanoTime() - t0) / 1_000_000
                Attempt(
                    withReferer = withReferer,
                    code = resp.code,
                    contentType = resp.header("Content-Type"),
                    contentRange = resp.header("Content-Range"),
                    acceptRanges = resp.header("Accept-Ranges"),
                    headHex = hexHead(buf.copyOf(n)),
                    headLen = n,
                    ms = ms,
                )
            }
        } catch (e: IOException) {
            Attempt(
                withReferer = withReferer,
                code = 0,
                error = e.javaClass.simpleName + (e.message?.let { ":" + it.take(60) } ?: ""),
                ms = (System.nanoTime() - t0) / 1_000_000,
            )
        } catch (e: IllegalArgumentException) {
            Attempt(
                withReferer = withReferer,
                code = 0,
                error = "地址非法",
                ms = (System.nanoTime() - t0) / 1_000_000,
            )
        }
    }
}
