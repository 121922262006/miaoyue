package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R45 / A-09：备份凭据排除清单、schema 版本兼容判断的纯逻辑测试。
 * 不挂 Context：只钉清单边界与兼容函数。
 */
class BackupSecretsSchemaTest {

    @Test
    fun schemaVersionIsOne() {
        assertEquals(1, Backup.SCHEMA)
    }

    @Test
    fun legacyBackupWithoutSchemaIsCompatible() {
        assertTrue(Backup.schemaCompatible(0))
    }

    @Test
    fun currentSchemaIsCompatible() {
        assertTrue(Backup.schemaCompatible(Backup.SCHEMA))
    }

    @Test
    fun futureSchemaIsRejected() {
        assertFalse(Backup.schemaCompatible(Backup.SCHEMA + 1))
        assertFalse(Backup.schemaCompatible(99))
    }

    @Test
    fun negativeSchemaIsRejected() {
        assertFalse(Backup.schemaCompatible(-1))
    }

    @Test
    fun secretListHasNoBlankOrDuplicateMembers() {
        val keys = Backup.SECRET_PREFS_KEYS
        assertTrue(keys.isNotEmpty())
        assertTrue(keys.all { it.isNotBlank() })
        assertEquals(keys.size, keys.distinct().size)
    }

    @Test
    fun allSecretKeysAreRealGlobalPrefsKeys() {
        val unknown = Backup.SECRET_PREFS_KEYS - Backup.ALL_GLOBAL_PREFS_KEYS
        assertTrue("凭据清单存在源码里查不到的键：$unknown", unknown.isEmpty())
    }

    @Test
    fun webdavCredentialsAreSkipped() {
        listOf("sync_webdav_url", "sync_webdav_user", "sync_webdav_pass").forEach {
            assertTrue("$it 应排除", Backup.shouldSkipSecretPref(it))
        }
    }

    @Test
    fun cloudAndCaiyunTokensAreSkipped() {
        listOf("caiyun_token", "cloud_profiles", "cloud_profile_index", "cloud_llm_key").forEach {
            assertTrue("$it 应排除", Backup.shouldSkipSecretPref(it))
        }
    }

    @Test
    fun pinAndProxyPasswordAreSkipped() {
        listOf("private_shelf_pin_salt", "private_shelf_pin_hash", "proxy_pass").forEach {
            assertTrue("$it 应排除", Backup.shouldSkipSecretPref(it))
        }
    }

    @Test
    fun ordinaryPrefsAreNotSkipped() {
        listOf(
            "fit_mode", "last_page_abc", "sync_webdav_dir", "proxy_host", "proxy_user",
            "cloud_llm_on", "cloud_llm_url", "cloud_llm_model", "download_concurrency",
        ).forEach { assertFalse("$it 不应被误排除", Backup.shouldSkipSecretPref(it)) }
    }

    @Test
    fun snapshotRetainSecretsRemainSubsetOfSecretList() {
        val retainCreds = setOf(
            "sync_webdav_pass", "caiyun_token", "cloud_profiles", "cloud_llm_key",
            "private_shelf_pin_salt", "private_shelf_pin_hash",
        )
        val missing = retainCreds - Backup.SECRET_PREFS_KEYS
        assertTrue("保留白名单里的凭据应全部纳入排除清单：$missing", missing.isEmpty())
    }
}