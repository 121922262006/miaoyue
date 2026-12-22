package com.dsh.comic.llm

import android.content.Context
import android.net.Uri
import com.dsh.comic.Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs

/**
 * GGUF 模型文件的下载 / 校验 / 存储管理。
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
        /**
         * true = 评测已证伪、暂停作为主力推荐（仍允许下载试玩，但界面要明确警示）。
         * 2026-12-21 评测：qwen2.5-3b-q4 在 App 同款 prompt 下 29.7% 整句照抄（两轮复现），
         * 质量低于 1.5B，不能再挂「强机档」名义误导用户。
         */
        val deprecated: Boolean = false,
        /** 下载前提示的补充警示（如：实验模型尚未真机验证）；空串 = 不显示。 */
        val warning: String = "",
        /**
         * true = 大模型批次（4B 强机档 / 7B / 8B 旗舰档）：允许把本地小批上限从 4 行放宽到
         * [LlmBatchPlan.LARGE_MODEL_MAX_LINES]（10 行整页），并放宽推理线程上限。
         * 小模型（1.5B/1.7B/3B/MiniCPM）保持 false，行为与 v0.13.448 完全一致。
         */
        val largeBatch: Boolean = false,
    )

    private const val PART_SUFFIX = ".part"

    /**
     * 手机端默认推荐模型（2026-12-21 评测：chrF 13.67，手机端第一，无空输出、速度最快）。
     * 注意：默认值仍是「不启用本地模型」，这里只是推荐口径的单一来源，不在用户未选择时自动加载。
     */
    const val DEFAULT_RECOMMENDED_ID = "qwen2.5-1.5b-q4"

    /**
     * 面向用户的模型体积文案（十进制 GB，1 GB = 10^9 B；v0.13.458）。
     *
     * 之前设置页按 GiB 算（1.5B 显示「约 1.0 GB」），与下载页/首启引导口径不统一；
     * 统一改为十进制后 1.5B = 约 1.1 GB、4B = 约 2.5 GB、7B = 约 4.3 GB、8B = 约 5.0 GB，
     * 与文件大小和用户直觉一致。所有界面都走这里，别再各自写除法。
     */
    fun fmtGigabytes(bytes: Long): String =
        "%.1f GB".format(Locale.US, bytes / 1_000_000_000.0)

    /** 模型目录：<files>/llm/。 */
    fun dir(ctx: Context): File = File(ctx.filesDir, "llm")

    /** 某个模型的正式落盘文件。id 进文件名（与 EnhanceBackend 的"id 编进路径"同一教训）。 */
    fun file(ctx: Context, m: Model): File = File(dir(ctx), "${m.id}.gguf")

    /**
     * 模型是否已下载就绪：存在、大小与 [Model.approxBytes] 匹配、**且文件头是 GGUF**。
     *
     * 为什么是"近似匹配"而不是精确相等：approxBytes 本来就是约数（写死在清单里），
     * 而且没有更权威的期望值（sha256 留空时）。允许 ±10% 的带宽足够识别
     * "下了一半 / 下载页 HTML 存成了文件"这类明显异常；.part 机制已经保证了
     * 不会出现真·半截文件，这里只是最后一道粗防线。
     *
     * 加文件头校验：只比大小的话，「大小对得上但根本不是模型」的文件
     * 会被当成"已下载"。设置页于是显示"已下载，点按启用"，用户点下去加载失败，
     * 提示「文件已保留」—— 文件永远留在那里，每次点都失败，而用户没有任何
     * 补救入口（唯一的删模型按钮在同一个菜单里，但他不知道要删）。
     * 判成"未下载"反而能自愈：重新下载会覆盖坏文件。
     *
     * 误杀风险：真 GGUF 的前 4 字节就是 ASCII `GGUF`，几乎不可能被判错；
     * 万一判错，代价是要求用户重下一份能用的文件，而不是拿坏文件跑推理。
     */
    fun isDownloaded(ctx: Context, m: Model): Boolean {
        val f = file(ctx, m)
        if (!f.exists()) return false
        val len = f.length()
        if (len <= 0) return false
        val slack = maxOf(1L shl 20, m.approxBytes / 10)  // 1MB 或 10%
        if (kotlin.math.abs(len - m.approxBytes) > slack) return false
        return GgufCheck.check(f).isOk
    }

    /**
     * 校验一个候选模型文件是否**完整可用**（v0.13.465）：大小在 [Model.approxBytes] 容差内、
     * 文件头是 GGUF、填了 [Model.sha256] 时哈希一致。
     *
     * 与 [isDownloaded] 的分工：`isDownloaded` 是设置页每行都要问的廉价判定（只看大小 + 头）；
     * 本函数多算一遍 sha256（GB 级几秒），只用在「下载落盘」「完整 `.part` 直接就位」这种一次性场合。
     */
    internal fun verifyModelFile(f: File, m: Model): Boolean {
        if (!f.isFile) return false
        val len = f.length()
        if (len <= 0) return false
        val slack = maxOf(1L shl 20, m.approxBytes / 10)
        if (abs(len - m.approxBytes) > slack) return false
        if (m.sha256.isNotBlank()) {
            val actual = runCatching { sha256Hex(f) }.getOrNull() ?: return false
            if (!actual.equals(m.sha256, ignoreCase = true)) return false
        }
        return GgufCheck.check(f).isOk
    }

    /** `.part` → 正式文件：优先同目录 rename（原子），失败退化为 copy + delete。 */
    private fun promote(part: File, dest: File): Boolean {
        if (part.renameTo(dest)) return true
        return runCatching {
            part.copyTo(dest, overwrite = true)
            part.delete()
            true
        }.getOrDefault(false)
    }

    /** 导入结果。 */
    sealed interface ImportResult {
        data class Ok(val model: Model) : ImportResult
        data class Failed(val reason: String) : ImportResult
    }

    /**
     * 从用户选中的文件导入模型（SAF 的 `content://` uri）。
     *
     * ## 为什么需要这个入口
     * 清单里的模型原先只有"URL 下载"一条路。而 Sakura-1.5B Q4 是**本地用
     * llama-quantize 自制的**（官方只发 fp16），没有可下载直链（`url` 留空），
     * 原本只能靠 `adb push` 进 `files/llm/`。一旦设备上没有 adb
     * （鸿蒙的 Android 兼容层、或者普通用户根本不会用 adb），这个模型就等于不存在。
     *
     * ## 匹配策略：按**文件大小**反查清单
     * 不按文件名匹配 —— 用户下载下来的名字千奇百怪（`sakura-1.5b-q4_k_m.gguf`、
     * `模型(1).gguf`、浏览器自动改名的副本…），按名字匹配必然错。
     * 大小用与 [isDownloaded] 同一口径（±10%），零交互、不会导到错的模型位。
     *
     * ## 写入用 .part + rename
     * 1 GB 级别的复制中途被杀（切后台、锁屏、空间不足）不能留下半截文件冒充
     * "已下载"——那会让推理层加载崩溃或产出乱码，而用户分不清是模型不行还是文件坏了。
     *
     * @param onProgress (已复制字节, 总字节)
     */
    suspend fun importFrom(
        ctx: Context,
        uri: Uri,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): ImportResult = withContext(Dispatchers.IO) {
        val resolver = ctx.contentResolver
        val total = runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull() ?: -1L
        if (total <= 0) return@withContext ImportResult.Failed("读不到文件大小，换个文件试试")

        // 文件名用来消歧（1.5B 的两份 Q4 只差 32 字节，光看大小分不开）
        val fileName = runCatching {
            resolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            }
        }.getOrNull()

        val model = matchModel(total, fileName)
            ?: return@withContext ImportResult.Failed(
                "认不出这是哪个模型。\n\n" +
                    "文件大小：${fmtBytes(total)}\n" +
                    "文件名：${fileName ?: "未知"}\n\n" +
                    "清单里的模型：\n" +
                    bundledModels().joinToString("\n") { "· ${it.id}  ${fmtBytes(it.approxBytes)}" } +
                    "\n\n把文件名改成含模型名的（如 sakura-1.5b-q4_k_m.gguf）再试。"
            )

        val target = file(ctx, model)
        val tmp = File(target.parentFile, "${target.name}.part")
        try {
            tmp.parentFile?.mkdirs()
            resolver.openInputStream(uri)?.use { ins ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(1 shl 16)
                    var done = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            } ?: return@withContext ImportResult.Failed("打不开这个文件")
            // 文件头校验：SAF 里选错文件是常态（整个 zip、别的模型的 fp16 母版、
            // 下载了一半的文件）。大小校验能挡掉大部分，但"大小刚好落在 ±10%"的
            // 错文件会一路进到推理层，报一个和真因无关的 native 错误。
            val header = GgufCheck.check(tmp)
            if (!header.isOk) {
                tmp.delete()
                return@withContext ImportResult.Failed("${header.reason()}\n\n请选择 .gguf 模型文件。")
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            return@withContext ImportResult.Failed(t.message ?: "复制失败")
        }
        if (!isDownloaded(ctx, model)) {
            return@withContext ImportResult.Failed("复制后校验不通过（文件大小与清单里的 ${fmtBytes(model.approxBytes)} 不符）")
        }
        ImportResult.Ok(model)
    }

    /** 人类可读的大小，用于提示文案。 */
    fun fmtBytes(b: Long): String = when {
        b >= 1L shl 30 -> "%.2f GB".format(b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> "%.0f MB".format(b / (1L shl 20).toDouble())
        else -> "${b / 1024} KB"
    }

    /**
     * 按文件大小列出候选模型（导入本地 gguf 用）。
     *
     * 口径与 [isDownloaded] 一致（1MB 或 10% 取大者）：
     * 同一个容差既用于"下载完没有"，也用于"这是哪个模型"，两处不会打架。
     * 返回**列表**而不是单个：Qwen2.5-1.5B 官方 Q4 是 1_117_320_736 字节，
     * Sakura 自制 Q4 是 1_117_320_704 —— 只差 32 字节，按大小根本分不开，
     * 必须交给 [matchModel] 用文件名消歧。
     */
    internal fun matchModelsBySize(total: Long, models: List<Model> = bundledModels()): List<Model> {
        if (total <= 0) return emptyList()
        val slack = maxOf(1L shl 20, total / 10)
        return models.filter { abs(total - it.approxBytes) <= slack }
    }

    /**
     * 综合「大小 + 文件名」判断用户导入的是哪个模型。
     *
     * 为什么要文件名：1.5B 的两份 Q4 只差 32 字节（见 [matchModelsBySize]），
     * 纯按大小会匹配到列表里排在前面的那个 —— 用户明明选的是 Sakura，
     * 却被写进 `qwen2.5-1.5b-q4.gguf`，加载后质量莫名变差，极难排查。
     *
     * 消歧规则：文件名里含模型的 id 前缀（`sakura-1.5b` / `qwen2.5-1.5b` / `qwen2.5-3b`）。
     * 消不了歧就返回 null —— **宁可让用户改名重选，也不猜**。
     */
    internal fun matchModel(
        total: Long,
        fileName: String?,
        models: List<Model> = bundledModels(),
    ): Model? {
        val cands = matchModelsBySize(total, models)
        if (cands.isEmpty()) return null
        if (cands.size == 1) return cands[0]
        val n = fileName?.lowercase().orEmpty()
        if (n.isBlank()) return null
        return cands.firstOrNull { m ->
            // id 形如 "sakura-1.5b-q4"，取 "-q" 之前的部分当关键词
            val key = m.id.substringBefore("-q").lowercase()
            n.contains(key) || n.contains(m.id.lowercase())
        }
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
     * 哈希不符……）。**失败时保留 .part**，下次调用自动续传；只有哈希不符
     * 才删 .part——那部分数据已经确定是坏的，留着只会浪费空间。
     */
    /**
     * 下载结果。
     *
     * 由 `Boolean` 改成带原因的密封类：原来失败只有一个 `false`，
     * 设置页只能笼统说「下载失败（已保留进度，重试自动续传）」。可是**哈希/大小
     * 校验失败的分支恰恰会把 `.part` 删掉** —— 提示说"已保留进度"，实际进度已经没了，
     * 用户重试从 0 开始，还以为是自己网络的问题。失败原因必须能传出来。
     */
    sealed interface DownloadResult {
        data object Ok : DownloadResult

        /**
         * @param reason 给用户看的一句话
         * @param keptPartial 是否保留了 `.part`（决定提示里能不能说"重试可续传"）
         */
        data class Failed(val reason: String, val keptPartial: Boolean) : DownloadResult
    }

    /**
     * 当前正在跑的下载连接（同一时刻只允许一个下载对话框）。
     *
     * 取消下载时协程 `cancel()` 只是把 Job 标成已取消，阻塞在 `ins.read()` 里的
     * IO 线程要等到下一个块到达（或 30s readTimeout）才会醒来 —— 用户会觉得
     * 「取消没反应」。所以取消时顺手 `disconnect()` 把连接掐掉，read 立刻抛异常退出。
     */
    @Volatile
    private var activeConn: HttpURLConnection? = null

    /** 断开当前下载连接（配合协程取消用，见 [activeConn]）。没有下载在跑时是空操作。 */
    fun cancelActiveDownload() {
        runCatching { activeConn?.disconnect() }
    }

    /** 进程级下载进度快照（v0.13.459）：设置页那一行与模型列表都能据此显示「正在下载」。 */
    data class DownloadState(
        val modelId: String,
        val got: Long,
        val total: Long,
        val speedBps: Double = 0.0,
    )

    @Volatile
    private var activeDownload: DownloadState? = null

    /** 当前是否有下载在跑；没有返回 null。 */
    fun activeDownloadState(): DownloadState? = activeDownload

    /** 下载进度回调每 ~100ms 更新一次（见 Pages.startLlmDownload）；结束时传 null 清除。 */
    fun updateDownloadState(state: DownloadState?) {
        activeDownload = state
    }

    /**
     * 存储占用汇总（v0.13.459）：设置页模型管理里告诉用户现在占了多少、能不能清。
     *
     * 已下载按实际文件字节算（不是清单里的 approxBytes）；未完成的 `.part` 单独列出来并
     * 提示「可清理」，避免用户以为取消下载就一点没占。
     */
    data class StorageEntry(
        val model: Model,
        val downloadedBytes: Long,
        val partialBytes: Long,
    )

    data class StorageUsage(val entries: List<StorageEntry>) {
        val downloaded: List<StorageEntry> get() = entries.filter { it.downloadedBytes > 0 }
        val partial: List<StorageEntry> get() = entries.filter { it.downloadedBytes <= 0 && it.partialBytes > 0 }
        val downloadedBytes: Long get() = downloaded.sumOf { it.downloadedBytes }
        val partialBytes: Long get() = partial.sumOf { it.partialBytes }
    }

    /** 纯函数版汇总：给定每个模型「已下载字节 / .part 字节」即可计算，便于单测。 */
    internal fun storageUsageOf(models: List<Model>, sizeOf: (Model) -> Pair<Long, Long>): StorageUsage =
        StorageUsage(models.map { m ->
            val (downloaded, partial) = sizeOf(m)
            StorageEntry(m, downloaded.coerceAtLeast(0), partial.coerceAtLeast(0))
        })

    /** 实际磁盘占用（按 files/llm 下的正式文件与 .part 统计）。 */
    fun storageUsage(ctx: Context, models: List<Model> = bundledModels()): StorageUsage =
        storageUsageOf(models) { m ->
            if (isDownloaded(ctx, m)) file(ctx, m).length() to 0L
            else 0L to partBytes(ctx, m)
        }

    /**
     * 存储占用汇总文案（纯函数）。
     *
     * 例：`已下载 1 个模型 · 共 1.1 GB（可在列表里点已下载模型删除释放空间）`；
     * 有未完成下载时追加 `；另有 1 个未完成下载占 240 MB`。体积与设置页其余位置统一走
     * 十进制 GB（[fmtGigabytes]），`.part` 继续用 [fmtBytes]。
     */
    fun fmtStorageSummary(u: StorageUsage): String {
        val d = u.downloaded
        val p = u.partial
        if (d.isEmpty() && p.isEmpty()) return "尚未下载模型，不占存储空间（下载后可在列表里删除释放空间）"
        val parts = ArrayList<String>(2)
        if (d.isNotEmpty()) parts += "已下载 ${d.size} 个模型 · 共 ${fmtGigabytes(u.downloadedBytes)}"
        if (p.isNotEmpty()) parts += "另有 ${p.size} 个未完成下载占 ${fmtBytes(u.partialBytes)}"
        return parts.joinToString("；") + "（可在列表里点已下载模型删除释放空间）"
    }

    /** 已下载但还没校验完成的 `.part` 字节数（0 = 没有）。取消 / 失败后给用户看「已保留多少」。 */
    fun partBytes(ctx: Context, m: Model): Long {
        val part = File(file(ctx, m).path + PART_SUFFIX)
        return if (part.exists()) part.length() else 0L
    }

    /**
     * 下载进度的展示文案（纯函数，单测覆盖）。
     *
     * 例：`42% · 450 / 1100 MB · 3.2 MB/s`；
     * 总大小未知时 `450 MB（总大小未知）`；速度未知（≤0）时省略速度段。
     * 百分比钳在 0..100：Content-Length 与实际写入偶尔有出入，不能给用户看 104%。
     */
    fun fmtProgress(got: Long, total: Long, bytesPerSec: Double = 0.0): String {
        val mb = 1024.0 * 1024.0
        val body = if (total > 0) {
            "%d%% · %.0f / %.0f MB".format((got * 100 / total).coerceIn(0, 100), got / mb, total / mb)
        } else {
            "%.0f MB（总大小未知）".format(got / mb)
        }
        // ★ 速度段不能拼进 format 模板：body 里已经带字面 `%`（"40%"），
        // 再交给 format 会被当成格式符（`% ` → UnknownFormatConversionException）。
        return if (bytesPerSec > 0) body + " · " + "%.1f MB/s".format(bytesPerSec / mb) else body
    }

    /**
     * 候选下载源（主源优先，镜像/直连互为兜底）。
     *
     * 清单里只写 hf-mirror 主源（国内实测 10 MB/s），但镜像偶尔会限流/抽风；
     * 此时自动试 huggingface.co 直连（国外网络反而通）。反过来也成立：
     * 主源若已是 huggingface.co，兜底就换成 hf-mirror。
     *
     * 抽成纯函数便于单测钉住「两源都不重复、空 URL 不产生候选」——
     * 两边漂移的表现是静默不兜底，用户只看到「下载失败」，很难归因。
     */
    internal fun candidateUrls(m: Model): List<String> {
        val main = m.url.trim()
        if (main.isEmpty()) return emptyList()
        val alt = when {
            main.startsWith("https://hf-mirror.com/", true) ->
                main.replaceFirst("https://hf-mirror.com/", "https://huggingface.co/", true)
            main.startsWith("https://huggingface.co/", true) ->
                main.replaceFirst("https://huggingface.co/", "https://hf-mirror.com/", true)
            else -> null
        }
        return if (alt.isNullOrEmpty() || alt.equals(main, true)) listOf(main) else listOf(main, alt)
    }

    suspend fun download(
        ctx: Context,
        m: Model,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): DownloadResult = withContext(Dispatchers.IO) {
        // URL 为空 = 清单里标了「待填」的条目，不该出现在可下载列表里；
        // 防御性拦截，避免把异常当 bug 抛给上层。
        if (m.url.isBlank()) {
            return@withContext DownloadResult.Failed("这个模型没有下载直链，请用「导入文件」", false)
        }

        val dest = file(ctx, m)
        if (isDownloaded(ctx, m)) return@withContext DownloadResult.Ok

        dir(ctx).mkdirs()
        var lastError = "下载失败"
        var lastKept = false
        // 逐个源尝试：主源失败（限流/拦截/内容坏）就换兜底源。
        // 取消不在这里吞——downloadFrom 里 ensureActive() 原样抛出，不会被当成失败换源。
        for (url in candidateUrls(m)) {
            val r = downloadFrom(ctx, m, url, dest, onProgress)
            if (r is DownloadResult.Ok) return@withContext r
            if (r is DownloadResult.Failed) {
                lastError = r.reason
                lastKept = r.keptPartial
            }
        }
        return@withContext DownloadResult.Failed(lastError, lastKept)
    }

    /** 单个源的下载（含断点、校验、落盘）。失败返回 Failed，由 [download] 决定是否换源。 */
    private suspend fun downloadFrom(
        ctx: Context,
        m: Model,
        url: String,
        dest: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val part = File(dest.path + PART_SUFFIX)
        // ★ 上次已把全部字节写进 .part、但没来得及校验/改名（进程被杀、sha256 途中退出）：
        // 直接校验后让它就位。否则下面会拿完整 .part 的长度去发 Range，服务器回 416，
        // 而旧实现不删 .part → 每次「重试」都 416，永远下不完（v0.13.465 修）。
        if (part.exists() && part.length() > 0 && verifyModelFile(part, m)) {
            if (promote(part, dest)) {
                onProgress(m.approxBytes, m.approxBytes)
                return@withContext DownloadResult.Ok
            }
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            activeConn = conn

            // 断点续传：已有 .part 就带 Range 头接着下
            val candidate = part.takeIf { it.exists() && it.length() > 0 }
            if (candidate != null) {
                conn.setRequestProperty("Range", "bytes=${candidate.length()}-")
            }

            // 先显式取响应码再决定怎么写文件，避免半截写入后才失败
            val code = conn.responseCode
            if (code == 416) {
                // Range 越界：.part 比服务端文件还大 / 续传位置对不上。残片已确定无用，
                // 清掉并如实告知「从头下」；不清的话每次重试都 416，永远卡死（v0.13.465 修）。
                runCatching { part.delete() }
                return@withContext DownloadResult.Failed(
                    "续传位置无效（HTTP 416），已清除残片，点「重试」会从头下载", false
                )
            }
            if (code !in 200..299) {
                // keptPartial 按磁盘真实状态报：非 2xx 时 .part 还在，不能骗用户说「会从头下」
                return@withContext DownloadResult.Failed(
                    "服务器返回 $code（镜像站限流或被拦截时常见，稍后再试）",
                    part.exists() && part.length() > 0,
                )
            }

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
                            // 协作式取消：用户点「取消」后 Job 立刻变 cancelled，
                            // 下一个块读回来就在这里抛 CancellationException 退出。
                            currentCoroutineContext().ensureActive()
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            onProgress(got, totalForProgress)
                        }
                    }
                }
            } catch (t: Throwable) {
                // 被取消（协程 cancel 或 cancelActiveDownload 断开连接）：.part 已保留，
                // 把取消原样抛出去，别伪装成「下载失败」。
                currentCoroutineContext().ensureActive()
                // 网络/磁盘中途断：保留 .part，下次续传
                return@withContext DownloadResult.Failed(
                    "下载中断（${t.javaClass.simpleName}），重试可续传", true
                )
            }

            // - ----- ---- 校验 - ----- ----
            if (m.sha256.isNotBlank()) {
                val actual = sha256Hex(part)
                if (!actual.equals(m.sha256, ignoreCase = true)) {
                    runCatching { part.delete() }  // 哈希不符 = 内容确定是坏的
                    return@withContext DownloadResult.Failed("哈希校验不通过（文件已损坏，已删除）", false)
                }
            }
            // sha256 留空的说明：该条目没有可信哈希（本地自制的 Sakura 1.5B；
            // 或以后新增、还没拿到官方 LFS oid 的模型）。宁可暂不校验也不编一个写死——
            // 错的哈希会让下载永远失败。大小校验已在下面兜底；填入 Model.sha256 即自动启用。

            // 大小粗校验：与 isDownloaded 同口径。服务器声称的长度和实际写入
            // 严重不符时（被劫持页、网关错误页），在这里拦下。
            val finalLen = part.length()
            val slack = maxOf(1L shl 20, m.approxBytes / 10)
            if (kotlin.math.abs(finalLen - m.approxBytes) > slack) {
                runCatching { part.delete() }
                return@withContext DownloadResult.Failed(
                    "下到 ${fmtBytes(finalLen)}，预期 ${fmtBytes(m.approxBytes)}（大小对不上，已删除）",
                    false
                )
            }

            // 文件头校验：大小对得上但内容不是 GGUF（等长错误页 / 续传拼错 / 导入选错文件）。
            // 见 GgufCheck 的类注释：这一步便宜、离线、几乎不会误伤。
            val header = GgufCheck.check(part)
            if (!header.isOk) {
                runCatching { part.delete() }
                return@withContext DownloadResult.Failed("${header.reason()}（已删除，换个时间或镜像重试）", false)
            }

            // 校验全过才就位。同目录内 rename 是原子的；极个别文件系统 rename 失败时退化为 copy+delete。
            if (promote(part, dest)) return@withContext DownloadResult.Ok
            return@withContext DownloadResult.Failed("写入失败（改名与复制都失败）", true)
        } catch (t: Throwable) {
            // 取消（例如连接刚建立就被 cancelActiveDownload 掐断）：原样抛出，不报「下载失败」
            currentCoroutineContext().ensureActive()
            return@withContext DownloadResult.Failed("下载失败（${t.javaClass.simpleName}）", part.exists())
        } finally {
            if (activeConn === conn) activeConn = null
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
        return Hex.encode(md.digest())
    }

    /**
     * 硬编码的候选模型清单。
     *
     * 选型原则：Qwen 官方 GGUF 仓库（HuggingFace），日中能力在同体积里可用，
     * Q4_K_M 量化是"质量/体积"的常见折中。2026-12-21 评测后手机端默认推荐 1.5B
     * （chrF 13.67，手机端第一）；3B 因 29.7% 整句照抄降为实验档（deprecated=true）。
     *
     * URL 走 **hf-mirror.com**（HF 国内镜像，API 兼容直链）： 真机实测
     * PC 端 10 MB/s 拉满；直连 huggingface.co 在国内网络大多不通，原直链注释保留。
     *
     * sha256 来源：HuggingFace 仓库的 LFS 指针（`<repo>/raw/main/<file>` 里的 `oid sha256:`，
     * 2026-12-20 经 hf-mirror 抄回，同页的 `size` 与 approxBytes 逐字节一致）。LFS 拿它当
     * 对象地址 —— 文件内容一变 oid 就变，比 README 更权威；下载完自动校验（1 GB 读一遍几秒）。
     * 本地自制量化的 Sakura 1.5B 没有官方哈希，仍留空（只做大小 + GGUF 头校验）。
     * 1.5B 的 approxBytes 已实测核对：官方文件 1_117_320_736 字节，一字不差。
     */
    fun bundledModels(): List<Model> = listOf(
        Model(
            id = "qwen2.5-1.5b-q4",
            // 2026-12-21 评测：手机端第一（chrF 13.67 / 46ms·行），改为默认推荐档
            name = "Qwen2.5 1.5B (Q4) · 手机推荐",
            url = "https://hf-mirror.com/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            // url = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            sha256 = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",  // HF LFS oid
            approxBytes = 1_117_320_736L,  // 实测 Content-Length（1.04 GiB）
            minRamMb = 4096,
        ),
        Model(
            id = "qwen3-4b-q4",
            // 2026-12-21 评测：chrF 16.59 / 交付 99.7% / gold 草稿参考 33.32，显著强于 3B（15.09）与 1.5B（14.98）→
            // 作为可选「强机档（实验）」放进清单；端侧真机速度与内存未验证（仅 PC Ollama GPU 等价评测），
            // 仅提示 8GB 内存以上设备尝试，不改变默认推荐（仍是 1.5B）。
            name = "Qwen3 4B (Q4) · 强机档（实验，未真机验证）",
            url = "https://modelscope.cn/models/Qwen/Qwen3-4B-GGUF/resolve/master/Qwen3-4B-Q4_K_M.gguf",
            sha256 = "7485fe6f11af29433bc51cab58009521f205840f5b4ae3a32fa7f92e8534fdf5",  // 实测下载文件 sha256
            approxBytes = 2_497_280_256L,  // 实测 Content-Length（2.33 GiB）
            minRamMb = 8192,
            warning = "强机档实验模型：仅 PC 端 Ollama 等价评测过（质量接近云端 8B），手机端真机速度与内存尚未验证，8GB 以下内存设备不建议下载。手机端首选仍是 Qwen2.5 1.5B (Q4)。",
            largeBatch = true,
        ),
        Model(
            id = "sakura-7b-iq4xs",
            // 评测机 sakura-7b:latest 的权重 blob 已核实：SakuraLLM/Sakura-7B-Qwen2.5-v1.0-GGUF 的
            // sakura-7b-qwen2.5-v1.0-iq4xs.gguf（4_250_298_208 B，sha256 30e82ca1…，HF LFS oid 与实测一致）。
            // 2026-12-21 v5 基线：chrF 17.97、交付 99.8%；仅 PC Ollama 等价评测，真机未验证。
            name = "Sakura 7B (iQ4_XS) · 旗舰档（实验，未真机验证）",
            url = "https://hf-mirror.com/SakuraLLM/Sakura-7B-Qwen2.5-v1.0-GGUF/resolve/main/sakura-7b-qwen2.5-v1.0-iq4xs.gguf",
            sha256 = "30e82ca13bc1e321f4f7b77459d533d483d46200522dc5c31eef9d2f2a6335d6",  // 实测下载文件 sha256 = HF LFS oid
            approxBytes = 4_250_298_208L,  // 4.25 GB（3.96 GiB）
            minRamMb = 12288,
            warning = "旗舰档实验模型（16GB 内存档）：仅 PC 端 Ollama 等价评测 chrF 17.97，手机端真机 CPU 速度与发热尚未验证，16GB 以下内存设备不建议下载。默认推荐仍是 Qwen2.5 1.5B (Q4)，次选 Qwen3 4B (Q4)。",
            largeBatch = true,
        ),
        Model(
            id = "qwen3-8b-q4",
            // 评测里 qwen3:8b 是 Ollama registry 自带打包（blob 5_225_374_496 B / sha256 a3de86cd…，
            // 公开 GGUF 仓库查不到同字节数文件）；上架改用 Qwen 官方 Qwen/Qwen3-8B-GGUF 的
            // Qwen3-8B-Q4_K_M.gguf（5_027_783_488 B，sha256 d98cdcbd…，ModelScope / hf-mirror 同一份，
            // 已下载并实测 sha256 一致）。官方权重未完成 600 句全量复测（评测机 GPU 被其它任务占用），
            // 警示文案里的 chrF/交付率标注来自 Ollama qwen3:8b 打包，不冒充官方权重结果。
            name = "Qwen3 8B (Q4) · 旗舰档（实验，未真机验证）",
            url = "https://hf-mirror.com/Qwen/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q4_K_M.gguf",
            sha256 = "d98cdcbd03e17ce47681435b5150e34c1417f50b5c0019dd560e4882c5745785",  // ModelScope 官方 sha256 = HF LFS oid
            approxBytes = 5_027_783_488L,  // 5.03 GB（4.68 GiB）
            minRamMb = 12288,
            warning = "旗舰档实验模型（16GB 内存档）：仅 PC 端 Ollama 等价评测 chrF 16.89（评测包为 Ollama qwen3:8b；上架为 Qwen 官方 Q4_K_M 权重，哈希已核对、未完成全量复测），交付 100%，手机端真机 CPU 速度与发热尚未验证，16GB 以下内存设备不建议下载。默认推荐仍是 Qwen2.5 1.5B (Q4)，次选 Qwen3 4B (Q4)。",
            largeBatch = true,
        ),
        Model(
            id = "sakura-1.5b-q4",
            name = "Sakura 1.5B (Q4) · ACGN 专调",
            // 官方仓（SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF）只发 fp16（3.56GB），
            // 没有官方 Q4 —— 这个量化是本地用 llama-quantize 自制的（母版与产物在
            // 本地模型目录/）。没有可下载直链，url 留空：
            // App 内不提供下载，adb 推入 files/llm/sakura-1.5b-q4.gguf 后在设置页启用。
            // prompt 风格自动切 Sakura 人设（LlmPrompt.STYLE_SAKURA）。
            url = "",
            sha256 = "",
            approxBytes = 1_117_320_704L,  // 自制 Q4_K_M 量化的实测字节数
            minRamMb = 4096,
        ),
        Model(
            id = "qwen3-1.7b-q4",
            // 2026-12-21 评测：chrF 13.77 / 36 行需降级（半中半日 58 行），弱于 1.5B（14.98 / 11 行），仅保留导入入口。
            name = "Qwen3 1.7B (Q4) · 实验（质量弱于 1.5B）",
            // 官方 Qwen3-1.7B-GGUF 只有 Q8_0（1.83GB），端侧 Q4_K_M 用 unsloth 的量化。
            // Qwen3 默认开 thinking：LlamaCpp 对 qwen3 模型会在 user 末尾加 /no_think
            // （官方 soft switch）关掉，否则输出 <think> 块会撑爆行数校验。
            url = "https://hf-mirror.com/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf",
            sha256 = "b139949c5bd74937ad8ed8c8cf3d9ffb1e99c866c823204dc42c0d91fa181897",  // HF LFS oid
            approxBytes = 1_107_409_472L,  // 实测 Content-Length（1.03 GiB）
            minRamMb = 4096,
            // 不标 deprecated（下载入口保留），用 warning 提示其半中半日/照抄风险
            warning = "评测中半中半日、照抄原文等坏行较多，需频繁单句重问，交付质量弱于 Qwen2.5 1.5B (Q4)。手机端首选仍是 Qwen2.5 1.5B (Q4)。",
        ),
        Model(
            id = "qwen2.5-3b-q4",
            // 2026-12-21 评测：29.7% 整句照抄日文（首轮 194/600、重跑 178/600 两轮复现），
            // 手机端 chrF 垫底（11.33）低于 1.5B（13.67）→ 撤下「强机档」推荐位，保留下载入口但明确警示。
            name = "Qwen2.5 3B (Q4) · 实验（易照抄，不推荐）",
            url = "https://hf-mirror.com/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            // url = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            sha256 = "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",  // HF LFS oid
            approxBytes = 2_104_932_768L,  // 实测 Content-Length（1.96 GiB）
            minRamMb = 6144,
            deprecated = true,
        ),
    )
}
