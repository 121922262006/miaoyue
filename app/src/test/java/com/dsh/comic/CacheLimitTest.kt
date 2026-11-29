package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CacheLimit] 的边界钉子：档位轮转与超限判定。
 *
 * 这两个纯计算是设置页「离线缓存上限」一行的全部决策逻辑，历史上
 * 同类「档位数组」bug（RES_LABELS 少项）出过真问题 —— 少一个测试就多一分侥幸。
 */
class CacheLimitTest {

    @Test
    fun `档位表以 0 开头且严格递增`() {
        assertTrue("第一档必须是 0（不限制）", CacheLimit.STEPS_MB.first() == 0)
        for (i in 1 until CacheLimit.STEPS_MB.size) {
            assertTrue(
                "档位表必须严格递增（$i 处 ${CacheLimit.STEPS_MB[i - 1]} !< ${CacheLimit.STEPS_MB[i]}）",
                CacheLimit.STEPS_MB[i] > CacheLimit.STEPS_MB[i - 1],
            )
        }
    }

    @Test
    fun `nextMb 按表轮转且表尾回到不限制`() {
        val steps = CacheLimit.STEPS_MB
        for (i in steps.indices) {
            val expected = steps[(i + 1) % steps.size]
            assertEquals("STEPS_MB[$i]=${steps[i]} 的下一档", expected, CacheLimit.nextMb(steps[i]))
        }
    }

    @Test
    fun `nextMb 对表外值从第一个非零档起算`() {
        // 手工改过 prefs / 旧版本遗留的不在表里的值：indexOf = -1 → 从 0 档的下一档（512）起
        assertEquals(512, CacheLimit.nextMb(300))
        assertEquals(512, CacheLimit.nextMb(-1))
    }

    @Test
    fun `limitBytes 换算正确`() {
        assertEquals(0L, CacheLimit.limitBytes(0))
        assertEquals(512L * 1024 * 1024, CacheLimit.limitBytes(512))
    }

    @Test
    fun `isOver 不限制时永不超`() {
        assertFalse("上限 0 = 不限制", CacheLimit.isOver(Long.MAX_VALUE, 0))
        assertFalse("负值档位按不限制处理", CacheLimit.isOver(Long.MAX_VALUE, -1))
    }

    @Test
    fun `isOver 恰好等于上限不算超`() {
        val limit = CacheLimit.limitBytes(512)
        assertFalse("恰好等于上限不算超", CacheLimit.isOver(limit, 512))
        assertTrue("超 1 字节就算超", CacheLimit.isOver(limit + 1, 512))
    }
}
