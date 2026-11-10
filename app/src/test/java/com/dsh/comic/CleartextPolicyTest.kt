package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 明文流量策略的纯逻辑测试。
 *
 * ★ 为什么需要：
 *   2026-10-11 把 `usesCleartextTraffic="true"`（对所有域名放行明文）收窄成
 *   `network_security_config` 白名单。这个改动有个**很容易踩的坑**：
 *   XML 里的 `<domain>` 清单和 [CleartextPolicy.LAN_PREFIXES] 是两份手写数据，
 *   改了 XML 忘了改 Kotlin（或反过来），就会出现「提示说能用、系统却拦了」——
 *   用户看到的还是一句"连不上"。
 *
 *   所以除了常规分类测试，这里还加了一条 **XML 与代码一致性校验**：
 *   直接读 `res/xml/network_security_config.xml`，把里面的 `<domain>` 抠出来，
 *   逐个断言 [CleartextPolicy.isLanHost] 认它是内网。这样两份数据一旦漂移，
 *   测试立刻红。
 */
class CleartextPolicyTest {

    // ---------- 基本分类 ----------

    @Test
    fun httpsIsAlwaysOk() {
        assertEquals(CleartextPolicy.Plain.Ok, CleartextPolicy.classify("https://example.com/rss"))
        assertEquals(CleartextPolicy.Plain.Ok, CleartextPolicy.classify("https://192.168.1.5/dav/"))
    }

    @Test
    fun publicHttpIsBlocked() {
        val p = CleartextPolicy.classify("http://example.com/rss")
        assertTrue("公网 http 必须被判为拦截", p is CleartextPolicy.Plain.Blocked)
        assertEquals("example.com", (p as CleartextPolicy.Plain.Blocked).host)
    }

    @Test
    fun privateHttpIsAllowed() {
        for (u in listOf(
            "http://192.168.1.9:5244/dav/",
            "http://192.168.31.100/dav/",
            "http://10.0.0.5/dav/",
            "http://10.0.5.7/dav/",
            "http://172.16.3.4/dav/",
            "http://127.0.0.1:8080/dav/",
            "http://localhost:5244/dav/",
            "http://nas.local/dav/",
        )) {
            assertEquals("内网/回环应放行：$u", CleartextPolicy.Plain.Ok, CleartextPolicy.classify(u))
        }
    }

    /**
     * ★ 2026-11-10：100.64.0.0/10（RFC 6598 CGNAT）必须算内网。
     *
     * Tailscale 默认给设备分 100.x 地址，用户在外面用它连家里的自建服务
     * （云端 LLM / 上色 / WebDAV）。若这里判成公网，设置页会弹
     * 「公网 http 会被系统拒绝」的假警告 —— 而系统其实允许（base-config 放行明文），
     * 用户就被自己的 App 劝退了。
     */
    @Test
    fun cgnatRangeIsTreatedAsLan() {
        for (u in listOf(
            "http://100.64.0.1:11434/v1/chat/completions",   // /10 起点
            "http://100.101.102.103:11434/v1/chat/completions", // 典型 Tailscale
            "http://100.127.255.254:11434/",                 // /10 终点
        )) {
            assertEquals("CGNAT 应算内网：$u", CleartextPolicy.Plain.Ok, CleartextPolicy.classify(u))
        }
        // 边界外：100.63.x 和 100.128.x 都不是 CGNAT，仍按公网处理
        assertTrue(CleartextPolicy.classify("http://100.63.0.1/") is CleartextPolicy.Plain.Blocked)
        assertTrue(CleartextPolicy.classify("http://100.128.0.1/") is CleartextPolicy.Plain.Blocked)
        // 公网 https 照常放行
        assertEquals(CleartextPolicy.Plain.Ok, CleartextPolicy.classify("https://100.128.0.1/"))
    }

    @Test
    fun nonHttpSchemeIsUnknown() {
        assertEquals(CleartextPolicy.Plain.Unknown, CleartextPolicy.classify("content://media/1"))
        assertEquals(CleartextPolicy.Plain.Unknown, CleartextPolicy.classify("example.com/rss"))
        assertEquals(CleartextPolicy.Plain.Unknown, CleartextPolicy.classify(""))
    }

    /** 大小写与前后空格不该影响判断 */
    @Test
    fun caseAndWhitespaceInsensitive() {
        assertEquals(CleartextPolicy.Plain.Ok, CleartextPolicy.classify("  HTTP://192.168.1.1/dav/  "))
        assertEquals(CleartextPolicy.Plain.Ok, CleartextPolicy.classify("https://EXAMPLE.com/x"))
    }

    /**
     * ★ 关键负例：**看起来像内网、其实不是**的地址要判成拦截。
     * 前缀匹配最容易在这里写错（比如把 `192.168.` 写成宽松前缀，
     * 结果 `192.1681.1` 之类也被放行）。
     */
    @Test
    fun lookalikePublicHostsAreBlocked() {
        for (u in listOf(
            "http://192.168example.com/dav/",   // 域名以 192.168 开头，但不是 IP
            "http://10.0.0.1.evil.com/x",       // 只是前缀相同
            "http://my192.168.1.1.net/x",
            "http://example.com/192.168.1.1",   // 内网串在路径里
        )) {
            assertTrue("伪装成内网的公网地址必须拦截：$u",
                CleartextPolicy.classify(u) is CleartextPolicy.Plain.Blocked)
        }
    }

    @Test
    fun hintOnlyGivenWhenBlocked() {
        assertNotNull(CleartextPolicy.hint("http://example.com/x"))
        assertNull(CleartextPolicy.hint("https://example.com/x"))
        assertNull(CleartextPolicy.hint("http://192.168.1.9/dav/"))
        assertNull(CleartextPolicy.hint("not a url"))
    }

    @Test
    fun hintMentionsHttpsAndHost() {
        val h = CleartextPolicy.hint("http://example.com/x")!!
        assertTrue("提示里要给出具体域名，用户才知道改哪个", h.contains("example.com"))
        assertTrue("提示要明确说换成 https", h.contains("https"))
    }

    // ---------- XML / 代码一致性 ----------

    /**
     * ★ 防漂移：`res/xml/network_security_config.xml` 里白名单放行的每个域，
     *   [CleartextPolicy] 也必须认为是内网。否则用户会拿到"提示说能用、
     *   系统实际拦截"的矛盾体验（比直接拦住更糟：用户会以为 App 坏了）。
     */
    @Test
    fun xmlAllowlistAgreesWithPolicy() {
        val f = findConfigFile()
        assertNotNull("找不到 network_security_config.xml，测试应随代码一起移动", f)
        val xml = f!!.readText()
        val domains = Regex("""<domain[^>]*>\s*([^<\s]+)\s*</domain>""")
            .findAll(xml).map { it.groupValues[1] }.toList()
        assertTrue("XML 里应至少声明几个白名单域", domains.size >= 5)

        for (d in domains) {
            if (d == "::1") continue   // IPv6 字面量由 policy 单独处理
            assertTrue(
                "XML 放行了 `$d`，但 CleartextPolicy.isLanHost 不认它 —— 两份清单漂移了",
                CleartextPolicy.isLanHost(d)
            )
        }
    }

    /**
     * XML 的 base-config 现在是**允许**明文的（2026-11-08 决策，理由见该文件头部注释）。
     *
     * 原来这里断言的是「必须禁止明文」，但那条路走不通：AOSP 的
     * `ApplicationConfig.getConfigForHostname` 子域匹配要求「后缀 + 后缀前是字面点号」，
     * 所以 `<domain includeSubdomains="true">192.168.1.0</domain>` 只精确命中
     * `192.168.1.0`，放行不了 `192.168.1.8`；而 `domain-config` 不支持 CIDR。
     * 结果就是私网自建服务（WebDAV / Komga / PC 上色服务）**全被系统拦**。
     *
     * 安全责任因此从「系统拦」下移到「应用层主动升级」——
     * 见 [CleartextPolicy.upgradePublicHttp] 与下面的 `publicHttpUpgradesToHttps`。
     * 这个用例存在的意义是：**别再有人无声无息地把它改回去**，改之前先读那段注释。
     */
    @Test
    fun xmlBaseConfigAllowsCleartextForSelfHostedLan() {
        val xml = findConfigFile()!!.readText()
        val base = Regex("""<base-config([^>]*)>""").find(xml)?.groupValues?.get(1) ?: ""
        assertTrue(
            "base-config 应为 cleartextTrafficPermitted=\"true\"（私网自建服务只能走 http）",
            base.contains("""cleartextTrafficPermitted="true"""")
        )
    }

    /** 清单里不该再有全局放行明文的属性 */
    @Test
    fun manifestNoLongerGloballyAllowsCleartext() {
        val m = findManifestFile()!!
        val text = m.readText()
        assertFalse(
            "AndroidManifest 不该再有 usesCleartextTraffic=\"true\"（那是对所有域名放行）",
            text.contains("""usesCleartextTraffic="true"""")
        )
        assertTrue(
            "应改为引用 networkSecurityConfig",
            text.contains("""android:networkSecurityConfig="@xml/network_security_config"""")
        )
    }

    // ---------- 公网 http 静默升级（2026-10-18） ----------

    @Test
    fun publicHttpUpgradesToHttps() {
        assertEquals("https://www.168manhua.com", CleartextPolicy.upgradePublicHttp("http://www.168manhua.com"))
        assertEquals(
            "https://m.manmanapp.com/comic/category-4_1.html",
            CleartextPolicy.upgradePublicHttp("http://m.manmanapp.com/comic/category-4_1.html")
        )
        // 带端口 / 查询串 / 大小写 scheme 都要能升级
        assertEquals("https://a.com:88/x?y=1", CleartextPolicy.upgradePublicHttp("http://a.com:88/x?y=1"))
        assertEquals("https://A.com/x", CleartextPolicy.upgradePublicHttp("HTTP://A.com/x"))
    }

    @Test
    fun lanHttpStaysUntouched() {
        // 内网/回环没有可信证书，必须继续允许 http
        assertEquals("http://192.168.1.5:5244/dav/", CleartextPolicy.upgradePublicHttp("http://192.168.1.5:5244/dav/"))
        assertEquals("http://10.0.0.2/x", CleartextPolicy.upgradePublicHttp("http://10.0.0.2/x"))
        assertEquals("http://127.0.0.1:8080/x", CleartextPolicy.upgradePublicHttp("http://127.0.0.1:8080/x"))
        assertEquals("http://nas.local/x", CleartextPolicy.upgradePublicHttp("http://nas.local/x"))
        assertEquals("http://localhost/x", CleartextPolicy.upgradePublicHttp("http://localhost/x"))
    }

    @Test
    fun httpsAndNonHttpAreUntouched() {
        assertEquals("https://example.com/x", CleartextPolicy.upgradePublicHttp("https://example.com/x"))
        // 仿冒私网段的公网域名也必须升级（不能凭前缀放过）
        assertEquals("https://10.0.0.1.evil.com/x", CleartextPolicy.upgradePublicHttp("http://10.0.0.1.evil.com/x"))
        // 解析不了 host 的原样返回（由后续流程报错）
        assertEquals("http://", CleartextPolicy.upgradePublicHttp("http://"))
    }

    // ---------- 定位资源文件（测试工作目录是 app/） ----------

    private fun findConfigFile(): File? =
        listOf(
            File("src/main/res/xml/network_security_config.xml"),
            File("app/src/main/res/xml/network_security_config.xml"),
        ).firstOrNull { it.exists() }

    private fun findManifestFile(): File? =
        listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.exists() }
}
