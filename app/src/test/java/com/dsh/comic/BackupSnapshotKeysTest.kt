package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真快照恢复时「应清掉哪些键」的纯函数契约。
 *
 * 当前恢复口径是「保留本机新增」（见 [Backup.importJson] 的 KDoc），本函数暂未被
 * 恢复流程调用；抽出它是为了将来若改真快照恢复，清理规则能单测钉住。
 */
class BackupSnapshotKeysTest {

    @Test
    fun managedLocalExtraNotInBackupIsRemoved() {
        val local = setOf("last_page_abc", "fit_mode")
        val backup = setOf("last_page_abc")
        val remove = Backup.keysToRemoveForSnapshot(local, backup, emptySet())
        assertEquals(setOf("fit_mode"), remove)
    }

    @Test
    fun retainKeysAreKeptEvenIfAbsentFromBackup() {
        val local = setOf("fit_mode", "sync_device_id", "notify_permission_asked")
        val backup = setOf("fit_mode")
        val retain = setOf("sync_device_id", "notify_permission_asked")
        assertEquals(emptySet<String>(), Backup.keysToRemoveForSnapshot(local, backup, retain))
    }

    @Test
    fun backupPresentKeysAreKept() {
        val local = setOf("fit_mode")
        val backup = setOf("fit_mode", "cloud_llm_on")
        assertEquals(emptySet<String>(), Backup.keysToRemoveForSnapshot(local, backup, emptySet()))
    }

    @Test
    fun emptyLocalAndBackupYieldEmpty() {
        assertEquals(
            emptySet<String>(),
            Backup.keysToRemoveForSnapshot(emptySet(), emptySet(), setOf("sync_device_id"))
        )
    }

    @Test
    fun pinSaltHashAndCredentialsCountAsRetained() {
        val local = setOf(
            "private_shelf_pin_salt", "private_shelf_pin_hash",
            "sync_webdav_pass", "caiyun_token",
        )
        val retain = setOf(
            "private_shelf_pin_salt", "private_shelf_pin_hash",
            "sync_webdav_pass", "caiyun_token",
        )
        assertEquals(emptySet<String>(), Backup.keysToRemoveForSnapshot(local, emptySet(), retain))
    }

    @Test
    fun retainedKeyNotDuplicatedInRemoveSet() {
        val local = setOf("fit_mode", "sync_device_id")
        val backup = setOf("fit_mode")
        val retain = setOf("sync_device_id")
        assertEquals(emptySet<String>(), Backup.keysToRemoveForSnapshot(local, backup, retain))
    }

    // ---------- SNAPSHOT_RETAIN_KEYS 常量清单 ----------

    @Test
    fun retainConstantIsNonEmptyWithoutBlankKeys() {
        val keys = Backup.SNAPSHOT_RETAIN_KEYS
        assertTrue("白名单不能为空", keys.isNotEmpty())
        assertTrue("键名不能是空白", keys.all { it.isNotBlank() })
        // Set 天然去重；这里再钉一次「无重复成员」的形状
        assertEquals(keys.size, keys.distinct().size)
    }

    @Test
    fun knownRetainedKeysArePresentInConstant() {
        val keys = Backup.SNAPSHOT_RETAIN_KEYS
        listOf(
            // 引导 / 权限标记
            "onboarded", "reader_onboarded", "first_import_hint", "notify_permission_asked",
            // 设备绑定 / 本机身份
            "tree_uri", "sync_device_id",
            // 运行时间戳 / 上次结果摘要
            "last_clean_at", "auto_backup_last_at", "sync_last_at", "repo_check_at",
            "update_check_at", "update_available_tag", "online_update_summary", "sync_last_summary",
            // 凭据 / 私密校验
            "sync_webdav_url", "sync_webdav_user", "sync_webdav_pass",
            "caiyun_token", "cloud_llm_key",
            "private_shelf_pin_salt", "private_shelf_pin_hash",
        ).forEach { assertTrue("白名单应包含 $it", it in keys) }
    }

    @Test
    fun defaultRetainKeepsRetainedLocalExtra() {
        val local = setOf("fit_mode", "onboarded", "private_shelf_pin_hash")
        val backup = setOf("fit_mode")
        // 不传 retainKeys：走 SNAPSHOT_RETAIN_KEYS 默认值，保留键即使备份没有也不进移除集
        assertEquals(emptySet<String>(), Backup.keysToRemoveForSnapshot(local, backup))
    }

    @Test
    fun nonRetainedLocalExtraIsRemoved() {
        val local = setOf("fit_mode", "cache_limit_mb")
        val backup = setOf("fit_mode")
        assertEquals(setOf("cache_limit_mb"), Backup.keysToRemoveForSnapshot(local, backup))
    }
}
