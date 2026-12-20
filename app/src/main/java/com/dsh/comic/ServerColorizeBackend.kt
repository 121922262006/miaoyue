package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.dsh.comic.color.PaletteStore
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 「服务端上色」增强后端 —— 把上色这件事交给 PC 上的扩散模型算（B 线）。
 *
 * ## 为什么要有它
 * 端侧那个 61 MB 的 ONNX 模型（见 [ColorizeBackend]）本质是"自动上色滤镜"：
 * 它没见过这本书的彩页，同一角色在不同页会被涂成不同发色，**色彩校准也够不到**
 * 根因见早期验证记录。
 *
 * PC 侧跑的是 1.7 GB 的扩散模型 + 「准则一」参考条件模型：
 * 把书内一张**真彩页**编码进扩散条件，人物的发色/服装色直接从原作条件进来。
 * 手机算不动这个模型，所以只能收发。
 *
 * ## 接口契约（与 PC 侧脚本 严格对应，**不要改这里去迁就服务端**）
 *
 * | 请求 | 含义 |
 * |---|---|
 * | `GET /status` | 探活，返回模型是否已加载、已缓存参考的书 |
 * | `POST /set_ref?book=KEY` | body = 彩页图片字节；重复上传同一本会重建条件 |
 * | `POST /colorize?book=KEY` | body = 原页字节 → **200** 成图 PNG |
 *
 * `/colorize` 的特殊状态码是本后端的**控制流**，不是错误：
 * - **428** = 服务端还没收到这本书的参考页 → 上传彩页后**重试一次**；
 * - **204** = 这页本身是彩页（服务端判定）→ 原样保留，`enhance` 返回 null；
 * - **400** = body 不是有效图片（编码问题，重试无意义）；
 * - **413** = 解码后像素超 8MP（页面过大），与 400 的编码异常分开归类。
 *
 * ## 准则一：没有参考页就**绝不**上色
 * 不退回"通用参考图"。理由与端侧 `PaletteStore` 的注释同源：用错参考比不校准更糟，
 * 而且这种错是**看起来有结果**的错（发色全错但页面确实变彩了），用户很难归因。
 *
 * ## 为什么 id 是 `server`
 * 后端 id 会编进离线结果的落盘路径（见 [OfflineEnhance.levelDir]），
 * 改它等于让设备上已落盘的结果失效；只用小写字母/数字。
 * 它必须与 `color` 分开：同一页在端侧模型和 PC 模型下是**两张不同的图**。
 *
 * ## 线程与超时
 * `enhance` 是同步阻塞的（调用方在后台线程）。PC 侧单页 4~6 s，
 * 加上模型冷启动（首次请求要加载 1.7 GB 权重，实测 90~100 s），
 * 所以 **read 超时给 180 s**：宁可让第一页慢，也不要让"冷启动"表现成"服务端坏了"。
 */
object ServerColorizeBackend : EnhanceBackend {

    override val id: String = "server"

    /** 上色后端改色 —— 出书自检（BookQc）对它生效，超标即不落盘。 */
    override val changesColor: Boolean get() = true

    /**
     * 上色质量档 —— 服务端的 `res` × `ensemble` 两个参数就是四档
     * （早期实测）。
     *
     * ## 为什么是这两个维度
     * 四档全部有**真值实测**（4 本书，把书内彩页去饱和再上色回去、拿原图当真值量 ΔE76），
     * 不是拍脑袋的档位表。实测结论有两条，方向相反：
     * - **步数无效**：8 / 16 / 32 步的单 seed ΔE 是 17.42 / 17.64 / 17.42，完全平的。
     * 所以**别再往这里加「多跑几步」的档位**，那是纯浪费。
     * - **分辨率与 seed 集成都有效，且所有指标同时变好**（ΔE / 色度还原比 / 亮度 / 色相
     * 四个指标没有任何权衡）。576 是 8 GB 显存的甜点：640 会溢出到系统内存
     * （68 秒/页），704 直接不可用。
     *
     * 集成有效的原因：模型对「哪一块该是什么颜色」的**逐页方差**很大（同一线稿不同 seed
     * 会给腿加粉红斑、给头发换色相），这些是随机误差而非信息，对 raw 输出取平均正好抵消。
     * 收益接近 1/√N，且**不能被任何全局颜色变换复现**（留一法拟合 per-channel 仿射只
     * 拿回 7%），所以只能靠真的多跑几遍 —— 这也解释了为什么 LoRA 学不到它。
     *
     * @param res 服务端扩散分辨率（448 / 512 / 576 三档真生效：决定控制图输入尺寸）。
     * 参考页按书存一份（与 res 无关），改档位不需要重新上传彩页。
     * @param ensemble 同页跑的 seed 数，对 raw 输出取平均后再走后处理
     * （顺序不能反：后处理有非线性）。
     */
    enum class Quality(
        val label: String,
        val res: Int,
        val ensemble: Int,
        val cost: String,
    ) {
        FAST("快", 448, 1, "ΔE 17.4 · 约 1.5 秒/页"),
        STANDARD("标准", 512, 1, "ΔE 16.2 · 约 2.2 秒/页"),
        HIGH("高（推荐）", 576, 1, "ΔE 14.8 · 约 2.5 秒/页"),
        MAX("最高", 576, 8, "ΔE 13.5 · 约 20 秒/页"),
        ;

        companion object {
            /**
             * 默认档 = 576 单 seed：比旧生产（512）ΔE 好 9%、只慢 14%，8 GB 卡上不溢出。
             *
             * 单独暴露 ordinal 是给 [Prefs.serverColorizeQuality] 的默认值用的：
             * Prefs 是最底层，不引用后端类型（避免初始化顺序耦合），所以那边写死数字
             * 由单测 `qualityDefaultsStayInSync` 钉住，别手工两边改。
             */
            const val DEFAULT_ORDINAL = 2

            /** 越界一律钳到默认档。Prefs 是裸 getInt，旧版本残留值可能越界，别直接下标访问。 */
            fun of(ordinal: Int): Quality = values().getOrElse(ordinal) { HIGH }

            fun ofPrefs(ctx: Context): Quality = of(Prefs.serverColorizeQuality(ctx))
        }
    }

    /** 连接超时：内网连不上要快点失败，别让用户干等。 */
    private const val CONNECT_TIMEOUT_MS = 4_000L

    /**
     * 读超时。
     *
     * PC 侧单页推理 4~6 s（8 步、512 长边），但**首次**请求要加载 1.7 GB 权重
     * （实测 90~100 s），再叠上 PC 正在跑别的东西的可能 —— 180 s 是"冷启动也能过"的量级。
     * 设短了的表现是：用户第一次点预览就超时，而服务端其实正在正常加载。
     */
    private const val READ_TIMEOUT_MS = 180_000L

    /**
     * 「服务忙」503 最多重试次数（总尝试 = 1 + 此值）。
     * 服务端排队名额满 / 等锁超时时才会回 busy；有界重试避免批量上色时漏页，也避免无限刷请求。
     */
    internal var maxBusyRetries: Int = 2

    /**
     * 第 n 次重试前的退避间隔（ms）：1s → 2s。测试可改 0 不拖慢；
     * 退避只包住推理 POST，不重复上传参考页。
     */
    internal var busyBackoffDelaysMs: LongArray = longArrayOf(1_000, 2_000)

    /** 测试桩：替换推理 POST；为 null 时走真实 [post]。仅测试注入，生产保持 null。 */
    internal var busyPostStub: ((url: String, body: ByteArray) -> Resp)? = null

    /** 上传/下载都是图片，PNG 无损；JPEG 会在服务端的灰度引导上留下块状伪影。 */
    private const val IMAGE_MIME = "image/png"

    /** 源页像素上限（与 [ColorizeBackend] 同口径）：只挡离谱尺寸，避免传输/内存炸掉。 */
    private const val MAX_SOURCE_PIXELS = 8_000_000L

    // 参考页重试的窗口步长 / 最多次数直接复用 PaletteStore 的常量：provider 是
    // PaletteStore.refPageFromPages 封出来的，窗口宽度就是 PaletteStore.REF_PAGES。
    // （2026-12-20 之前这里另抄了 4 / 4：步长只有窗口的一半，相邻两次重试重扫半个窗口，
    //  还会把刚被彩度闸拒掉的同一页又送回来。）
    private const val REF_WINDOW_STEP = PaletteStore.REF_PAGES
    private const val REF_MAX_TRIES = PaletteStore.REF_MAX_TRIES

    private val PNG = IMAGE_MIME.toMediaType()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)   // 重试语义自己控（428 要换动作，不能无脑重发）
        .build()

    /**
     * 探活专用客户端：用户点「测试连接」是要**当场拿到结论**，不能用 [http] 的 180 秒。
     *
     * 那个长超时是给 [enhance] 里首次冷加载 1.7 GB 权重准备的；探活 /status 只是读一个
     * JSON，连不上就该几秒内报错。共用一个客户端时，服务端占着连接不放会让设置页卡三分钟。
     */
    private const val PROBE_READ_TIMEOUT_MS = 8_000L
    private val probeHttp: OkHttpClient = http.newBuilder()
        .readTimeout(PROBE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    /**
     * 已经上传过参考页的书。
     *
     * 为什么要缓存：服务端按书缓存条件（LRU 2 本），但**每次翻页都先撞一次 428 再上传**
     * 会白白多一次往返 + 一次条件重建（每次 ~0.5 GB 显存级）。这里记一笔，
     * 正常情况下每本书只在上传一次。
     *
     * ★ 这个标记**不是**"服务端一定还有"的证明：服务端 LRU 只留 2 本、重启全丢。
     *   所以 [enhance] 一旦收到 428（服务端明确说没有），必须先 [forgetRef] 清掉标记，
     *   否则 [ensureRef] 会直接短路返回 true，第二次 /colorize 又是 428 ——
     *   这本书从此每页都跳过、永远不自愈，直到 App 重启。
     */
    internal val refUploaded: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /** 收到 428 后清掉本地标记，强制 [ensureRef] 真去重传。见 [enhance] 的 428 分支。 */
    internal fun forgetRef(book: String) { refUploaded.remove(book) }

    /** 仅供单测钉住缓存生命周期：本地是否记着这本书已上传参考页。 */
    internal fun hasRefUploaded(book: String): Boolean = book in refUploaded

    /**
     * 上一次 [enhance] 为什么没出结果；null = 上一次是成功的。
     *
     * 与 [ColorizeBackend.lastSkipReason] 同一套理由：预览端必须能区分
     * 「这页本来就是彩色的」（正常跳过）和「PC 连不上 / 没配地址」（真坏了）。
     */
    @Volatile
    var lastSkipReason: String? = null
        private set

    private fun skip(reason: String): EnhanceOutput? {
        lastSkipReason = reason
        android.util.Log.i("ColorizeSrv", "跳过：$reason")
        return null
    }

    /**
     * 服务端状态码 → 给用户的跳过理由。抽成纯函数是为了不碰 Context / 网络也能单测。
     *
     * 413（页面过大）必须与 400（编码异常）分开：前者是尺寸问题、缩小/拆分可解，
     * 后者是 body 解不开、重试无意义；旧实现把 413 一并报成「编码异常」，错因被归错类。
     *
     * `-1` 不是服务端状态码，而是 `post()` 捕获网络异常后的占位：连不上 PC / 传输
     * 失败。必须单独给人话原因，不能落进 else 拼成「HTTP -1」——那会把传输问题
     * 错报成「服务端返回了一个状态码」。
     *
     * 通用分支与 [probeFailureReason] 共用同一套空白判定与截断（trim 后为空 →
     * 「（无响应内容）」；非空截断 120），避免两处口径漂移。
     */
    internal fun serverSkipReason(code: Int, text: String?): String = when (code) {
        -1 -> "连接服务端失败：${text?.take(120) ?: "网络异常"}"
        204 -> "服务端判定这页是彩页，原样保留"
        428 -> "服务端仍未收到参考页（上传可能失败），先跳过这一页"
        400 -> "服务端说原页不是有效图片（编码异常）"
        413 -> "页面过大（超过 800 万像素），请拆分或降低分辨率后再试"
        503 -> {
            // 「服务忙」是排队名额满 / 等锁超时的人话文案，本身已经是给用户的话，
            // 不再套「服务端暂不可用」前缀；模型未就绪 / 上色失败等其它 503 仍走前缀。
            val body = text?.trim()?.take(120)
            if (body != null && body.startsWith("服务忙")) body
            else "服务端暂不可用：${body ?: "模型未就绪"}"
        }
        else -> probeFailureReason(code, text)
    }

    /**
     * 是否为「服务忙」503：只有排队名额满 / 等锁超时的人话文案才触发退避重试。
     * 模型未就绪 / 上色失败等其它 503，以及 428 / 413 / 204 / 400 / 网络错误(-1) 一律不重试。
     */
    internal fun isBusy503(code: Int, text: String?): Boolean =
        code == 503 && text?.trim()?.startsWith("服务忙") == true

    /**
     * 推理 POST 的有界退避重试：只包 `/colorize` 这次请求，不重复上传参考页。
     *
     * 每次重试前响应都已由 [post] 读完并关闭；退避在本方法内休眠。若被外部中断，
     * 恢复中断标志并返回当前响应，走原有 skip 路径，不继续重试。
     */
    internal fun postColorizeWithBusyRetry(url: String, body: ByteArray): Resp {
        var attempt = 0
        while (true) {
            val r = busyPostStub?.invoke(url, body) ?: post(url, body)
            if (!isBusy503(r.code, r.text)) return r
            if (attempt >= maxBusyRetries) return r
            val delay = busyBackoffDelaysMs.getOrElse(attempt) { busyBackoffDelaysMs.last() }
            // 纯 JVM 单测里 android.util.Log 未实现（会抛 "not mocked"），包一层 runCatching 不拖垮重试流程
            runCatching { android.util.Log.i("ColorizeSrv", "服务忙，第 ${attempt + 1} 次重试（${delay}ms 后）") }
            try {
                Thread.sleep(delay)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return r
            }
            attempt++
        }
    }

    /**
     * 能不能用。
     *
     * ★ 必须**廉价**：`EnhanceBackends.current` 会对每个注册后端都问一遍，
     * 而设置页与翻页路径都在**主线程**调它（见 [ColorizeBackend.available] 的注释）。
     * 所以这里只读一个 SharedPreferences 字符串，**不做任何网络探测** ——
     * 探活留到 [enhance]（后台线程）里做，失败也只影响那一页。
     *
     * 代价：配了地址但 PC 没开时这里仍报 true，表现为"选了服务端后端但一页都没落盘"。
     * 这是可接受的：真正的错因会写进 [lastSkipReason]，UI 能显示出来。
     */
    override fun available(ctx: Context): Boolean = Prefs.serverColorizeUrl(ctx).isNotBlank()

    /**
     * 设置页的「测试连接」：探一次 `GET /status`，返回**给用户看的一句话**。
     *
     * 为什么要做成可见的测试而不是静默重试：这个后端失败的样子和"上色没效果"一模一样
     * （一页都没落盘、也没报错），用户根本分不清是 PC 没开、地址填错、还是被明文策略拦了。
     * 探活把这三件事在设置页里当场区分开。
     *
     * ⚠ **必须**在 IO 线程调用（同步阻塞，最长 连接超时 + [PROBE_READ_TIMEOUT_MS] ≈ 12 秒，
     * 绝不会像 [enhance] 那样等 180 秒冷启动）。
     */
    fun probe(rawUrl: String): String {
        val base = rawUrl.trim().trimEnd('/')
        if (base.isEmpty()) return "地址是空的"
        if (!base.startsWith("http://", true) && !base.startsWith("https://", true)) {
            return "地址要以 http:// 或 https:// 开头，例如 http://192.168.1.8:8765"
        }
        // 明文策略检查放在最前面：http + 非白名单主机时，请求必然被系统拦，
        // 报错是 "CLEARTEXT communication ... not permitted"，用户看不懂。
        CleartextPolicy.hint(base)?.let { return it }

        val req = Request.Builder().url("$base/status").get().build()
        return try {
            probeHttp.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return probeFailureReason(resp.code, text)
                // 服务端 /status 返回 JSON；不解析，直接透出关键字段，避免两边结构强耦合
                "连接成功 ✓ $text"
            }
        } catch (e: Exception) {
            NetErrors.friendly(e)
        }
    }

    /**
     * 非成功探测的人话文案（纯函数：不碰网络、不打日志，可纯 JVM 单测）。
     * 响应体为空/全空白时不拼悬空冒号；非空保留原因并截断 120。
     */
    internal fun probeFailureReason(code: Int, text: String?): String {
        val t = text?.trim()?.take(120).orEmpty()
        return "服务端返回 HTTP $code" + if (t.isEmpty()) "（无响应内容）" else "：$t"
    }

    /**
     * 与 [ColorizeBackend.shouldStore] 完全同口径：上色与"页面够不够大"无关，
     * 只看档位非关 + 源页像素不超上限。
     */
    override fun shouldStore(
        pageW: Int, pageH: Int,
        viewW: Int, viewH: Int,
        fitWidth: Boolean,
        level: Int,
        gpuMinGain: Float,
        maxPixels: Int,
    ): Boolean {
        if (level == SuperRes.LEVEL_OFF) return false
        if (pageW <= 0 || pageH <= 0) return false
        if (pageW.toLong() * pageH.toLong() > MAX_SOURCE_PIXELS) return false
        return true
    }

    override fun enhance(ctx: Context, src: Bitmap, req: EnhanceRequest): EnhanceOutput? {
        lastSkipReason = null

        val base = Prefs.serverColorizeUrl(ctx).trimEnd('/')
        if (base.isEmpty()) return skip("没有配置服务端地址（设置 → 离线预增强 → 服务端上色）")

        // ① 彩度闸：与端侧**同一套判据**（ColorizeBackend.chromaOf / gateOf），
        // 免得同一页在两条路径上得到相反的判断（端侧跳过、服务端上色）。
        val ch = ColorizeBackend.chromaOf(src)
        when (ColorizeBackend.gateOf(ch)) {
            ColorizeBackend.ColorGate.COLORED -> return skip(
                "这页已经是彩色的（彩度 %.0f），不需要上色".format(ch)
            )
            ColorizeBackend.ColorGate.UNSURE -> if (!req.userAsked) {
                return skip("这页可能已经是彩色的（彩度 %.0f 落在模糊区间），批量上色时保守跳过".format(ch))
            }
            ColorizeBackend.ColorGate.MONO -> Unit
        }

        val book = req.bookKey ?: ADHOC_BOOK
        val quality = Quality.ofPrefs(ctx)
        val pageBytes = encodePng(src) ?: return skip("源页编码 PNG 失败（内存不足）")

        // ② 先直接请求；428 = 本书还没参考页；busy 503 由重试方法做有界退避
        var r = postColorizeWithBusyRetry(colorizeUrl(base, book, quality), pageBytes)
        if (r.code == 428) {
            // ★ 服务端明确说没有这本书的参考页 → 本地标记已失效（被 LRU 挤掉 / 服务端重启），
            //   必须清掉，否则 ensureRef 短路返回 true、这次重传变成空操作，
            //   这本书从此每页都卡在 428 直到 App 重启。
            forgetRef(book)
            val uploaded = ensureRef(req, base, book)
            if (!uploaded) {
                return skip(
                    "本书还没有参考页，且没取到可用彩页 —— " +
                        "准则一：没有书内彩页就不上色（避免发色全错却看不出是错的）"
                )
            }
            r = postColorizeWithBusyRetry(colorizeUrl(base, book, quality), pageBytes)
        }

        when (r.code) {
            200 -> Unit
            // 503 = 服务端**自己**起不来（显存不足拒绝加载 / 权重缺失），不是网络问题。
            // 必须把服务端那句话原样带给用户：那里面写了"关掉什么、要多少显存"，
            // 是唯一能让人自救的信息。笼统报"网络异常"会让人去查 Wi-Fi。
            else -> return skip(serverSkipReason(r.code, r.text))
        }

        val body = r.bytes ?: return skip("服务端返回空响应")
        val out = runCatching { BitmapFactory.decodeByteArray(body, 0, body.size) }.getOrNull()
            ?: return skip("服务端返回的不是有效图片（${body.size} 字节）")
        return EnhanceOutput(out, SuperRes.LEVEL_ENHANCE, 1f)
    }

    /**
     * 保证服务端有本书的参考页：先查缓存集合，必要时让调用方给一张**真彩页**上传。
     *
     * 客户端也要过一遍彩度闸：`refPageProvider` 的契约是"给彩页"，但它来自调用方的
     * 页列表遍历，偶发给到黑白页（封面内页、目录页）时不能把条件搞脏 ——
     * 拿灰度页当参考等于让模型"以灰为准"，后果比不校准严重。
     */
    private fun ensureRef(req: EnhanceRequest, base: String, book: String): Boolean {
        if (book in refUploaded) return true
        val provider = req.refPageProvider
        if (provider == null) {
            android.util.Log.i("ColorizeSrv", "服务端要参考页，但调用方没提供 refPageProvider")
            return false
        }
        for (i in 0 until REF_MAX_TRIES) {
            val refBmp = runCatching { provider(i * REF_WINDOW_STEP) }.getOrNull() ?: continue
            val refCh = ColorizeBackend.chromaOf(refBmp)
            if (ColorizeBackend.gateOf(refCh) == ColorizeBackend.ColorGate.MONO) {
                android.util.Log.i("ColorizeSrv", "候选参考页是黑白的（彩度 %.0f），换下一页".format(refCh))
                continue
            }
            val bytes = encodePng(refBmp) ?: continue
            val r = post("$base/set_ref?book=${enc(book)}", bytes)
            if (r.code == 200) {
                refUploaded.add(book)
                android.util.Log.i("ColorizeSrv", "参考页已上传 book=${book.take(12)} 彩度=%.0f".format(refCh))
                return true
            }
            // -1 = 网络异常占位，日志别写成「HTTP -1」；只有真实状态码才带 HTTP 前缀。
            val statusLabel = if (r.code == -1) "连接服务端" else "HTTP ${r.code}"
            android.util.Log.w("ColorizeSrv", "上传参考页失败 $statusLabel${r.text?.let { "：${it.take(60)}" } ?: ""}")
        }
        return false
    }

    /**
     * 组 `/colorize` 的 URL。
     *
     * 抽成独立函数是为了**能被单测钉住**：`res` / `ensemble` 这两个参数名是服务端
     * `parse_qs` 的键，一旦两边漂移不会报错，只会静默回到默认档（用户以为选了「最高」
     * 其实跑的是 576 单 seed）。这种错没人看得出来，只能靠契约测试。
     */
    internal fun colorizeUrl(base: String, book: String, q: Quality): String =
        "$base/colorize?book=${enc(book)}&res=${q.res}&ensemble=${q.ensemble}"

    /** 一次 POST 的结果（只保留这个后端用得到的部分）。internal 仅供重试桩构造。 */
    internal class Resp(val code: Int, val bytes: ByteArray?, val text: String?)

    private fun post(url: String, body: ByteArray): Resp {
        val req = Request.Builder().url(url)
            .post(body.toRequestBody(PNG))
            .header("Accept", "image/png, application/json")
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val code = resp.code
                val ct = resp.header("Content-Type").orEmpty()
                if (ct.startsWith("image/")) {
                    Resp(code, resp.body?.bytes(), null)
                } else {
                    // 非图片响应一律当文本读（服务端的错误是 JSON），便于日志定位
                    Resp(code, null, resp.body?.string())
                }
            }
        } catch (e: Exception) {
            Resp(-1, null, NetErrors.friendly(e))
        }
    }

    private fun encodePng(src: Bitmap): ByteArray? = runCatching {
        ByteArrayOutputStream().use { baos ->
            if (!src.compress(Bitmap.CompressFormat.PNG, 100, baos)) return null
            baos.toByteArray()
        }
    }.getOrNull()

    /** book key 里可能有 `/`、空格、中文，必须转义，否则 query 会被截断。 */
    private fun enc(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8")

    /**
     * 没有 `bookKey` 时用的假书 key。
     *
     * 单页临时上色（预览）确实不知道属于哪本书；给个固定值让服务端仍能按"这本"缓存
     * 一次条件，而不是每页都 428。代价是多本书混用同一个 adhoc 槽位 ——
     * 预览路径本来就是"看一眼"，可接受。
     */
    private const val ADHOC_BOOK = "_adhoc"
}
