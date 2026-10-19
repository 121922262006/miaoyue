package com.dsh.comic.llm

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * GGUF 模型文件的下载 / 校验 / 存储管理（任务卡 T5）。
 *
 * ## 为什么走 <files>/llm/ 而不是外部存储
 * 模型文件是"程序资产"而非用户文档：卸载即删、别的 App 不需要读。
 * 放内部存储免权限、免 MediaStore，也天然满足「零数据外传」——
 * 文件只在本 App 沙盒里。
 *
 * ## 为什么先写 .part 再 rename
 * 半截的 GGUF 比"没模型"危害大得多：推理层加载会崩或产出乱码译文，
 * 而用户分不清是"模型不行"还是"文件坏了"。.part 阶段文件对 [isDownloaded]
 * 不可见，校验（大小 + 可选 sha256）全过才改名——改名在同一目录内是原子操作，
 * 要么是完整模型、要么不存在。
 */
object LlmModelManager {

    /** 一个候选模型。 */
    data class Model(
        val id: String,        // "qwen2.5-1.5b-q4"；同时用作落盘文件名的一部分
        val name: String,      // 显示名（设置页用）
        val url: String,       // GGUF 直链；空串 = 尚未核实，不显示/不可下载
        val sha256: String,    // 期望哈希（小写 hex）；空串 = 跳过哈希校验
        val approxBytes: Long, // 近似大小（用于下载前的空间提示与下载后的完整性粗校验）
        val minRamMb: Int,     // 建议最低设备内存（弱机提示用，不做硬限制）
    )

    private const val PART_SUFFIX = ".part"

    /** 模型目录：<files>/llm/。 */
    fun dir(ctx: Context): File = File(ctx.filesDir, "llm")

    /** 某个模型的正式落盘文件。id 进文件名（与 EnhanceBackend 的"id 编进路径"同一教训）。 */
    fun file(ctx: Context, m: Model): File = File(dir(ctx), "${m.id}.gguf")

    /**
     * 模型是否已下载就绪：存在且大小与 [Model.approxBytes] 匹配。
     *
     * 为什么是"近似匹配"而不是精确相等：approxBytes 本来就是约数（写死在清单里），
     * 而且没有更权威的期望值（sha256 留空时）。允许 ±10% 的带宽足够识别
     * "下了一半 / 下载页 HTML 存成了文件"这类明显异常；.part 机制已经保证了
     * 不会出现真·半截文件，这里只是最后一道粗防线。
     */
    fun isDownloaded(ctx: Context, m: Model): Boolean {
        val f = file(ctx, m)
        if (!f.exists()) return false
        val len = f.length()
        if (len <= 0) return false
        val slack = maxOf(1L shl 20, m.approxBytes / 10)  // 1MB 或 10%
        return kotlin.math.abs(len - m.approxBytes) <= slack
    }

    /** 删除模型文件。返回是否确认已不存在（本来就没有也算成功）。 */
    fun delete(ctx: Context, m: Model): Boolean {
        val f = file(ctx, m)
        if (!f.exists()) return true
        return f.delete()
    }

    /**
     * 下载模型（支持断点续传）。
     *
     * @param onProgress 已下载字节 / 总字节。续传时从 .part 已有字节起算。
     * @return true = 文件就位且校验通过；false = 失败（网络断、不支持续传且重下又断、
     *         哈希不符……）。**失败时保留 .part**，下次调用自动续传；只有哈希不符
     *         才删 .part——那部分数据已经确定是坏的，留着只会浪费空间。
     */
    suspend fun download(
        ctx: Context,
        m: Model,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        // URL 为空 = 清单里标了「待填」的条目，不该出现在可下载列表里；
        // 防御性拦截，避免把异常当 bug 抛给上层。
        if (m.url.isBlank()) return@withContext false

        val dest = file(ctx, m)
        if (isDownloaded(ctx, m)) return@withContext true

        dir(ctx).mkdirs()
        val part = File(dest.path + PART_SUFFIX)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(m.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }

            // 断点续传：已有 .part 就带 Range 头接着下
            val candidate = part.takeIf { it.exists() && it.length() > 0 }
            if (candidate != null) {
                conn.setRequestProperty("Range", "bytes=${candidate.length()}-")
            }

            // 先显式取响应码再决定怎么写文件，避免半截写入后才失败
            val code = conn.responseCode
            if (code !in 200..299) return@withContext false

            // 服务器返回 206 = 支持续传，从已有偏移接着写；
            // 返回 200 = 无视了 Range（全文），必须清掉旧 part 从头写，
            // 否则新旧数据会拼成一个错乱的文件。
            val resuming = candidate != null && code == 206
            if (candidate != null && !resuming) {
                runCatching { part.delete() }
            }
            val resumeFrom = if (resuming) candidate!!.length() else 0L

            // 总大小：续传时把已有偏移加回去，进度条才是从 0 到 100% 的完整视角
            val reported = conn.contentLengthLong
            val total = when {
                reported > 0 && resuming -> reported + resumeFrom
                reported > 0 -> reported
                else -> -1L
            }
            val totalForProgress = if (total > 0) total else maxOf(resumeFrom, m.approxBytes)

            try {
                conn.inputStream.use { ins ->
                    FileOutputStream(part, resuming).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var got = resumeFrom
                        onProgress(got, totalForProgress)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            onProgress(got, totalForProgress)
                        }
                    }
                }
            } catch (t: Throwable) {
                // 网络/磁盘中途断：保留 .part，下次续传
                return@withContext false
            }

            // ---------- 校验 ----------
            if (m.sha256.isNotBlank()) {
                val actual = sha256Hex(part)
                if (!actual.equals(m.sha256, ignoreCase = true)) {
                    runCatching { part.delete() }  // 哈希不符 = 内容确定是坏的
                    return@withContext false
                }
            }
            // sha256 留空的说明：候选清单里的哈希值尚未人工核实（不能编一个写死——
            // 错的哈希会让下载永远失败）。大小校验已在下面兜底；待拿到官方哈希后
            // 填入 Model.sha256，校验即自动启用。

            // 大小粗校验：与 isDownloaded 同口径。服务器声称的长度和实际写入
            // 严重不符时（被劫持页、网关错误页），在这里拦下。
            val finalLen = part.length()
            val slack = maxOf(1L shl 20, m.approxBytes / 10)
            if (kotlin.math.abs(finalLen - m.approxBytes) > slack) {
                runCatching { part.delete() }
                return@withContext false
            }

            // 校验全过才就位。同目录内 rename 是原子的；极个别文件系统 rename 失败时退化为 copy+delete。
            if (part.renameTo(dest)) return@withContext true
            runCatching {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }.onFailure { return@withContext false }
            return@withContext true
        } catch (t: Throwable) {
            return@withContext false
        } finally {
            conn?.disconnect()
        }
    }

    /** 流式算 sha256（模型上 GB，不能整读进内存）。 */
    private fun sha256Hex(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 硬编码的候选模型清单。
     *
     * 选型原则：Qwen 官方 GGUF 仓库（HuggingFace），日中能力在同体积里可用，
     * Q4_K_M 量化是"质量/体积"的常见折中（弱机 1.5B，强机 3B）。
     *
     * URL 走 **hf-mirror.com**（HF 国内镜像，API 兼容直链）：2026-10-19 真机实测
     * PC 端 10 MB/s 拉满；直连 huggingface.co 在国内网络大多不通，原直链注释保留。
     *
     * sha256 一律留空：官方 README 未给出单文件哈希，本地也没下过这几个 GB 的文件
     * 来自算——宁可暂不校验也不写编造值（错的哈希会让下载永远失败）。
     * 1.5B 的 approxBytes 已实测核对：官方文件 1_117_320_736 字节，一字不差。
     */
    fun bundledModels(): List<Model> = listOf(
        Model(
            id = "qwen2.5-1.5b-q4",
            name = "Qwen2.5 1.5B (Q4) · 弱机",
            url = "https://hf-mirror.com/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            // url = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            sha256 = "",            // 待填：拿到官方/自核哈希后填入即自动启用校验
            approxBytes = 1_117_320_736L,  // 实测 Content-Length（1.04 GiB）
            minRamMb = 4096,
        ),
        Model(
            id = "sakura-1.5b-q4",
            name = "Sakura 1.5B (Q4) · ACGN 专调",
            // 官方仓（SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF）只发 fp16（3.56GB），
            // 没有官方 Q4 —— 这个量化是本地用 llama-quantize 自制的（母版与产物在
            // tools/llm_models/，制作流程见交接文档）。没有可下载直链，url 留空：
            // App 内不提供下载，adb 推入 files/llm/sakura-1.5b-q4.gguf 后在设置页启用。
            // prompt 风格自动切 Sakura 人设（LlmPrompt.STYLE_SAKURA）。
            url = "",
            sha256 = "",
            approxBytes = 1_117_320_704L,  // 自制 Q4_K_M 实测字节数（2026-10-19 WSL 量化产物）
            minRamMb = 4096,
        ),
        Model(
            id = "qwen2.5-3b-q4",
            name = "Qwen2.5 3B (Q4) · 强机",
            url = "https://hf-mirror.com/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            // url = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            sha256 = "",            // 待填
            approxBytes = 2_104_932_768L,  // 实测 Content-Length（1.96 GiB）
            minRamMb = 6144,
        ),
    )
}
