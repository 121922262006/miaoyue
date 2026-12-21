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
    fun `动态生成上限按批行数分档且小批保持 320`() {
        assertEquals(320, maxTokensForLines(1))
        assertEquals(320, maxTokensForLines(4))
        assertEquals(512, maxTokensForLines(5))
        assertEquals(512, maxTokensForLines(6))
        assertEquals(768, maxTokensForLines(7))
        assertEquals(768, maxTokensForLines(10))
        assertEquals(768, maxTokensForLines(20))
    }
}