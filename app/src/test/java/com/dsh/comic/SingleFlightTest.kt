package com.dsh.comic

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R24 / v0.13.489：同 key 并发请求合并（SingleFlight）回归。 */
class SingleFlightTest {

    @Test
    fun concurrentSameKeyRunsBlockOnlyOnce() = runBlocking {
        val flight = SingleFlight<String, String>()
        var calls = 0
        coroutineScope {
            val a = async { flight.run("k") { delay(60); calls++; "v" } }
            val b = async { flight.run("k") { delay(60); calls++; "other" } }
            assertEquals("v", a.await().getOrNull())
            assertEquals("v", b.await().getOrNull())
        }
        assertEquals("同 key 并发只应真正执行一次", 1, calls)
    }

    @Test
    fun differentKeysRunIndependently() = runBlocking {
        val flight = SingleFlight<String, String>()
        var calls = 0
        coroutineScope {
            val a = async { flight.run("a") { delay(30); calls++; "A" } }
            val b = async { flight.run("b") { delay(30); calls++; "B" } }
            assertEquals("A", a.await().getOrNull())
            assertEquals("B", b.await().getOrNull())
        }
        assertEquals(2, calls)
    }

    @Test
    fun failureIsSharedAndAfterwardsRetries() = runBlocking {
        val flight = SingleFlight<String, String>()
        var calls = 0
        coroutineScope {
            val a = async { flight.run("k") { delay(40); calls++; error("boom") } }
            val b = async { flight.run("k") { delay(40); calls++; "ok" } }
            assertTrue(a.await().isFailure)
            assertTrue("等待者应收到同一失败结果", b.await().isFailure)
        }
        assertEquals(1, calls)
        val retry = flight.run("k") { calls++; "ok" }
        assertTrue(retry.isSuccess)
        assertEquals("ok", retry.getOrNull())
        assertEquals("失败后必须允许重试", 2, calls)
    }

    @Test
    fun nullValueIsSharedCorrectly() = runBlocking {
        val flight = SingleFlight<String, String?>()
        var calls = 0
        coroutineScope {
            val a = async { flight.run("k") { delay(30); calls++; null } }
            val b = async { flight.run("k") { delay(30); calls++; "x" } }
            assertTrue(a.await().isSuccess)
            assertEquals(null, a.await().getOrNull())
            assertTrue(b.await().isSuccess)
            assertEquals(null, b.await().getOrNull())
        }
        assertEquals(1, calls)
        assertFalse(flight.run("k") { "y" }.isFailure)
    }
}