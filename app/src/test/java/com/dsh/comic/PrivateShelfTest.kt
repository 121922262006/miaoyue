package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateShelfTest {

    @Test
    fun pinValidation_acceptsOnlyFourToTwelveDigits() {
        assertFalse(PrivateShelfLock.validPin("123"))
        assertTrue(PrivateShelfLock.validPin("1234"))
        assertTrue(PrivateShelfLock.validPin("123456789012"))
        assertFalse(PrivateShelfLock.validPin("1234567890123"))
        assertFalse(PrivateShelfLock.validPin("12a4"))
        assertFalse(PrivateShelfLock.validPin(""))
    }

    @Test
    fun pinHash_isSaltedAndDeterministic() {
        val saltA = ByteArray(16) { it.toByte() }
        val saltB = ByteArray(16) { (it + 1).toByte() }
        val a = PrivateShelfLock.derivePinHash("4826", saltA)
        val same = PrivateShelfLock.derivePinHash("4826", saltA)
        val otherPin = PrivateShelfLock.derivePinHash("4827", saltA)
        val otherSalt = PrivateShelfLock.derivePinHash("4826", saltB)
        assertEquals(32, a.size)
        assertTrue(a.contentEquals(same))
        assertFalse(a.contentEquals(otherPin))
        assertFalse(a.contentEquals(otherSalt))
    }

    @Test
    fun privateShelfMarker_survivesCodecEvenWhenItIsTheOnlyMetadata() {
        val source = mapOf("comic-key" to ShelfMeta.Meta(privateBook = true))
        val decoded = ShelfMetaCodec.decode(ShelfMetaCodec.encode(source))
        assertEquals(source, decoded)
    }

    @Test
    fun keyMerge_neverAccidentallyMakesPrivateBookPublic() {
        val from = ShelfMeta.Meta(privateBook = true)
        val to = ShelfMeta.Meta(collection = "热血")
        val merged = ShelfMetaMerge.decide(from, to).merged
        assertTrue(merged?.privateBook == true)
        assertEquals("热血", merged?.collection)
    }

    @Test
    fun merge_bothPrivateStaysPrivate() {
        val merged = ShelfMetaMerge.decide(
            ShelfMeta.Meta(privateBook = true, tags = listOf("甲")),
            ShelfMeta.Meta(privateBook = true, tags = listOf("乙")),
        ).merged
        assertTrue(merged?.privateBook == true)
        assertEquals(listOf("乙", "甲"), merged?.tags)
    }

    @Test
    fun merge_targetPrivateKeptWhenSourcePublic() {
        val merged = ShelfMetaMerge.decide(
            ShelfMeta.Meta(privateBook = false, collection = "公开组"),
            ShelfMeta.Meta(privateBook = true),
        ).merged
        assertTrue(merged?.privateBook == true)
        assertEquals("公开组", merged?.collection)
    }

    @Test
    fun unprivateOnlyEntryIsRemovedByCodec() {
        val map = mapOf("comic-key" to ShelfMeta.Meta(privateBook = false))
        assertEquals(emptyMap<String, ShelfMeta.Meta>(), ShelfMetaCodec.decode(ShelfMetaCodec.encode(map)))
    }
}
