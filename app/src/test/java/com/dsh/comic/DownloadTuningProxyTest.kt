package com.dsh.comic

import com.dsh.comic.source.DownloadBandwidth
import com.dsh.comic.source.DownloadTuning
import com.dsh.comic.source.ProxyConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.net.URI

/**
 * R43 / A-04 + B-01：下载并发/限速纯逻辑与代理配置解析。
 */
class DownloadTuningProxyTest {

    @Test
    fun concurrencyIsClampedOneToTen() {
        assertEquals(1, DownloadTuning.clampConcurrency(0))
        assertEquals(1, DownloadTuning.clampConcurrency(-5))
        assertEquals(3, DownloadTuning.clampConcurrency(3))
        assertEquals(10, DownloadTuning.clampConcurrency(10))
        assertEquals(10, DownloadTuning.clampConcurrency(99))
        assertEquals(3, DownloadTuning.DEFAULT_CONCURRENCY)
    }

    @Test
    fun limitIsClampedToRange() {
        assertEquals(0, DownloadTuning.clampLimitKib(-1))
        assertEquals(0, DownloadTuning.clampLimitKib(0))
        assertEquals(DownloadTuning.MAX_LIMIT_KIB, DownloadTuning.clampLimitKib(999999))
    }

    @Test
    fun parseLimitKibConvertsMibDecimalHalfUp() {
        assertEquals(0, DownloadTuning.parseLimitKib(""))
        assertEquals(0, DownloadTuning.parseLimitKib("  "))
        assertEquals(0, DownloadTuning.parseLimitKib("0"))
        assertEquals(512, DownloadTuning.parseLimitKib("0.5"))
        assertEquals(1024, DownloadTuning.parseLimitKib("1"))
        assertEquals(1264, DownloadTuning.parseLimitKib("1.234"))
        assertEquals(0, DownloadTuning.parseLimitKib("0.0001"))
        assertNull(DownloadTuning.parseLimitKib("abc"))
        assertNull(DownloadTuning.parseLimitKib("-1"))
        assertNull(DownloadTuning.parseLimitKib("101"))
    }

    @Test
    fun formatMibPerSecTrimsTrailingZeros() {
        assertEquals("0", DownloadTuning.formatMibPerSec(0))
        assertEquals("0.5", DownloadTuning.formatMibPerSec(512))
        assertEquals("1", DownloadTuning.formatMibPerSec(1024))
        assertEquals("1.5", DownloadTuning.formatMibPerSec(1536))
        assertEquals("1.25", DownloadTuning.formatMibPerSec(1280))
        assertEquals("0.977", DownloadTuning.formatMibPerSec(1000))
    }

    @Test
    fun roundTripLimitFormatsBack() {
        for (mib in listOf("0.5", "1", "2.25", "10")) {
            val kib = DownloadTuning.parseLimitKib(mib)!!
            assertEquals(kib, DownloadTuning.parseLimitKib(DownloadTuning.formatMibPerSec(kib)))
        }
    }

    @Test
    fun bandwidthScheduleUnlimitedIsNoWait() {
        val (wait, end) = DownloadBandwidth.schedule(10_240, 0, 1_000L, 500L)
        assertEquals(0L, wait)
        assertEquals(1_000L, end)
    }

    @Test
    fun bandwidthSchedulePacesToAggregateLimit() {
        // 100 KiB/s 读 10 KiB → 占 100ms
        val (w1, end1) = DownloadBandwidth.schedule(10_240, 100, 1_000L, 0L)
        assertEquals(100L, w1)
        assertEquals(1_100L, end1)
        // 10ms 后又读 10 KiB：要排到 1_100 之后，等到 1_200
        val (w2, end2) = DownloadBandwidth.schedule(10_240, 100, 1_010L, end1)
        assertEquals(190L, w2)
        assertEquals(1_200L, end2)
        // 空闲足够久后回到零等待
        val (w3, end3) = DownloadBandwidth.schedule(10_240, 100, 5_000L, end2)
        assertEquals(100L, w3)
        assertEquals(5_100L, end3)
    }

    @Test
    fun proxyHostPortParsing() {
        assertEquals("127.0.0.1" to 8080, ProxyConfig.parseHostPort("127.0.0.1:8080"))
        assertEquals("proxy.local" to 3128, ProxyConfig.parseHostPort("http://proxy.local:3128/"))
        assertEquals("host" to 8888, ProxyConfig.parseHostPort("user:pw@host:8888"))
        assertEquals("::1" to 8080, ProxyConfig.parseHostPort("[::1]:8080"))
        assertNull(ProxyConfig.parseHostPort(""))
        assertNull(ProxyConfig.parseHostPort("hostonly"))
        assertNull(ProxyConfig.parseHostPort("host:0"))
        assertNull(ProxyConfig.parseHostPort("host:99999"))
        assertNull(ProxyConfig.parseHostPort(":8080"))
    }

    @Test
    fun proxyModeMapping() {
        assertEquals(ProxyConfig.Mode.HTTP, ProxyConfig.parseMode("http"))
        assertEquals(ProxyConfig.Mode.HTTP, ProxyConfig.parseMode(" HTTP "))
        assertEquals(ProxyConfig.Mode.DIRECT, ProxyConfig.parseMode("direct"))
        assertEquals(ProxyConfig.Mode.DIRECT, ProxyConfig.parseMode(""))
        assertEquals(ProxyConfig.Mode.UNSUPPORTED, ProxyConfig.parseMode("socks5"))
        assertEquals(ProxyConfig.Mode.UNSUPPORTED, ProxyConfig.parseMode("pac"))
    }

    @Test
    fun bypassParsingAndMatching() {
        val list = ProxyConfig.parseBypass(" *.local, .foo.cn\nexample.com ;; ")
        assertEquals(listOf("*.local", ".foo.cn", "example.com"), list)
        assertTrue(ProxyConfig.shouldBypass("printer.local", list))
        assertTrue(ProxyConfig.shouldBypass("a.b.foo.cn", list))
        assertTrue(ProxyConfig.shouldBypass("example.com", list))
        assertTrue(ProxyConfig.shouldBypass("api.example.com", list))
        assertTrue(ProxyConfig.shouldBypass("API.Example.com.", list))
        assertFalse(ProxyConfig.shouldBypass("notexample.com", list))
        assertFalse(ProxyConfig.shouldBypass("example.com.evil.net", list))
        assertTrue(ProxyConfig.shouldBypass("anything.at.all", listOf("*")))
        assertFalse(ProxyConfig.shouldBypass("anything", emptyList()))
    }

    @Test
    fun bypassSelectorRoutesAroundList() {
        val proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("127.0.0.1", 8080))
        val sel = ProxyConfig.BypassProxySelector(proxy, listOf("local.test"))
        assertEquals(listOf(Proxy.NO_PROXY), sel.select(URI("http://printer.local.test/a")))
        assertEquals(listOf(proxy), sel.select(URI("https://remote.example.com/a")))
        assertEquals(listOf(Proxy.NO_PROXY), sel.select(null))
    }

    @Test
    fun keyedLimiterResizeStillReleasesKeys() {
        val limiter = KeyedLimiter(2)
        limiter.setMaxParallel(5)
        runBlocking {
            val out = limiter.withKey("k1") { "ok" }
            assertEquals("ok", out)
        }
        assertEquals(0, limiter.trackedKeys)
    }
}