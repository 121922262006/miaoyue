package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * 服务端上色后端的**契约测试**。
 *
 * 这个后端不碰 Bitmap 也能测的部分，恰恰是最容易静默出错的部分：
 *  - 质量档的 `res` / `ensemble` 是服务端 `parse_qs` 的键，两边漂移不会报错，
 *    只会静默退回默认档（用户以为选了「最高」，其实跑的是单 seed）；
 *  - 档位是**存进 Prefs 的 ordinal**，改顺序等于让老用户的配置漂到隔壁档；
 *  - 参数值全部来自真值实测（早期实测），
 *    不是可以随手"调优"的超参 —— 改了就等于换了一档，必须同步文档与实测。
 */
class ServerColorizeBackendTest {

    /**
     * 全局 `refUploaded` 是进程级单例状态：每个用例前后都清空，避免上一个用例
     * 留下的标记串扰（例如 428 自愈用例没收尾时，后面判"缓存为空"的用例会红）。
     */
    @Before
    fun setUp() {
        ServerColorizeBackend.refUploaded.clear()
    }

    @After
    fun tearDown() {
        ServerColorizeBackend.refUploaded.clear()
        // 重试桩与退避参数复位，避免串到同 JVM 的其它用例。
        ServerColorizeBackend.busyPostStub = null
        ServerColorizeBackend.maxBusyRetries = 2
        ServerColorizeBackend.busyBackoffDelaysMs = longArrayOf(1_000, 2_000)
    }

    /**
     * 四档必须与文档 §22.3 那张表**逐值一致**。
     *
     * 表（4 本书真值，单 seed 除最后一档）：
     *   448 → ΔE 17.42 / 1.5s；512 → 16.21 / 2.2s；576 → 14.80 / 2.5s；
     *   576 + 8 seed → 13.52 / 20s。
     *
     * 这条测试的作用是**挡住"顺手调一下"**：640 看着更好（14.24）但会溢出到共享内存
     * （68 秒/页），写进来就等着某天有人问"为什么上色突然变慢十倍"。
     */
    @Test
    fun qualityTableMatchesMeasuredSweep() {
        val expected = mapOf(
            ServerColorizeBackend.Quality.FAST to (448 to 1),
            ServerColorizeBackend.Quality.STANDARD to (512 to 1),
            ServerColorizeBackend.Quality.HIGH to (576 to 1),
            ServerColorizeBackend.Quality.MAX to (576 to 8),
        )
        for ((q, pair) in expected) {
            assertEquals("${q.label} 的 res 必须与 §22.3 实测表一致", pair.first, q.res)
            assertEquals("${q.label} 的 ensemble 必须与 §22.3 实测表一致", pair.second, q.ensemble)
        }
        // 640/704 会溢出（68s / 275s per page），不该出现在任何档里
        for (q in ServerColorizeBackend.Quality.values()) {
            assertTrue("${q.label} 的 res=${q.res} 超过 576 —— 8GB 卡会溢出", q.res <= 576)
            assertTrue("${q.label} 的 ensemble 必须 ≥1", q.ensemble >= 1)
        }
    }

    /**
     * 档位 ordinal 是**落进 Prefs 的值**，顺序即存储格式。
     *
     * 往中间插一档 = 所有老用户的质量设置静默漂到隔壁。要加档只能往末尾追加
     * （或者同时写数据迁移），这条测试就是提醒这件事的。
     */
    @Test
    fun qualityOrdinalsAreStable() {
        assertEquals(0, ServerColorizeBackend.Quality.FAST.ordinal)
        assertEquals(1, ServerColorizeBackend.Quality.STANDARD.ordinal)
        assertEquals(2, ServerColorizeBackend.Quality.HIGH.ordinal)
        assertEquals(3, ServerColorizeBackend.Quality.MAX.ordinal)
    }

    /**
     * Prefs 里的默认值是写死的数字 2（底层不引用后端类型，见 `Prefs.serverColorizeQuality`），
     * 这里钉住它确实等于 HIGH —— 否则"默认档"会在两处各说各话。
     */
    @Test
    fun qualityDefaultsStayInSync() {
        assertEquals(
            "Prefs.serverColorizeQuality 的默认值 2 必须等于 Quality.HIGH.ordinal",
            2, ServerColorizeBackend.Quality.HIGH.ordinal,
        )
        assertEquals(
            "DEFAULT_ORDINAL 必须指向 HIGH",
            ServerColorizeBackend.Quality.HIGH, ServerColorizeBackend.Quality.of(2),
        )
    }

    /** 越界值钳到默认档，不能抛 AIOOBE（Prefs 裸 getInt，旧版本残留值可能越界）。 */
    @Test
    fun outOfRangeQualityFallsBackToDefault() {
        assertEquals(ServerColorizeBackend.Quality.HIGH, ServerColorizeBackend.Quality.of(-1))
        assertEquals(ServerColorizeBackend.Quality.HIGH, ServerColorizeBackend.Quality.of(99))
    }

    /** 从「快」到「最高」必须严格变好：分辨率不降、集成数增加。 */
    @Test
    fun qualityLadderIsMonotonic() {
        val qs = ServerColorizeBackend.Quality.values()
        for (i in 1 until qs.size) {
            val prev = qs[i - 1]
            val cur = qs[i]
            assertTrue(
                "${cur.label} 的 res 不该低于 ${prev.label}",
                cur.res >= prev.res,
            )
            assertTrue(
                "${cur.label} 应该比 ${prev.label} 至少多花一点算力（res 或 ensemble 变大）",
                cur.res > prev.res || cur.ensemble > prev.ensemble,
            )
        }
        // 「最高」= 分辨率不降 + 集成 8 倍，是这条阶梯的顶端
        assertEquals(8, ServerColorizeBackend.Quality.MAX.ensemble)
        assertNotEquals(
            ServerColorizeBackend.Quality.HIGH.res,
            704,
        )
    }

    /** URL 必须把两个质量参数带上，且 book 要编码（书号可能是含 / & 空格的路径哈希）。 */
    @Test
    fun colorizeUrlCarriesQualityAndEncodesBook() {
        val q = ServerColorizeBackend.Quality.MAX
        val url = ServerColorizeBackend.colorizeUrl("http://10.0.0.2:8765", "a/b &c", q)
        assertTrue("必须带 res=$q.res：$url", url.contains("res=${q.res}"))
        assertTrue("必须带 ensemble=${q.ensemble}：$url", url.contains("ensemble=${q.ensemble}"))
        assertTrue("路径 / 必须被编码（否则服务端解析不到 book）：$url", !url.contains("book=a/b"))
        assertTrue("book 参数要在：$url", url.contains("book="))
        assertEquals(
            "服务端 base 不带尾斜杠的约定不该被破坏",
            true, url.startsWith("http://10.0.0.2:8765/colorize?"),
        )
    }

    /** 默认档（HIGH）的 URL 不该带 ensemble=1 之外的惊喜 —— 单 seed 就是 1 次前向。 */
    @Test
    fun defaultQualityIsSingleSeedAt576() {
        val q = ServerColorizeBackend.Quality.of(2)
        assertEquals(576, q.res)
        assertEquals(1, q.ensemble)
        val url = ServerColorizeBackend.colorizeUrl("http://h:1", "b", q)
        assertTrue(url.contains("res=576"))
        assertTrue(url.contains("ensemble=1"))
    }

    /**
     * 428 必须让本地"已上传参考页"标记失效。
     *
     * 真缺陷回归：服务端 LRU 只留 2 本，书被挤掉后再上色会回 428。旧实现里 ensureRef
     * 一看到 `book in refUploaded` 就直接 return true（不重传），于是这本书每一页都
     * 428、每一页都跳过，直到 App 重启 —— 而注释却写着"那时自然重传"。
     * 现在 enhance 的 428 分支先 forgetRef，单测钉住这个清标记的动作。
     */
    @Test
    fun missingReferenceInvalidatesLocalUploadMark() {
        val book = "test-selfheal-book"
        ServerColorizeBackend.refUploaded.add(book)
        assertTrue("前置条件：标记应已写入", ServerColorizeBackend.hasRefUploaded(book))

        ServerColorizeBackend.forgetRef(book)
        assertTrue(
            "收到 428 后必须清掉标记，否则重传被短路、这本书永久 428",
            !ServerColorizeBackend.hasRefUploaded(book),
        )
    }

    /**
     * 413（页面过大）必须单独归类，不能落进 400 的「编码异常」。
     *
     * 服务端把超 8MP 的页回 413；旧 enhance 把所有超限一并说成"不是有效图片（编码异常）"，
     * 页面太大这种尺寸问题被归成文件坏了，错因不成立。纯函数契约测试钉住这个分叉。
     */
    @Test
    fun oversizedPageMapsToSizeErrorNotEncodingError() {
        val reason = ServerColorizeBackend.serverSkipReason(413, "页面过大（超过 8000000 像素）")
        assertTrue("413 必须点出页面过大：$reason", reason.contains("页面过大"))
        assertTrue("413 不能归成编码异常：$reason", !reason.contains("编码异常"))

        val encoding = ServerColorizeBackend.serverSkipReason(400, "not an image")
        assertTrue("400 仍是编码异常：$encoding", encoding.contains("编码异常"))
    }

    /**
     * -1 是网络异常占位（连不上 PC / 传输失败），不是服务端状态码：理由必须说人话，
     * 不能出现「HTTP -1」；text 为 null 时要有兜底文案。
     */
    @Test
    fun transportFailureIsNotReportedAsHttpMinusOne() {
        val reason = ServerColorizeBackend.serverSkipReason(-1, "连接超时")
        assertTrue("-1 不能写成 HTTP -1：$reason", !reason.contains("HTTP -1"))
        assertTrue("-1 要带连接失败原因：$reason", reason.contains("连接服务端失败"))
        assertTrue("-1 要带原始原因文本：$reason", reason.contains("连接超时"))

        val fallback = ServerColorizeBackend.serverSkipReason(-1, null)
        assertTrue("text 为 null 要有兜底文案：$fallback", fallback.contains("网络异常"))
    }

    /**
     * 503 的「服务忙」文案要原样透出，不再套「服务端暂不可用」前缀；
     * 模型未就绪 / 上色失败等其它 503 仍带前缀，text 为 null 回兜底文案。
     */
    @Test
    fun busy503MessageIsPassedThroughWithoutPrefix() {
        val busy = ServerColorizeBackend.serverSkipReason(503, "服务忙：已有请求在排队，请稍后再试")
        assertEquals("busy 文案必须原样透出、不带前缀", "服务忙：已有请求在排队，请稍后再试", busy)
        assertTrue("busy 文案不该被套上「服务端暂不可用」：$busy", !busy.startsWith("服务端暂不可用"))

        val other = ServerColorizeBackend.serverSkipReason(503, "显存不足，拒绝加载模型")
        assertTrue("非 busy 503 仍要带前缀：$other", other.startsWith("服务端暂不可用："))
        assertTrue("非 busy 503 要保留原始原因：$other", other.contains("显存不足"))

        val fallback = ServerColorizeBackend.serverSkipReason(503, null)
        assertEquals("text 为 null 回兜底文案", "服务端暂不可用：模型未就绪", fallback)
    }

    /**
     * `probe` 非成功分支的人话文案（纯函数，不碰网络/日志）：
     * 响应体为空/全空白时不能拼出悬空冒号；非空保留原因并截断 120。
     */
    @Test
    fun probeFailureReasonOmitsTrailingColonWhenBodyBlank() {
        assertEquals(
            "null 响应体不带悬空冒号",
            "服务端返回 HTTP 204（无响应内容）",
            ServerColorizeBackend.probeFailureReason(204, null),
        )
        assertEquals(
            "全空白响应体不带悬空冒号",
            "服务端返回 HTTP 500（无响应内容）",
            ServerColorizeBackend.probeFailureReason(500, "   "),
        )
    }

    @Test
    fun probeFailureReasonKeepsReasonAndTruncatesTo120() {
        val withBody = ServerColorizeBackend.probeFailureReason(500, "模型未就绪")
        assertTrue("非空响应体要带原始原因：$withBody", withBody.startsWith("服务端返回 HTTP 500：模型未就绪"))

        val long = "x".repeat(130)
        val longReason = ServerColorizeBackend.probeFailureReason(500, long)
        assertTrue("超长文本必须截断到 120：${longReason.length}", longReason.length <= "服务端返回 HTTP 500：".length + 120)
        assertTrue("截断后仍带状态码前缀：$longReason", longReason.startsWith("服务端返回 HTTP 500："))
    }

    /**
     * 通用分支与 [probeFailureReason] 同口径：非 null 但全空白的 body 不能拼出悬空冒号；
     * null 同样走「（无响应内容）」；非空保留原因。503/busy 等分支不受影响。
     */
    @Test
    fun serverSkipReasonGenericBlankBodyHasNoDanglingColon() {
        val blank = ServerColorizeBackend.serverSkipReason(500, "   ")
        assertEquals("全空白 body 不带悬空冒号", "服务端返回 HTTP 500（无响应内容）", blank)

        val nullBody = ServerColorizeBackend.serverSkipReason(500, null)
        assertEquals("null body 不带悬空冒号", "服务端返回 HTTP 500（无响应内容）", nullBody)

        val withBody = ServerColorizeBackend.serverSkipReason(500, "boom")
        assertEquals("非空 body 保留原因", "服务端返回 HTTP 500：boom", withBody)
    }

    /**
     * 脚本桩：按调用次序返回队列里的 (code, text)，记录 /colorize 请求次数；退避置 0 不拖慢。
     * 队列耗尽后重复最后一条，便于测「连续 busy 耗尽重试」。
     */
    private fun scriptedStub(queue: List<Pair<Int, String?>>): MutableList<String> {
        val urls = mutableListOf<String>()
        var i = 0
        ServerColorizeBackend.busyPostStub = { url, _ ->
            urls.add(url)
            val (code, text) = queue[i.coerceAtMost(queue.size - 1)]
            i++
            ServerColorizeBackend.Resp(code, null, text)
        }
        ServerColorizeBackend.busyBackoffDelaysMs = longArrayOf(0, 0)
        return urls
    }

    /**
     * busy 503 有界退避：前两次排队忙、第三次 200 → 最终成功，/colorize 共 3 次；
     * 参考页上传不参与这条重试路径。
     */
    @Test
    fun busy503RetriesThenSucceeds() {
        val urls = scriptedStub(
            listOf(
                503 to "服务忙：已有请求在排队，请稍后再试",
                503 to "服务忙：等待超时，请稍后再试",
                200 to null,
            )
        )
        val r = ServerColorizeBackend.postColorizeWithBusyRetry(
            "http://h:1/colorize?book=bk", ByteArray(0),
        )
        assertEquals("第三次应成功", 200, r.code)
        assertEquals("共 3 次 /colorize 请求", 3, urls.size)
        assertTrue("全部走 /colorize：$urls", urls.all { it.contains("/colorize") })
    }

    /**
     * 连续 busy 503：重试耗尽仍回 busy，理由原样「服务忙：…」；总尝试有界（3 次），不无限重试。
     */
    @Test
    fun busy503ExhaustsRetriesWithoutLooping() {
        val urls = scriptedStub(listOf(503 to "服务忙：已有请求在排队，请稍后再试"))
        val r = ServerColorizeBackend.postColorizeWithBusyRetry(
            "http://h:1/colorize?book=bk", ByteArray(0),
        )
        assertEquals("耗尽仍回 busy 503", 503, r.code)
        assertEquals("有界：总尝试 3 次", 3, urls.size)
        val reason = ServerColorizeBackend.serverSkipReason(r.code, r.text)
        assertTrue("理由原样透出「服务忙」：$reason", reason.startsWith("服务忙"))
    }

    /**
     * 非 busy 503（显存不足 / 模型未就绪 / 上色失败）不重试：只发 1 次，理由仍带「服务端暂不可用」前缀。
     */
    @Test
    fun nonBusy503DoesNotRetry() {
        val urls = scriptedStub(listOf(503 to "显存不足，拒绝加载模型"))
        val r = ServerColorizeBackend.postColorizeWithBusyRetry(
            "http://h:1/colorize?book=bk", ByteArray(0),
        )
        assertEquals("非 busy 503 直接返回", 503, r.code)
        assertEquals("不重试：只 1 次请求", 1, urls.size)
        val reason = ServerColorizeBackend.serverSkipReason(r.code, r.text)
        assertTrue("非 busy 仍带前缀：$reason", reason.startsWith("服务端暂不可用："))
        assertTrue("非 busy 保留原始原因：$reason", reason.contains("显存不足"))
    }

    /** busy 判定只认「服务忙」前缀：其它 503 文本、null、非 503 都不算 busy。 */
    @Test
    fun busyPredicateOnlyMatchesServiceBusyText() {
        assertTrue(ServerColorizeBackend.isBusy503(503, " 服务忙：等待超时，请稍后再试"))
        assertFalse(ServerColorizeBackend.isBusy503(503, "显存不足，拒绝加载模型"))
        assertFalse(ServerColorizeBackend.isBusy503(503, null))
        assertFalse(ServerColorizeBackend.isBusy503(428, "服务忙：x"))
    }

    /** 清一本不该误伤别的书（并发跑多本时靠 book key 隔离）。 */
    @Test
    fun forgettingOneBookKeepsOthers() {
        val a = "selfheal-a"
        val b = "selfheal-b"
        ServerColorizeBackend.refUploaded.add(a)
        ServerColorizeBackend.refUploaded.add(b)
        ServerColorizeBackend.forgetRef(a)
        assertTrue(!ServerColorizeBackend.hasRefUploaded(a))
        assertTrue("只清目标书，另一本的标记要保留", ServerColorizeBackend.hasRefUploaded(b))
        ServerColorizeBackend.forgetRef(b)   // 收尾，别污染同 JVM 的其它用例
    }
}
