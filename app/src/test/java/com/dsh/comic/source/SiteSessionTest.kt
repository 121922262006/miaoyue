package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R61 / B-04：站点会话模型纯逻辑单测。 */
class SiteSessionTest {

    private fun sess(gen: Long = 1, savedAt: Long = 1000L) = SiteSession(
        sourceId = "src-1",
        token = "tk",
        cookies = mapOf("sid" to "abc", "uid" to "9"),
        userId = "u42",
        savedAt = savedAt,
        generation = gen,
    )

    @Test
    fun hasAuth_detectsAnyCredential() {
        assertTrue(sess().hasAuth())
        assertTrue(SiteSession("s", cookies = mapOf("a" to "b")).hasAuth())
        assertTrue(SiteSession("s", userId = "u").hasAuth())
        assertFalse(SiteSession("s").hasAuth())
    }

    @Test
    fun isExpired_usesTtlAndToleratesZeroSavedAt() {
        assertFalse(sess(savedAt = 1000L).isExpired(now = 1000L + 100, ttlMs = 1000L))
        assertFalse(sess(savedAt = 1000L).isExpired(now = 2000L, ttlMs = 1000L))
        assertTrue(sess(savedAt = 1000L).isExpired(now = 2001L, ttlMs = 1000L))
        assertFalse(sess(savedAt = 0L).isExpired(now = Long.MAX_VALUE / 2))
        assertFalse(sess(savedAt = 1000L).isExpired(now = 999999L, ttlMs = 0L))
    }

    @Test
    fun encodeDecode_roundTrip() {
        val back = SiteSessionCodec.decode(SiteSessionCodec.encode(sess()))
        assertEquals(sess(), back)
    }

    @Test
    fun decode_toleratesGarbageAndMissingSourceId() {
        assertNull(SiteSessionCodec.decode(null))
        assertNull(SiteSessionCodec.decode(""))
        assertNull(SiteSessionCodec.decode("not-json"))
        assertNull(SiteSessionCodec.decode("{\"token\":\"t\"}"))
        assertNull(SiteSessionCodec.decode("[]"))
    }

    @Test
    fun decode_ignoresWrongTypedFields() {
        val s = SiteSessionCodec.decode("{\"sourceId\":\"x\",\"token\":5,\"cookies\":[1],\"savedAt\":\"bad\",\"generation\":2}")
        assertEquals("x", s!!.sourceId)
        assertEquals("", s.token)
        assertTrue(s.cookies.isEmpty())
        assertEquals(0L, s.savedAt)
        assertEquals(2L, s.generation)
    }

    @Test
    fun accept_newerGenerationReplacesAndStaleIsDropped() {
        val cur = sess(gen = 3)
        val newer = sess(gen = 4).copy(token = "new")
        assertEquals(newer, SiteSessionGuard.accept(cur, newer))
        assertNull(SiteSessionGuard.accept(cur, sess(gen = 3)))
        assertNull(SiteSessionGuard.accept(cur, sess(gen = 2)))
    }

    @Test
    fun accept_firstSessionOrOtherSourceAccepted_emptySourceRejected() {
        assertEquals(sess(), SiteSessionGuard.accept(null, sess()))
        val other = sess().copy(sourceId = "src-2", generation = 0)
        assertEquals(other, SiteSessionGuard.accept(sess(gen = 9), other))
        assertNull(SiteSessionGuard.accept(null, sess().copy(sourceId = "  ")))
    }

    @Test
    fun storageKey_prefixedBySourceId() {
        assertEquals("site_session_src-1", SiteSessionGuard.storageKey(" src-1 "))
    }

    @Test
    fun onHttp401_onlyFor401() {
        assertTrue(SiteSessionGuard.onHttp401(401))
        assertFalse(SiteSessionGuard.onHttp401(403))
        assertFalse(SiteSessionGuard.onHttp401(200))
    }

    @Test
    fun redact_neverLeaksTokenOrCookieValues() {
        val out = SiteSessionGuard.redact(sess())
        assertFalse(out.contains("tk"))
        assertFalse(out.contains("abc"))
        assertFalse(out.contains("u42"))
        assertTrue(out.contains("cookies=2"))
        assertEquals("session=none", SiteSessionGuard.redact(null))
    }
}
