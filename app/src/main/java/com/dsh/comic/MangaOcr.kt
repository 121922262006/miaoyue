package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.dsh.comic.llm.CloudFailover
import com.dsh.comic.llm.LlmBackends
import com.dsh.comic.llm.LlmPrompt
import com.dsh.comic.llm.LlmTranslator
import com.dsh.comic.translate.Bubble
import com.dsh.comic.translate.GlossaryEntry
import com.dsh.comic.translate.GlossaryStore
import com.dsh.comic.translate.JapaneseText
import com.dsh.comic.translate.OcrText
import com.dsh.comic.translate.TermMasker
import com.dsh.comic.translate.TranslationQuality
import com.dsh.comic.translate.TermExtractor
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * 「生肉翻译」的文字侧：OCR 出日文 → 译中文 → 落缓存。
 *
 * ## OCR 引擎：ML Kit **bundled** 日文识别（接入）
 * 依赖 `com.google.mlkit:text-recognition-japanese:16.0.1`。
 *
 * **为什么推翻了「ML Kit 不能用」的旧判断**：那条结论只对
 * `com.google.android.gms:play-services-mlkit-text-recognition-*`（非 bundled 变体）
 * 成立 —— 它走 Google Play 服务按需下载模型。**bundled 变体**则是：
 * - 识别模型（taser/gocr/aksara 系列）打在 AAR 的 assets 里，随 APK 安装；
 * - native 库 `libmlkit_google_ocr_pipeline.so` 在
 * `text-recognition-bundled-common:17.0.0`，实测**四 ABI 齐全（含 x86_64）**
 * → 无 GMS 的机器照样跑。
 *
 * 试过并放弃的：`com.rmtheis:tess-two:9.1.0`（Tesseract 4.1.1）—— 在 mumu
 * （houdini 转译）上 `TessBaseAPI.init` 在 **native 层直接崩进程**，
 * Java 层 try/catch 抓不到；换 datapath、换 tessdata_fast / 标准版均无效。
 *
 * ## 输出粒度
 * 取 **TextBlock**（≈一个气泡）而不是整页或单行：整页一句太长，翻译质量差；
 * 单行会把同一句竖排日文切断。相邻气泡被并成一个 block 时整体翻译，语义反而更稳。
 */
object MangaOcr {

    @Volatile
    private var recognizer: TextRecognizer? = null

    /**
     * 单页 OCR 的硬上限（秒）。
     *
     * 取值理由：正常一页 150~400ms（真机 144 页 dump 的 ocrMs 中位约 220ms），
     * 给 20 秒是 50 倍余量 —— 只有「task 永远不回来」才会撞上，不会误杀正常的慢页
     * （低端机 + 大页最慢也就 1 秒级）。
     */
    private const val OCR_TIMEOUT_SEC = 20L

    /** OCR 覆盖率实验：第一遍气泡数 ≤ 该值时，才做第二遍放大识别（避免整批翻倍）。 */
    private const val SECOND_PASS_MAX_FIRST = 3

    /** 云端 OCR 单页读超时：PC 上一页约 10~15 秒，给 60 秒余量。 */
    private const val CLOUD_OCR_TIMEOUT_MS = 60_000

    /** 第二遍的放大倍数（1.6 倍：小字检出明显改善，再大则慢且易爆内存）。 */
    private const val SECOND_PASS_UPSCALE = 1.6f

    // ---- 气泡合并阈值（收紧） ----
    //
    // 真机量化：132 页里 ML Kit 共认出 1186 个文本块，最终只剩 591 个气泡（**保留 50%**），
    // 50/132 页保留不到一半，最极端的第 35 页 9 块 → 2 个气泡、第 115 页 10 块 → 3 个。
    //
    // 而把整页放大重认时，那些页能认到 7~11 个块却「可新增 0」—— 说明原始尺寸下
    // 该认的都认到了，是**合并**把它们吃掉的。旧阈值（gap ≤ 0.9×气泡高、重叠 ≥60%）
    // 在一页 8 个对话框的页面上极易把**不同气泡**判成同一个：一旦错合，整块只翻一次、
    // 只画一个框，其余气泡永远没有译文 —— 表现得就是「生肉」。
    //
    // 取舍是**不对称**的：漏合只是多翻几句（每句独立成框，页面照样能读），
    // 错合会让整块永久没有译文。所以宁可收紧。

    /** 允许的「负间距」（两块互相重叠时）上限，相对气泡高。 */
    private const val MERGE_GAP_NEG = 0.15f

    /** 允许的正间距上限，相对气泡高。同一气泡被切开时行距通常远小于 0.9。 */
    private const val MERGE_GAP_POS = 0.35f

    /** 重叠比例下限（相对较小边）。 */
    private const val MERGE_MIN_OVERLAP = 0.8f

    @Volatile
    private var lastErr: String? = null

    /**
     * 最近一次 [recognize] 实际走的是哪条路：`cloud` / `local` / `none`。
     *
     * 加它的原因是**埋点踩过一次坑** —— 原先只在 `dumpOcr`
     * （本机 ML Kit 那条路）里写 book/index，但云端 OCR 成功时 `recognize`
     * 会**提前 return**，`dumpOcr` 根本执行不到。于是批量翻译（默认走云端）
     * 一页都不落盘，`ocr_dump.jsonl` 的 mtime 一直停在旧时间，看起来像
     * 「埋点没生效」。真相是埋点放错了分支。
     */
    @Volatile
    var lastSource: String = "none"
        private set

    /**
     * 最近一页**实际用的识别通道**，给通知栏显示。
     *
     * 起因：三级 OCR 自动切换后，第②条（公网隧道）失败会静默退回本机 ML Kit ——
     * 队列照跑、页数照涨，但每页气泡从 5~12 掉到 2~4，用户完全看不出来。
     * 把「这一页走的哪条」暴露到通知栏，降级就不再无声无息。
     *
     * 取值：`云端#1`（在家）/ `云端#2`（外出隧道）/ `本机` / `本机(云端不可达)`
     */
    @Volatile
    var lastOcrMode: String = ""
        private set


    /** 引擎是否已接入。bundled ML Kit 随包发布，恒可用。 */
    fun available(): Boolean = true

    /** 引擎描述（设置/排查信息用）。 */
    fun reason(): String = "ML Kit bundled 日文识别（模型随包，无需 GMS）"

    /** 最近一次失败原因（阅读器失败提示用）。 */
    fun lastError(): String? = lastErr

    /**
     * 逐页埋点：**谁**（bookKey）、**第几页**（pageIndex）、**拿到几个气泡**、走哪条路。
     *
     * 与 `ocr_dump.jsonl` 分工不同 —— 那个记「认成了什么」（逐块文本+几何），
     * 只在本机路径写；这个记「每页的产出量」，云端/本机**两条路都会写**，
     * 用来精确定位「有字但没气泡」的页，重翻时能定点补而不是整本重跑。
     */
    fun tracePage(ctx: Context, bookKey: String?, pageIndex: Int, bubbles: Int) {
        runCatching {
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "ocr_trace.jsonl")
            if (f.length() > 2_000_000) f.delete()
            val o = org.json.JSONObject().apply {
                put("t", System.currentTimeMillis() / 1000)
                put("book", bookKey ?: "")
                put("index", pageIndex)
                put("bubbles", bubbles)
                put("src", lastSource)
            }
            f.appendText(o.toString() + "\n")
        }
    }

    private fun client(): TextRecognizer {
        recognizer?.let { return it }
        synchronized(this) {
            recognizer?.let { return it }
            // 首次 getClient 会触发模型从 assets 装载（几秒），之后复用同一实例。
            // getClient 若抛异常（如 native 库缺失），由 recognize 里的 try 兜住，不崩。
            val r = TextRecognition.getClient(
                JapaneseTextRecognizerOptions.Builder().build()
            )
            recognizer = r
            return r
        }
    }

    /**
     * 识别一页日文，返回按气泡结构化后的结果。
     * 失败返回 null（上层提示 [lastErr]）；没认到文字返回空 list。
     *
     * 新增 [bookKey] / [pageIndex] 两个**只用于埋点**的参数。
     * 起因：`ocr_dump.jsonl` 原来只有页面尺寸，没有书 id 和页号 ——
     * 于是「174 页降级了」这种结论只能靠时间窗口反推，精确到页做不到，
     * 重翻时只能整本重跑，无法定点补。默认值让所有旧调用点不受影响。
     */
    suspend fun recognize(
        ctx: Context,
        page: Bitmap,
        bookKey: String? = null,
        pageIndex: Int = -1,
    ): List<Bubble>? = withContext(Dispatchers.IO) {
        lastErr = null
        if (page.isRecycled) {
            lastErr = "页面位图已回收"
            return@withContext null
        }
        // 【云 OCR 优先】：端侧 ML Kit 的检测是天花板 —— 真机量化
        // 1186 个文本块里只保住 591 个气泡，翻车页甚至「整页 0 个」，而拟声字、
        // 竖排小字基本认不到。PC 侧 `comic-text-detector + manga-ocr` 实测同批页
        // 0~1 个 → 8~11 个，且认字更准（送げ→逃げ、都こすか上よ→起こすかよ）。
        //
        // 这里只做**加法**：云端拿到结果就用，拿不到（没配/断网/超时/异常）
        // 无条件回退本机，行为与改造前一致。
        val cloud = runCatching { cloudOcr(ctx, page) }.getOrNull()
        if (!cloud.isNullOrEmpty()) {
            lastSource = "cloud"
            return@withContext cloud
        }
        lastSource = "local"
        // 配了云端端点却退回本机 → 明确记下来（通知栏会显示）。
        // 否则用户只看到「页数在涨」，不知道每页气泡已经从 5~12 掉到 2~4。
        lastOcrMode = if (Prefs.cloudOcrEndpoints(ctx).isEmpty()) "本机" else "本机(云端不可达)"
        // 整体兜底：downscaleIfHuge / InputImage.fromBitmap 原先都在 try 之外，而
        // 低内存时 createScaledBitmap 抛 OutOfMemoryError 并不罕见；调用方是
        // lifecycleScope.launch，异常没人接 → 崩进程、loading 遮罩永不消失。
        // 任何 Throwable 都转成 lastErr + null，让上层走降级提示而不是崩溃。
        try {
            // 输入尺寸控制：大图直喂检测+识别两个模型又慢又吃内存；日漫小字需要一定分辨率保精度。
            val bmp = downscaleIfHuge(page)
            try {
                // 识别在缩小图上做，但下游按原页擦除排字，坐标得换回原图。
                val scale = bmp.width.toFloat() / page.width
                val image = InputImage.fromBitmap(bmp, 0)
                // ★ OCR 计时：整条链路的耗时一直混在一起算，看不出
                // OCR 和 LLM 各占多少。真机实测一页要 21 秒，而 LLM 只占 3 秒 ——
                // 说明瓶颈在识别，不在推理。落盘量化，别再靠猜。
                val tOcr = android.os.SystemClock.elapsedRealtime()
                // 【整本翻译卡死真凶】：`Tasks.await(task)` 是**无超时**的
                // 阻塞等待。ML Kit 的 task 一旦不返回（真机复现：整本跑到第 160 页
                // 时永久挂住，取消按钮无效、TranslateRunner 的 120 秒预算也不触发），
                // 线程就永远停在这行 —— 因为这是阻塞调用，协程的 withTimeoutOrNull
                // 要等到下一个挂起点才有机会检查，而它永远等不到。
                //
                // 改用具名超时的重载：超时抛 TimeoutException，按「本页 OCR 失败」
                // 处理（返回 null），至少能让整本继续往下跑、能取消。
                // 底层 task 会在后台自然结束，不需要（也无法）强杀。
                val text: Text = try {
                    Tasks.await(
                        client().process(image),
                        OCR_TIMEOUT_SEC,
                        java.util.concurrent.TimeUnit.SECONDS,
                    )
                } catch (e: java.util.concurrent.TimeoutException) {
                    lastErr = "OCR 超时（${OCR_TIMEOUT_SEC} 秒）"
                    return@withContext null
                }
                val ocrMs = android.os.SystemClock.elapsedRealtime() - tOcr
                // 诊断开关默认关：这条覆盖写每页一次，而耗时在转储里也能间接看到，
                // 不参与翻译/渲染决策（见 Prefs.translateDiag）。
                val diag = Prefs.translateDiag(ctx)
                if (diag) runCatching {
                    java.io.File(ctx.filesDir, "ocr_last.txt").writeText(
                        "ocrMs=$ocrMs\n" +
                            "page=${page.width}x${page.height} input=${bmp.width}x${bmp.height} " +
                            "maxLongSide=$MAX_LONG_SIDE\n" +
                            "blocks=${text.textBlocks.size} at=${System.currentTimeMillis()}\n"
                    )
                }

                val out = ArrayList<Bubble>(text.textBlocks.size)
                // （OCR 覆盖率排查）：把**被丢弃的块**也记下来。
                //
                // 起因：真机上出现过「rawBlocks=5 但气泡数=0」的页 —— ML Kit 明明认出了
                // 5 个块，却一个都没进译文，而这页看起来是有对白的。旧 dump 只写活下来的
                // 气泡，被丢弃的块（以及为什么丢）完全不可见，于是只能猜是"OCR 不行"还是
                // "过滤太狠"。埋点补上这一半，才能用数据回答。
                val rejected = if (diag) ArrayList<org.json.JSONObject>() else null
                for (block in text.textBlocks) {
                    val box = block.boundingBox
                    if (box == null) { rejected?.add(reject("noBox", block.text, null)); continue }
                    val rect: Rect = box
                    val vertical = isVertical(block)
                    // 竖排必须按「右→左」重排再拼文本。ML Kit 给的 lines 顺序是按横排
                    // 习惯（左→右）排的，直接取 block.text 会把最后一列读到最前面：
                    // 实测「佐藤さん、ちょっと来てくれないか。」→「いか。 佐藤さんちょつと…」。
                    // 阴险之处是错位后的译文往往依然通顺，用户察觉不到原文被读乱，所以这步不能省。
                    val ordered = if (vertical) {
                        // 列间右→左（centerX 降序）；同一列被 ML Kit 拆成多段时，
                        // 段内必须上→下（top 升序），否则后半句会跑到最前面。
                        block.lines.sortedWith(
                            compareByDescending<Text.Line> { it.boundingBox?.centerX() ?: Int.MIN_VALUE }
                                .thenBy { it.boundingBox?.top ?: Int.MAX_VALUE }
                        )
                    } else {
                        block.lines
                    }
                    val raw = if (vertical) {
                        // 竖排逐列拼接，列与列之间不加空格（日文没有词间空格）
                        ordered.joinToString("") { it.text.trim() }
                    } else {
                        block.text
                    }.trim().replace(WHITESPACE, " ")
                    // 先删 OCR 噪声再判日文。实测 20.6% 的块带 `>` 之类
                    // 装饰符（ML Kit 把收笔笔画认成尖括号），会一路进译文变成「勃起吧>」。
                    // 只删不改字 —— 小假名误认（やつと→やっと）不在这里修，理由见 OcrText。
                    val all = OcrText.clean(raw)
                    if (all.isEmpty() || !OcrText.hasContent(all)) { rejected?.add(reject("empty", raw, rect)); continue }
                    // 关键：只认含假名的文本。纯汉字块多半是中文（双语页的译文层），
                    // 送去日→中翻译只会得到音译式乱码。
                    if (!isJapanese(all)) { rejected?.add(reject("notJapanese", all, rect)); continue }
                    // 试过并已回退：局部放大二次识别（裁块 ×2 再认一遍）。
                    // 5 页实测改动 25 处 / 18 个气泡，其中改好 5、改坏 11 —— 净负。
                    // 典型坏法：`俺が → が俺`、`ねえだろ! → えなろねだ`（字符顺序倒置）、
                    // `あれ2年の東雲さんだろ... → あれ2年の`（截断）、
                    // `かんけい → けヨか!こい3ん.`（新乱码）。放大不解决字符级误认
                    // （`ちっと → ちょつと`，っ 仍是 つ），却破坏了竖排的列序重排。
                    // 结论：这条路要重开必须换判据（confidence 选优），不是调倍数。
                    val lines = ordered.mapNotNull { ln -> ln.text.trim().takeIf { s -> s.isNotEmpty() } }
                    out += Bubble(rect = toPageRect(rect, scale), text = all, lines = lines, vertical = vertical)
                }
                val merged = mergeFragments(out)
                // 【OCR 覆盖率实验，纯测量不改行为】：
                //
                // 背景：真机整本跑批里约 7% 的页一个气泡都认不出、13% 只认出 1~2 个，
                // 那几页无论翻译多好都还是生肉。ML Kit 一页要 200~350ms，整本里却是
                // 0.49 秒/页 —— 说明瓶颈不在算力，在**检测**。
                //
                // 假设：把整页**放大**再认一遍，能捞回漏掉的小字/竖排。
                // 这里只统计「第二遍能新增多少不重叠的气泡」，**不参与渲染**：
                // 先量化救回率，够本才改真逻辑（历史上「局部放大二次识别」因为
                // **替换**旧结果而净负：改好 5 / 改坏 11，见下方注释）。
                //
                // 两步都收进诊断开关（默认关）：
                // `measureSecondPass` 对第一遍 ≤3 个气泡的页再跑一遍 ML Kit 并放大临时
                // 位图，结果只进 dump、不参与渲染；`dumpOcr` 每页序列化全部气泡几何 +
                // 被丢弃的块并写 JSONL。它们不参与翻译/渲染决策，留在生产路径上等于让
                // 每一本漫画替这个实验付代价。
                if (diag) {
                    val pass2 = measureSecondPass(bmp, scale, merged)
                    dumpOcr(ctx, page, bmp, ocrMs, text.textBlocks.size, merged, rejected.orEmpty(), pass2,
                        bookKey = bookKey, pageIndex = pageIndex)
                }
                merged
            } finally {
                // 缩放副本是一次性的（ARGB_8888 下约 24MB），不回收的话每次翻译
                // 都额外常驻一份，低内存机直接 OOM。回收必须放在 Tasks.await
                // 返回之后：InputImage 一直持有位图引用，await 前回收可能让
                // 识别管线用到半途的 native 崩溃。finally 保证异常路径也回收。
                // page 来自 PageLoader 的缓存，无论走到哪条路径都绝不能回收 ——
                // 所以判断条件是 bmp !== page 而不是无脑 recycle。
                if (bmp !== page) bmp.recycle()
            }
        } catch (t: Throwable) {
            // 协程取消会以 InterruptedException 冒出来，恢复中断标志，
            // 让上层"取消翻译"的语义不丢（原逻辑，保留）。
            if (t is InterruptedException) Thread.currentThread().interrupt()
            lastErr = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            null
        }
    }

    private val WHITESPACE = Regex("\\s+")

    /** OCR dump 文件名。排查资产：每页一条 JSONL，含 rect / 文本 / 竖排标记。 */
    private const val OCR_DUMP_NAME = "ocr_dump.jsonl"

    /**
     * 把一页的识别结果落盘（JSONL 追加），用于离线量化「OCR 到底认成了什么」。
     *
     * 为什么必须落盘：`ocr_last.txt` 只有耗时和 block 数，判断"OCR 是不是瓶颈"
     * 全靠猜。有了逐块文本 + 几何，才能算碎片率（同气泡被切成几块）、
     * 短块占比、以及和真实日文逐句对照的错字率。
     *
     * 写 `getExternalFilesDir`（app 专属，其他应用不可读，adb 可 pull）；
     * 无外部存储时退回 `filesDir`。2MB 上限，超了自动重建。
     */
/**
     * 被丢弃的 OCR 块（诊断用，进 `ocr_dump.jsonl` 的 `rejected`）。
     *
     * 为什么不只记条数：要判断「是 OCR 认不出，还是过滤太狠」，必须看到
     * **原文长什么样**。比如一整页 `notJapanese` 且文本是纯汉字，说明 ML Kit 把
     * 竖排误判成了中文层；而 `empty` 居多则是清洗规则把内容吃掉了。
     */
/**
     * 云端 OCR：把整页图片发给 PC 的 `comic-text-detector + manga-ocr` 服务。
     *
     * 端点从已有的「云端 LLM」配置推导：取它的 origin + `/ocr`
     * （例：`https://xxx.lhr.life/v1/chat/completions` → `https://xxx.lhr.life/ocr`）。
     * 这样不用再加一个配置项 —— 用户配好翻译端点，识别端点自然就通了。
     *
     * 任何异常都返回 null（调用方回退本机 ML Kit），**不抛**。
     */
    /**
     * 云端 OCR 是否**真的连得上**（探活）。
     *
     * 为什么需要它：`cloudOcr` 的失败是**静默**的 —— 连不上就返回 null，
     * 上层无条件回退手机端 ML Kit。单页手动翻译时这没问题（用户就在旁边，
     * 看得出生肉没翻）。但**批量跑整本**时它是灾难：手机端 ML Kit 只能保住一半气泡、
     * 翻车页整页 0 个，于是整本书被"跑完"却全是生肉，而且 0 气泡的页会被写成
     * 空记录、之后重跑还会被断点快进跳过 —— 等于永久废掉。
     *
     * 真机证据：PC 服务没起的那 3 分半里跑的 5 段，零气泡率
     * 61% / 78% / 73% / 50% / 84%；服务起来之后的段只有 10% / 41%。
     * 所以「断了还硬跑」比「干脆别跑」糟得多。
     *
     * @return null = 用户没配云端 OCR（那就该用手机端，不算故障）；
     * true = 配了且连得上；false = 配了但连不上（**该中止批量任务**）
     */
        // 超时 3s → 10s。
    //
    // 真机实测：手机 → PC 的同一个局域网 GET，耗时在 **0.26~1.77 秒**之间抖动
    // （PC 本机只要 2 毫秒），WiFi 省电/邻居占用都会把首包顶到 1 秒以上。
    // 3 秒的探测超时余量太薄，抖一次就判「连不上」→ 整本任务直接中止，
    // 而实际服务是好的（用户看到「还是连不上」但 curl 明明 200）。
    suspend fun probeCloudOcr(ctx: Context, timeoutMs: Int = 10_000): Boolean? =
        withContext(Dispatchers.IO) {
            // 三级端点下「连不上」不再等于「该中止」。
            // 任一端点可达 → true；全不可达且允许回退本机 → true（用 ML Kit 继续跑）；
            // 全不可达且不允许回退 → false（中止，沿用旧语义）。
            val endpoints = Prefs.cloudOcrEndpoints(ctx)
            if (endpoints.isEmpty()) return@withContext null
            var anyOk = false
            for (ep in endpoints) {
                if (probeOne(ep, timeoutMs)) { anyOk = true; break }
            }
            if (anyOk) return@withContext true
            if (Prefs.cloudOcrFallbackLocal(ctx)) return@withContext true
            false
        }

    /** 单个端点探活（GET，短超时）。 */
    private suspend fun probeOne(endpoint: String, timeoutMs: Int): Boolean =
        withContext(Dispatchers.IO) {
            var conn: java.net.HttpURLConnection? = null
            try {
                conn = (java.net.URL(endpoint).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                }
                conn.responseCode in 200..299
            } catch (e: Throwable) {
                false
            } finally {
                runCatching { conn?.disconnect() }
            }
        }

    private suspend fun cloudOcr(ctx: Context, page: Bitmap): List<Bubble>? {
        // **三级端点**（在家 LAN → 短暂外出 WAN → 都不行就回退本机）。
        // 顺序由 Prefs.cloudOcrEndpoints 给；任意一个返回非空就用它。
        // distinct：LAN/WAN 配成同一 URL 时不要把同一端点连撞两次（先 3s 再 12s 白等一轮）。
        val endpoints = Prefs.cloudOcrEndpoints(ctx).distinct()
        if (endpoints.isEmpty()) return null

        // **上传前缩图**。
        //
        // 服务端检测时本来就把整页缩到 1024×1024（comic-text-detector 的固定输入），
        // 所以传 1280×1816 的 q85 原图是纯浪费 —— 真机在移动数据下实测
        // **20 秒/页**，瓶颈就是那 500KB 的上传。
        //
        // 缩到最长边 1024、q80 后体积约 1/3，检测精度几乎不变（它最终都要缩到 1024）。
        // 返回的坐标是**缩放空间**的，解析时再乘回去。
        // 回滚：1024/q80 把 0 区域率显著推高了（真机连着 3 页 0 个文字区域），
        // 因为服务端检测前还要再缩一次，双向缩放把小字糊掉。改回 1280/q85：
        // 在家 WiFi 不在乎多传 200KB；出门要用小图时可再调。
        val maxSide = 1280
        val longSide = maxOf(page.width, page.height)
        val scaleDown = if (longSide > maxSide) maxSide.toFloat() / longSide else 1f
        val sendBmp = if (scaleDown < 1f) {
            Bitmap.createScaledBitmap(
                page,
                (page.width * scaleDown).toInt().coerceAtLeast(1),
                (page.height * scaleDown).toInt().coerceAtLeast(1),
                true,
            )
        } else page
        val bytes = java.io.ByteArrayOutputStream().use { bo ->
            sendBmp.compress(Bitmap.CompressFormat.JPEG, 85, bo)
            bo.toByteArray()
        }
        if (sendBmp !== page) sendBmp.recycle()
        if (bytes.isEmpty()) return null

        // 按顺序试每个端点；任意一个成功就返回。全失败返回 null（上层决定 ML Kit 还是中止）。
        for ((i, endpoint) in endpoints.withIndex()) {
            val r = cloudOcrOnce(endpoint, bytes, first = i == 0, scaleDown = scaleDown)
            if (r != null) {
                lastOcrMode = "云端#${i + 1}"
                if (i > 0) android.util.Log.i("Translate", "OCR 端点 #${i + 1} 生效: $endpoint")
                return r
            }
            if (i < endpoints.size - 1) {
                android.util.Log.w("Translate", "OCR 端点 #${i + 1} 不可用，换下一个: $endpoint")
            }
        }
        return null
    }

    /** 打单个 OCR 端点；返回 null 表示这个端点不行。 */
    private suspend fun cloudOcrOnce(
        endpoint: String,
        bytes: ByteArray,
        first: Boolean,
        scaleDown: Float = 1f,
    ): List<Bubble>? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                // LAN 端点用短超时（在家几乎必中，连不上说明不在家，别浪费时间）；
                // 公网端点给足超时（要走隧道+上行带宽）。
                connectTimeout = if (first) 3_000 else 12_000
                readTimeout = CLOUD_OCR_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/octet-stream")
            }
            conn.outputStream.use { it.write(bytes) }
            if (conn.responseCode !in 200..299) return@withContext null
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = org.json.JSONObject(raw).optJSONArray("bubbles") ?: return@withContext null
            val out = ArrayList<Bubble>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val text = normalizeCloudText(o.optString("text", "")) ?: continue
                val r = o.optJSONArray("rect") ?: continue
                if (r.length() < 4) continue
                // 云端给的就是**原页坐标**（服务端按原图返回），不需要换算
                // 服务端按收到的图返回坐标；我们上传的是缩放图，要乘回去
                val inv = if (scaleDown > 0f && scaleDown < 1f) 1f / scaleDown else 1f
                val rect = Rect(
                    (r.getInt(0) * inv).toInt(),
                    (r.getInt(1) * inv).toInt(),
                    (r.getInt(2) * inv).toInt(),
                    (r.getInt(3) * inv).toInt(),
                )
                out += Bubble(
                    rect = rect,
                    text = text,
                    lines = listOf(text),
                    vertical = o.optBoolean("vertical", true),
                )
            }
            out.takeIf { it.isNotEmpty() }
        } catch (e: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
    private fun reject(reason: String, text: String, rect: Rect?): org.json.JSONObject =
        org.json.JSONObject().apply {
            put("reason", reason)
            put("text", text.take(120))
            if (rect != null) {
                put("rect", JSONArray().apply {
                    put(rect.left); put(rect.top); put(rect.right); put(rect.bottom)
                })
            }
        }
    private fun dumpOcr(
        ctx: Context,
        page: Bitmap,
        input: Bitmap,
        ocrMs: Long,
        rawBlocks: Int,
        bubbles: List<Bubble>,
        rejected: List<org.json.JSONObject> = emptyList(),
        pass2: Pair<Int, Int>? = null,
        bookKey: String? = null,
        pageIndex: Int = -1,
    ) {
        runCatching {
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            // 目录必须自己建：getExternalFilesDir 只返回路径，不会创建；缺 mkdirs 时
            // appendText 抛 FileNotFoundException，被 runCatching 吞掉后表现为「文件不存在」，
            // 排查时会误以为是 dump 没被调用（实际踩过）。
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, OCR_DUMP_NAME)
            if (f.length() > 2_000_000) f.delete()
            val arr = JSONArray()
            for (b in bubbles) {
                arr.put(org.json.JSONObject().apply {
                    put("text", b.text)
                    put("vertical", b.vertical)
                    put("rect", JSONArray().apply {
                        put(b.rect.left); put(b.rect.top); put(b.rect.right); put(b.rect.bottom)
                    })
                    put("lines", JSONArray().apply { for (l in b.lines) put(l) })
                })
            }
            val o = org.json.JSONObject().apply {
                put("ts", System.currentTimeMillis())
                // 书 id + 页号。缺了这两项，「哪些页降级了」只能靠时间窗口反推，
                // 重翻时无法定点补，只能整本重跑。空值也照写，便于区分「没传」和「传了空」。
                put("book", bookKey ?: "")
                put("index", pageIndex)
                put("page", "${page.width}x${page.height}")
                put("input", "${input.width}x${input.height}")
                put("ocrMs", ocrMs)
                put("rawBlocks", rawBlocks)
                put("bubbles", arr)
                put("rejected", JSONArray().apply { for (r in rejected) put(r) })
                if (pass2 != null) {
                    put("pass2Total", pass2.first)
                    put("pass2Added", pass2.second)
                }
            }
            f.appendText(o.toString() + "\n")
            // logcat 兜底：外部存储不可用（部分机型/权限策略）时至少还能 adb logcat 抓到。
            // 一页十几个块、单条 2KB 上下，不会撞 4KB 上限。
            android.util.Log.i("MangaOcrDump", o.toString())
        }
    }

    /**
     * 把被 ML Kit 拆散的、**属于同一个气泡**的多个 block 合并回一个语义单元。
     *
     * ## 为什么需要这一步（真机实测）
     * ML Kit 的 `TextBlock` 不是"气泡"级分组，而是它自己的段落判定。气泡里两行
     * 文字只要行距稍大，就会被判成两个 block —— 实测 `jp_fit.cbz` 第 1 页：
     * 3 个气泡返回了 **6 个 Bubble**，于是：
     * ```
     * "佐藤さん、 ちょっと" → "佐藤同学，可以"
     * "来てくれないか。" → "来一下吗？" ← 一句被劈成两半
     * ```
     * 译文本身没译错，但读起来是断的。这一步把它们粘回一句再送去翻译。
     *
     * ## 判据（保守优先，宁可漏合并也不要错合并）
     * - 方向一致（同横排或同竖排）
     * - **间距**：`gap` 落在 `[-h/2, 0.9h]`（h = 前一块高度）。上限 0.9h 是"行距"
     * 与"气泡间距"的分界线 —— 行距通常 < 0.5h，气泡间距通常 > 1.5h。
     * - **重叠**：垂直于排布方向的重叠长度 / 较窄块尺寸 ≥ 0.6。同一气泡内的行
     * 几乎完全重叠；不同气泡通常水平错开，这条能挡掉大部分误合并。
     *
     * 竖排（`vertical=true`）按"列从右往左"处理，方向相反但逻辑对称。
     */
    internal fun mergeFragments(blocks: List<Bubble>): List<Bubble> {
        if (blocks.size < 2) return blocks
        // 横排/竖排分开处理：阅读方向不同，排序方向也不同。
        // 横排按 top 升序（从上往下），竖排按 centerX 降序（从右往左）。
        // 混在一起排序会让竖排的左右列顺序颠倒，拼出来的句子是反的。
        // 横排按 top 升序、竖排按 centerX 降序（从右往左读）。
        // 竖排用 -centerX 转成"升序"，让 mergeToStable 只认一个比较器。
        val mergedH = mergeToStable(blocks.filter { !it.vertical }) { it.rect.top }
        val mergedV = mergeToStable(blocks.filter { it.vertical }) { -it.rect.centerX() }
        return (mergedH + mergedV).sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
    }

    /**
     * 反复合并到块数不再变化（最多 [MAX_MERGE_ROUNDS] 轮）。
     *
     * 真机量化（5 页 / 34 块）：合并后**仍有 8 对块满足 [sameBubble] 判据**，
     * 也就是「同一气泡被切开却没合上」。真机表现就是「嗯，/ 已经开…/ 来了…」这种
     * 一句被拆成三行短句。
     *
     * 根因是旧实现只跟 `out.last` 比**一次**：排序里只要中间插进一个无关块
     * （竖排两列之间夹着别的气泡的块很常见），后面那个本该合并的块就永远轮不到比较。
     *
     * 现在每轮把每个块与 `out` 里**最近 [MERGE_LOOKBACK] 个**比较，并重新排序，直到收敛。
     * 参数取保守值：`sameBubble` 的 gap 上限用 `a.rect.height`，合并后 rect 变高会让判据
     * 略微放宽，轮数/回看都限制住，避免把相邻气泡粘成一片。
     */
    private fun mergeToStable(blocks: List<Bubble>, sortKey: (Bubble) -> Int): List<Bubble> {
        if (blocks.size < 2) return blocks
        var cur = blocks.sortedBy(sortKey)
        repeat(MAX_MERGE_ROUNDS) {
            val next = oneMergePass(cur).sortedBy(sortKey)
            if (next.size == cur.size) return next
            cur = next
        }
        return cur
    }

    /** 扫一遍：每个块与 out 尾部最近 [MERGE_LOOKBACK] 个比，命中就粘上去。 */
    private fun oneMergePass(sorted: List<Bubble>): List<Bubble> {
        val out = ArrayList<Bubble>(sorted.size)
        for (b in sorted) {
            var merged = false
            var j = out.size - 1
            var looked = 0
            while (j >= 0 && looked < MERGE_LOOKBACK) {
                if (sameBubble(out[j], b)) {
                    out[j] = mergeTwo(out[j], b)
                    merged = true
                    break
                }
                j--
                looked++
            }
            if (!merged) out += b
        }
        return out
    }

    /** 回看窗口：2 个足够跨过「中间夹一个无关块」，再大就容易误合。 */
    private const val MERGE_LOOKBACK = 2

    /** 收敛轮数上限。正常 2 轮内稳定，留 3 轮兜病态输入。 */
    private const val MAX_MERGE_ROUNDS = 3

    /** 两段的重叠长度（一维区间交集）。 */
    private fun overlap(a0: Int, a1: Int, b0: Int, b1: Int): Int =
        (minOf(a1, b1) - maxOf(a0, b0)).coerceAtLeast(0)

    private fun sameBubble(a: Bubble, b: Bubble): Boolean {
        if (a.vertical != b.vertical) return false
        return if (a.vertical) {
            // 竖排：列从右往左，b 应在 a 的左边
            val h = a.rect.height().toFloat()
            if (h <= 0f) return false
            val gap = a.rect.left - b.rect.right
            val minH = minOf(h, b.rect.height().toFloat())
            if (minH <= 0f) return false
            val ov = overlap(a.rect.top, a.rect.bottom, b.rect.top, b.rect.bottom).toFloat()
            gap >= -h * MERGE_GAP_NEG && gap <= h * MERGE_GAP_POS && ov / minH >= MERGE_MIN_OVERLAP
        } else {
            // 横排：行从上往下，b 应在 a 的下方
            val h = a.rect.height().toFloat()
            if (h <= 0f) return false
            val gap = b.rect.top - a.rect.bottom
            val minW = minOf(a.rect.width().toFloat(), b.rect.width().toFloat())
            if (minW <= 0f) return false
            val ov = overlap(a.rect.left, a.rect.right, b.rect.left, b.rect.right).toFloat()
            gap >= -h * MERGE_GAP_NEG && gap <= h * MERGE_GAP_POS && ov / minW >= MERGE_MIN_OVERLAP
        }
    }

    private fun mergeTwo(a: Bubble, b: Bubble): Bubble {
        val r = Rect(
            minOf(a.rect.left, b.rect.left),
            minOf(a.rect.top, b.rect.top),
            maxOf(a.rect.right, b.rect.right),
            maxOf(a.rect.bottom, b.rect.bottom),
        )
        // 日文没有词间空格，直接拼就是正确的句子；只在接缝处去掉多余空白，
        // 免得出现 "佐藤さん、 ちょっと 来てくれないか。" 这种双空格。
        return a.copy(
            rect = r,
            text = a.text.trimEnd() + b.text.trimStart(),
            lines = a.lines + b.lines,
        )
    }

    /**
     * 是否日文 —— 交给 [JapaneseText.looksJapanese]（按假名占比判定）。
     *
     * 这里刻意不在本类里内联实现：判据本身要能被单测覆盖，
     * 而 MangaOcr 依赖 ML Kit，JVM 单测跑不起来。
     */
    private fun isJapanese(s: String): Boolean = JapaneseText.looksJapanese(s)

    /**
     * 云端 OCR 文本与本机同一套归一化/闸门：先清 OCR 噪声，再判有内容、再判含假名。
     * 返回清洗后的文本；任一闸门不过返回 null。纯函数，JVM 单测可直接调。
     *
     * 两条链路必须同口径：本机路径在 [recognize] 里走 clean → hasContent → isJapanese，
     * 云端路径原先只 `trim()` + 判空，装饰符/中文层噪声会一路进译文与缓存。
     */
    internal fun normalizeCloudText(raw: String): String? {
        val all = OcrText.clean(raw)
        if (all.isEmpty() || !OcrText.hasContent(all)) return null
        if (!JapaneseText.looksJapanese(all)) return null
        return all
    }

    /**
     * 判断一个文本块是不是竖排。
     *
     * 做法：看每个 line 内部相邻 element 中心的位移 —— 竖排时字符是**上下叠**的
     * （|Δy| 明显大于 |Δx|），横排时是左右排列的。取多数投票，避免个别
     * 异常 element 带偏结果。
     *
     * 为什么不用"整块宽高比"：一个气泡里既有竖排多列、又有单行横排时，
     * 整块宽高比会互相抵消，判不出来。
     */
    private fun isVertical(block: Text.TextBlock): Boolean {
        var votes = 0
        var total = 0
        for (line in block.lines) {
            val boxes = line.elements.mapNotNull { el -> el.boundingBox }
            if (boxes.size < 2) continue
            var dy = 0
            var dx = 0
            for (i in 1 until boxes.size) {
                dy += abs(boxes[i].centerY() - boxes[i - 1].centerY())
                dx += abs(boxes[i].centerX() - boxes[i - 1].centerX())
            }
            total++
            if (dy > dx) votes++
        }
        if (total > 0) return votes * 2 >= total
        // 退化判据一（单列气泡的唯一可靠判据）：整块宽高比。
        // 竖排气泡窄而高，横排气泡宽而扁。ML Kit 常把整列识别成**一个** line，
        // line 内只有一个 element，元素投票和 lines 排列两种判据都会失效 ——
        // 实测「佐藤さん、ちょっと来てくれないか。」就是这么漏判的。
        val bb = block.boundingBox
        if (bb != null && bb.height() > bb.width() * 1.2f) return true
        // 退化判据二：lines 之间的排列（多列并排时成立）。
        // 各列水平并排（y 接近、x 递增）→ 竖排；各行垂直堆叠（x 接近、y 递增）→ 横排。
        val lb = block.lines.mapNotNull { it.boundingBox }
        if (lb.size < 2) return false
        var dy2 = 0
        var dx2 = 0
        for (i in 1 until lb.size) {
            dy2 += abs(lb[i].centerY() - lb[i - 1].centerY())
            dx2 += abs(lb[i].centerX() - lb[i - 1].centerX())
        }
        return dx2 > dy2
    }

    /** 长边超上限时等比缩小；否则原样返回（不复制）。 */
    private fun downscaleIfHuge(src: Bitmap): Bitmap {
        val longSide = maxOf(src.width, src.height)
        if (longSide <= MAX_LONG_SIDE) return src
        val scale = MAX_LONG_SIDE.toFloat() / longSide
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    /**
     * **实验用**：整页放大后重认一遍，统计能补回几个不重叠的气泡。**不参与渲染**。
     *
     * 为什么要放大：真机数据里整本跑批 0.49 秒/页，远快于 ML Kit 单页 200~350ms 的
     * 正常耗时 —— 说明大量页是「快速判空」，小字/竖排在原始尺寸下没被检出。
     *
     * 为什么不做成替换： 已证否过局部放大二次识别（5 页改动 25 处、
     * 改好 5 坏 11，净负）。那次的破坏全部来自**用新结果覆盖旧结果**；
     * 这里只统计"能新增多少"，若救回率够高，正式实现也必须**只补不换**。
     *
     * @return Pair(第二遍认到的总数, 其中不与第一遍重叠的个数)；失败返回 null
     */
    private suspend fun measureSecondPass(
        bmp: Bitmap,
        scale: Float,
        first: List<Bubble>,
    ): Pair<Int, Int>? {
        // 只对「第一遍几乎没认到」的页做实验，避免整批翻倍耗时
        if (first.size > SECOND_PASS_MAX_FIRST) return null
        var up: Bitmap? = null
        return try {
            val f = SECOND_PASS_UPSCALE
            up = Bitmap.createScaledBitmap(
                bmp, (bmp.width * f).toInt().coerceAtLeast(1),
                (bmp.height * f).toInt().coerceAtLeast(1), true,
            )
            val t2 = Tasks.await(
                client().process(InputImage.fromBitmap(up, 0)),
                OCR_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS,
            )
            var total = 0
            var added = 0
            val inv = 1f / (f * scale)
            for (block in t2.textBlocks) {
                val r = block.boundingBox ?: continue
                total++
                val s = block.text.trim()
                if (s.isEmpty() || !OcrText.hasContent(s) || !isJapanese(s)) continue
                val pageRect = Rect(
                    (r.left * inv).toInt(), (r.top * inv).toInt(),
                    (r.right * inv).toInt(), (r.bottom * inv).toInt(),
                )
                if (first.none { overlapsRect(it.rect, pageRect) }) added++
            }
            total to added
        } catch (e: Throwable) {
            null
        } finally {
            if (up != null && !up.isRecycled) up.recycle()
        }
    }

    /** 两个页面坐标矩形是否重叠到「小框一半被盖住」——与 TranslateStore.sameSpot 同口径。 */
    private fun overlapsRect(a: Rect, b: Rect): Boolean {
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (iw <= 0 || ih <= 0) return false
        val inter = iw.toLong() * ih
        val small = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height())
        return small > 0 && inter * 2 >= small
    }

    /** ML Kit 的框是缩小图坐标系，渲染却按原页擦除，不换算就会整体偏移。 */
    private fun toPageRect(r: Rect, scale: Float): Rect {
        if (scale == 1f) return r
        val inv = 1f / scale
        return Rect(
            (r.left * inv).toInt(),
            (r.top * inv).toInt(),
            (r.right * inv).toInt(),
            (r.bottom * inv).toInt(),
        )
    }

    /**
     * OCR 输入长边上限。
     * 2048 是"精度 vs 内存/耗时"的折中：再高对小字帮助有限，却会让
     * 检测+识别两个模型的耗时与内存成倍上涨（ARGB_8888 下 2048×2900 ≈ 24MB 起）。
     */
    private const val MAX_LONG_SIDE = 2048
}

/**
 * 译文获取 + 缓存。
 *
 * ## 为什么是在线（以及它的死穴）
 * 离线日→中翻译模型（几十 MB 起）比上色模型还大，且质量差；在线翻译命中一次就
 * 缓存到磁盘，同一句第二次起不再联网 —— 漫画对白重复度高，缓存命中率其实不错。
 *
 * **实测发现的关键缺陷**：Google 公开 `client=gtx` 端点在**国内网络直接超时**
 * （mumu 与用户同网实测；同期百度 0.13s、阿里云 0.18s 正常）。也就是说旧版
 * "只依赖 gtx" 的设计在用户真实环境里 100% 失败 —— 这是必须换本地后端的根因。
 *
 * ## 后端与一致性
 * 1. **彩云小译**（主）：国内直连可用；`source` 收**数组**，一页气泡一次请求翻完。
 * 方向用 `auto2zh` + `detect`。
 * 2. **Google gtx**（兜底）：海外网络可用；国内超时即失败，不无脑重试。
 * 3. **术语一致性**：翻译前把术语表里的日文形式替换成**私用区占位符**，
 * 译完再换回规范译法 —— 引擎"看不到"这些词，也就没机会乱翻。
 *
 * 失败一律降级（返回空译文由上层显示原文），**不弹错误框、不崩**。
 */
object PageTranslator {

    /**
     * 云端 LLM 通道最近一次失败原因（诊断用）。
     *
     * 为什么不复用 `MangaOcr.lastErr`：那是 `object MangaOcr` 的私有字段，
     * PageTranslator 访问不到；而且两条链路的失败原因不该互相覆盖
     * （OCR 失败会写 MangaOcr.lastErr，云通道失败写这里，排查时才分得清）。
     */
    @Volatile
    var lastCloudError: String? = null
        private set

    /** 彩云小译官方文档公开的测试 Token（不保证可用，仅作兜底默认值）。 */
    const val PUBLIC_TOKEN = "3975l6lr5pcbvidl6jl2"

    private const val CAIYUN_ENDPOINT = "https://api.interpreter.caiyunai.com/v1/translator"
    private const val GOOGLE_ENDPOINT = "https://translate.googleapis.com/translate_a/single"

    /**
     * 单次云端尝试的结果：译文（null = 本端点不通）+ 本次是否鉴权/配置类硬错误。
     *
     * 硬错误分类必须随返回值带出，不能挂在跨批次共享的可变字段上：并发翻译两本书时，
     * 批次 B 的入口重置会清掉批次 A 刚置位的标志（或反向交错），导致 401/403/404 被
     * 误判成传输失败、错冷却端点或错误跳过降级。
     */
    private data class CloudAttemptResult(val translation: Map<String, String>?, val fatal: Boolean)

    /** HTTP 状态码是否属于鉴权/配置类硬错误（401/403/404）；这类错误重试与降级都不会变好。 */
    internal fun cloudFatalStatus(code: Int): Boolean = code == 401 || code == 403 || code == 404

    /**
     * 多端点聚合口径：**只有所有尝试过的端点都是配置类硬错误**，才判本通道 fatal、
     * 不降级到彩云/gtx。
     *
     * 为什么不是 anyFatal（任一硬错误就不降级）：混合失败很常见 —— 首选 401/403/404，
     * 备用 503/429/超时。按 anyFatal 会被首选的硬错误连累，把整页的降级兜底跳过，
     * 页面 0 条译文；而备用端点只是传输不通，彩云/gtx 仍有机会出结果。
     * 单一端点 401 仍是 fatal（`[true] -> true`），保持 368 的原意；只要有任一传输类
     * 失败或成功就不算 fatal、允许降级；一次都没尝试也不算 fatal。
     */
    internal fun cloudFatalAll(results: List<Boolean>): Boolean =
        results.isNotEmpty() && results.all { it }

    /** 单端点失败的记账分类：鉴权/配置硬错误走鉴权冷却，其余走传输退避。纯函数便于单测。 */
    internal enum class FailoverCharge { AUTH, TRANSPORT }

    internal fun chargeFor(fatal: Boolean): FailoverCharge =
        if (fatal) FailoverCharge.AUTH else FailoverCharge.TRANSPORT

    /**
     * 最近一页**实际用的识别通道**，给通知栏/日志显示。
     *
     * 起因：三级 OCR 自动切换后，第②条（公网隧道）失败会静默退回本机 ML Kit ——
     * 队列照跑、页数照涨，但每页气泡从 5~12 掉到 2~4，用户完全看不出来。
     * 把「这一页到底走的哪条」暴露出来，降级就不再无声无息。
     *
     * 取值：`云端#1` / `云端#2` / `本机` / `空`
     */


    private const val MAX_ATTEMPTS = 3
    private val BACKOFF_MS = longArrayOf(500L, 2_000L, 5_000L)

    /**
     * 缓存专用锁。不用 PageTranslator 自身当锁：手动点翻译和后台批量任务
     * 并发时都在抢这把锁，拿对象自身当锁容易和以后加的其它同步块互相牵连。
     * cache 的实例恒为 LinkedHashMap —— 它保留插入序，缓存修剪（留最新
     * 2000 条）依赖这个性质，HashMap 的迭代序无意义，修剪等于乱删。
     */
    private val cacheLock = Any()

    /**
     * 译文缓存条数上限。
     *
     * 原来 2000 条，看着够用，实际一本 200 页的漫画就有 4000+ 句（每页 20 个气泡）——
     * 翻到第 120 页时前 100 页的译文已经被挤出去了，用户往回翻会**重新联网/推理**。
     * 8000 条约 1MB JSON（每条 ~120 字节），加载/落盘都在 IO 线程，成本可忽略；
     * 真正的上限约束是别让一本书把全书库的缓存冲掉，8000 条按一本 4000 句算能装两本。
     */
    private const val CACHE_LIMIT = 8000

    /** A/B 度量日志文件名（JSONL，逐批追加；见 [logAbMeasure]）。 */
    const val AB_LOG_NAME = "translate_ab_log.jsonl"

    /** 句子缓存落盘的最小间隔（见 [save]）。 */
    private const val SAVE_MIN_INTERVAL_MS = 3_000L

    /** 上次成功落盘的时刻（0 = 本次进程还没写过）。 */
    @Volatile
    private var lastSaveAt = 0L

    /** 节流窗口内有过未落盘的写入。 */
    @Volatile
    private var cacheDirty = false

    @Volatile
    private var cache: MutableMap<String, String>? = null

    /**
     * 最近一次翻译**实际用到的术语**（按 ja 去重），阅读器提示用。
     *
     * 为什么要有：内置表 2000+ 条，用户根本不知道这一页命中了哪些、哪些词漏了。
     * 把它显示出来，用户才能自己判断「该往书级术语表补什么」——否则加词全凭感觉。
     * 只统计真正发出去翻的句子；整页走缓存时为空（[lastAllCached] 为 true）。
     */
    @Volatile
    private var lastHits: List<GlossaryEntry> = emptyList()

    /** 最近一次翻译是否整页命中缓存（true = 没发新请求，[lastHits] 无意义）。 */
    @Volatile
    private var lastAllCached = false

    /** 见 [lastHits]。 */
    fun lastTermHits(): List<GlossaryEntry> = lastHits

    /** 见 [lastAllCached]。 */
    fun lastAllCached(): Boolean = lastAllCached

    /** 每次新的翻译请求前重置统计（单句/整页两条入口都要调，否则会串上一次的数）。 */
    private fun resetStats() {
        lastHits = emptyList()
        lastAllCached = true
    }

    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "translate_cache.json")

    /**
     * A/B 度量落盘：每批翻译追加一条 JSONL 元数据，不记原文/译文。
     * 停用 / 启用内置表各翻同一页 → 按 `hash`（输入行哈希）对齐即可对比。
     * 文件超过 1MB 就重建，避免长期使用无限增长。
     */
    private fun logAbMeasure(
        ctx: Context,
        bookKey: String?,
        lines: List<String>,
        cacheHits: Int,
        termHits: Int,
        abOff: Boolean,
    ) {
        runCatching {
            val f = File(ctx.filesDir, AB_LOG_NAME)
            if (f.length() > 1_000_000) f.delete()
            val hash = lines.joinToString("\n").hashCode().toUInt().toString(16)
            val o = org.json.JSONObject()
            o.put("ts", System.currentTimeMillis())
            o.put("ab", abOff)
            o.put("book", bookKey.orEmpty())
            o.put("lines", lines.size)
            o.put("cacheHits", cacheHits)
            o.put("termHits", termHits)
            o.put("hash", hash)
            f.appendText(o.toString() + "\n")
        }
    }

    private fun load(ctx: Context): MutableMap<String, String> {
        // 快路径：已初始化直接返回。volatile 只保证"读到非 null 引用"，
        // 对 map 内容的任何读写仍必须进 synchronized(cacheLock)。
        cache?.let { return it }
        // 文件读取放在锁外：持锁做磁盘 IO 会拖慢所有并发翻译请求。
        // 冷启动竞争时两个线程可能各读一遍文件，只是浪费一次 IO ——
        // 下面锁内的双重检查保证最终只提升一份实例，不会各用各的各写各的。
        val m = runCatching {
            val txt = cacheFile(ctx).takeIf { it.exists() }?.readText().orEmpty()
            if (txt.isBlank()) return@runCatching LinkedHashMap<String, String>()
            val obj = org.json.JSONObject(txt)
            val out = LinkedHashMap<String, String>()
            val it = obj.keys()
            while (it.hasNext()) { val k = it.next(); out[k] = obj.optString(k) }
            out
        }.getOrDefault(LinkedHashMap())
        synchronized(cacheLock) {
            // 双重检查：等锁期间别的线程可能已经放好了
            cache?.let { return it }
            cache = m
            return m
        }
    }

    private fun save(ctx: Context, force: Boolean = false) {
        // 锁内只做内存操作（修剪 + 拷快照），磁盘写入移到锁外，
        // 不阻塞并发的翻译请求。
        val snapshot: List<Pair<String, String>> = synchronized(cacheLock) {
            val c = cache ?: return
            if (c.isEmpty()) return
            // LinkedHashMap 的迭代序就是插入序，从头删最旧的才真正是
            // 「只留最近 2000 条」；HashMap 时代 entries 顺序无意义，
            // takeLast(2000) 其实从未按"最新"修剪过。
            val kit = c.keys.iterator()
            while (c.size > CACHE_LIMIT) {
                kit.next()
                kit.remove()
            }
            c.map { it.key to it.value }
        }
        // ★【节流】：原来是**每页一次**全量落盘。一本 200 页的书就是
        //   200 次「序列化 8000 条 JSON（~1MB）→ AtomicWrite 先 readText 比对旧内容
        //   → 再写 1MB」。而且 AtomicWrite 的内容比对本身要读一遍旧文件，
        //   等于每页 2MB 的磁盘 IO 纯粹为了"把刚翻好的几句存下来"。
        //
        //   现在 3 秒内的多次写入合并成一次；`flushCache` 在整章结束/取消时补最后一次。
        //   代价：进程在节流窗口里被杀，最近 ≤3 秒的**句子缓存**没落盘 —— 那些译文
        //   本身已经写进 TranslateStore 的 manifest（每页一次、原子写），只是下次
        //   别的书遇到同一句要重新请求一次。缓存是加速手段，不是数据，可以丢。
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveAt < SAVE_MIN_INTERVAL_MS) {
            cacheDirty = true
            return
        }
        val obj = org.json.JSONObject()
        for ((k, v) in snapshot) obj.put(k, v)
        val ok = runCatching { AtomicWrite.write(cacheFile(ctx), obj.toString()) }.getOrDefault(false)
        if (ok) {
            lastSaveAt = now
            cacheDirty = false
        }
    }

    /** 把节流窗口里还没落盘的句子缓存立刻写掉（整章翻译结束、取消时调）。 */
    fun flushCache(ctx: Context) {
        if (!cacheDirty) return
        runCatching { save(ctx, force = true) }
    }

    /** 译一句；失败返回 null（调用方显示原文 + 提示）。 */
    suspend fun translate(ctx: Context, ja: String): String? {
        val key = ja.trim()
        if (key.isEmpty()) return null
        resetStats()
        // 单句路径 bookKey 传 null、history 为空；变体前缀必须与 translateBatch
        // 走同一口径（术语版本 / 跨页上下文 / 风格后缀），否则批量写回的句子这里
        // 查不到，或读到旧风格后缀下的陈旧译文。
        val abOff = Prefs.glossaryAbOff(ctx)
        val variant = variantPrefix(ctx, null, emptyList(), abOff)
        // 快速路径同样要过质量闸门，否则会绕过 translateBatch 的校验、交出旧版本落盘的噪声。
        // v0.13.483（R18-5）：先 load（冷启动时含磁盘读取 + JSON 解析）再进锁，
        // 避免把 IO 包在 cacheLock 里阻塞并发的翻译请求（与 load 的注释口径一致）。
        val cachedMap = load(ctx)
        synchronized(cacheLock) { cachedMap[cacheKey(variant, key)] }
            ?.let { TranslationQuality.usable(key, it) }
            ?.let { return it }
        return translateBatch(ctx, listOf(key), null)[key]
    }

    /**
     * 前文窗口的稳定摘要：空 history → ""；非空 → FNV-1a 32 位十六进制短串。
     *
     * 缓存键原来只记「有无 history」，不记内容；同一句原文在不同前序上下文下可能
     * 命中另一上下文产出的旧译。这里把窗口内容压成确定性短哈希拼进变体前缀 ——
     * 不把整段原文塞进键（键过长、且泄露原文）。FNV 是 JVM 上跨进程稳定的哈希，
     * 不引新依赖。
     */
    internal fun historyDigest(history: List<String>): String {
        if (history.isEmpty()) return ""
        var h = 0x811c9dc5u.toInt()
        for (line in history) {
            for (ch in line) {
                h = h xor ch.code
                h = h * 0x01000193
            }
            h = h xor '\n'.code
        }
        return h.toUInt().toString(16)
    }

    /**
     * 句子缓存键的**变体前缀**（不含原句）。
     *
     * 三项都会改变同一段原文的产出，缺一项就等于对应开关"改了不生效"：
     * - `v<术语表版本>`：改术语表 → 旧译文必须失效；
     * - `h<historyDigest>`：开了跨页上下文（history）→ 按窗口内容隔离，不能命中无 history、
     *   也不能命中别的上下文的缓存；
     * - `s<hash>`：翻译风格后缀 → 同上。
     *
     * ★ 后缀 / 摘要为空时刻意**不加任何标记**：键与旧版本逐字节一致，老缓存继续命中。
     *   这条被 `PageTranslatorCacheVariantTest` 钉住——向后兼容是这个改动的前提。
     */
    internal fun cacheVariant(ver: Long, history: List<String>, styleSuffix: String): String {
        val digest = historyDigest(history)
        return "v$ver" +
            (if (digest.isEmpty()) "" else "h$digest") +
            (if (styleSuffix.isEmpty()) "" else "s" + styleSuffix.hashCode().toUInt().toString(16))
    }

    /** 内部缓存键：变体前缀 + 原句。对外返回的 Map 永远只用原句当 key。 */
    internal fun cacheKey(variant: String, s: String): String = "$variant|$s"

    /**
     * 缓存变体前缀（术语版本 / 跨页上下文 / 风格后缀），单句与批量两条入口共用同一口径：
     * 一边按后缀隔离、另一边按裸前缀查，就会出现"存了查不到"或读到旧后缀下的陈旧译文。
     */
    private fun variantPrefix(
        ctx: Context,
        bookKey: String?,
        history: List<String>,
        abOff: Boolean,
    ): String {
        val ver = if (abOff) -1L else (bookKey?.let { GlossaryStore.version(ctx, it) } ?: 0L)
        val suffix = runCatching { Prefs.llmStyleSuffix(ctx) }.getOrDefault("")
        return cacheVariant(ver, history, suffix)
    }

    /**
     * 批量译一批句子，返回「原句 → 译文」。缓存命中的直接跳过不发请求。
     * 彩云整批失败才逐句走 Google gtx 兜底。
     *
     * 缓存 key 带 `v<术语表版本>|` 前缀：术语表一改旧译文自动失效 ——
     * 不带版本的话，用户改了译法仍命中旧缓存，且完全看不出为什么没生效。
     * **前缀只在内部存储用，返回给调用方的 Map 的 key 永远是原句**；
     * 这一点搞错，整条翻译链路会静默失效（上层全按原句取译文）。
     */
    private suspend fun translateBatch(
        ctx: Context,
        lines: List<String>,
        bookKey: String?,
        history: List<String> = emptyList(),
    ): Map<String, String> {
        // 版本号每批次只取一次：它要读术语表文件，逐句读就太浪费了。
        // bookKey 为 null 时按版本 0 处理，与单句路径行为一致。
        // A/B：临时停用内置术语表时版本取 -1，缓存前缀与正常态分开，
        // 否则「停用后」和「启用时」的译文会互相命中，对比直接失效。
        val abOff = Prefs.glossaryAbOff(ctx)
        // 跨页上下文与风格后缀都进缓存键（口径见 [variantPrefix]）：history / 风格一变，
        // 旧译文必须失效，否则重翻会命中旧缓存，开关等于没生效。后缀为空时
        // [cacheVariant] 刻意不加标记，老缓存继续命中。
        val variant = variantPrefix(ctx, bookKey, history, abOff)
        fun keyOf(s: String) = cacheKey(variant, s)

        // 命中检测放进锁内：裸 map 并发读写会 CME 或丢条目。
        // 按调用顺序逐句判断，天然对 lines 里的重复句去重。
        val hits: LinkedHashMap<String, String>
        val missing: List<String>
        // v0.13.483（R18-5）：冷启动的 load（读文件 + JSON 解析）放在锁外，
        // 锁内只做纯内存的命中检查，避免两个并发翻译在首句互相堵磁盘 IO。
        val cached = load(ctx)
        synchronized(cacheLock) {
            hits = LinkedHashMap()
            val ms = ArrayList<String>()
            for (line in lines) {
                // 缓存值也要过闸门。旧版本已经把带 `>` /「，5 」的
                // 坏译文写进盘了，只防「写」不防「读」的话，用户升级后重翻那一页
                // 依旧命中老噪声，闸门等于没生效。
                // - 能无损修好的（首尾装饰符）直接用，不必联网重译；
                // - 修不好的当 miss，重新走通道，新译文会覆盖同 key 的旧值。
                val v = cached[keyOf(line)]?.let { TranslationQuality.usable(line, it) }
                if (v != null) hits[line] = v
                else if (line !in ms) ms.add(line)
            }
            missing = ms
        }
        if (missing.isEmpty()) {
            logAbMeasure(ctx, bookKey, lines, hits.size, 0, abOff)
            return hits
        }

        // ★ effective 而不是 load：内置通用术语表也要参与（书级同名词条优先）。
        // A/B 停用内置表时直接给空表，等价于「完全不用术语表」。
        val glossary = if (abOff) emptyList<GlossaryEntry>()
        else bookKey?.let { GlossaryStore.effective(ctx, it) }.orEmpty()
        val (maskedRaw, legend) = TermMasker.mask(missing, glossary)
        // ★ 敬称必须在掩码**之后**剥：`奥さん`/`神様`/`彼氏` 这类已词汇化的条目
        // 已经变成占位符，不会被当成「名字 + さん」切掉（详见 stripHonorifics 注释）。
        val masked = TermMasker.stripHonorifics(maskedRaw)
        // ★ prompt 只带本批真正用到的条目：内置表几百条，整表进 prompt 会顶爆提示词预算。
        val usedGlossary = TermMasker.entriesUsed(missing, glossary)
        // 命中统计：只统计这一批真正发出去翻的句子，阅读器据此提示「命中了哪些术语」。
        if (usedGlossary.isNotEmpty()) {
            lastHits = (lastHits + usedGlossary).distinctBy { it.ja }
        }
        lastAllCached = false
        logAbMeasure(ctx, bookKey, lines, hits.size, usedGlossary.size, abOff)

        // 通道优先级：本地 LLM（完全离线）→ 彩云 → gtx 兜底。
        // LlmBackends.active 在 native 后端没装时恒为 null，行为与之前完全一致；
        // 装上之后这里就是零成本生效的第一入口。
        // 兜底加载：App 启动预热失败/被杀后，第一次翻译就地补加载（幂等，几秒）；
        // 没下载模型时 prepare 内部 selectedModel 为 null 直接 false，无额外开销。
        runCatching {
            com.dsh.comic.llm.LlmBackends.get(com.dsh.comic.llm.LlamaCppTranslator.id)
                ?.takeIf { !it.isReady() }
                ?.prepare()
        }
        // 1) 本地 LLM（完全离线）：
        //    - 小批切分（LlmBatchPlan.LOCAL_MAX_LINES）规避小模型整页照抄/截断/行数漂移；
        //    - 批内坏行（照抄/假名/英文漂移/占位符或开关残留/空输出）单句重问一次；
        //    - 返回的 map 只含通过质量闸门的行，未覆盖的行继续按 云端 LLM → 彩云 → gtx 降级，
        //      绝不让坏行漏给用户（以前 fromLocal 非空就整批短路，坏行被 drop 后无兜底）。
        val fresh = LinkedHashMap<String, String>()
        val local = LlmBackends.active()
        val cloudFirst = Prefs.translateCloudFirst(ctx)
        var fatalCloud = false

        suspend fun runLocal(remaining: List<String>) {
            if (remaining.isEmpty() || local == null) return
            val (m, l, g) = remask(remaining, missing, masked, legend, usedGlossary, glossary)
            val raw = runCatching {
                translateViaLocal(local, g, m, remaining, l, history)
            }.getOrNull()
            raw?.let { sanitize(it) }?.let { fresh.putAll(it) }
        }

        suspend fun runCloud(remaining: List<String>): Boolean {
            if (remaining.isEmpty()) return false
            val (cloudMap, fatal) = cloudWithRetry(
                ctx, glossary, remaining, missing, masked, legend, usedGlossary, history,
            )
            if (cloudMap.isNotEmpty()) fresh.putAll(cloudMap)
            return fatal
        }

        if (cloudFirst) {
            // 可选：云端大模型优先（云端 LLM → 本地 LLM → 彩云 → gtx），公开版默认 false。
            // 云端配置类硬错误（401/403/404）只跳过云端；之后仍可走本地，彩云/gtx 不误走。
            fatalCloud = runCloud(missing)
            val afterCloud = missing.filter { it !in fresh }
            if (afterCloud.isNotEmpty()) runLocal(afterCloud)
        } else {
            // 默认：本地模型优先（本地 LLM → 云端 LLM → 彩云 → gtx）。
            if (local != null) runLocal(missing)
            val afterLocal = missing.filter { it !in fresh }
            if (afterLocal.isNotEmpty()) fatalCloud = runCloud(afterLocal)
        }

        // 3) 彩云：剩余行仍不为空且云端没有配置类硬错误
        val afterCloud = missing.filter { it !in fresh }
        if (afterCloud.isNotEmpty() && !fatalCloud) {
            val (mRem, lRem, _) = remask(afterCloud, missing, masked, legend, usedGlossary, glossary)
            caiyun(ctx, mRem, afterCloud, lRem)?.let { sanitize(it) }?.let { fresh.putAll(it) }
        }

        // 4) Google gtx（最后兜底，逐句翻，不用掩码）
        val afterCaiyun = missing.filter { it !in fresh }
        if (afterCaiyun.isNotEmpty() && !fatalCloud) {
            googleGtx(afterCaiyun)?.let { sanitize(it) }?.let { fresh.putAll(it) }
        }

        if (fresh.isNotEmpty()) {
            // 写回必须在锁内（cached 是共享裸 map）；fresh 的 key 是原句，
            // 落缓存时换成带版本前缀的内部 key。锁内只做内存写，
            // 磁盘落盘由 save 在锁外完成。
            val shared = load(ctx)
            synchronized(cacheLock) {
                for ((orig, zh) in fresh) shared[keyOf(orig)] = zh
            }
            save(ctx)
        }
        // 最终返回必须先按前缀拼出内部 key 再逐句取值，对外 key 用原句 ——
        // 旧的 filterKeys { it in lines } 是拿原句去比带前缀的 key，
        // 加了前缀后会永远返回空 map。
        val sharedOut = load(ctx)
        return synchronized(cacheLock) {
            val out = LinkedHashMap<String, String>()
            for (line in lines) sharedOut[keyOf(line)]?.let { out[line] = it }
            out
        }
    }

    /**
     * 单次请求的句子上限。
     *
     * 彩云的 `target` 数组长度上限没有公开文档。一页气泡通常只有几条，但长页/双页
     * 可能几十条 —— 一旦被服务端截断，`target.length != masked.size` 会让**整批**
     * 判失败，而国内 gtx 兜底本来就不通，等于这一页全空。保守按 20 条分批。
     */
    private const val MAX_BATCH = 20

    /**
     * 质量闸门：**先无损修复、再判坏**；坏行丢掉（不进缓存），坏行过半整通道判失败 → 下一级降级。
     *
     * 为什么必须在这里做：缓存键只看原句 + 术语表版本，坏译文一旦落盘就永久命中，
     * 用户重翻也拿不到正确结果（详见 [TranslationQuality] 的类注释）。
     *
     * 三个通道（本地 LLM / 彩云 / gtx）都过这一道，所以修复也必须放
     * 在这里而不是只在 LlmPrompt.parseOutput —— 在线译文同样会带 `>` 之类的噪声。
     * 顺序不能反：先 repair 再 mostlyBroken，否则「每句结尾都挂一个 >」会被当成
     * 系统性坏掉整页退回在线，而它其实只是首尾装饰符、剥掉就是好译文。
     */
    private fun sanitize(m: Map<String, String>): Map<String, String>? {
        if (m.isEmpty()) return null
        val fixed = LinkedHashMap<String, String>(m.size)
        for ((ja, zh) in m) fixed[ja] = TranslationQuality.repair(zh)
        if (TranslationQuality.mostlyBroken(fixed.entries.map { it.key to it.value })) return null
        val out = LinkedHashMap<String, String>(fixed.size)
        for ((ja, zh) in fixed) if (!TranslationQuality.broken(ja, zh)) out[ja] = zh
        return out.takeIf { it.isNotEmpty() }
    }

    /**
     * 给「降级通道剩下的行」重新准备掩码文本 / 占位符对照 / 命中术语。
     *
     * 未降级时（remaining 与原始 missing 完全相同）直接复用原批次结果，保持与旧行为逐字节一致；
     * 只有本地模型部分覆盖后才重新掩码（Token 编号可能不同，但 legend 同步重建，unmask 仍一致）。
     */
    private fun remask(
        remaining: List<String>,
        allLines: List<String>,
        maskedAll: List<String>,
        legendAll: Map<String, String>,
        usedAll: List<GlossaryEntry>,
        glossary: List<GlossaryEntry>,
    ): Triple<List<String>, Map<String, String>, List<GlossaryEntry>> {
        if (remaining == allLines) return Triple(maskedAll, legendAll, usedAll)
        val (mRaw, lg) = TermMasker.mask(remaining, glossary)
        val m = TermMasker.stripHonorifics(mRaw)
        val used = TermMasker.entriesUsed(remaining, glossary)
        return Triple(m, lg, used)
    }

    /**
     * 云端 LLM（OpenAI 兼容端点，典型是自建 Sakura）。
     *
     * 与 [caiyun]/[googleGtx] 那两级「通用机翻」的本质区别：这一级**复用本地 LLM
     * 那一整套** —— 同样的 `LlmPrompt.build`（术语表 / 跨页上下文 / 占位符对照）、
     * 同样的 `TermMasker.unmask`、同样的 `sanitize` 质量闸门。只有模型规模与推理
     * 位置不同（见 `）。
     *
     * 失败一律返回 null → 调用方降级到彩云/gtx。**绝不返回空 map**：
     * 空 map 会让上层以为「这页没文字」，和「通道失败」在日志上分不开。
     *
     * 超时：连接 8s / 读取 60s。单页总预算是 `TranslateRunner.PAGE_BUDGET_MS = 120s`，
     * 60s 已经吃了一半，所以**重试只对 429/5xx 做 1 次**，不用彩云那套 3 次退避。
     */
    /**
     * 云端大模型：整页批 + 质量闸门 + 坏行单句重问（含一次人名音译提示）。
     *
     * 与本地 [translateViaLocal] 同一套质量口径：首轮整批返回的行逐句 `usable`，
     * 不合格的行（假名残留/照抄/空输出…）再单句重问，仍不合格才交给下一级通道。
     * 只有首轮真的拿到响应才重问坏行；首轮全失败（网络/端点挂）直接降级，避免逐句撞超时。
     *
     * @return (通过闸门的行, 是否配置类硬错误)
     */
    private suspend fun cloudWithRetry(
        ctx: Context,
        glossary: List<GlossaryEntry>,
        remaining: List<String>,
        allLines: List<String>,
        maskedAll: List<String>,
        legendAll: Map<String, String>,
        usedAll: List<GlossaryEntry>,
        history: List<String>,
    ): Pair<Map<String, String>, Boolean> {
        if (remaining.isEmpty()) return emptyMap<String, String>() to false
        val (mRem, lRem, gRem) = remask(remaining, allLines, maskedAll, legendAll, usedAll, glossary)
        val first = runCatching {
            cloudLlm(ctx, gRem, mRem, remaining, lRem, history)
        }.getOrNull()
        if (first?.fatal == true) return emptyMap<String, String>() to true
        val raw = first?.translation ?: return emptyMap<String, String>() to false
        val good = LinkedHashMap<String, String>()
        val badIdx = ArrayList<Int>()
        for (i in remaining.indices) {
            val ja = remaining[i]
            val zh = raw[ja]
            val usable = zh?.let { TranslationQuality.usable(ja, it) }
            if (usable != null) good[ja] = usable else badIdx.add(i)
        }
        var fatal = false
        for (idx in badIdx) {
            if (fatal) break
            val ja = remaining[idx]
            val (m1, l1, g1) = remask(listOf(ja), allLines, maskedAll, legendAll, usedAll, glossary)
            // 第一次单句重问（极简直译指令）
            val r1 = runCatching {
                cloudLlm(ctx, g1, m1, listOf(ja), l1, emptyList(), retry = true)
            }.getOrNull()
            if (r1?.fatal == true) { fatal = true; break }
            val ok1 = r1?.translation?.get(ja)?.let { TranslationQuality.usable(ja, it) }
            if (ok1 != null) {
                good[ja] = ok1
                continue
            }
            // 第二次：带「人名地名用中文音译，不要保留假名」提示
            val r2 = runCatching {
                cloudLlm(ctx, g1, m1, listOf(ja), l1, emptyList(), retry = true, nameHint = true)
            }.getOrNull()
            if (r2?.fatal == true) { fatal = true; break }
            val ok2 = r2?.translation?.get(ja)?.let { TranslationQuality.usable(ja, it) }
            if (ok2 != null) good[ja] = ok2
        }
        return good to fatal
    }

    private suspend fun cloudLlm(
        ctx: Context,
        glossary: List<GlossaryEntry>,
        masked: List<String>,
        originals: List<String>,
        legend: Map<String, String>,
        history: List<String> = emptyList(),
        retry: Boolean = false,
        nameHint: Boolean = false,
    ): CloudAttemptResult = withContext(Dispatchers.IO) {
        if (!Prefs.cloudLlmOn(ctx)) return@withContext CloudAttemptResult(null, false)

        // **多端点保底**。
        //
        // 原来只打「当前配置」这一个端点。一旦它坏了（模型名填错 → Ollama 404、
        // 电脑关机、网关挂了），整页就废了 —— 而且配置类错误会跳过彩云，
        // 于是那一页 0 条译文（实测：第 6 页烧 108 秒、译文 0）。
        //
        // 现在按「当前端点 → 其余已配置端点」的顺序依次试，任意一个成功就用它。
        // 典型组合：家里 Sakura（快）→ VPS 网关（出门可用）→ DeepSeek（兜底）。
        // 只有全部端点都失败才返回 null，交给上层决定要不要降级彩云。
        //
        // 排序与熔断交给 [CloudFailover]：它早就有这套逻辑（连续 3 次传输失败后
        // 指数冷却、401/403 直接冷 30 分钟、成功一次退一半），却一直没接线 ——
        // 生产走的是这里自己写的简版（当前端点优先 + 上次成功的排最前 sticky），
        // **缺熔断**：端点挂掉之后每一页都要重新撞一次 connectTimeout，
        // 一章 158 页就是 158 次白等（8 秒 × 158 ≈ 21 分钟）。
        // 现在 order 给顺序（当前配置优先 + sticky + 冷却中的排最后，**不剔除**），
        // 成功/失败回写给它，跨页跨书都记得住。
        val profiles = Prefs.cloudProfiles(ctx)
        if (profiles.isEmpty()) return@withContext CloudAttemptResult(null, false)
        val endpoints = profiles.mapIndexed { i, p ->
            CloudFailover.Endpoint(name = p.name, url = p.url, model = p.model, index = i)
        }
        val tryOrder = CloudFailover.order(endpoints, Prefs.cloudProfileIndex(ctx))
        if (tryOrder.isEmpty()) return@withContext CloudAttemptResult(null, false)

        val fatalFlags = ArrayList<Boolean>()
        for ((idx, ep) in tryOrder.withIndex()) {
            val prof = profiles.getOrNull(ep.index) ?: continue
            val res = cloudLlmOnce(
                ctx, prof.url, prof.key, prof.model, glossary, masked, originals, legend, history,
                retry = retry, nameHint = nameHint,
            )
            if (res.translation != null) {
                CloudFailover.onSuccess(ep.id)
                // 任意端点成功都清掉旧错误（含首选端点成功的情况）：
                // 之前只在 idx>0 清，一次备用救回后首选恢复，诊断提示里仍挂着旧错误。
                lastCloudError = null
                return@withContext res
            }
            // 鉴权/配置类硬错误（401/403/404）与传输失败分开记：
            // 前者换个模型才会好，冷却 30 分钟；后者是端点不可用，指数退避。
            // 分类只认本次返回的 fatal，不读跨批次共享字段。
            fatalFlags += res.fatal
            when (chargeFor(res.fatal)) {
                FailoverCharge.AUTH -> CloudFailover.onAuthFailure(ep.id)
                FailoverCharge.TRANSPORT -> CloudFailover.onTransportFailure(ep.id)
            }
            if (idx < tryOrder.size - 1) {
                android.util.Log.w("Translate", "端点 ${prof.name} 失败（${lastCloudError}），换下一个")
            }
        }
        CloudAttemptResult(null, cloudFatalAll(fatalFlags))
    }

    /** 打**单个**端点；返回 null 表示这个端点不行（原因写 [lastCloudError]）。 */
    private suspend fun cloudLlmOnce(
        ctx: Context,
        url: String,
        key: String,
        model: String,
        glossary: List<GlossaryEntry>,
        masked: List<String>,
        originals: List<String>,
        legend: Map<String, String>,
        history: List<String>,
        retry: Boolean = false,
        nameHint: Boolean = false,
    ): CloudAttemptResult = withContext(Dispatchers.IO) {

        // Sakura 系端点用它的专调人设（v2.0 模型走 user-only 格式），其余端点用通用 prompt。
        // 判定规则收在 LlmPrompt.styleFor 里（含 v2/2.0 关键词区分），单测钉住。
        val style = LlmPrompt.styleFor(url, model)

        val bundle = if (retry && masked.size == 1) {
            LlmPrompt.buildRetry(masked[0], legend, style, Prefs.llmStyleSuffix(ctx), nameHint = nameHint)
        } else {
            LlmPrompt.build(glossary, history, masked, legend, style, Prefs.llmStyleSuffix(ctx))
        }
        // 主流通用大模型上下文更长：单页整批输出上限放宽到 4096；Sakura 保持 2048。
        val cap = if (style == LlmPrompt.STYLE_GENERIC) {
            com.dsh.comic.llm.CloudLlmRequest.MODERN_MAX_TOKENS_CAP
        } else {
            com.dsh.comic.llm.CloudLlmRequest.MAX_TOKENS_CAP
        }
        val body = com.dsh.comic.llm.CloudLlmRequest.body(
            model = model,
            system = bundle.system,
            user = bundle.user,
            maxTokens = com.dsh.comic.llm.CloudLlmRequest.estimateMaxTokens(masked, cap),
            userOnly = bundle.userOnly,
            maxTokensCap = cap,
        )

        var attempt = 0
        while (attempt <= 1) {                       // 首次 + 最多 1 次重试
            attempt++
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(com.dsh.comic.llm.CloudLlmPresets.endpoint(url)).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    // 文本请求很小：连不上就是不在同一网络，3 秒足够判断，别白等
                    connectTimeout = 3_000
                    readTimeout = 60_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (cloudFatalStatus(code)) {
                    // 鉴权/配置类硬错误：key 错、模型名/端点路径不对。重试与降级都不会变好，
                    // 随结果带出 fatal，由外层决定冷 30 分钟并跳过后面的彩云/gtx。
                    lastCloudError = if (code == 404) {
                        "云端 LLM 返回 404：模型名或端点路径不对"
                    } else {
                        "云端 LLM 鉴权失败（$code）：请检查 API Key"
                    }
                    return@withContext CloudAttemptResult(null, true)
                }
                if (code == 429 || code >= 500) {
                    if (attempt <= 1) { backoff(attempt); continue }
                    lastCloudError = "云端 LLM 限流/服务错误（$code）"
                    return@withContext CloudAttemptResult(null, false)
                }
                if (code !in 200..299) {
                    lastCloudError = "云端 LLM 返回 $code"
                    return@withContext CloudAttemptResult(null, false)
                }
                val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val content = com.dsh.comic.llm.CloudLlmRequest.extractContent(raw)
                    ?: run {
                        lastCloudError = "云端 LLM 响应里没有 choices[0].message.content"
                        return@withContext CloudAttemptResult(null, false)
                    }
                // ★ 行数校验：半截结果会污染缓存（缓存 key 只看原句+术语表版本，落盘即永久命中）
                val lines = LlmPrompt.parseOutput(content, masked.size)
                    ?: run {
                        lastCloudError = "云端 LLM 行数不符（期望 ${masked.size}）"
                        return@withContext CloudAttemptResult(null, false)
                    }
                val m = LinkedHashMap<String, String>()
                for (i in masked.indices) {
                    val zh = TermMasker.unmask(lines[i].trim(), legend)
                    if (zh.isNotEmpty()) m[originals[i]] = zh
                }
                return@withContext CloudAttemptResult(m.takeIf { it.isNotEmpty() }, false)
            } catch (e: CancellationException) {
                // 协程取消必须原样上抛：不能被下面的 Exception 当普通失败吞掉降级。
                throw e
            } catch (e: SocketTimeoutException) {
                lastCloudError = "云端 LLM 超时"
                if (attempt <= 1) { backoff(attempt); continue }
                return@withContext CloudAttemptResult(null, false)
            } catch (e: Exception) {
                lastCloudError = "云端 LLM 异常：${e.javaClass.simpleName}"
                return@withContext CloudAttemptResult(null, false)
            } finally {
                conn?.disconnect()
            }
        }
        CloudAttemptResult(null, false)
    }

    /**
     * 走本地 LLM 翻一批。失败返回 null（调用方降级到在线通道）。
     *
     * [originals] 是原句、[masked] 是掩码后的句子，同索引对应 ——
     * 缓存与返回值都用**原句**当 key，与 [caiyun] 的口径完全一致
     * （掩码句当 key 的教训见 [translateBatch] 的注释）。
     */
    private suspend fun translateViaLocal(
        local: LlmTranslator,
        glossary: List<GlossaryEntry>,
        masked: List<String>,
        originals: List<String>,
        legend: Map<String, String>,
        history: List<String> = emptyList(),
    ): Map<String, String>? = withContext(Dispatchers.IO) {
        if (!local.prepare()) return@withContext null
        // 跨页上下文：整章执行器逐页累积「上一页末两句 原文→译文」，由调用方按开关决定是否传。
        // prompt 风格随当前选中的模型走：Sakura 系模型用它自己的训练人设，其余走通用。
        val selectedModel = com.dsh.comic.llm.LlmRuntime.appContext
            ?.let { com.dsh.comic.llm.LlmRuntime.selectedModel(it) }
        val modelId = selectedModel?.id.orEmpty()
        val style = LlmPrompt.styleFor("", modelId)
        // 旗舰档大模型（7B/8B）整页 10 行一批；其余模型/未匹配到清单的自定义导入仍按 4 行小批。
        val maxLines = com.dsh.comic.llm.LlmBatchPlan.maxLinesFor(selectedModel?.largeBatch == true)
        // 本地通道不接 Context，从 LlmRuntime 取 appContext（prepare 已保证它非空）；
        // 万一取不到就传空后缀，宁可不追加也不传错东西进 prompt。
        val styleSuffix = com.dsh.comic.llm.LlmRuntime.appContext
            ?.let { Prefs.llmStyleSuffix(it) }.orEmpty()
        val out = LinkedHashMap<String, String>()
        // P1：小批切分。端侧内置模型都是 ≤3B 的 GGUF，整页一次给容易出现整批照抄、
        // 320-token 截断、行数漂移；按 LlmBatchPlan.LOCAL_MAX_LINES 切小批，批内再用单句重问兜底。
        for (range in com.dsh.comic.llm.LlmBatchPlan.partitions(masked.size, maxLines)) {
            val chunkMasked = masked.subList(range.first, range.last + 1)
            val chunkOut = localChunk(local, glossary, chunkMasked, legend, history, style, styleSuffix)
            for (k in chunkMasked.indices) {
                val idx = range.first + k
                val ja = originals[idx]
                val fromBatch = chunkOut?.getOrNull(k)?.let { TranslationQuality.usable(ja, it) }
                if (fromBatch != null) {
                    out[ja] = fromBatch
                    continue
                }
                // 行数漂移 / 坏行（照抄、假名、英文漂移、占位符或 /no_think 残留…）→ 单句重问一次。
                // 单句重问走极简直译指令（LlmPrompt.buildRetry），对照实验救回率显著更高。
                val single = localChunk(
                    local, glossary, listOf(masked[idx]), legend, emptyList(), style, styleSuffix,
                    retry = true,
                )
                val retried = single?.getOrNull(0)?.let { TranslationQuality.usable(ja, it) }
                if (retried != null) {
                    out[ja] = retried
                    continue
                }
                // 第一次单句重问仍坏：多为残留假名的专名/助词（リリィ也爱你、龙母よ）。
                // 再给一次带「人名地名用中文音译、不要保留假名」的单句机会（仅失败行多一次调用）。
                // Sakura v2.0 的 buildRetry 退回 build，重试两次完全等价，跳过。
                if (style != LlmPrompt.STYLE_SAKURA_V2) {
                    val second = localChunk(
                        local, glossary, listOf(masked[idx]), legend, emptyList(), style, styleSuffix,
                        retry = true, nameHint = true,
                    )
                    val rescued = second?.getOrNull(0)?.let { TranslationQuality.usable(ja, it) }
                    if (rescued != null) out[ja] = rescued
                }
            }
        }
        out.takeIf { it.isNotEmpty() }
    }

    /**
     * 本地 LLM 翻一个小批：组装 prompt → 推理 → 按行 unmask。
     * 行数不符 / 推理失败一律返回 null（调用方降级到单句重问或在线通道）。
     */
    private suspend fun localChunk(
        local: LlmTranslator,
        glossary: List<GlossaryEntry>,
        maskedLines: List<String>,
        legend: Map<String, String>,
        history: List<String>,
        style: String,
        styleSuffix: String,
        retry: Boolean = false,
        nameHint: Boolean = false,
    ): List<String>? {
        val bundle = if (retry && maskedLines.size == 1) {
            LlmPrompt.buildRetry(maskedLines[0], legend, style, styleSuffix, nameHint = nameHint)
        } else {
            LlmPrompt.build(glossary, history, maskedLines, legend, style, styleSuffix)
        }
        val lines = local.translate(maskedLines, bundle) ?: return null
        if (lines.size != maskedLines.size) return null
        return lines.map { TermMasker.unmask(it.trim(), legend) }
    }

    /**
     * 彩云小译：带术语掩码与瞬时错误重试；超过 [MAX_BATCH] 时自动分批。
     */
    private suspend fun caiyun(
        ctx: Context,
        masked: List<String>,
        originals: List<String>,
        legend: Map<String, String>,
    ): Map<String, String>? = withContext(Dispatchers.IO) {
        if (masked.size <= MAX_BATCH) {
            return@withContext caiyunOnce(ctx, masked, originals, legend)
        }
        val out = LinkedHashMap<String, String>()
        var i = 0
        while (i < masked.size) {
            val end = minOf(i + MAX_BATCH, masked.size)
            // 任一批失败就整批放弃交给兜底：只落一半译文会让缓存状态前后不一致
            val part = caiyunOnce(ctx, masked.subList(i, end), originals.subList(i, end), legend)
                ?: return@withContext null
            out.putAll(part)
            i = end
        }
        out
    }

    /**
     * 单批请求（原 caiyun 主体）。
     *
     * [originals] 与 [masked] 同索引对应：请求发的是掩码句，但缓存与调用方都按原句
     * 查，所以回填时必须用原句当 key，否则带术语的句子永远命中不到。
     */
    private suspend fun caiyunOnce(
        ctx: Context,
        masked: List<String>,
        originals: List<String>,
        legend: Map<String, String>,
    ): Map<String, String>? = withContext(Dispatchers.IO) {
        val token = Prefs.caiyunToken(ctx)
        for (attempt in 0 until MAX_ATTEMPTS) {
            var conn: HttpURLConnection? = null
            try {
                val body = org.json.JSONObject().apply {
                    put("source", JSONArray(masked))
                    put("trans_type", "auto2zh")
                    put("detect", true)
                    put("media", "text")
                }
                conn = (URL(CAIYUN_ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8_000
                    readTimeout = 15_000
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("X-Authorization", "token $token")
                    doOutput = true
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.use { it.readBytes() }?.toString(Charsets.UTF_8).orEmpty()

                // 永久错误：Token 无效/无权限 —— 重试没意义，直接交兜底
                if (code == 401 || code == 403) return@withContext null
                if (code !in 200..299) {
                    // 瞬时错误（服务端/限流）才退避重试
                    if ((code in 500..599 || code == 429) && attempt < MAX_ATTEMPTS - 1) {
                        backoff(attempt)
                        continue
                    }
                    return@withContext null
                }
                val obj = org.json.JSONObject(text)
                if (obj.optInt("rc", -1) != 0) return@withContext null
                val target = obj.optJSONArray("target") ?: return@withContext null
                if (target.length() != masked.size) return@withContext null
                val m = LinkedHashMap<String, String>()
                for (i in 0 until target.length()) {
                    val zh = TermMasker.unmask(target.optString(i).trim(), legend)
                    if (zh.isNotEmpty()) m[originals[i]] = zh
                }
                return@withContext m
            } catch (t: CancellationException) {
                // 协程取消必须原样上抛：不能被下面的 Throwable 当普通失败吞掉降级。
                throw t
            } catch (t: SocketTimeoutException) {
                if (attempt == MAX_ATTEMPTS - 1) return@withContext null
                backoff(attempt)
            } catch (t: IOException) {
                if (attempt == MAX_ATTEMPTS - 1) return@withContext null
                backoff(attempt)
            } catch (t: Throwable) {
                return@withContext null
            } finally {
                conn?.disconnect()
            }
        }
        null
    }

    /** Google 公开 gtx 端点逐句翻（无 key）。国内超时即失败，由上层降级。 */
    private suspend fun googleGtx(lines: List<String>): Map<String, String>? =
        withContext(Dispatchers.IO) {
            val m = LinkedHashMap<String, String>()
            // ★【别把整页预算烧在一句句的超时上】。
            //
            //   这个端点在**国内网络下必然全句超时**（真机实测，与用户同网）。
            //   原来的写法对每一句各重试 3 次 × 8 秒：一页 10 句 = 30 次连接 × 8 秒
            //   ≈ 4 分钟，直接把 `TranslateRunner.PAGE_BUDGET_MS`（120 秒）吃穿，
            //   整页变成"超时失败"，而且下一句照样从头再撞一遍。
            //
            //   现在：某一句**彻底失败**（重试耗尽）就认为这条通道不通，放弃本批剩下的。
            //   语义不变（返回已成功的那几句），但把最坏情况从「N 句 × 24 秒」压到
            //   「1 句 × 24 秒」。这条通道本来就是最后的兜底，不通就该快点交差。
            var gaveUp = false
            for (key in lines) {
                if (gaveUp) break
                val url = "$GOOGLE_ENDPOINT?client=gtx&sl=ja&tl=zh-CN&dt=t&q=" +
                    URLEncoder.encode(key, "UTF-8")
                for (attempt in 0 until MAX_ATTEMPTS) {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 8_000
                            readTimeout = 8_000
                            setRequestProperty("User-Agent", "Mozilla/5.0")
                        }
                        val out = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                        val sb = StringBuilder()
                        runCatching {
                            val arr = JSONArray(out)
                            val sentences = arr.optJSONArray(0)
                            if (sentences != null) {
                                for (i in 0 until sentences.length()) {
                                    sb.append(sentences.optJSONArray(i)?.optString(0).orEmpty())
                                }
                            }
                        }
                        val zh = sb.toString().trim()
                        if (zh.isNotEmpty()) m[key] = zh
                        break
                    } catch (t: IOException) {
                        if (attempt == MAX_ATTEMPTS - 1) {
                            gaveUp = true
                            break
                        }
                        backoff(attempt)
                    } catch (t: CancellationException) {
                        // 协程取消必须原样抛出，不能被当成普通失败吞掉，否则当前任务停不下来。
                        throw t
                    } catch (t: Throwable) {
                        // 非 IO 异常（畸形数据/解析等）只记本句失败，不连累本批后面的句子；
                        // 通道是否不通只由重试耗尽的 IO 异常判定。
                        break
                    } finally {
                        runCatching { conn?.disconnect() }
                    }
                }
            }
            m.takeIf { it.isNotEmpty() }
        }

    private suspend fun backoff(attempt: Int) {
        val base = BACKOFF_MS.getOrElse(attempt) { BACKOFF_MS.last() }
        // ±20% 抖动，避免多任务同时重试撞在一起
        val jitter = (base * 0.2 * (Math.random() - 0.5)).toLong()
        delay((base + jitter).coerceAtLeast(0))
    }

    /** 一页：OCR + 批量翻译。OCR 不可用时返回 null（上层据此提示）。 */
    suspend fun translatePage(
        ctx: Context,
        page: Bitmap,
        bookKey: String? = null,
    ): List<Pair<String, String>>? {
        val (bubbles, zh) = translateBubbles(ctx, page, bookKey) ?: return null
        return bubbles.map { it.text to (zh[it.text] ?: "") }
    }

    /**
     * 一页：OCR + 批量翻译，**返回结构化气泡与译文映射**。
     *
     * 覆盖排版需要几何信息，光有 `原文 → 译文` 的字符串对没法排版，
     * 所以单独暴露这个入口给渲染与后台任务用。
     *
     * @return 第一项 = 气泡（含 rect / 竖排标记）；第二项 = 原文 → 译文
     */
    suspend fun translateBubbles(
        ctx: Context,
        page: Bitmap,
        bookKey: String? = null,
        history: List<String> = emptyList(),
        /** 只用于埋点（写进 `ocr_dump.jsonl` 的 `index`）；-1 = 不知道 */
        pageIndex: Int = -1,
    ): Pair<List<Bubble>, Map<String, String>>? {
        resetStats()
        val bubbles = MangaOcr.recognize(ctx, page, bookKey, pageIndex)
        if (bubbles == null) {
            MangaOcr.tracePage(ctx, bookKey, pageIndex, -1)
            return null
        }
        MangaOcr.tracePage(ctx, bookKey, pageIndex, bubbles.size)
        if (bubbles.isEmpty()) return emptyList<Bubble>() to emptyMap()
        val texts = bubbles.map { it.text }
        // 跨页上下文开关关着就当没传（避免任何 prefill 开销）
        val effective = if (Prefs.crossPageContext(ctx)) history else emptyList()
        val got = translateBatch(ctx, texts, bookKey, effective)
        return bubbles to got
    }
}
