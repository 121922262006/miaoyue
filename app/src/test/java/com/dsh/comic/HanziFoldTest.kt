package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HanziFoldTest {

    @Test
    fun `繁体折叠为简体`() {
        assertEquals("龙珠", HanziFold.fold("龍珠"))
        assertEquals("咒术回战", HanziFold.fold("咒術迴戰"))
        assertEquals("战记", HanziFold.fold("戰記"))
    }

    @Test
    fun `简体原样返回`() {
        assertEquals("龙珠", HanziFold.fold("龙珠"))
        assertEquals("", HanziFold.fold(""))
    }

    @Test
    fun `折叠幂等`() {
        val once = HanziFold.fold("龍珠戰記")
        assertEquals(once, HanziFold.fold(once))
    }

    @Test
    fun `书架搜索繁简互通`() {
        assertTrue("繁体 haystack 能被简体查询命中", ShelfSearch.match("龍珠", "龙珠"))
        assertTrue("简体 haystack 能被繁体查询命中", ShelfSearch.match("龙珠", "龍珠"))
    }
}
