package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    /** v0.13.465：native load 幂等（已加载不会换模型），换模型前必须先 free 旧句柄。 */
    @Test
    fun `已加载别的模型时加载前必须先释放`() {
        assertTrue(shouldFreeBeforeLoad(ready = true, loadedId = "qwen2.5-1.5b-q4", targetId = "qwen3-4b-q4"))
        assertTrue(shouldFreeBeforeLoad(ready = false, loadedId = "qwen2.5-1.5b-q4", targetId = "qwen3-4b-q4"))
        assertFalse(
            "就是同一个模型不需要释放",
            shouldFreeBeforeLoad(ready = true, loadedId = "qwen2.5-1.5b-q4", targetId = "qwen2.5-1.5b-q4"),
        )
        assertFalse("没加载过不需要释放", shouldFreeBeforeLoad(ready = false, loadedId = null, targetId = "qwen2.5-1.5b-q4"))
    }
}