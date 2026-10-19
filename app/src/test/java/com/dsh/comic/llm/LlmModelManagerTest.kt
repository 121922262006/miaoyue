package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导入本地 gguf 的模型识别逻辑（2026-10-20）。
 *
 * ★ 为什么这块要单独钉住：
 *   清单里只有 URL 下载这条路，而 Sakura-1.5B Q4 是本地自制量化、没有直链，
 *   原本只能 `adb push` 进 `files/llm/`。加了「从文件导入」之后，
 *   必须靠**文件大小 + 文件名**判断用户选的是哪个模型 —— 判错的后果是把
 *   Sakura 写进 `qwen2.5-1.5b-q4.gguf`，加载后译文质量莫名变差，极难排查。
 *
 *   坑：Qwen2.5-1.5B 官方 Q4 是 1_117_320_736 字节，Sakura 自制 Q4 是
 *   1_117_320_704 —— **只差 32 字节**，纯按大小匹配必然撞车。
 */
class LlmModelManagerTest {

    /** 真机实测的 Sakura Q4 字节数（不是估算值）。 */
    private val sakuraQ4 = 1_117_320_704L

    /** Qwen2.5-1.5B-Instruct 官方 Q4_K_M 的字节数。 */
    private val qwen15Q4 = 1_117_320_736L

    @Test
    fun `1_5B 的两份 Q4 大小几乎相同，靠文件名消歧`() {
        // 这两个大小只差 32 字节，都在容差内 → 候选有两个
        val cands = LlmModelManager.matchModelsBySize(sakuraQ4)
        assertTrue("1.5B 应该匹配到多个候选", cands.size >= 2)

        assertEquals(
            "sakura-1.5b-q4",
            LlmModelManager.matchModel(sakuraQ4, "sakura-1.5b-q4_k_m.gguf")?.id,
        )
        assertEquals(
            "qwen2.5-1.5b-q4",
            LlmModelManager.matchModel(qwen15Q4, "qwen2.5-1.5b-instruct-q4_k_m.gguf")?.id,
        )
    }

    @Test
    fun `文件名没有线索时不猜`() {
        // 候选有多个、文件名又是 model.gguf 这种 → 宁可让用户改名，也不能瞎选
        assertNull(LlmModelManager.matchModel(sakuraQ4, "model.gguf"))
        assertNull(LlmModelManager.matchModel(sakuraQ4, null))
        assertNull(LlmModelManager.matchModel(sakuraQ4, ""))
    }

    @Test
    fun `大小唯一命中时不需要文件名`() {
        // 3B 的 Q4 是 2_104_932_768 字节，跟 1.5B 差得远，候选只有一个
        val m = LlmModelManager.matchModel(2_104_932_768L, null)
        assertNotNull(m)
        assertEquals("qwen2.5-3b-q4", m!!.id)
    }

    @Test
    fun `明显对不上的大小返回空`() {
        assertTrue(LlmModelManager.matchModelsBySize(5_000_000_000L).isEmpty())
        assertNull(LlmModelManager.matchModel(5_000_000_000L, "whatever.gguf"))
        assertTrue("1KB 不是模型", LlmModelManager.matchModelsBySize(1024L).isEmpty())
    }

    @Test
    fun `零和负数不匹配任何模型`() {
        assertTrue(LlmModelManager.matchModelsBySize(0L).isEmpty())
        assertTrue(LlmModelManager.matchModelsBySize(-1L).isEmpty())
        assertNull(LlmModelManager.matchModel(0L, "x.gguf"))
    }

    @Test
    fun `大小格式化按量级选单位`() {
        assertEquals("1.00 GB", LlmModelManager.fmtBytes(1L shl 30))
        assertEquals("512 MB", LlmModelManager.fmtBytes(512L shl 20))
        assertEquals("100 KB", LlmModelManager.fmtBytes(100L * 1024))
    }
}
