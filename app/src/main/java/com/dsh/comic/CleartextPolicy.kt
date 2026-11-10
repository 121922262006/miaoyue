package com.dsh.comic

/**
 * 明文（http）流量策略的**纯逻辑**部分（可单测，不碰 Context）。
 *
 * 背景：`AndroidManifest.xml` 原来写的是 `usesCleartextTraffic="true"` ——
 * 它对所有域名放行明文。2026-10-11 改成 `network_security_config` 白名单：
 * **只有内网段 / 回环允许 http，公网一律强制 HTTPS**（见
 * `res/xml/network_security_config.xml`）。
 *
 * 但白名单有个副作用：用户在「添加订阅源 / 在线漫画书源 / WebDAV 同步」
 * 里填一个**公网的 http:// 地址**时，系统会直接拒绝这次请求，而 OkHttp 抛出的
 * 是 `java.net.UnknownServiceException: CLEARTEXT communication to … not permitted`，
 * 用户看到的是"连不上"三个字 —— 完全猜不到是"被安全策略拦了、请改用 https"。
 *
 * 所以这里做一个分类器：把 URL 分成
 *   · [Plain.Ok]      可以安全用（https，或 http + 白名单内的内网/回环）
 *   · [Plain.Blocked] 用了 http 但不在白名单 → **提前**告诉用户换成 https
 * 调用方在输入框旁边就能给出准确提示，不必等请求失败。
 *
 * ⚠ 与 XML 白名单**必须保持一致**：改一处就要同步另一处。
 *   XML 的 `<domain>` 是"字面量 / 后缀"，本文件是等价的逻辑判定
 *   （私有 IPv4 用 [isPrivateIpv4] 精确解析，绝不前缀匹配）。
 *   `CleartextPolicyTest.xmlAllowlistAgreesWithPolicy` 会读 XML 逐个校验，防止漂移。
 */
object CleartextPolicy {

    /** 本地域名（mDNS / 家庭网络规范）。XML 里是 includeSubdomains=true，故裸名与后缀都算。 */
    private val LOCAL_NAMES = listOf("local", "home.arpa")

    /**
     * 是否是「私有 / 回环」IPv4 字面量。
     *
     * ⚠ **必须先把字符串解析成四段数字再判，不能用「前缀匹配」**。
     *   踩过的坑：早先写成 `host.startsWith("10.0.")`，于是
     *   `10.0.0.1.evil.com` 这种**公网域名**也满足前缀 —— 而域名是攻击者能注册的，
     *   等于给明开放了个口子（本文件的 `lookalikePublicHostsAreBlocked` 就是这条的回归）。
     */
    private fun isPrivateIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val n = parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: return false }
        return when {
            n[0] == 127 -> true                                   // 回环 127.0.0.0/8
            n[0] == 10 -> true                                    // 10.0.0.0/8
            n[0] == 192 && n[1] == 168 -> true                    // 192.168.0.0/16
            n[0] == 172 && n[1] in 16..31 -> true                 // 172.16.0.0/12
            n[0] == 169 && n[1] == 254 -> true                    // 链路本地 169.254.0.0/16
            // ★ 2026-11-10：100.64.0.0/10（RFC 6598 CGNAT）。
            //
            //   为什么算「局域网」：这个段**不可公网路由**，实际几乎只被组网 overlay
            //   使用 —— **Tailscale 默认就给 100.x**，ZeroTier 也常用。
            //   对用户而言它就是「我自己的内网」，和 192.168 没区别。
            //
            //   不补这条的后果：用户装好 Tailscale、把云端 LLM 端点填成
            //   `http://100.x.y.z:11434/...`，设置页会弹「公网 http 会被系统拒绝」
            //   的假警告（系统其实允许，见 network_security_config 的 base-config），
            //   用户被自己的 App 劝退。
            n[0] == 100 && n[1] in 64..127 -> true                // 100.64.0.0/10 CGNAT
            else -> false
        }
    }

    sealed class Plain {
        /** 不需要提醒 */
        object Ok : Plain()
        /** 用的是 http 且不在白名单：会被系统拦，让用户改用 https */
        data class Blocked(val host: String) : Plain()
        /** 不是 http(s)（可能是别的东西），不做判断 */
        object Unknown : Plain()
    }

    /** 取 URL 的 host（去掉端口 / userInfo / 路径）。解析不了就返回 null。 */
    fun hostOf(url: String): String? {
        val u = url.trim()
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) return null
        return runCatching { java.net.URI(u).host }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** 是否在白名单内的主机（可安全走明文） */
    fun isLanHost(host: String): Boolean {
        val h = host.trim().lowercase()
        if (h.isEmpty()) return false
        // 回环（含 IPv6 字面量的几种写法）
        if (h == "localhost" || h == "::1" || h == "[::1]" || h == "0:0:0:0:0:0:0:1") return true
        // 本地域名：XML 里 `local` / `home.arpa` 都是 includeSubdomains=true，
        // 所以裸名（`local`）与子域（`nas.local`）都该认。
        if (LOCAL_NAMES.any { h == it || h.endsWith(".$it") }) return true
        // 其余一律要求是**合法 IPv4 字面量**且在私有段内 —— 绝不做字符串前缀匹配。
        return isPrivateIpv4(h)
    }

    /**
     * 判断一个用户输入的地址会不会被明文策略拦下。
     * https 一律 OK（证书问题由 `RemoteClient` 单独报错，不在这管）。
     */
    fun classify(url: String): Plain {
        val u = url.trim()
        if (u.startsWith("https://", true)) return Plain.Ok
        if (!u.startsWith("http://", true)) return Plain.Unknown
        val host = hostOf(u) ?: return Plain.Unknown
        return if (isLanHost(host)) Plain.Ok else Plain.Blocked(host)
    }

    /** 给用户看的一句话提示；不需要提醒时返回 null。 */
    fun hint(url: String): String? = when (val p = classify(url)) {
        is Plain.Blocked ->
            "这个地址是 http://（明文），公网上不安全，喵阅 已不再放行。\n" +
                "把 ${p.host} 换成 https:// 就能用了。\n" +
                "（局域网/本机的自建服务仍然可以用 http，比如 192.168.x.x、10.x.x.x。）"
        else -> null
    }

    /**
     * 把「公网 http://」静默升级成 https:// 再返回；内网/回环/非 http(s) 原样返回。
     *
     * 背景（2026-10-18 诊断用户设备上的 483 条书源）：
     * 一大批社区书源只写了 `http://`（483 条里 151 条，启用的 159 条里 50 条），
     * 而 `network_security_config` 对公网一律禁明文 —— 这些源**连都连不上**，
     * OkHttp 抛 `UnknownServiceException: CLEARTEXT … not permitted`，
     * 表现为「搜不到书 / 推荐流全空」。实测其中 61 条的站点其实支持 https
     * （168/250/517/1kkk/dm5/有妖气……），升级后即刻可用；
     * 不支持的升级后也只是换一种失败方式（连接失败），没有额外损失。
     *
     * 与 [classify] 用同一套白名单判定（[isLanHost]），两份数据不会漂移：
     * 内网/回环没有可信证书，继续允许 http。
     */
    fun upgradePublicHttp(url: String): String {
        val u = url.trim()
        if (!u.startsWith("http://", true)) return url
        val host = hostOf(u) ?: return url
        if (isLanHost(host)) return url
        return "https://" + u.substring("http://".length)
    }
}
