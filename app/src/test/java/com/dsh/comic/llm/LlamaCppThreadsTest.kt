package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Test

/** 推理线程策略：小模型维持 v0.13.448 行为，旗舰档大模型放宽上限到 6 线程。 */
class LlamaCppThreadsTest {

    @Test
    fun `小模型线程数维持 2 到 4`() {
        assertEquals(2, threadsForModel(1, largeModel = false))
        assertEquals(2, threadsForModel(2, largeModel = false))
        assertEquals(4, threadsForModel(4, largeModel = false))
        assertEquals(4, threadsForModel(8, largeModel = false))
        assertEquals(4, threadsForModel(16, largeModel = false))
    }

    @Test
    fun `大模型线程数放宽到 2 到 6`() {
        assertEquals(2, threadsForModel(1, largeModel = true))
        assertEquals(2, threadsForModel(2, largeModel = true))
        assertEquals(4, threadsForModel(4, largeModel = true))
        assertEquals(6, threadsForModel(8, largeModel = true))
        assertEquals(6, threadsForModel(16, largeModel = true))
    }
}