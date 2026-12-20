package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 凭据迁移决策纯函数钉子（纯 JVM，不碰 Context / Keystore / 日志）。
 *
 * 三态（无前缀旧明文 / plain: 退化明文 / enc:v1: 密文）× supported true/false 全矩阵。
 */
class SecretStoreTest {

    @Test
    fun emptyValueNeedsNoMigration() {
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.EMPTY, false),
            SecretStore.decide(SecretStore.storedKind(null), true)
        )
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.EMPTY, false),
            SecretStore.decide(SecretStore.storedKind(""), true)
        )
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.EMPTY, false),
            SecretStore.decide(SecretStore.storedKind(null), false)
        )
    }

    @Test
    fun legacyPlaintextMigratesOnlyWhenSupported() {
        assertEquals(SecretStore.StoredKind.LEGACY_PLAIN, SecretStore.storedKind("my-old-password"))
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.PLAINTEXT, true),
            SecretStore.decide(SecretStore.StoredKind.LEGACY_PLAIN, true)
        )
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.PLAINTEXT, false),
            SecretStore.decide(SecretStore.StoredKind.LEGACY_PLAIN, false)
        )
    }

    @Test
    fun degradedPlainMigratesOnlyWhenSupported() {
        assertEquals(SecretStore.StoredKind.PLAIN, SecretStore.storedKind("plain:abc"))
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.PLAINTEXT, true),
            SecretStore.decide(SecretStore.StoredKind.PLAIN, true)
        )
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.PLAINTEXT, false),
            SecretStore.decide(SecretStore.StoredKind.PLAIN, false)
        )
    }

    @Test
    fun encryptedNeverNeedsMigration() {
        assertEquals(SecretStore.StoredKind.ENCRYPTED, SecretStore.storedKind("enc:v1:AAAA"))
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.ENCRYPTED, false),
            SecretStore.decide(SecretStore.StoredKind.ENCRYPTED, true)
        )
        assertEquals(
            SecretStore.Decision(SecretStore.DecryptAs.ENCRYPTED, false),
            SecretStore.decide(SecretStore.StoredKind.ENCRYPTED, false)
        )
    }

    @Test
    fun malformedPrefixFallsBackToLegacyPlain() {
        // 既不匹配 enc:v1: 也不匹配 plain: 的畸形串，按旧明文处理
        assertEquals(SecretStore.StoredKind.LEGACY_PLAIN, SecretStore.storedKind("enc:v2:xyz"))
        assertEquals(SecretStore.StoredKind.LEGACY_PLAIN, SecretStore.storedKind("junk:abc"))
    }
}
