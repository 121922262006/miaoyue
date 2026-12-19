package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「检查更新」的版本比较判据。
 *
 * 只测纯函数（解析 + 比较），不碰网络 —— 网络那部分靠手动点一次验证，
 * 不值得为它引 Robolectric 或 mock server。
 *
 * 这里守的是**误报与漏报的边界**：误报让用户白跑下载页，漏报让用户错过升级，
 * 两者都不该发生，所以每条规则都写成显式断言。
 */
class UpdateCheckerTest {

    @Test
    fun parsesTagWithVPrefix() {
        assertEquals(listOf(0, 13, 345), UpdateChecker.parseVersion("v0.13.345"))
    }

    @Test
    fun parsesPlainVersion() {
        assertEquals(listOf(0, 13, 345), UpdateChecker.parseVersion("0.13.345"))
    }

    @Test
    fun ignoresCommitSuffixAfterPlus() {
        // `0.13.345+3` = 比 v0.13.345 多 3 个提交，**不是**更高版本
        assertEquals(listOf(0, 13, 345), UpdateChecker.parseVersion("0.13.345+3"))
        assertEquals(
            UpdateChecker.parseVersion("0.13.345"),
            UpdateChecker.parseVersion("0.13.345+3")
        )
    }

    @Test
    fun unparseableYieldsEmpty() {
        assertEquals(emptyList<Int>(), UpdateChecker.parseVersion(""))
        assertEquals(emptyList<Int>(), UpdateChecker.parseVersion("v"))
        assertEquals(emptyList<Int>(), UpdateChecker.parseVersion("nightly"))
    }

    @Test
    fun newerPatchIsNewer() {
        assertTrue(UpdateChecker.isNewer("v0.13.346", "0.13.345"))
    }

    @Test
    fun newerMinorAndMajorAreNewer() {
        assertTrue(UpdateChecker.isNewer("v0.14.0", "0.13.345"))
        assertTrue(UpdateChecker.isNewer("v1.0.0", "0.99.99"))
    }

    @Test
    fun sameVersionIsNotNewer() {
        assertFalse(UpdateChecker.isNewer("v0.13.345", "0.13.345"))
        // 本地带 +N 也算同版本 —— 这是最容易写错的一条
        assertFalse(UpdateChecker.isNewer("v0.13.345", "0.13.345+7"))
    }

    @Test
    fun olderRemoteIsNotNewer() {
        assertFalse(UpdateChecker.isNewer("v0.13.344", "0.13.345"))
        assertFalse(UpdateChecker.isNewer("v0.12.999", "0.13.0"))
    }

    @Test
    fun missingSegmentsCountAsZero() {
        assertFalse(UpdateChecker.isNewer("v0.13", "0.13.0"))
        assertTrue(UpdateChecker.isNewer("v0.13.1", "0.13"))
    }

    @Test
    fun garbageNeverReportsNewer() {
        // 解析不出数字 → 一律不报新版本（宁漏勿误）
        assertFalse(UpdateChecker.isNewer("nightly", "0.13.345"))
        assertFalse(UpdateChecker.isNewer("v0.13.346", "unknown"))
        assertFalse(UpdateChecker.isNewer("", ""))
    }

    // ---------- 启动静默检查的节流（2026-12-19） ----------

    @Test
    fun autoCheckRunsOnFirstInstall() {
        // lastAt=0 表示从没检查过 → 首次启动要跑一次
        assertTrue(UpdateChecker.shouldRunAutoCheck(0L, 1_700_000_000_000L))
    }

    @Test
    fun autoCheckSkipsWithin24Hours() {
        val now = 1_700_000_000_000L
        assertFalse(UpdateChecker.shouldRunAutoCheck(now - 23 * 3600_000L, now))
        assertFalse(UpdateChecker.shouldRunAutoCheck(now, now))
    }

    @Test
    fun autoCheckRunsAtOrAfter24Hours() {
        val now = 1_700_000_000_000L
        assertTrue(UpdateChecker.shouldRunAutoCheck(now - 24 * 3600_000L, now))
        assertTrue(UpdateChecker.shouldRunAutoCheck(now - 25 * 3600_000L, now))
    }

    @Test
    fun autoCheckRunsWhenClockGoesBackwards() {
        // 用户把时间调回过去：不能让检查被"永久锁死"
        val now = 1_700_000_000_000L
        assertTrue(UpdateChecker.shouldRunAutoCheck(now + 3600_000L, now))
    }

    // ---- 设置页「版本」行的「有新版本 vX」标记（hasNewerTag） ----

    @Test
    fun storedNewerTagShowsAvailable() {
        assertTrue(UpdateChecker.hasNewerTag("v0.13.349", "0.13.348"))
        assertTrue("带 +N 的本地版本也要正确比较", UpdateChecker.hasNewerTag("v0.13.349", "0.13.348+5"))
    }

    @Test
    fun storedTagSameOrOlderHidesAvailable() {
        // 已升级到该版本 / 远端被回退 → 旧记录自动失效
        assertFalse(UpdateChecker.hasNewerTag("v0.13.348", "0.13.348"))
        assertFalse(UpdateChecker.hasNewerTag("v0.13.347", "0.13.348"))
    }

    @Test
    fun blankOrGarbageStoredTagHidesAvailable() {
        // 没查过 / 存了脏数据 → 不显示，宁可漏报也不误报
        assertFalse(UpdateChecker.hasNewerTag("", "0.13.348"))
        assertFalse(UpdateChecker.hasNewerTag("   ", "0.13.348"))
        assertFalse(UpdateChecker.hasNewerTag("nightly", "0.13.348"))
    }

    // ---- 更新弹窗的 Release 正文整理（formatReleaseNotes） ----

    @Test
    fun notesStripInlineMarkdown() {
        val body = "- **设置页「版本」直接显示新版本**：写「有新版本 vX」\n" +
            "- 细节修正：文案改为 `hf-mirror.com` 镜像\n" +
            "- 参考 [English](#english) 说明"
        assertEquals(
            "· 设置页「版本」直接显示新版本：写「有新版本 vX」\n" +
                "· 细节修正：文案改为 hf-mirror.com 镜像\n" +
                "· 参考 English 说明",
            UpdateChecker.formatReleaseNotes(body)
        )
    }

    @Test
    fun notesSkipHeadingsAndLanguageSwitcher() {
        val body = "**简体中文** | [English](#english)\n\n# 喵阅 v0.13.349\n\n## 这次更新了什么\n\n- 第一条\n"
        assertEquals("· 第一条", UpdateChecker.formatReleaseNotes(body))
    }

    @Test
    fun notesStopAtHorizontalRule() {
        // 中文要点之后的 --- 是完整说明 / 英文段，不该塞进弹窗
        val body = "- 第一条\n- 第二条\n\n---\n\n- 手机：app-arm64-v8a-release.apk\n"
        assertEquals("· 第一条\n· 第二条", UpdateChecker.formatReleaseNotes(body))
    }

    @Test
    fun notesCapAtMaxLines() {
        val body = (1..20).joinToString("\n") { "- 第 $it 条" }
        val got = UpdateChecker.formatReleaseNotes(body)
        assertEquals(8, got.lines().size)
        assertEquals("· 第 1 条", got.lines().first())
        assertEquals("· 第 8 条", got.lines().last())
        assertEquals(3, UpdateChecker.formatReleaseNotes(body, maxLines = 3).lines().size)
    }

    @Test
    fun notesEmptyBodyYieldsEmpty() {
        assertEquals("", UpdateChecker.formatReleaseNotes(""))
        assertEquals("", UpdateChecker.formatReleaseNotes("   \n\n## 只有标题\n---\n正文"))
    }

    // - ----- ---- 应用内下载：资产解析与选包 - ----- ----

    /** 造一个 Release JSON 形状的 assets 条目（org.json 兼容容器）。 */
    private fun asset(
        name: String,
        url: String = "https://github.com/121922262006/miaoyue/releases/download/v0.13.354/$name",
        size: Long = 27_000_000L,
        digest: String? = "sha256:abcd1234",
    ): Map<String, Any?> = mapOf(
        "name" to name,
        "browser_download_url" to url,
        "size" to size,
        "digest" to digest,
    )

    private fun releaseWith(vararg assets: Map<String, Any?>): Map<String, Any?> =
        mapOf("tag_name" to "v0.13.354", "assets" to assets.toList())

    @Test
    fun parseAssets_keepsOnlyApkNamingConvention() {
        val got = UpdateChecker.parseAssets(
            releaseWith(
                asset("app-arm64-v8a-release.apk"),
                asset("app-x86_64-release.apk"),
                asset("screenshot.png"),            // 非产物命名
                asset("app-arm64-v8a-release.zip"), // 后缀不对
            )
        )
        assertEquals(listOf("app-arm64-v8a-release.apk", "app-x86_64-release.apk"), got.map { it.name })
    }

    @Test
    fun parseAssets_toleratesMissingFields() {
        // 镜像回传的 JSON 字段偶尔缺（digest 老版本没有；size 变 null）：
        // 缺字段 = 该资产信息不全，但不该让解析炸掉
        val got = UpdateChecker.parseAssets(
            mapOf("assets" to listOf(
                mapOf("name" to "app-arm64-v8a-release.apk", "browser_download_url" to "https://x/y.apk"),
                mapOf("name" to 42),               // 名字类型不对
                "garbage",                          // 不是 map
            ))
        )
        assertEquals(1, got.size)
        assertEquals(-1L, got[0].size)      // size 缺失 → -1（禁用大小校验）
        assertEquals("", got[0].sha256)     // digest 缺失 → 跳过哈希校验
    }

    @Test
    fun parseDigest_stripsPrefix() {
        assertEquals("abcd1234", UpdateChecker.parseDigest("sha256:abcd1234"))
        assertEquals("", UpdateChecker.parseDigest("sha256:"))      // 空哈希
        assertEquals("", UpdateChecker.parseDigest("abcd1234"))     // 没前缀
        assertEquals("", UpdateChecker.parseDigest(null))
        assertEquals("", UpdateChecker.parseDigest("  "))
    }

    @Test
    fun pickApk_prefersDeviceAbi() {
        val assets = UpdateChecker.parseAssets(
            releaseWith(asset("app-arm64-v8a-release.apk"), asset("app-x86_64-release.apk"))
        )
        assertEquals("app-arm64-v8a-release.apk", UpdateChecker.pickApk(assets, listOf("arm64-v8a", "armeabi-v7a"))!!.name)
        assertEquals("app-x86_64-release.apk", UpdateChecker.pickApk(assets, listOf("x86_64", "x86"))!!.name)
    }

    @Test
    fun pickApk_fallsBackToArm64OnUnmatched64BitDevice() {
        val assets = UpdateChecker.parseAssets(releaseWith(asset("app-arm64-v8a-release.apk")))
        // 设备报了没适配的 64 位 ABI（假想 riscv64）→ 只要 64 位就能跑 arm64，兜底
        assertEquals("app-arm64-v8a-release.apk", UpdateChecker.pickApk(assets, listOf("riscv64"))!!.name)
        // 32 位纯设备装不了 arm64 → null（弹窗退回浏览器下载页）
        assertNull(UpdateChecker.pickApk(assets, listOf("armeabi-v7a", "armeabi")))
    }

    @Test
    fun pickApk_emptyAssetsYieldsNull() {
        assertNull(UpdateChecker.pickApk(emptyList(), listOf("arm64-v8a")))
        assertNull(UpdateChecker.pickApk(UpdateChecker.parseAssets(mapOf("assets" to null)), listOf("arm64-v8a")))
    }

    @Test
    fun downloadUrls_mirrorFirstDirectLast() {
        val urls = UpdateChecker.downloadUrls("https://github.com/x/y.apk")
        assertEquals(2, urls.size)
        assertEquals("https://gh-proxy.com/https://github.com/x/y.apk", urls[0])
        assertEquals("https://github.com/x/y.apk", urls[1])
    }
}
