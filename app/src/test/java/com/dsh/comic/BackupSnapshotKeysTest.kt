package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            "caiyun_token", "cloud_profiles", "cloud_llm_key",
            "private_shelf_pin_salt", "private_shelf_pin_hash",
        ).forEach { assertTrue("白名单应包含 $it", it in keys) }
    }

    /**
     * 全局键核对基准来自 [Backup.ALL_GLOBAL_PREFS_KEYS]（与 Prefs / PrivateShelfLock 源码
     * 对照维护，唯一清单）。这里做双向差集：白名单 ⊆ 真实全局键；被管理键抽样也必须落在
     * 清单内且不进白名单。
     */
    @Test
    fun retainedKeysAreAllRealGlobalPrefsKeys() {
        val unknown = Backup.SNAPSHOT_RETAIN_KEYS - Backup.ALL_GLOBAL_PREFS_KEYS
        assertTrue("白名单存在源码里查不到的键：$unknown", unknown.isEmpty())
    }

    @Test
    fun globalKeyListHasNoBlankOrDuplicateMembers() {
        val keys = Backup.ALL_GLOBAL_PREFS_KEYS
        assertTrue("全局键清单不能为空", keys.isNotEmpty())
        assertTrue("键名不能是空白", keys.all { it.isNotBlank() })
        assertEquals(keys.size, keys.distinct().size)
    }

    /**
     * 明确属于「被管理」的键（全局设置 / 进度 / 书源 / 统计等）不得进保留白名单，
     * 防止以后有人把用户设置误加进 retain 清单导致旧值被错误回滚。
     */
    @Test
    fun managedKeysAreNotRetained() {
        // 全局设置 / 书源 / 统计类（确切全局键）：既要在全局清单里，又不能进白名单
        val managedGlobal = listOf(
            // 全局阅读 / 外观偏好
            "fit_mode", "rtl", "continuous", "dark_mode", "resolution", "cache_limit_mb",
            "reader_brightness_override",
            "server_colorize_url", "cloud_llm_on", "llm_model_id", "enhance_backend",
            // 书源 / 订阅 / 远程目录等被管理配置
            "rss_sources_v1", "remote_sources_v1", "source_repo_subs_v1",
            // 统计类全局键
            "stat_sec_total", "stat_pages_total",
            "stat_novel_sec_total", "stat_novel_chars_total",
        )
        managedGlobal.forEach {
            assertTrue("被管理键 $it 应在全局键清单里（核对基准需覆盖它）", it in Backup.ALL_GLOBAL_PREFS_KEYS)
            assertFalse("被管理键 $it 不应进保留白名单", it in Backup.SNAPSHOT_RETAIN_KEYS)
        }
        // 前缀键（进度 / 书签）：清单按前缀排除，这里只钉它们不进白名单
        listOf("last_page_abc", "opened_at_abc").forEach {
            assertFalse("前缀进度键 $it 不应进保留白名单", it in Backup.SNAPSHOT_RETAIN_KEYS)
        }
    }

    /**
     * 「预载 N 页」开关已下线：阅读器邻页预取由 PageAdapter 内部跨度控制，不消费
     * `reader_preload_pages` 键。该键留在全局清单里仅为兼容旧版本已存值与备份恢复，
     * 新代码不要再读取（见 Prefs.preloadPages 的注释）。这里钉住它不会被清理掉。
     */
    @Test
    fun dormantPreloadKeyStaysInGlobalKeyListForCompat() {
        assertTrue(
            "下线的预载键需留在全局清单，兼容旧值/备份恢复",
            "reader_preload_pages" in Backup.ALL_GLOBAL_PREFS_KEYS
        )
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
