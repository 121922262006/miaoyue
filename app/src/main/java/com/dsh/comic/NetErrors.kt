package com.dsh.comic

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.ConnectException
import java.net.NoRouteToHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException

/**
 * 把网络异常翻译成「用户看得懂 + 知道下一步该做什么」的中文提示。
 *
 * 2026-10-11 从 [RemoteClient] 抽出来（原 `friendly()` 是 private，无法单测）。
 * 本类是**纯函数**：只读异常的**类型与 message**，不碰网络/Context —— 因此可被 JVM 单测覆盖。
 *
 * ## 为什么证书错误要细分
 *
 * 原实现只按 `SSLException` 一个大类兜底，所有证书问题提示同一句
 * 「HTTPS 证书有问题：xxx（自建服务可改用 http://）」。
 * 但用户面对的情况差别很大，**同一句话帮不上忙**：
 *
 * | 真实原因 | 用户该做的事 |
 * |---|---|
 * | **自签名证书**（自建 NAS/WebDAV 最常见） | 这是你自己的服务 → 可临时用 http 或换证书 |
 * | **证书过期** | 与"自建"无关，服务器该续期了 |
 * | **域名不匹配** | 多半是用 IP 直连，或用错了域名 |
 * | **协议不匹配** | 老服务器只支持 TLS1.0，与证书本身无关 |
 *
 * ⚠ **刻意不做的事**：不提供"一键忽略证书错误"。
 * 那会把全局 TLS 校验撬开（见盘点文档"无任何 TLS 降级"这一条），
 * 本工程全仓库 0 处 `TrustManager` 自定义，这个底线不能被这条提示破坏。
 */
object NetErrors {

    /**
     * 异常 → 中文提示。永不抛异常（任何分支都返回非空字符串）。
     *
     * @param e 捕获到的异常
     */
    fun friendly(e: Exception): String {
        val m = e.message ?: ""

        // ---- SSL/证书：必须先于通用 SSLException 判断（子类优先级更高）----
        // 注意顺序：SSLHandshakeException 是 SSLException 的子类，
        // 而"证书过期"等又常常**包在** SSLHandshakeException 的 cause 里。
        sslReason(e)?.let { return it }

        // ---- 明文被安全策略拦下 ----
        // OkHttp 抛 `UnknownServiceException: CLEARTEXT communication to <host> not permitted`，
        // 它不是 SSLException，落到下面的通用分支只会得到"网络异常"，用户完全猜不到
        // 该去改 network_security_config。这里单独给一句能直接照做的提示。
        //
        // ★ 2026-11-08：`<domain includeSubdomains="true">192.168.1.0</domain>` **并不放行**
        //   192.168.1.8 —— AOSP `ApplicationConfig.getConfigForHostname` 的子域判定是
        //   「后缀 + 后缀前必须是字面点号」，所以白名单里的 IP 只按**精确字面量**命中。
        //   `CleartextPolicy.isLanHost` 只是给 UI 提示用的分类器，**不会**让系统放行。
        if (e is java.net.UnknownServiceException && m.contains("CLEARTEXT", true)) {
            val host = Regex("""to\s+([^\s]+)\s+not permitted""")
                .find(m)?.groupValues?.getOrNull(1) ?: "该主机"
            return "被明文(HTTP)策略拦了：$host 不在 network_security_config 白名单里。" +
                "白名单只认**精确 IP 或域名后缀**，不支持网段 —— " +
                "要么把服务端换成 https，要么在 res/xml/network_security_config.xml 里" +
                "把这个 IP 原样加一行 <domain includeSubdomains=\"false\">$host</domain>"
        }

        return when {
            // ---- 先按异常类型分流（比抠 message 更可靠）----
            e is SocketTimeoutException -> {
                if (m.contains("connect", true) || m.contains("connect timed out", true))
                    "连接超时：连不上服务器，检查地址与网络（可能不在同一局域网）"
                else
                    "读取超时：服务器没在 20 秒内响应，可能是网盘限速或服务假死，稍后重试"
            }
            e is UnknownHostException ->
                "域名解析失败：${e.message ?: ""}，检查地址拼写或本机 DNS"
            e is ConnectException ->
                "连不上服务器：${e.message ?: ""}（服务没开？端口不对？）"
            e is NoRouteToHostException ->
                "网络不可达：检查 Wi-Fi / 数据网络是否正常"
            e is SSLException ->
                "HTTPS 握手失败：${e.message ?: ""}（自建服务可改用 http://）"
            e is java.io.InterruptedIOException ->
                "网络中断（已自动重试 3 次都不通）"

            // ---- 再按 HTTP 状态码 ----
            m.contains("401") -> "需要账号密码（认证失败）"
            m.contains("403") -> "服务器拒绝访问（可能没开 WebDAV 权限）"
            m.contains("404") -> "路径不存在"
            m.contains("405") -> "这个地址不支持 WebDAV，试试改成「HTTP 目录」类型"
            m.contains("500") || m.contains("502") || m.contains("503") ->
                "服务器出错了（${m.take(40)}），已自动重试仍失败，稍后再试"

            // ---- 兜底 ----
            m.contains("timeout", true) -> "请求超时，检查网络或服务器地址"
            m.isNotEmpty() -> m
            else -> e.javaClass.simpleName
        }
    }

    /**
     * 证书/协议类问题的细分。不是 SSL 相关则返回 null（交给 [friendly] 的其余分支）。
     *
     * 之所以要**同时**看异常类型和 `cause` 链：OkHttp 会把"证书过期"这类
     * `CertificateException` 包在 `SSLHandshakeException` 的 cause 里，
     * 只看最外层的类型会漏判。
     */
    internal fun sslReason(e: Throwable): String? {
        val chain = generateSequence(e) { it.cause }.take(6).toList()

        // 1) 证书本体问题（Cause 链里找，最精确）
        chain.filterIsInstance<CertificateExpiredException>().firstOrNull()?.let {
            return "服务器证书已过期，请更新服务器上的证书（与是否自建无关）"
        }
        chain.filterIsInstance<CertificateNotYetValidException>().firstOrNull()?.let {
            return "服务器证书尚未生效：请检查服务器时间是否准确（时区/时钟错误会导致此问题）"
        }

        // 2) 证书不被信任 —— 自签名 / 私有 CA 最常见
        val peerUnverified = chain.any { it is SSLPeerUnverifiedException }
        val handshake = chain.any { it is SSLHandshakeException }
        if (peerUnverified) {
            return "服务器证书不被信任（多半是自签名证书）。若是你自己的服务，" +
                "可改用 http:// 或换成受信任的证书"
        }

        // 3) message 里的关键词兜底 —— 不同 Android 版本/厂商把原因写在不同位置
        val joined = chain.joinToString(" | ") { it.message ?: "" }.lowercase()
        if (joined.contains("expired") || joined.contains("expire")) {
            return "服务器证书已过期，请更新服务器上的证书"
        }
        if (joined.contains("not yet valid") || joined.contains("notyetvalid")) {
            return "服务器证书尚未生效：请检查服务器时间是否准确"
        }
        if (joined.contains("hostname") || joined.contains("no subject alternative") ||
            joined.contains("doesn't match") || joined.contains("does not match")
        ) {
            return "证书域名与访问地址不符：检查是否用 IP 直连，或改用证书签发的那个域名"
        }
        // ★ 自签名证书在**真实 JVM/Android TLS 栈**上的实际形态（2026-10-11 实测）：
        //   抛的不是 SSLPeerUnverifiedException，而是一个普通的 SSLHandshakeException，
        //   message = "(certificate_unknown) PKIX path building failed:
        //              ...SunCertPathBuilderException: unable to find valid certification path"
        //   —— 一个英文技术串，用户完全看不懂。这些关键词必须覆盖到，
        //   否则最常见的"自建 NAS 用了自签名证书"会掉进兜底分支，
        //   把整段英文异常原文糊到用户脸上。
        if (joined.contains("pkix") || joined.contains("certpathbuilder") ||
            joined.contains("certification path") ||
            joined.contains("unable to find valid certification") ||
            joined.contains("certificate_unknown") ||
            joined.contains("trust anchor")
        ) {
            return "服务器证书不被信任（多半是自签名证书）。若是你自己的服务，" +
                "可改用 http:// 或换成受信任的证书"
        }
        if (joined.contains("self signed") || joined.contains("self-signed") ||
            joined.contains("selfsigned")
        ) {
            return "服务器证书不被信任（多半是自签名证书）。若是你自己的服务，" +
                "可改用 http:// 或换成受信任的证书"
        }

        // 4) 协议层问题（老服务器只支持 TLS1.0/1.1）
        if (chain.any { it is SSLProtocolException } ||
            joined.contains("protocol") || joined.contains("no cipher") ||
            joined.contains("handshake failed")
        ) {
            return "TLS 协议不匹配：服务器可能只支持过旧的 TLS 版本（与证书无关，需更新服务器）"
        }

        // 5) 只是 SSL 握手失败，但上面都不匹配
        if (handshake || chain.any { it is SSLException }) {
            // 这种情况里最常见的两类「服务端把连接掐了」：
            //   - "connection closed" / "unexpected end of stream"：
            //     服务端在握手阶段直接断开（对端根本不谈 TLS，或中间设备拦截）
            //   - "Connection reset"：同义
            // 光说"握手失败"用户无从下手，这里给出**可执行**的两条路。
            if (joined.contains("connection closed") || joined.contains("connection reset") ||
                joined.contains("unexpected end of stream") || joined.contains("broken pipe") ||
                joined.contains("eof")
            ) {
                return "TLS 握手被对面中断了：多半是地址填成了 http 端口，或中间有设备拦截 HTTPS。" +
                    "确认地址是 https:// 且端口正确；自建服务可改用 http:// 试试"
            }
            return "HTTPS 握手失败：${e.message ?: ""}（自建服务可改用 http://）"
        }
        return null
    }
}
