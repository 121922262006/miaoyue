package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 凭据信封格式（P2 收尾）。
 *
 * 这里测的是**能不能区分三种状态**：加密过的 / 老设备退化的 plain: / 迁移前的旧明文。
 * 分不清就会出现把密文当明文再加密一遍的事故（数据直接废掉）。
 * 真正的加解密要走 Android Keystore，属于设备集成验证的范围。
 */
class SecretEnvelopeTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun packUnpackRoundTrip() {
        val iv = bytes(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val ct = bytes(100, 101, 102)
        val packed = SecretEnvelope.pack(iv, ct)
        assertTrue(packed.startsWith(SecretEnvelope.ENC_PREFIX))
        val (iv2, ct2) = SecretEnvelope.unpack(packed)
        assertTrue(iv.contentEquals(iv2))
        assertTrue(ct.contentEquals(ct2))
    }

    @Test
    fun payloadIsNotRawText() {
        // 密文里不该出现原始密码（防止"看起来加密了其实没有"）
        val secret = "hunter2-my-webdav-password"
        val packed = SecretEnvelope.pack(ByteArray(12) { 7 }, secret.toByteArray())
        assertFalse("密文里不该有明文", packed.contains(secret))
    }

    @Test
    fun hexCodecMatchesKnownVectors() {
        // 自写的十六进制要能被外部工具对上（"hello" -> 68656c6c6f）
        assertEquals("68656c6c6f", SecretEnvelope.toHex("hello".toByteArray()))
        assertEquals("hello", String(SecretEnvelope.fromHex("68656C6C6F")))   // 大写也认
        assertEquals("", SecretEnvelope.toHex(ByteArray(0)))
        assertEquals("", String(SecretEnvelope.fromHex("")))
        // 非法输入必须抛，而不是返回半截数据
        assertTrue(runCatching { SecretEnvelope.fromHex("abc") }.isFailure)      // 奇数长度
        assertTrue(runCatching { SecretEnvelope.fromHex("zz") }.isFailure)       // 非十六进制
    }

    @Test
    fun recognisesEncryptedAndPlain() {
        assertTrue(SecretEnvelope.isEncrypted("enc:v1:AAAA"))
        assertFalse(SecretEnvelope.isEncrypted("plain:abc"))
        assertTrue(SecretEnvelope.isPlain("plain:abc"))
        // 迁移前的旧数据：两个前缀都没有
        assertFalse(SecretEnvelope.isEncrypted("my-old-password"))
        assertFalse(SecretEnvelope.isPlain("my-old-password"))
    }

    @Test
    fun unpackRejectsJunkInsteadOfReturningGarbage() {
        // 格式不对必须抛异常：调用方要能知道"这串坏了"，而不是拿垃圾去解密
        val cases = listOf("not-encrypted", "plain:x", "enc:v1:", "enc:v1:!!!")
        for (c in cases) {
            val threw = runCatching { SecretEnvelope.unpack(c) }.isFailure
            assertTrue("「$c」应当被拒绝", threw)
        }
    }

    @Test
    fun unpackRejectsTooShortPayload() {
        // 只有 IV、没有密文（或更短）都不合法
        val ivOnly = SecretEnvelope.pack(ByteArray(12) { 1 }, ByteArray(0))
        assertTrue(runCatching { SecretEnvelope.unpack(ivOnly) }.isFailure)
        val short = SecretEnvelope.ENC_PREFIX + "0102"
        assertTrue(runCatching { SecretEnvelope.unpack(short) }.isFailure)
    }

    @Test
    fun prefixConstantsAreDistinct() {
        // 前缀一旦撞车，三态判断就失效了
        assertFalse(SecretEnvelope.ENC_PREFIX == SecretEnvelope.PLAIN_PREFIX)
        assertTrue(SecretEnvelope.ENC_PREFIX.endsWith(":"))
        assertTrue(SecretEnvelope.PLAIN_PREFIX.endsWith(":"))
    }
}
