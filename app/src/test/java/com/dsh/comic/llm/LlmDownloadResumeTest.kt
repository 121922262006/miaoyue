package com.dsh.comic.llm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * 模型下载的断点续传 / 416 恢复（R4 / v0.13.465）。
 *
 * ## 修的是什么
 * `.part` 已经写满全部字节、但没来得及校验/改名（进程被杀、sha256 途中退出）时，
 * 下一次「重试」会拿完整 `.part` 的长度发 `Range: bytes=<总长>-` → 服务器回 **416**。
 * 旧实现：非 2xx 直接返回 Failed，**不删 `.part`**，还报 `keptPartial=false`（提示"点重试会从头下载"）。
 * 结果每次重试都 416，模型永远下不完，提示还在骗人。
 *
 * 现在：下载前先校验 `.part`，完整就直接就位；真 416 则清掉残片并如实告知；
 * 其它非 2xx 的 keptPartial 按磁盘真实状态报。
 *
 * 用裸 `ServerSocket` 起本地 HTTP 服务（同 RemoteTlsIntegrationTest 的做法）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LlmDownloadResumeTest {

    private lateinit var ctx: Context
    private val closers = ArrayList<() -> Unit>()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        LlmModelManager.dir(ctx).deleteRecursively()
    }

    @After
    fun tearDown() {
        closers.forEach { runCatching { it() } }
        LlmModelManager.dir(ctx).deleteRecursively()
    }

    private fun gguf(size: Int = 64): ByteArray {
        val b = ByteArray(size)
        "GGUF".toByteArray(Charsets.US_ASCII).copyInto(b, 0, 0, 4)
        b[4] = 3
        return b
    }

    /** 起一个只回固定应答的裸 HTTP 服务；把收到的请求头交给 [onRequest]。 */
    private fun serve(responses: List<Pair<Int, ByteArray>>, onRequest: (String) -> Unit = {}): Int {
        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        closers += { ss.close() }
        thread(isDaemon = true) {
            for ((code, body) in responses) {
                val sock = runCatching { ss.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val inp = s.getInputStream()
                    val head = ByteArrayOutputStream()
                    while (true) {
                        val b = inp.read()
                        if (b < 0) break
                        head.write(b)
                        if (head.size() >= 4 && head.toString("ISO-8859-1").endsWith("\r\n\r\n")) break
                    }
                    onRequest(head.toString("ISO-8859-1"))
                    val reason = when (code) {
                        200 -> "OK"
                        416 -> "Range Not Satisfiable"
                        503 -> "Service Unavailable"
                        else -> "X"
                    }
                    val out = s.getOutputStream()
                    out.write(
                        ("HTTP/1.1 $code $reason\r\nContent-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                    )
                    out.write(body)
                    out.flush()
                }
            }
        }
        return ss.localPort
    }

    private fun model(port: Int) = LlmModelManager.Model(
        id = "resume-test-only",
        name = "续传探针",
        url = "http://127.0.0.1:$port/model.gguf",
        sha256 = "",
        approxBytes = 64L,
        minRamMb = 0,
    )

    private fun partOf(m: LlmModelManager.Model) =
        File(LlmModelManager.file(ctx, m).path + ".part")

    @Test
    fun `416 清掉残片 下一次从头下载成功`() {
        val reqs = ArrayList<String>()
        val port = serve(listOf(416 to ByteArray(0), 200 to gguf(64))) { reqs += it }
        val m = model(port)
        // 残留一个对不上的 .part（比服务端文件大）：旧实现会一直 416
        partOf(m).parentFile?.mkdirs()
        partOf(m).writeBytes(ByteArray(4096) { 7 })

        val first = runBlocking { LlmModelManager.download(ctx, m) }
        assertTrue("首轮应失败: $first", first is LlmModelManager.DownloadResult.Failed)
        val f1 = first as LlmModelManager.DownloadResult.Failed
        assertTrue("原因应提到 416: ${f1.reason}", f1.reason.contains("416"))
        assertFalse("416 后残片已清掉，不能说保留了进度", f1.keptPartial)
        assertFalse("残片应被删除", partOf(m).exists())
        assertTrue("首轮请求应带 Range", reqs.firstOrNull()?.contains("Range: bytes=4096-") == true)

        val second = runBlocking { LlmModelManager.download(ctx, m) }
        assertTrue("重试应成功: $second", second is LlmModelManager.DownloadResult.Ok)
        assertTrue(LlmModelManager.isDownloaded(ctx, m))
        assertTrue("第二轮不该再带 Range", reqs.getOrNull(1)?.contains("Range:") == false)
    }

    @Test
    fun `503 保留 part 且如实告知可续传`() {
        val port = serve(listOf(503 to ByteArray(0)))
        val m = model(port)
        partOf(m).parentFile?.mkdirs()
        partOf(m).writeBytes(ByteArray(16) { 1 })
        val r = runBlocking { LlmModelManager.download(ctx, m) }
        assertTrue(r is LlmModelManager.DownloadResult.Failed)
        val f = r as LlmModelManager.DownloadResult.Failed
        assertTrue("非 2xx 时 .part 还在，keptPartial 必须为 true", f.keptPartial)
        assertTrue("残片应保留", partOf(m).exists())
    }
}
