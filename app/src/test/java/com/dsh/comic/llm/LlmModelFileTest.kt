package com.dsh.comic.llm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [LlmModelManager.isDownloaded] 的「文件头」这一层（Robolectric）。
 *
 * ★ 为什么需要：
 *   设置页对每个模型都调一次 `isDownloaded` 决定显示「已下载，点按启用」还是「下载」。
 *   原来它只比大小 —— 一个「大小对得上但不是 GGUF」的文件会被显示成"已下载"，
 *   用户点启用 → 加载失败 → 提示「文件已保留」→ 文件永远留着，每次点都失败，
 *   而唯一的删除入口在同一个菜单里，用户不知道要删。判成"未下载"才能自愈
 *   （重新下载会覆盖坏文件）。
 *
 * ★ 为什么用假的 approxBytes = 64：
 *   真模型 1.1 GB，测试里不可能造。大小校验的带宽是 `max(1MB, 10%)`，
 *   所以 64 字节的文件照样能通过大小校验 —— 正好把「头校验」这一层单独隔离出来测。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LlmModelFileTest {

    private lateinit var ctx: Context

    /** 探针模型：不在 bundledModels 里，避免测试碰到真实模型位。 */
    private val probe = LlmModelManager.Model(
        id = "probe-test-only",
        name = "探针",
        url = "",
        sha256 = "",
        approxBytes = 64L,
        minRamMb = 0,
    )

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        LlmModelManager.dir(ctx).deleteRecursively()
    }

    private fun write(bytes: ByteArray) {
        val f = LlmModelManager.file(ctx, probe)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
    }

    private fun ggufHeader(version: Long = 3, size: Int = 64): ByteArray {
        val b = ByteArray(size)
        "GGUF".toByteArray(Charsets.US_ASCII).copyInto(b, 0, 0, 4)
        b[4] = (version and 0xFF).toByte()
        b[5] = ((version shr 8) and 0xFF).toByte()
        b[6] = ((version shr 16) and 0xFF).toByte()
        b[7] = ((version shr 24) and 0xFF).toByte()
        return b
    }

    @Test
    fun `文件不存在时不是已下载`() {
        assertFalse(LlmModelManager.isDownloaded(ctx, probe))
    }

    @Test
    fun `正常的 GGUF 头算已下载`() {
        write(ggufHeader())
        assertTrue(LlmModelManager.isDownloaded(ctx, probe))
    }

    @Test
    fun `大小对得上但内容是网页时不算已下载`() {
        // 核心回归：以前这里返回 true
        write("<html><body>429 Too Many Requests</body></html>".toByteArray().copyOf(64))
        assertFalse(LlmModelManager.isDownloaded(ctx, probe))
    }

    @Test
    fun `空文件不算已下载`() {
        write(ByteArray(0))
        assertFalse(LlmModelManager.isDownloaded(ctx, probe))
    }

    @Test
    fun `大小差太远时不算已下载`() {
        // 带宽是 max(1MB, 10%)，所以要比 64 字节大出 1MB 以上才算"差太远"
        write(ggufHeader(size = 2 * 1024 * 1024))
        assertFalse(LlmModelManager.isDownloaded(ctx, probe))
    }

    @Test
    fun `换成坏文件后再换成好文件能自愈`() {
        // 这就是把"坏文件判成已下载"改成"判成未下载"的收益：
        // 用户重新下载/导入一次就能恢复，不需要先找到删除按钮。
        write("<html>error</html>".toByteArray().copyOf(64))
        assertFalse(LlmModelManager.isDownloaded(ctx, probe))
        write(ggufHeader())
        assertTrue(LlmModelManager.isDownloaded(ctx, probe))
    }

    @Test
    fun `版本不认识的 GGUF 不算已下载`() {
        // 头是对的但版本 v9：本机加载不了，不该显示"已下载，点按启用"
        write(ggufHeader(version = 9))
        assertFalse(LlmModelManager.isDownloaded(ctx, probe))
    }

    @Test
    fun `同目录里残留的 part 文件不影响判定`() {
        write(ggufHeader())
        val part = java.io.File(LlmModelManager.file(ctx, probe).path + ".part")
        part.writeBytes(ByteArray(1024))
        assertTrue("残留 .part 不该让正式文件失效", LlmModelManager.isDownloaded(ctx, probe))
    }

    // ---------- v0.13.465：完整 .part 直接就位（不再发 Range → 不再 416 死循环） ----------

    private fun partOf(m: LlmModelManager.Model) =
        java.io.File(LlmModelManager.file(ctx, m).path + ".part")

    @Test
    fun `完整的 part 直接校验就位 不再发请求`() {
        // 不可达地址：只要走了网络就一定失败 —— 成功说明是本地校验后直接就位
        val m = probe.copy(url = "http://127.0.0.1:1/never-reached.gguf")
        partOf(m).parentFile?.mkdirs()
        partOf(m).writeBytes(ggufHeader())
        val r = kotlinx.coroutines.runBlocking { LlmModelManager.download(ctx, m) }
        assertTrue("完整 .part 应直接就位: $r", r is LlmModelManager.DownloadResult.Ok)
        assertTrue(LlmModelManager.isDownloaded(ctx, m))
        assertFalse("就位后 .part 应消失", partOf(m).exists())
    }

    @Test
    fun `part 哈希不符不直接就位`() {
        val m = probe.copy(url = "http://127.0.0.1:1/never-reached.gguf", sha256 = "0".repeat(64))
        partOf(m).parentFile?.mkdirs()
        partOf(m).writeBytes(ggufHeader())
        val r = kotlinx.coroutines.runBlocking { LlmModelManager.download(ctx, m) }
        assertTrue("哈希不符不能就位: $r", r is LlmModelManager.DownloadResult.Failed)
        assertFalse(LlmModelManager.isDownloaded(ctx, m))
        assertTrue(".part 应保留（网络失败可续传）", partOf(m).exists())
    }
}
