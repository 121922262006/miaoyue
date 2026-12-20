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
     * Prefs.kt / PrivateShelfLock 里能落地成**确切全局键**的 SP 键清单（人工核对源码头
     * 后维护；按书 / 按源 / 按天的前缀键不进这份清单）。
     *
     * 用途：钉住「白名单里不能混进源码里根本不存在的拼写 / 臆造键」。白名单 ⊆ 本清单。
     */
    private val realGlobalPrefsKeys: Set<String> = setOf(
        // 引导 / 权限标记
        "onboarded", "reader_onboarded", "first_import_hint", "notify_permission_asked",
        // 设备绑定 / 本机身份
        "tree_uri", "sync_device_id",
        // 运行时间戳 / 上次结果摘要
        "last_clean_at", "auto_backup_last_at", "sync_last_at", "repo_check_at",
        "update_check_at", "update_available_tag", "online_update_summary", "sync_last_summary",
        // 凭据 / 私密校验
        "sync_webdav_url", "sync_webdav_user", "sync_webdav_pass", "sync_webdav_dir",
        "caiyun_token", "cloud_profiles", "cloud_profile_index", "cloud_llm_key",
        "cloud_llm_url", "cloud_llm_model", "private_shelf_pin_salt", "private_shelf_pin_hash",
        // 全局阅读 / 外观 / 书架偏好（被管理键，不应进白名单）
        "fit_mode", "rtl", "continuous", "seamless_scroll", "fit_width_no_crop",
        "sort_mode", "span_count", "dark_mode", "waterfall", "header_cover", "resolution",
        "auto_clean", "cache_limit_mb", "cache_auto_trim", "source_health_keyword",
        "translate_diag", "shelf_auto_pin_recent", "reader_volkey_page", "reader_volkey_chapter",
        "reader_dual_page", "reader_slide_brightness", "reader_keep_screen_on",
        "auto_backup_on", "offline_enhance_on", "translate_night_on", "reader_longstrip_pad",
        "reader_dir_mode", "reader_slice_count", "reader_preload_pages", "reader_crop_borders",
        "reader_super_res", "enhance_backend", "server_colorize_url", "server_colorize_quality",
        "llm_model_id", "glossary_ab_off", "cloud_llm_on", "cloud_ocr_url", "cloud_ocr_lan",
        "cloud_ocr_wan", "cloud_ocr_fallback_local", "llm_style_suffix", "search_concurrency",
        "cross_page_context", "reader_gpu_min_gain", "reader_tap_zone", "reader_tap_invert_h",
        "reader_tap_invert_v", "reader_dim_level", "reader_eink_refresh",
        "reader_dual_cover_alone", "reader_dual_swap", "reader_eink_gray", "reader_wide_split",
        "reader_auto_zoom_wide", "reader_zoom_start_edge", "auto_scroll_level",
        "reader_menu_autohide", "reader_orientation", "auto_webtoon", "sync_auto",
        "follow_interval_hours", "follow_wifi_only", "online_update_enabled",
        "online_update_interval_hours", "online_smart_update", "repo_auto_check",
        "update_auto_check", "stat_sec_total", "stat_pages_total", "reader_show_statusbar",
        "reader_show_indicator", "rss_sources_v1", "shelf_saved_searches_v1",
        "ch_skip_read_v1", "ch_skip_dup_v1", "ch_filter_keywords_v1", "remote_sources_v1",
        "remote_sort", "source_repo_subs_v1",
    )

    @Test
    fun retainedKeysAreAllRealGlobalPrefsKeys() {
        val unknown = Backup.SNAPSHOT_RETAIN_KEYS - realGlobalPrefsKeys
        assertTrue("白名单存在源码里查不到的键：$unknown", unknown.isEmpty())
    }

    /**
     * 明确属于「被管理」的键（全局设置 / 进度 / 书源 / 统计等）不得进保留白名单，
     * 防止以后有人把用户设置误加进 retain 清单导致旧值被错误回滚。
     */
    @Test
    fun managedKeysAreNotRetained() {
        val managed = listOf(
            // 全局阅读 / 外观偏好
            "fit_mode", "rtl", "continuous", "dark_mode", "resolution", "cache_limit_mb",
            "server_colorize_url", "cloud_llm_on", "llm_model_id", "enhance_backend",
            // 书源 / 订阅 / 远程目录等被管理配置
            "rss_sources_v1", "remote_sources_v1", "source_repo_subs_v1",
            // 进度 / 统计类（前缀键，这里取代表）
            "last_page_abc", "opened_at_abc", "stat_sec_total", "stat_pages_total",
        )
        managed.forEach { assertFalse("被管理键 $it 不应进保留白名单", it in Backup.SNAPSHOT_RETAIN_KEYS) }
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
