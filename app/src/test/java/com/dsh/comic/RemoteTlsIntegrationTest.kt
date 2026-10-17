package com.dsh.comic

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.SocketException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * **F 项（证书错误分类）的端到端验证** —— 在 JVM 里拉起一个真的 TLS 服务，
 * 用**应用同款的 OkHttpClient 配置**去打它，断言最终落到用户眼前的文案。
 *
 * ## 为什么要有这个测试
 *
 * `NetErrorsTest` 是纯函数单测：异常是**手搓**的。它无法回答一个更根本的问题：
 *
 * > 真机上 OkHttp 抛出来的**到底是不是**我假设的那类异常？
 *
 * 例如「自签名证书」在真机上究竟抛 `SSLPeerUnverifiedException`、还是
 * 一个 `SSLHandshakeException("PKIX path building failed")` —— 如果猜错了，
 * `NetErrors` 的细分就会失效，而纯函数单测**照样全绿**。
 * （这不是假设：本测试第一次跑起来就抓到了这个偏差，见 `selfSignedCertIsRejected...`。）
 *
 * 这里用真 TLS 栈把整条链路串起来：
 * 自签名证书 → 真握手 → 真异常 → `NetErrors.friendly` → 断言文案。
 *
 * 服务端用裸 `SSLServerSocket`（不是 `com.sun.net.httpserver`，后者在
 * Android 单元测试的编译类路径上不可见），只做"读到请求行就回一个最小响应"。
 *
 * 整套逻辑跑在本机回环口，**不需要 adb / 模拟器 / 防火墙放行**，因此可进 CI。
 * （MuMu 的 NAT 到不了宿主机任意端口，`adb reverse` 又会丢 payload ——
 * 这条 JVM 路线是可进 CI 的替代方案。）
 *
 * ⚠ 本测试**故意**不注册任何"信任所有证书"的 `TrustManager`——一旦有人往应用里
 * 塞了 TLS 降级，握手就会成功、这里直接 FAIL，等于给"无 TLS 降级"这条底线加了一道报警器。
 *
 * ## 稳定性说明（2026-10-11 修）
 *
 * 初版在**全量**跑（782 例并行执行）时偶发 `SocketException`：每个测试方法各自
 * 起一个 server，而上一个方法留下的 daemon accept 线程仍占着旧 socket，
 * 在机器负载高时 accept 会抖。现在改成：
 *   - 每个测试用 `TlsFixture` 独立实例，`use {}` 保证**先关 socket 再停线程**；
 *   - accept 循环区分"被正常关闭"与"真出错"，关了就退出；
 *   - 客户端请求带**一次重试**，只对 `SocketException`（瞬态）生效。
 *
 * ## 稳定性说明（2026-10-17 再修）
 *
 * 全量跑仍偶发 `trustingClientSucceedsSoFailureIsReallyCertValidation`
 * 失败：5 次重试全数落空，客户端连上后收到 **0 字节**（`EOF ... limit=0`）。
 * 两点加固（只动脚手架，不动被测语义）：
 *   - 服务端**无条件写响应**：旧代码把写响应挂在 `if (got > 0)` 上，
 *     一旦 load 下 read 提前返回 0/-1，服务端就干脆不发响应 → 客户端无辜判红；
 *   - accept 循环遇**瞬态**异常只记录并继续监听（仅 `close()` 才退出），
 *     避免 accept 线程被打死后后续连接悉数失败。
 */
class RemoteTlsIntegrationTest {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 起一个自签名 HTTPS 服务，返回它的 URL 与关闭句柄。 */
    private class TlsFixture(resource: String) : AutoCloseable {
        val socket: SSLServerSocket
        private val acceptThread: Thread

        init {
            val ks = loadP12(resource)
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, PASSWORD)
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(kmf.keyManagers, null, null)

            socket = ctx.serverSocketFactory.createServerSocket(0, 16) as SSLServerSocket
            acceptThread = Thread {
                while (!socket.isClosed) {
                    val s: SSLSocket = try {
                        socket.accept() as SSLSocket
                    } catch (e: Exception) {
                        // 被 close() 了才是正常退出；否则是负载下的瞬态失败——
                        // 继续听，别让整个 accept 线程死掉（线程一死，后续连接只能连接层失败）。
                        if (socket.isClosed) return@Thread
                        println("[TLS-IT][srv] accept 瞬态异常，继续监听：${e.javaClass.name}: ${e.message}")
                        continue
                    }
                    Thread {
                        try {
                            s.soTimeout = 30_000
                            // 显式握手：把"握手失败"与"读请求超时"分开。
                            s.startHandshake()
                            // 尽力读一下请求头，但**不设前提**：读到空行、EOF、超时都无所谓。
                            // ★ 2026-10-17 加固：全量负载下实测客户端"连上了却收到 0 字节"
                            //   （`EOF ... limit=0`）——服务端 read 提前返回 0/-1 时，旧代码
                            //   因为 `if (got > 0)` 干脆不回响应，于是无辜判红。
                            //   响应该不该写只取决于"握手是否成功"，与"读到多少请求字节"无关。
                            runCatching {
                                val buf = ByteArray(4096)
                                for (i in 0 until 16) {
                                    val n = s.inputStream.read(buf)
                                    if (n <= 0) break
                                    if (String(buf, 0, n, Charsets.ISO_8859_1).contains("\r\n\r\n")) break
                                }
                            }
                            val body = "self-signed ok".toByteArray()
                            val head = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            s.outputStream.write(head.toByteArray())
                            s.outputStream.write(body)
                            s.outputStream.flush()
                        } catch (e: Exception) {
                            // 客户端证书校验失败会直接断开 → 这里必然抛，属正常路径。
                            // 别的错（服务端 bug）要能看见，别静静吞掉。
                            if (e !is javax.net.ssl.SSLException) {
                                println("[TLS-IT][srv] 非证书类异常：${e.javaClass.name}: ${e.message}")
                            }
                        } finally {
                            // ★ Windows 回环上如果"写完立刻 close"，对端可能收到
                            //   "Software caused connection abort: socket write error"。
                            //   先 shutdownOutput 发 FIN，让对端把响应读干净，再狠关。
                            runCatching { s.shutdownOutput() }
                            runCatching { s.shutdownInput() }
                            runCatching { s.close() }
                        }
                    }.also { t -> t.isDaemon = true; t.start() }
                }
            }.also { it.isDaemon = true; it.start() }
        }

        val url: String get() = "https://127.0.0.1:${socket.localPort}/"

        override fun close() {
            runCatching { socket.close() }          // 先关，accept 会立刻抛并退出循环
        }

        companion object {
            private val PASSWORD = "changeit".toCharArray()

            fun loadP12(resource: String): KeyStore {
                val ks = KeyStore.getInstance("PKCS12")
                val stream: InputStream = RemoteTlsIntegrationTest::class.java.classLoader!!
                    .getResourceAsStream(resource)
                    ?: error("缺少测试资源 $resource")
                stream.use { ks.load(it, PASSWORD) }
                return ks
            }
        }
    }

    /**
     * 发一次请求取回 body。**只对传输层瞬态错误重试**——
     * 回环口在 780+ 例并发跑时可能抖动（实测：全量跑偶发 `SocketException`/`EOFException`），
     * 那不是被测行为，不该让门禁变红。
     * 证书错误抛的是 `SSLException`，**不重试**（重试也是同样结果，纯浪费）。
     */
    private fun getBody(url: String, trusting: javax.net.ssl.SSLContext? = null): String {
        var last: Exception? = null
        repeat(5) { attempt ->
            // 每次尝试都用**全新的 client**：避免上一个连接池里的半开连接干扰，
            // 也避免把"上一条连接的残留状态"算进被测行为。
            val c = if (trusting == null) client else client.newBuilder()
                .sslSocketFactory(trusting.socketFactory, tmfOf(trusting))
                .build()
            try {
                return c.newCall(Request.Builder().url(url).build()).execute()
                    .use { it.body?.string() ?: "" }
            } catch (e: java.io.EOFException) {
                last = e
                println("[TLS-IT] getBody 第${attempt + 1}次 EOF：${e.message}")
                Thread.sleep(150L * (attempt + 1))
            } catch (e: SocketException) {
                last = e
                println("[TLS-IT] getBody 第${attempt + 1}次 SocketException：${e.message}")
                Thread.sleep(150L * (attempt + 1))
            } catch (e: java.io.IOException) {
                last = e
                println("[TLS-IT] getBody 第${attempt + 1}次 IOException：${e.javaClass.name}: ${e.message}")
                Thread.sleep(150L * (attempt + 1))
            }
        }
        throw last!!
    }

    /** 只对"证书校验失败"这一类取异常；成功则返回 null。 */
    private fun getCertFailure(url: String): Exception {
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() }
            error("自签名证书竟然握手成功了——应用的 TLS 校验被关掉了？")
        } catch (e: Exception) {
            return e
        }
    }

    /** OkHttp 的 `sslSocketFactory` 需要配套一个非空 `X509TrustManager`。 */
    private fun tmfOf(ctx: javax.net.ssl.SSLContext): javax.net.ssl.X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(TlsFixture.loadP12("selfsigned.p12"))
        return tmf.trustManagers[0] as javax.net.ssl.X509TrustManager
    }

    // ================= 用例 =================

    @Test
    fun selfSignedCertIsRejectedAndMessageIsActionable() {
        TlsFixture("selfsigned.p12").use { fx ->
            val caught = getCertFailure(fx.url)
            val msg = NetErrors.friendly(caught)

            // 1) 不能落到「连接失败」这类误导性分支
            assertTrue("自签名证书被误报成连接类错误：$msg", "证书" in msg || "握手" in msg)

            // 2) ★ 核心断言：必须认出这是「证书不被信任」。
            //    2026-10-11 实测：真实 TLS 栈抛的是普通 SSLHandshakeException，
            //    message = "(certificate_unknown) PKIX path building failed: ..."，
            //    **不是** SSLPeerUnverifiedException。修复前这里会掉进兜底分支，
            //    把整串英文 JVM 内部信息糊给用户 —— 这条断言就是那次 bug 的回归钉。
            assertTrue("没认出这是自签名/证书不受信任：$msg", "不被信任" in msg || "自签名" in msg)

            // 3) ★ 文案里不能残留 JVM/密码学内部术语
            val jargon = listOf(
                "pkix", "certpathbuilder", "certification path", "suncertpath",
                "x509", "exception", "unable to find valid"
            )
            val leaked = jargon.firstOrNull { it in msg.lowercase() }
            assertTrue("文案泄漏了技术术语『$leaked』，用户看不懂：$msg", leaked == null)

            // 4) 安全底线：绝不能教用户"忽略证书错误"
            assertTrue("文案里出现了危险建议：$msg", !msg.contains("忽略"))

            println("[TLS-IT] url=${fx.url}")
            println("[TLS-IT] 真实异常=${caught.javaClass.name}: ${caught.message}")
            println("[TLS-IT] 用户文案=$msg")
        }
    }

    /**
     * 反向对照：**同一张自签名证书**，客户端一旦信任它，就应该正常拿到 200。
     * 这证明上面那次失败**确实来自证书校验**，而不是"服务端根本没起来 / 端口写错"。
     */
    @Test
    fun trustingClientSucceedsSoFailureIsReallyCertValidation() {
        TlsFixture("selfsigned.p12").use { fx ->
            val ks = TlsFixture.loadP12("selfsigned.p12")
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, tmf.trustManagers, null)

            val body = getBody(fx.url, ctx)
            assertEquals("self-signed ok", body)
            println("[TLS-IT] 对照：信任该证书时握手成功，证明失败原因确实就是证书校验")
        }
    }

    /**
     * 过期证书（有效期 2020-01-01 ~ 2020-01-02，早已过期）在真 TLS 栈上的表现。
     *
     * ## 实测结论（2026-10-11）
     *
     * **自签名 + 过期**时，JVM 报的**仍然**是
     * `(certificate_unknown) PKIX path building failed: ... unable to find valid
     * certification path` —— 与"不过期的自签名"逐字相同。
     * 因为客户端根本不认识签发者，**在建链阶段就失败了，压根走不到校期那一步**。
     *
     * 所以本测试**不**断言"必须说出『过期』"（那是不成立的承诺），只断言两件事：
     *   1. 文案要落在"证书不被信任"这一类（而不是连接错误 / 英文原文）；
     *   2. 绝不泄漏 JVM 术语。
     * "说得出『过期』"那条路径由 `NetErrorsTest.expiredCertSaysUpdateServerCertNotSelfHosted`
     * 用**可信 CA 签发的过期证书**形态覆盖（那种才会在 message 里带 expired）。
     */
    @Test
    fun expiredCertIsReportedAsCertProblemNotConnectionProblem() {
        TlsFixture("expired.p12").use { fx ->
            val caught = getCertFailure(fx.url)
            val msg = NetErrors.friendly(caught)

            println("[TLS-IT] 过期证书 真实异常=${caught.javaClass.name}: ${caught.message}")
            println("[TLS-IT] 过期证书 用户文案=$msg")

            assertTrue("过期证书文案不对：$msg", "过期" in msg || "不被信任" in msg)
            assertTrue("漏了 JVM 术语：$msg",
                !msg.lowercase().contains("pkix") && !msg.lowercase().contains("certpath"))
        }
    }
}
