package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [GgufCheck] 的判定逻辑。
 *
 * ★ 为什么值得单独测：
 *   `LlmModelManager` 之前对 1.1~2.1 GB 的下载只有「大小 ±10%」一道防线
 *   （三个内置模型的 `sha256` 全空）。一旦某个文件大小恰好落在带宽内，
 *   它会一路进到推理层，在 native 里报一个和真因无关的错。
 *   这个类就是那道新防线，判错一次要么放过坏文件、要么误杀能用的模型，
 *   两种都不可接受，所以每条分支都得钉住。
 */
class GgufCheckTest {

    /** 造一个最小 GGUF 头：`GGUF` + little-endian u32 版本号。 */
    private fun header(version: Long, magic: String = "GGUF"): ByteArray {
        val b = ByteArray(GgufCheck.HEADER_BYTES)
        magic.toByteArray(Charsets.US_ASCII).copyInto(b, 0, 0, minOf(4, magic.length))
        b[4] = (version and 0xFF).toByte()
        b[5] = ((version shr 8) and 0xFF).toByte()
        b[6] = ((version shr 16) and 0xFF).toByte()
        b[7] = ((version shr 24) and 0xFF).toByte()
        return b
    }

    @Test
    fun `v3 是最常见的当前版本`() {
        val v = GgufCheck.verdict(header(3))
        assertTrue(v.isOk)
        assertEquals(3, (v as GgufCheck.Verdict.Ok).version)
    }

    @Test
    fun `v1 和 v2 也放过`() {
        // v1 已废弃，但网上仍有存量文件；把它判死等于让用户拿不到能用的模型
        assertEquals(1, (GgufCheck.verdict(header(1)) as GgufCheck.Verdict.Ok).version)
        assertEquals(2, (GgufCheck.verdict(header(2)) as GgufCheck.Verdict.Ok).version)
    }

    @Test
    fun `版本 0 判为不认识而不是直接拒绝`() {
        // 魔数对但版本怪，说明"这是 GGUF，只是我不认识"——和"根本不是 GGUF"
        // 是两种病，提示文案要能区分（前者可能是版本太新，后者是文件选错了）
        val v = GgufCheck.verdict(header(0))
        assertTrue(v is GgufCheck.Verdict.UnknownVersion)
        assertEquals(0L, (v as GgufCheck.Verdict.UnknownVersion).version)
    }

    @Test
    fun `未来版本 v4 也判为不认识`() {
        val v = GgufCheck.verdict(header(4))
        assertEquals(4L, (v as GgufCheck.Verdict.UnknownVersion).version)
    }

    @Test
    fun `大端编码的版本号会被识破`() {
        // 规范要求 little-endian。若有人按 big-endian 写 v3（0x00000003 写成 00 00 00 03），
        // 小端读出来是 0x03000000 —— 必须落进"不认识"，不能当成合法 v3 放过去。
        val b = header(3)
        val be = byteArrayOf(b[0], b[1], b[2], b[3], 0, 0, 0, 3)
        val v = GgufCheck.verdict(be)
        assertTrue(v is GgufCheck.Verdict.UnknownVersion)
        assertEquals(0x03000000L, (v as GgufCheck.Verdict.UnknownVersion).version)
    }

    @Test
    fun `下载到网页时报不是 GGUF`() {
        // 最现实的坏文件：镜像站限流返回的 HTML 错误页
        val v = GgufCheck.verdict("<html><body>429 Too Many Requests</body></html>".toByteArray())
        assertTrue(v is GgufCheck.Verdict.NotGguf)
        assertTrue(v.reason().contains("GGUF"))
    }

    @Test
    fun `魔数必须大写`() {
        // GGUF 规范的魔数是大写 ASCII；小写不该被当成合法（真有这种文件也不该放进去）
        assertTrue(GgufCheck.verdict(header(3, magic = "gguf")) is GgufCheck.Verdict.NotGguf)
    }

    @Test
    fun `空文件和短于 8 字节都判太短`() {
        assertTrue(GgufCheck.verdict(ByteArray(0)) is GgufCheck.Verdict.TooShort)
        assertTrue(GgufCheck.verdict(byteArrayOf('G'.code.toByte())) is GgufCheck.Verdict.TooShort)
        // 差一个字节：正好 7 字节也要判太短，不能因为前 4 字节对就放过
        assertTrue(GgufCheck.verdict(header(3).copyOf(7)) is GgufCheck.Verdict.TooShort)
    }

    @Test
    fun `刚好 8 字节就够判`() {
        assertTrue(GgufCheck.verdict(header(3)).isOk)
    }

    @Test
    fun `真文件的判定与内存字节一致`() {
        val f = File.createTempFile("gguf-test", ".gguf")
        try {
            // 头 8 字节 + 一堆填充，模拟真实文件（判定只看头）
            f.writeBytes(header(3) + ByteArray(4096) { 0x7F })
            assertTrue(GgufCheck.check(f).isOk)
            assertEquals(3, (GgufCheck.check(f) as GgufCheck.Verdict.Ok).version)
        } finally {
            f.delete()
        }
    }

    @Test
    fun `文件不存在时判太短而不是抛异常`() {
        // 调用方（isDownloaded）本来就会先判 exists；但这条路径不能崩 ——
        // 设置页渲染时对三个模型各查一次，抛一次就是整页打不开
        val missing = File(File(System.getProperty("java.io.tmpdir")), "gguf-does-not-exist-${System.nanoTime()}.gguf")
        assertFalse(missing.exists())
        assertTrue(GgufCheck.check(missing) is GgufCheck.Verdict.TooShort)
    }

    @Test
    fun `目录也判太短`() {
        val d = File(System.getProperty("java.io.tmpdir"), "gguf-dir-${System.nanoTime()}")
        assertTrue(d.mkdirs())
        try {
            assertTrue(GgufCheck.check(d) is GgufCheck.Verdict.TooShort)
        } finally {
            d.delete()
        }
    }

    @Test
    fun `每种结论都有非空且互不相同的说明`() {
        val reasons = listOf(
            GgufCheck.Verdict.Ok(3),
            GgufCheck.Verdict.TooShort,
            GgufCheck.Verdict.NotGguf,
            GgufCheck.Verdict.UnknownVersion(9),
        ).map { it.reason() }
        reasons.forEach { assertTrue("说明不能为空", it.isNotBlank()) }
        assertEquals("四种结论的说明不能重样", 4, reasons.toSet().size)
        // 版本号要出现在说明里，否则用户没法判断"是不是版本太新"
        assertTrue(reasons[3].contains("9"))
    }

    @Test
    fun `isOk 只对 Ok 为真`() {
        assertTrue(GgufCheck.Verdict.Ok(3).isOk)
        assertFalse(GgufCheck.Verdict.TooShort.isOk)
        assertFalse(GgufCheck.Verdict.NotGguf.isOk)
        assertFalse(GgufCheck.Verdict.UnknownVersion(9).isOk)
    }

    @Test
    fun `头部 8 字节的常量与实际读到的字节数一致`() {
        // check() 按 HEADER_BYTES 读；verdict() 也按它判长度。
        // 两边若不同步，会出现"读到 8 字节却按 12 字节判"这种永远失败的组合。
        assertEquals(8, GgufCheck.HEADER_BYTES)
        assertEquals(GgufCheck.HEADER_BYTES, header(3).size)
        assertNotEquals(GgufCheck.Verdict.TooShort, GgufCheck.verdict(header(3)))
    }
}
