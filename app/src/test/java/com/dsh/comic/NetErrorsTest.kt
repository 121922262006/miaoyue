package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException

/**
 * [NetErrors] 的回归测试。
 *
 * 重点覆盖 2026-10-11 的改动：**证书错误细分**。
 * 原实现所有 SSL 问题一句话兜底，用户无法定位；现在按错因给不同建议。
 *
 * ⚠ 测试用的是 JDK 自带的**真实异常类**（`SSLHandshakeException` /
 * `SSLPeerUnverifiedException` / `CertificateExpiredException` 等），不是我编的桩。
 * 但注意：**异常本身真实 ≠ message 真实**。
 * 下面 `pkixPathBuildingFailureIsSelfSigned` 等用例里的 message 是
 * 2026-10-11 用真 TLS 栈**实测抓下来**的原文；其余用例的 message 是我构造的。
 *
 * 「构造的 message 是否代表真机」这个盲区，由
 * [RemoteTlsIntegrationTest]（拉真 HTTPS 服务跑真握手）来兜底 ——
 * 它已经抓到过一次真实形态与假设不符的 bug。
 */
class NetErrorsTest {

    // ================= 证书错误细分 =================

    /**
     * ★ 自签名证书在真实 JVM/Android TLS 栈上的**实际**形态（2026-10-11 实测原文）。
     *
     * 修复前：这条会掉进兜底分支，把 `(certificate_unknown) PKIX path building failed:
     * sun.security.provider.certpath.SunCertPathBuilderException: unable to find valid
     * certification path to requested target` 整段英文糊给用户。
     * 这是自建 NAS/WebDAV 用户**最常见**的一种失败，必须认出来。
     */
    @Test
    fun pkixPathBuildingFailureIsSelfSigned() {
        val e = SSLHandshakeException(
            "(certificate_unknown) PKIX path building failed: " +
                "sun.security.provider.certpath.SunCertPathBuilderException: " +
                "unable to find valid certification path to requested target"
        )
        val msg = NetErrors.friendly(e)
        assertTrue("PKIX path building 失败应判为证书不被信任: $msg",
            msg.contains("不被信任") || msg.contains("自签名"))
        assertTrue("不得把 JVM 术语漏给用户: $msg",
            !msg.lowercase().contains("pkix") && !msg.lowercase().contains("certpath"))
    }

    /** 同一个真实形态、但只有最常见的那半句（不同 Android 版本截断位置不同）。 */
    @Test
    fun pkixShortFormsAreAlsoDetected() {
        for (m in listOf(
            "Unable to find valid certification path to requested target",
            "Trust anchor for certification path not found.",
            "java.security.cert.CertPathBuilderException: unable to find valid certification path",
            "CertificateException: certificate_unknown",
            "PKIX path building failed"
        )) {
            val msg = NetErrors.friendly(SSLHandshakeException(m))
            assertTrue("『$m』应判为证书不被信任，实际：$msg",
                msg.contains("不被信任") || msg.contains("自签名"))
        }
    }

    /**
     * ★ 「握手阶段被对面掐断」（2026-10-11 模拟器实测遇到）。
     *
     * 当时真实文案是 `HTTPS 握手失败：connection closed` —— 用户看完
     * 完全不知道该干什么。现在要给出**可执行**的两条路（端口错 / 中间设备拦截）。
     */
    @Test
    fun handshakeClosedConnectionGivesActionableAdvice() {
        for (m in listOf("connection closed", "Connection reset", "unexpected end of stream", "EOF")) {
            val msg = NetErrors.friendly(SSLHandshakeException(m))
            assertTrue("『$m』应给出可执行建议，实际：$msg", msg.contains("中断") || msg.contains("端口"))
        }
    }

    @Test
    fun selfSignedCertPointsToSelfHostedAdvice() {
        // OkHttp 对自签名证书抛 SSLPeerUnverifiedException
        val e = SSLPeerUnverifiedException("Hostname example.com not verified")
        val msg = NetErrors.friendly(e)
        assertTrue("应提到证书不被信任: $msg", msg.contains("不被信任"))
        assertTrue("应给自建服务的可执行建议: $msg", msg.contains("自签名") || msg.contains("http://"))
    }

    @Test
    fun selfSignedWrappedInHandshakeIsStillDetected() {
        // 真实场景：证书异常常被包在 SSLHandshakeException 的 cause 链里
        val e = SSLHandshakeException("java.security.cert.CertPathValidatorException").apply {
            initCause(SSLPeerUnverifiedException("self signed certificate"))
        }
        val msg = NetErrors.friendly(e)
        assertTrue("cause 链里的自签名应被识别: $msg", msg.contains("不被信任") || msg.contains("自签名"))
    }

    /**
     * 「过期」走的是**可信 CA 签发**的形态：能建链，但在校期那步失败 →
     * 异常 cause 里是 `CertificateExpiredException`。
     *
     * ⚠ 注意区分：**自签名 + 过期**在真机上不走这条路（实测见
     * [RemoteTlsIntegrationTest.expiredCertIsReportedAsCertProblemNotConnectionProblem]）——
     * 那种情况下客户端连着都建不起来，报的仍是 PKIX path building failed。
     */
    @Test
    fun expiredCertSaysUpdateServerCertNotSelfHosted() {
        val e = SSLHandshakeException("Certificate expired").apply {
            initCause(CertificateExpiredException())
        }
        val msg = NetErrors.friendly(e)
        assertTrue("应指出证书过期: $msg", msg.contains("过期"))
        // 关键：过期与"是否自建"无关，不该给出"改用 http"这种误导
        assertTrue("不该把过期建议成自建: $msg", !msg.contains("自签名"))
    }

    @Test
    fun notYetValidCertPointsToClockSkew() {
        val e = SSLHandshakeException("Certificate not yet valid").apply {
            initCause(CertificateNotYetValidException())
        }
        val msg = NetErrors.friendly(e)
        assertTrue("应指出尚未生效: $msg", msg.contains("尚未生效") || msg.contains("未生效"))
        assertTrue("应提示检查服务器时间: $msg", msg.contains("时间"))
    }

    @Test
    fun hostnameMismatchPointsToIpDirectAccess() {
        // message 里带 hostname 关键词（不同 Android 版本写法不同）
        val e = SSLHandshakeException(
            "Hostname 192.168.1.5 not verified: certificate: CN=nas.local"
        )
        val msg = NetErrors.friendly(e)
        assertTrue("应指出域名不匹配: $msg", msg.contains("域名") || msg.contains("不符"))
        assertTrue("应提示 IP 直连: $msg", msg.contains("IP"))
    }

    @Test
    fun subjectAlternativeNameMismatchIsHostnameProblem() {
        val e = SSLHandshakeException(
            "No subject alternative DNS name matching api.example.com found."
        )
        val msg = NetErrors.friendly(e)
        assertTrue("SAN 不匹配应归为域名问题: $msg", msg.contains("域名") || msg.contains("不符"))
    }

    @Test
    fun protocolMismatchSaysNotCertRelated() {
        val e = SSLHandshakeException("TLS version mismatch").apply {
            initCause(SSLProtocolException("Protocol SSLv3 not supported"))
        }
        val msg = NetErrors.friendly(e)
        assertTrue("应指出协议问题: $msg", msg.contains("TLS") || msg.contains("协议"))
        assertTrue("应说明与证书无关: $msg", msg.contains("与证书无关") || msg.contains("更新服务器"))
    }

    @Test
    fun genericSslStillFallsBackGracefully() {
        // 无法细分的 SSL 异常，仍要有可用提示（不能返回空）
        val e = SSLException("some unknown ssl glitch")
        val msg = NetErrors.friendly(e)
        assertTrue("兜底不应为空: $msg", msg.isNotBlank())
        assertTrue("应含 HTTPS 字样: $msg", msg.contains("HTTPS"))
    }

    // ================= 证书细分不得干扰原有分类 =================

    @Test
    fun nonSslExceptionIsNotMisclassifiedAsCertProblem() {
        val e = ConnectException("Connection refused")
        val msg = NetErrors.friendly(e)
        assertTrue("连接拒绝不该出现证书字样: $msg", !msg.contains("证书"))
        assertTrue("应提示连不上: $msg", msg.contains("连不上"))
    }

    @Test
    fun sslReasonReturnsNullForNonSsl() {
        assertEquals(null, NetErrors.sslReason(IOException("plain")))
        assertEquals(null, NetErrors.sslReason(SocketTimeoutException("read timed out")))
    }

    // ================= 原有分类回归（重构不许改坏）=================

    @Test
    fun connectTimeoutVsReadTimeout() {
        val c = SocketTimeoutException("connect timed out")
        assertTrue(NetErrors.friendly(c).contains("连接超时"))
        val r = SocketTimeoutException("read timed out")
        assertTrue(NetErrors.friendly(r).contains("读取超时"))
    }

    @Test
    fun unknownHostSaysCheckDns() {
        val msg = NetErrors.friendly(UnknownHostException("nas.local"))
        assertTrue(msg.contains("域名解析失败"))
        assertTrue(msg.contains("DNS"))
    }

    @Test
    fun noRouteToHostSaysCheckWifi() {
        val msg = NetErrors.friendly(NoRouteToHostException("no route"))
        assertTrue(msg.contains("网络不可达"))
        assertTrue(msg.contains("Wi-Fi") || msg.contains("数据网络"))
    }

    @Test
    fun httpStatusCodesAreTranslated() {
        assertTrue(NetErrors.friendly(IOException("HTTP 401")).contains("账号密码"))
        assertTrue(NetErrors.friendly(IOException("HTTP 403")).contains("拒绝访问"))
        assertTrue(NetErrors.friendly(IOException("HTTP 404")).contains("路径不存在"))
        assertTrue(NetErrors.friendly(IOException("HTTP 405")).contains("HTTP 目录"))
        assertTrue(NetErrors.friendly(IOException("HTTP 503")).contains("服务器出错"))
    }

    @Test
    fun emptyMessageFallsBackToClassName() {
        // 极端情况：message 为 null，也不能返回空串
        val msg = NetErrors.friendly(IOException())
        assertTrue("不该为空: [$msg]", msg.isNotBlank())
    }

    @Test
    fun cleartextPolicyRejectionIsExplainedWithHost() {
        // OkHttp 对公网 http:// 直接抛 UnknownServiceException；原先落到通用兜底，
        // 用户只看到一句英文异常。这里要认出「被明文策略拦下」并带出主机与配置位置。
        val e = UnknownServiceException(
            "CLEARTEXT communication to 192.168.1.8 not permitted by network security policy"
        )
        val msg = NetErrors.friendly(e)
        assertTrue("应点出被明文策略拦下: $msg", msg.contains("明文"))
        assertTrue("应带出具体主机: $msg", msg.contains("192.168.1.8"))
        assertTrue("应给出 network_security_config 这个可执行位置: $msg",
            msg.contains("network_security_config"))
    }

    @Test
    fun interruptedIoIsReportedAsInterruptedRetry() {
        // 流被中断/超时被打断，归到「网络中断，已自动重试」这一类，不要回退成英文原文。
        val msg = NetErrors.friendly(InterruptedIOException("stream interrupted"))
        assertTrue("网络中断应给出已重试提示: $msg", msg.contains("网络中断"))
    }

    @Test
    fun genericTimeoutMessageFallsBackToTimeoutHint() {
        // 非上面那些类型、但 message 里带 timeout 的兜底，也要给超时方向的提示。
        val msg = NetErrors.friendly(IOException("socket timeout"))
        assertTrue("含 timeout 的兜底应给超时提示: $msg", msg.contains("超时"))
    }

    // ================= 安全底线 =================

    @Test
    fun neverSuggestsIgnoringCertificateErrors() {
        // 所有证书类提示都不得诱导用户"忽略证书错误"
        val cases = listOf(
            SSLPeerUnverifiedException("x"),
            SSLHandshakeException("expired").apply { initCause(CertificateExpiredException()) },
            SSLHandshakeException("hostname x not verified"),
            SSLProtocolException("protocol")
        )
        for (e in cases) {
            val msg = NetErrors.friendly(e)
            assertTrue("不得出现『忽略』: $msg", !msg.contains("忽略"))
            assertTrue("不得出现『信任此服务器』之类的降级暗示: $msg",
                !msg.contains("信任此服务器"))
        }
    }
}
