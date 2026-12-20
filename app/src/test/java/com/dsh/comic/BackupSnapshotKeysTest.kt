package com.dsh.comic

import org.junit.Assert.assertEquals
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
}
