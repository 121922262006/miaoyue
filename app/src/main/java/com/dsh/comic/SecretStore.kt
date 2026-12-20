package com.dsh.comic

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 本机凭据加密（P2 收尾）：把 WebDAV 密码这类东西**加密后再落 SharedPreferences**。
 *
 * 为什么值得做（三条真实泄露路径，都不是假想）：
 * 1. **系统云备份**：manifest 里 `allowBackup="true"`，明文密码会被换机恢复/`adb backup` 带走；
 * 2. **我们自己的「整库备份」**：那个 JSON 是把 SharedPreferences 整个导出的 ——
 * 用户很可能把备份丢网盘或发给自己，**密码就跟着跑了**；
 * 3. **root / 开过 USB 调试的手机**：应用私有目录里的 `shared_prefs` XML 明文可读。
 *
 * 实现：Android Keystore 里生成一把**不可导出**的 AES 密钥，用 AES-GCM 加密（带随机 IV）。
 * 密钥是**设备绑定**的 —— 所以备份文件里的密文换台手机就解不开，
 * App 会检测到并让用户重填（这正是想要的效果：凭据不跟着备份跑）。
 *
 * ⚠ API 21/22 没有 `KeyGenParameterSpec`（API 23 才有）。那两台古董机上退化为
 * **明文 + `plain:` 前缀**存储，并在设置页提示——总比直接崩掉或悄悄明文好。
 */
object SecretStore {

    private const val KEY_ALIAS = "miaoyue_secrets_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_TAG_BITS = 128

    /** 能加密吗（API 23+）。老设备上 UI 要提示。 */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    /** 存储值三态（纯分类，不碰 Keystore）。 */
    internal enum class StoredKind {
        /** 空值（null / 空串） */
        EMPTY,
        /** 迁移前的旧明文：无前缀，解密原样返回 */
        LEGACY_PLAIN,
        /** 老设备退化的 plain: 明文：剥前缀返回 */
        PLAIN,
        /** enc:v1: 密文：交 Keystore 解密 */
        ENCRYPTED
    }

    /** 解密语义：空值 / 明文直出 / 密文交 Keystore。 */
    internal enum class DecryptAs { EMPTY, PLAINTEXT, ENCRYPTED }

    /** 纯决策：解密语义 + 是否需要迁移。 */
    internal data class Decision(
        val decryptAs: DecryptAs,
        val needsMigration: Boolean
    )

    /** 把原始存储值分类成三态（畸形前缀按旧明文处理）。 */
    internal fun storedKind(raw: String?): StoredKind = when {
        raw == null || raw.isEmpty() -> StoredKind.EMPTY
        SecretEnvelope.isEncrypted(raw) -> StoredKind.ENCRYPTED
        SecretEnvelope.isPlain(raw) -> StoredKind.PLAIN
        else -> StoredKind.LEGACY_PLAIN
    }

    /** 叠加设备加密能力（API 23+）后的迁移决策。 */
    internal fun decide(kind: StoredKind, supported: Boolean): Decision = when (kind) {
        StoredKind.EMPTY -> Decision(DecryptAs.EMPTY, false)
        StoredKind.LEGACY_PLAIN, StoredKind.PLAIN -> Decision(DecryptAs.PLAINTEXT, supported)
        StoredKind.ENCRYPTED -> Decision(DecryptAs.ENCRYPTED, false)
    }

    // - ----- ----- ----- 对外：字符串加解密 - ----- ----- -----

    /** 加密后存进偏好（含格式前缀）。不支持加密的设备退化为 `plain:`。 */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        if (!supported) return SecretEnvelope.PLAIN_PREFIX + plain
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            SecretEnvelope.pack(iv, ct)
        }.getOrElse {
            android.util.Log.w("MiaoyueSecret", "加密失败，退化为明文: ${it.javaClass.simpleName}")
            SecretEnvelope.PLAIN_PREFIX + plain
        }
    }

    /**
     * 解密。返回 null 表示**解不开**（换设备、密钥被清、数据被改），调用方应当当作"空"并要求重填。
     *
     * 旧数据（没有前缀的明文）会被原样返回，由调用方负责迁移成密文。
     */
    fun decrypt(stored: String?): String? {
        val s = stored ?: return null
        if (s.isEmpty()) return ""
        val kind = storedKind(s)
        val decision = decide(kind, supported)
        return when (decision.decryptAs) {
            DecryptAs.EMPTY -> ""
            DecryptAs.PLAINTEXT -> when (kind) {
                StoredKind.PLAIN -> s.removePrefix(SecretEnvelope.PLAIN_PREFIX)
                else -> s
            }
            DecryptAs.ENCRYPTED -> if (!supported) null else runCatching {
                val (iv, ct) = SecretEnvelope.unpack(s)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            }.getOrElse {
                // 换设备后必然走到这里：Keystore 里没有对应的密钥
                android.util.Log.w("MiaoyueSecret", "解密失败（换设备或密钥被清？）: ${it.javaClass.simpleName}")
                null
            }
        }
    }

    /** 这个存储值需不需要迁移成密文（旧明文 or 在没有加密能力的设备上存的 plain:） */
    fun needsMigration(stored: String?): Boolean =
        decide(storedKind(stored), supported).needsMigration

    // - ----- ----- ----- Keystore - ----- ----- -----

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                // 不要求用户认证：后台自动同步（启动时静默同步）没法弹指纹
                .setUserAuthenticationRequired(false)
                .build()
        )
        return gen.generateKey()
    }

    // - ----- ----- ----- 便捷封装：直接读写某个偏好键 - ----- ----- -----

    /** 读取并**顺带迁移**：旧明文读出来后立刻写成密文 */
    fun readAndMigrate(key: String, get: (String) -> String?, put: (String, String) -> Unit): String {
        val raw = get(key)
        if (needsMigration(raw)) {
            val plain = raw ?: ""
            runCatching { put(key, encrypt(plain)) }
        }
        return decrypt(raw) ?: ""
    }
}

/**
 * 存储信封格式（**纯逻辑，可单测**）。
 *
 * 为什么要显式格式而不是直接丢密文：要能区分三种状态——
 * ① 加密过的（`enc:v1:`）② 落设备上退化的明文（`plain:`）③ **迁移前的旧明文**（无前缀）。
 * 分不清这三者，迁移就会把密文当明文再加密一遍（数据就废了）。
 */
object SecretEnvelope {

    const val ENC_PREFIX = "enc:v1:"
    const val PLAIN_PREFIX = "plain:"

    /** GCM 的 IV 长度（字节）。属于格式约定，所以放在信封这边。 */
    const val IV_BYTES = 12

    fun isEncrypted(s: String?) = s?.startsWith(ENC_PREFIX) == true
    fun isPlain(s: String?) = s?.startsWith(PLAIN_PREFIX) == true

    /**
     * IV 和密文拼在一起再编码（IV 是随机且每次不同，不需要保密）。
     *
     * ⚠ 用**自己写的十六进制**而不是 `android.util.Base64`：
     * 后者在 JVM 单测里是 Android 桩（调用即 "Stub!"），会让这套格式逻辑无法测试；
     * 而十六进制实现短、显然正确，代价只是存储长度翻倍（这里存的是一个密码，无所谓）。
     */
    fun pack(iv: ByteArray, cipherText: ByteArray): String =
        ENC_PREFIX + toHex(iv + cipherText)

    /**
     * 拆包。格式不对抛 [IllegalArgumentException]——**不要在这里兜底**：
     * 调用方需要知道"这串东西坏了"，而不是拿到一段垃圾去解密。
     */
    fun unpack(s: String): Pair<ByteArray, ByteArray> {
        require(isEncrypted(s)) { "不是加密信封：$s" }
        val bytes = fromHex(s.removePrefix(ENC_PREFIX))
        require(bytes.size > IV_BYTES) { "内容太短，不可能是 iv+密文" }
        return bytes.copyOfRange(0, IV_BYTES) to bytes.copyOfRange(IV_BYTES, bytes.size)
    }

    private const val HEX = "0123456789abcdef"

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    /** 非法（长度奇数 / 非十六进制字符）直接抛异常，不返回半截数据 */
    fun fromHex(s: String): ByteArray {
        require(s.length % 2 == 0) { "十六进制长度必须是偶数" }
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = HEX.indexOf(s[i * 2].lowercaseChar())
            val lo = HEX.indexOf(s[i * 2 + 1].lowercaseChar())
            require(hi >= 0 && lo >= 0) { "不是合法的十六进制" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
