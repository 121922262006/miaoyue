package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
        // 7GB 远离清单里所有模型（最大 8B 约 5.03GB，±10% 到 5.53GB 为止）
        assertTrue(LlmModelManager.matchModelsBySize(7_000_000_000L).isEmpty())
        assertNull(LlmModelManager.matchModel(7_000_000_000L, "whatever.gguf"))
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

    // ---- 下载进度文案（fmtProgress） ----

    @Test
    fun `进度文案含百分比已下与总量和速度`() {
        val got = 450L shl 20
        val total = 1100L shl 20
        val s = LlmModelManager.fmtProgress(got, total, 3.2 * 1024 * 1024)
        assertEquals("40% · 450 / 1100 MB · 3.2 MB/s", s)
    }

    @Test
    fun `总大小未知时不显示百分比`() {
        val s = LlmModelManager.fmtProgress(450L shl 20, -1L)
        assertEquals("450 MB（总大小未知）", s)
    }

    @Test
    fun `速度未知或为零时省略速度段`() {
        val got = 512L shl 20
        val total = 1024L shl 20
        assertEquals("50% · 512 / 1024 MB", LlmModelManager.fmtProgress(got, total, 0.0))
        assertEquals("50% · 512 / 1024 MB", LlmModelManager.fmtProgress(got, total, -1.0))
    }

    @Test
    fun `百分比钳在0到100之间`() {
        // Content-Length 与实际写入偶有出入，不能给用户看 104% 或负数
        val s = LlmModelManager.fmtProgress(1100L shl 20, 1000L shl 20, 0.0)
        assertTrue("超量写入要钳到 100%：$s", s.startsWith("100%"))
        val z = LlmModelManager.fmtProgress(0L, 1000L shl 20, 0.0)
        assertTrue("零字节是 0%：$z", z.startsWith("0%"))
    }

    // ------------------------------------------------ 下载源兜底

    private fun model(url: String) = LlmModelManager.Model(
        id = "test", name = "test", url = url, sha256 = "",
        approxBytes = 1L, minRamMb = 1,
    )

    @Test
    fun `镜像主源兜底到直连`() {
        val url = "https://hf-mirror.com/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/a.gguf"
        val got = LlmModelManager.candidateUrls(model(url))
        assertEquals(2, got.size)
        assertEquals(url, got[0])
        assertEquals("https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/a.gguf", got[1])
    }

    @Test
    fun `直连主源兜底到镜像`() {
        val url = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/b.gguf"
        val got = LlmModelManager.candidateUrls(model(url))
        assertEquals(2, got.size)
        assertEquals("https://hf-mirror.com/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/b.gguf", got[1])
    }

    @Test
    fun `空URL没有候选`() {
        assertTrue(LlmModelManager.candidateUrls(model("")).isEmpty())
        assertTrue(LlmModelManager.candidateUrls(model("   ")).isEmpty())
    }

    @Test
    fun `非HF源只有一个候选不瞎兜底`() {
        val url = "https://example.com/model.gguf"
        assertEquals(listOf(url), LlmModelManager.candidateUrls(model(url)))
    }

    @Test
    fun `两个候选不重复`() {
        val got = LlmModelManager.candidateUrls(
            model("https://hf-mirror.com/a.gguf")
        )
        assertEquals(2, got.size)
        assertNotEquals(got[0], got[1])
    }

    // ------------------------------------------------ Qwen3-1.7B 清单条目

    @Test
    fun `Qwen3 1_7B 在清单里且有下载直链`() {
        val q = LlmModelManager.bundledModels().firstOrNull { it.id == "qwen3-1.7b-q4" }
        assertNotNull("清单里应有 qwen3-1.7b-q4", q)
        assertEquals(1_107_409_472L, q!!.approxBytes)
        assertTrue("要有可下载直链", q.url.startsWith("https://"))
        assertEquals("4GB 内存设备可跑", 4096, q.minRamMb)
    }

    @Test
    fun `可下载模型的 sha256 已填官方 LFS 哈希且是 64 位小写 hex`() {
        // 2026-12-20 经 hf-mirror 抄回 HuggingFace LFS 指针的 oid（同页 size 与 approxBytes 一致）。
        // 之前三个全是空串 → 下载完从不校验内容；填错一个字符会让下载永远失败，所以钉住格式与值。
        val ms = LlmModelManager.bundledModels()
        for (m in ms.filter { it.url.isNotBlank() }) {
            assertTrue(
                "${m.id} 的 sha256 应是 64 位小写 hex：'${m.sha256}'",
                Regex("^[0-9a-f]{64}$").matches(m.sha256),
            )
        }
        // 本地自制量化的 Sakura 没有官方哈希 —— 宁可留空，不能编
        assertEquals("", ms.first { it.id == "sakura-1.5b-q4" }.sha256)
    }

    @Test
    fun `手机端默认推荐 1_5B 且 3B 降为实验档`() {
        // 2026-12-21 评测：1.5B chrF 13.67（手机端第一）；3B 29.7% 整句照抄（两轮复现）
        val ms = LlmModelManager.bundledModels()
        assertEquals("qwen2.5-1.5b-q4", LlmModelManager.DEFAULT_RECOMMENDED_ID)
        assertEquals("推荐模型排在清单第一位", "qwen2.5-1.5b-q4", ms.first().id)
        assertTrue(ms.first().name.contains("推荐"))
        assertTrue("推荐模型不能被标废弃", !ms.first().deprecated)

        val m3 = ms.first { it.id == "qwen2.5-3b-q4" }
        assertTrue("3B 暂停作为主力推荐", m3.deprecated)
        assertTrue("3B 文案明确不推荐", m3.name.contains("不推荐"))
        assertEquals("3B 排到清单末尾", "qwen2.5-3b-q4", ms.last().id)
        assertTrue("其余模型不被标废弃", ms.filter { it.id != "qwen2.5-3b-q4" }.none { it.deprecated })

        // 2026-12-21 v4 评测：Qwen3-4B Q4_K_M chrF 16.59 / 交付 99.7%，作为可选强机档（实验）
        val m4 = ms.first { it.id == "qwen3-4b-q4" }
        assertTrue("4B 排在第一推荐 1.5B 之后、3B 之前", ms.indexOf(m4) in 1 until ms.indexOfFirst { it.id == "qwen2.5-3b-q4" })
        assertTrue("4B 需要 8GB 内存门槛", m4.minRamMb >= 8192)
        assertTrue("4B 下载前必须提示真机未验证", m4.warning.contains("未"))
        assertTrue("4B 必须有可校验哈希", m4.sha256.length == 64)
        assertTrue("4B 不抢默认推荐", !m4.deprecated && m4.id != LlmModelManager.DEFAULT_RECOMMENDED_ID)
        assertTrue("4B 走大模型 10 行批（离线对照坏行 2 vs 22）", m4.largeBatch)
        // 1.7B 用 warning 提示弱于 1.5B，而不是套用 3B 的照抄警示
        val m17 = ms.first { it.id == "qwen3-1.7b-q4" }
        assertTrue("1.7B 有弱于 1.5B 的提示", m17.warning.contains("1.5B"))
        assertTrue("1.7B 不套用 3B deprecated 文案", !m17.deprecated)
    }

    @Test
    fun `Qwen3 导入时靠文件名与 1_5B 消歧`() {
        // 1.107GB 与 1.5B 的 1.117GB 只差 ~10MB，在大小容差内 → 必须靠文件名
        val cands = LlmModelManager.matchModelsBySize(1_107_409_472L)
        assertTrue("应与 1.5B 同处候选", cands.size >= 2)
        assertEquals(
            "qwen3-1.7b-q4",
            LlmModelManager.matchModel(1_107_409_472L, "Qwen3-1.7B-Q4_K_M.gguf")?.id,
        )
        assertEquals(
            "qwen2.5-1.5b-q4",
            LlmModelManager.matchModel(1_117_320_736L, "qwen2.5-1.5b-instruct-q4_k_m.gguf")?.id,
        )
    }

    // ------------------------------------------------ 旗舰档（16GB 实验，2026-12-21）

    @Test
    fun `旗舰档 7B 与 8B 排在 4B 之后且不抢默认推荐`() {
        val ms = LlmModelManager.bundledModels()
        val i15 = ms.indexOfFirst { it.id == "qwen2.5-1.5b-q4" }
        val i4 = ms.indexOfFirst { it.id == "qwen3-4b-q4" }
        val i3 = ms.indexOfFirst { it.id == "qwen2.5-3b-q4" }
        val sakura7 = ms.first { it.id == "sakura-7b-iq4xs" }
        val qwen8 = ms.first { it.id == "qwen3-8b-q4" }
        assertEquals("默认推荐仍是 1.5B", "qwen2.5-1.5b-q4", ms.first().id)
        assertTrue("1.5B 在 4B 之前", i15 < i4)
        for (m in listOf(sakura7, qwen8)) {
            assertTrue("${m.id} 排在 4B 之后", ms.indexOf(m) > i4)
            assertTrue("${m.id} 排在废弃 3B 之前", ms.indexOf(m) < i3)
            assertTrue("${m.id} 不标废弃", !m.deprecated)
            assertTrue("${m.id} 不抢默认推荐", m.id != LlmModelManager.DEFAULT_RECOMMENDED_ID)
            assertEquals("${m.id} 是 16GB 档门槛", 12288, m.minRamMb)
            assertTrue("${m.id} 名称标明旗舰档与未真机验证", m.name.contains("旗舰档") && m.name.contains("未真机验证"))
            assertTrue("${m.id} 警示写明未真机验证", m.warning.contains("未") && m.warning.contains("16GB"))
            assertTrue("${m.id} 警示保留默认推荐口径", m.warning.contains("默认推荐仍是") && m.warning.contains("1.5B") && m.warning.contains("4B"))
            assertTrue("${m.id} 有 64 位小写 sha256", Regex("^[0-9a-f]{64}$").matches(m.sha256))
            assertTrue("${m.id} 走 hf-mirror 直链", m.url.startsWith("https://hf-mirror.com/"))
            assertTrue("${m.id} 启用大模型批大小/线程放宽", m.largeBatch)
        }
        // 其余模型（1.5B/1.7B/3B/MiniCPM 等）保持小批/小线程原行为
        val largeIds = setOf("qwen3-4b-q4", "sakura-7b-iq4xs", "qwen3-8b-q4")
        for (m in ms.filter { it.id !in largeIds }) {
            assertTrue("${m.id} 不启用大模型批大小/线程放宽", !m.largeBatch)
        }
        // 与评测机实测 blob 对齐的字节数/哈希（HF LFS oid 与本地 Get-FileHash 一致）
        assertEquals(4_250_298_208L, sakura7.approxBytes)
        assertEquals("30e82ca13bc1e321f4f7b77459d533d483d46200522dc5c31eef9d2f2a6335d6", sakura7.sha256)
        // 8B 上架为 Qwen 官方 Q4_K_M（评测机 Ollama blob 为 5_225_374_496 B，公开仓库无同文件）
        assertEquals(5_027_783_488L, qwen8.approxBytes)
        assertEquals("d98cdcbd03e17ce47681435b5150e34c1417f50b5c0019dd560e4882c5745785", qwen8.sha256)
    }

    // ---------- v0.13.459：模型存储占用汇总 + 下载进度快照 ----------

    private fun fakeModel(id: String) =
        LlmModelManager.Model(id, "模型 $id", "https://example.invalid/$id", "", 1_000_000_000L, 4096)

    @Test
    fun `没有已下载模型时汇总提示不占空间`() {
        val usage = LlmModelManager.storageUsageOf(listOf(fakeModel("a"))) { 0L to 0L }
        val text = LlmModelManager.fmtStorageSummary(usage)
        assertTrue(text.contains("尚未下载模型"))
        assertTrue(text.contains("不占存储空间"))
        assertTrue("仍要提示可以清理", text.contains("释放空间"))
        assertEquals(0L, usage.downloadedBytes)
    }

    @Test
    fun `已下载模型按实际字节合计并走十进制 GB`() {
        val m1 = fakeModel("a")
        val m2 = fakeModel("b")
        val usage = LlmModelManager.storageUsageOf(listOf(m1, m2)) { m ->
            if (m.id == "a") 1_117_320_736L to 0L else 2_503_000_000L to 0L
        }
        assertEquals(2, usage.downloaded.size)
        assertEquals(3_620_320_736L, usage.downloadedBytes)
        val text = LlmModelManager.fmtStorageSummary(usage)
        assertTrue("个数与合计体积：$text", text.contains("已下载 2 个模型 · 共 3.6 GB"))
        assertTrue(text.contains("删除释放空间"))
        assertTrue("没有 .part 时不提未完成下载", !text.contains("未完成下载"))
    }

    @Test
    fun `未完成的 part 单独列出并计入可清理提示`() {
        val done = fakeModel("done")
        val half = fakeModel("half")
        val usage = LlmModelManager.storageUsageOf(listOf(done, half)) { m ->
            if (m.id == "done") 1_117_320_736L to 0L else 0L to 250L * 1024 * 1024
        }
        assertEquals(1, usage.downloaded.size)
        assertEquals(1, usage.partial.size)
        assertEquals("part 不计入已下载合计", 1_117_320_736L, usage.downloadedBytes)
        assertEquals(250L * 1024 * 1024, usage.partialBytes)
        val text = LlmModelManager.fmtStorageSummary(usage)
        assertTrue(text.contains("已下载 1 个模型 · 共 1.1 GB"))
        assertTrue(text.contains("另有 1 个未完成下载占 250 MB"))
        assertTrue(text.contains("删除释放空间"))
    }

    @Test
    fun `只有未完成 part 时也提示占用与清理`() {
        val usage = LlmModelManager.storageUsageOf(listOf(fakeModel("half"))) { 0L to 10L * 1024 * 1024 }
        val text = LlmModelManager.fmtStorageSummary(usage)
        assertTrue(text.contains("另有 1 个未完成下载占 10 MB"))
        assertTrue(!text.contains("已下载 "))
        assertTrue(text.contains("释放空间"))
    }

    @Test
    fun `下载进度快照可更新可清除`() {
        assertNull(LlmModelManager.activeDownloadState())
        LlmModelManager.updateDownloadState(LlmModelManager.DownloadState("qwen2.5-1.5b-q4", 100, 1000, 2048.0))
        val d = LlmModelManager.activeDownloadState()
        assertNotNull(d)
        assertEquals("qwen2.5-1.5b-q4", d!!.modelId)
        assertEquals(100L, d.got)
        assertEquals(1000L, d.total)
        assertEquals(2048.0, d.speedBps, 0.001)
        LlmModelManager.updateDownloadState(null)
        assertNull("结束后必须清空，别让设置行卡在「正在下载」", LlmModelManager.activeDownloadState())
    }
}
