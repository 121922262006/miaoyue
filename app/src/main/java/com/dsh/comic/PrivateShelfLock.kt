package com.dsh.comic

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 私密库 PIN 与进程内解锁态。
 *
 * 安全边界说清楚：
 * - PIN **不明文保存**：随机 salt + PBKDF2-HMAC-SHA1 120,000 轮，保存 256-bit 派生值；
 * - 未解锁时书架列表、搜索结果、合集筛选、数量统计都排除私密书；进程进后台后重新上锁；
 * - ReaderActivity 对私密书加 `FLAG_SECURE`（系统最近任务缩略图不显示内容）；
 * - **不加密漫画文件、不防 root/ADB/文件管理器，也不防知道 PIN 的人**。这是"借手机时不让书架直接露出来"，不是保险柜。
 *
 * 解锁态只在进程内（不落盘）；进程重启 / App 切后台锁屏后都需要再输 PIN。
 *
 * ⚠ PIN salt/hash 落在全局 `comic_reader` SP，两个确切键已登记在 `Backup.ALL_GLOBAL_PREFS_KEYS`，
 * 由 `BackupSnapshotKeysTest` 双向核对。
 */
object PrivateShelfLock {

    private const val PREFS = "comic_reader"
    private const val K_SALT = "private_shelf_pin_salt"
    private const val K_HASH = "private_shelf_pin_hash"
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val MIN_PIN = 4
    private const val MAX_PIN = 12

    @Volatile
    private var unlocked = false

    fun isConfigured(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(K_HASH)

    fun isUnlocked(): Boolean = unlocked
    fun lock() { unlocked = false }
    fun unlockWithoutPinForSetup() { unlocked = true }

    /** 保存新 PIN。限制 4–12 位数字，拒绝重复/不合格的值（返回 false）。 */
    fun setPin(ctx: Context, pin: String): Boolean {
        if (!validPin(pin)) return false
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = derivePinHash(pin, salt)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_SALT, toHex(salt))
            .putString(K_HASH, toHex(hash))
            .apply()
        unlocked = true
        return true
    }

    /** 验证 PIN；成功后解锁进程态，失败不改变状态。 */
    fun verifyAndUnlock(ctx: Context, pin: String): Boolean {
        if (!validPin(pin)) return false
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val salt = runCatching { fromHex(sp.getString(K_SALT, null) ?: return false) }.getOrNull() ?: return false
        val expected = runCatching { fromHex(sp.getString(K_HASH, null) ?: return false) }.getOrNull() ?: return false
        val actual = runCatching { derivePinHash(pin, salt) }.getOrNull() ?: return false
        val ok = MessageDigest.isEqual(expected, actual)
        if (ok) unlocked = true
        actual.fill(0)
        return ok
    }

    fun validPin(pin: String): Boolean =
        pin.length in MIN_PIN..MAX_PIN && pin.all { it in '0'..'9' }

    /** 纯逻辑入口，可单测。 */
    fun derivePinHash(pin: String, salt: ByteArray): ByteArray {
        require(validPin(pin)) { "PIN 必须是 4–12 位数字" }
        require(salt.size >= 16) { "salt 至少 16 字节" }
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                .generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private const val HEX = "0123456789abcdef"
    private fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xff
            append(HEX[v ushr 4]); append(HEX[v and 15])
        }
    }

    private fun fromHex(s: String): ByteArray {
        require(s.length % 2 == 0)
        return ByteArray(s.length / 2) { i ->
            val hi = HEX.indexOf(s[i * 2].lowercaseChar())
            val lo = HEX.indexOf(s[i * 2 + 1].lowercaseChar())
            require(hi >= 0 && lo >= 0)
            ((hi shl 4) or lo).toByte()
        }
    }
}
