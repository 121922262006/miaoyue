package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect

/**
 * 「离线增强」的**后端抽象**（2026-10-17 接手后新增）。
 *
 * ## 为什么需要这层
 * C1 离线预增强原本直接调 [SuperResRenderer.enhance]：只有"双三次放大 + USM 锐化"这一种做法。
 * 而后面两件想做的大事——**C2 换 Real-ESRGAN**（CNN 重建）与 **AI 上色**——本质都是
 * "拿一张页图，产出一张新页图"，区别只在算法。三者共用同一条离线管线
 * （充电约束、每轮限量、原子写、可续、阅读端直读），差别只在"怎么算"。
 *
 * 于是把"怎么算"抽成后端：管线不动，换算法 = 换一个 [EnhanceBackend]。
 *
 * ## 关键约束：后端 id 必须编进落盘路径
 * 同一页在不同后端下的结果是**两张完全不同的图**（锐化 vs CNN 重建 vs 上色）。
 * 混在一个目录里会互相覆盖 —— 与 [OfflineEnhance.levelDir] 当初"档位必须编进路径"是同一个教训。
 * 见 [OfflineEnhance.levelDir] 的重载。
 *
 * ## 现在有几个后端
 * 只有 [SuperResBackend]（id = `cpu`，即现有实现）。C2/上色落地时在这里注册新后端即可，
 * 离线管线与阅读端**一行都不用改**（它们只认 `EnhanceBackends.currentId`）。
 */
interface EnhanceBackend {

    /** 稳定标识，**会进磁盘路径**，改它等于让已有落盘结果失效。只用小写字母/数字。 */
    val id: String

    /**
     * 这个后端会不会**改变颜色**（上色类）。
     *
     * `BookQc` 的纸白 / 暗部 / 页边三项量的全是**色度**，只对改色后端有意义。
     * 拿它去拦超分/锐化是错的：那类后端不改色，量出来的偏色是**原扫描件本来的偏色**，
     * 拦掉等于把本来合格的超分结果白白丢掉。所以判据挂在后端上，与 [shouldStore] 同一思路。
     *
     * 默认 false；上色后端覆写成 true 后，出书自检才会从"打日志"升级成"门禁"。
     */
    val changesColor: Boolean get() = false

    /** 这台设备上能不能用（CNN 后端要看 ABI、可用内存、模型是否已下载）。 */
    fun available(ctx: Context): Boolean

    /**
     * 算一页。
     *
     * 返回 null 表示"这次没算成"（后端不可用、页太大、模型缺失、**页本身不适合**等）——
     * 调用方应把它当成"跳过这一页"，**不要**当成失败去 retry 整个任务。
     */
    fun enhance(ctx: Context, src: Bitmap, req: EnhanceRequest): EnhanceOutput?

    /**
     * 这一页要不要为「离线预增强」落盘。
     *
     * 默认按**显示倍率**判断（页比屏幕大就不值得存）——这是 2026-10-11 定的口径。
     * 但这条只对"放大类"后端成立：上色后端与页面尺寸/倍率无关，
     * 沿用默认会把大部分页直接跳过（等于没跑）。所以判据挂在后端上，由后端自己说。
     *
     * 改名/改语义都不要让默认实现漂移 —— 默认实现必须保持与 [OfflineEnhance.shouldStore] 逐参数一致。
     */
    fun shouldStore(
        pageW: Int, pageH: Int,
        viewW: Int, viewH: Int,
        fitWidth: Boolean,
        level: Int,
        gpuMinGain: Float,
        maxPixels: Int,
    ): Boolean = OfflineEnhance.shouldStore(
        pageW, pageH, viewW, viewH, fitWidth, level, gpuMinGain, maxPixels
    )
}

/**
 * 一次增强请求。
 *
 * @param level 档位（[SuperRes.LEVEL_*]）。CNN 后端可以忽略它，只当作"用户想要多强"的提示。
 * @param gain 阅读时的显示倍率（`屏幕尺寸 / 页尺寸`）。决定"要不要放大、放大多少"。
 * @param maxPixels 输出像素上限（超了会 OOM，后端必须自己判断是否跳过）。
 * @param visible 只处理这块区域（实时路径的 A3 优化）；离线路径传 null = 整页。
 */
data class EnhanceRequest(
    val level: Int,
    val gain: Float,
    val maxPixels: Int,
    val visible: Rect? = null,
    /**
     * 这本书的 key（跨页一致性用）。
     *
     * 上色后端要按书维护调色板 —— 模型是逐页独立推理的，同一角色在第 3 页和第 12 页
     * 可能是两种颜色，用户一眼就看出「不是一个人」。有了这个 key 才能把颜色吸附到
     * 全书共用的色板上。为 null 时后端应跳过一致性处理（例如单页临时上色）。
     */
    val bookKey: String? = null,
    /**
     * 用户是不是**为了这一页**主动点了处理（阅读器里的「AI 上色预览」）。
     *
     * 只影响"拿不准"时的取舍：上色后端的彩度闸是三态的（见
     * `ColorizeBackend.GATE_MONO`），落在模糊区时 ——
     * - `true`（用户主动要）→ 照做，因为用户就是要看这页；
     * - `false`（离线批量）→ 跳过，因为"毁掉一本彩漫"比"少上一页"严重得多。
     *
     * 默认 false 是刻意的：批量路径（`OfflineEnhanceWorker`）会写盘，
     * 误判的后果是持久的；预览不落盘，误判只是看一眼。
     */
    val userAsked: Boolean = false,
    /**
     * 「这本书的彩页基准」提供者，返回 [com.dsh.comic.color.PaletteStore.BookRef]
     * （招牌色 + 鲜艳度，同一页算出）；没有彩页返回 null。
     *
     * 只在本书**开始上色**时被调用（结果存进 PaletteStore 的 `refRgb`/`refChroma`），
     * 之后每次都是 0 次调用。为什么由调用方提供而不是后端自己找：后端手里只有一页
     * Bitmap，没有书的页列表；调用方（阅读器 / 离线任务）才知道怎么取前面的页。
     *
     * 契约：
     * - 入参 Int 是**跳过的页数**（重试窗口递进：第 1 次重试传 0，之后每次 +REF_PAGES；
     *   实现里解第 i 页就该用绝对页号 i，让每次重试往后扫一段新窗口）；
     * - 后端**只读**它，不持有、不回收 —— 返回值不是 Bitmap，所以没有所有权问题；
     * - 实现里通常取前几页（漫画封面就是彩页），建议直接用
     *   [com.dsh.comic.color.PaletteStore.refStatsFromPages]（把 skip 透传进去），
     *   两侧口径才一致；
     * - 返回 null **不再**立刻被判成"这本书没有彩页"：会重试
     *   [com.dsh.comic.color.PaletteStore.REF_MAX_TRIES] 次才认输 —— 取彩页要解码一张图，
     *   偶发失败（坏页 / OOM）不该永久关掉整本书的功能；
     * - 为 null 时后端直接跳过校准，**且不落任何负缓存**（没给 ≠ 没有）。
     */
    val refProvider: ((Int) -> com.dsh.comic.color.PaletteStore.BookRef?)? = null,
    /**
     * 「这本书的彩页**图片**」提供者，返回可直接上传的位图；没有彩页返回 null。
     *
     * 与 [refProvider] 的区别：后者只给**统计量**（招牌色/鲜艳度），够端侧模型做色相校准用；
     * 而 [ServerColorizeBackend] 要把彩页**原图**发给 PC —— 那边用 `precompute_context`
     * 把参考页编码进扩散模型的条件（准则一），一张统计量喂不进去。
     *
     * 契约：
     * - 入参 Int 是**跳过的页数**，语义与 [refProvider] 完全一致（重试窗口递进）；
     * - 返回的 Bitmap **归调用方所有**，后端只读不回收 —— 它可能来自 `PageLoader` 的
     *   LruCache，谁 recycle 谁就把翻页搞崩（同 [ColorizeBackend.composeBack] 的教训）；
     * - 为 null 时服务端后端会跳过这本书（准则一：没有参考页绝不上色）。
     */
    val refPageProvider: ((Int) -> Bitmap?)? = null,
)

/**
 * 一次增强的产出。
 *
 * @param bitmap 结果位图；**可能与入参是同一个对象**（没做任何处理时）
 * @param appliedLevel 实际生效的档位（[SuperRes.LEVEL_OFF] = 什么也没做）
 * @param scale 按几倍放大算出来的，绘制时要 `1/scale` 补偿矩阵
 */
data class EnhanceOutput(
    val bitmap: Bitmap,
    val appliedLevel: Int,
    val scale: Float = 1f,
)

/**
 * 后端注册表与选择逻辑。
 *
 * 选择规则刻意做成纯函数 [choose]，因为"选错后端"的后果很隐蔽：
 * 写进了 A 后端的目录、读的却是 B 后端的目录 → 表现为"离线预增强完全没生效"，
 * 排查时极难联想到是选择逻辑的问题。
 */
object EnhanceBackends {

    private val registry = LinkedHashMap<String, EnhanceBackend>()

    init {
        register(SuperResBackend)
        // AI 上色（2026-10-18 落地）：注册即可用，离线管线与阅读端不用改一行。
        register(ColorizeBackend)
        // 服务端上色（2026-11-08）：PC 跑 1.7GB 扩散模型 + 准则一参考条件。
        // 与 ColorizeBackend 必须**同时存在**：端侧适合没网/离线，服务端适合质量优先。
        // available() 只判"配了地址没有"，所以没配地址时它不会抢走后端选择。
        register(ServerColorizeBackend)
    }

    fun register(backend: EnhanceBackend) {
        registry[backend.id] = backend
    }

    fun get(id: String): EnhanceBackend? = registry[id]

    fun ids(): List<String> = registry.keys.toList()

    /**
     * 当前该用哪个后端。
     *
     * 现阶段只有 `cpu`；将来加了 CNN 后端，这里改成"读用户偏好 + 可用性检查"，
     * 而**离线管线与阅读端仍然只调这个方法**，不需要知道背后换了什么。
     */
    fun current(ctx: Context): EnhanceBackend {
        val id = choose(
            // 用户偏好（设置页「离线预增强」里的后端选择）；没选过是全 null → 走兜底
            preferred = Prefs.enhanceBackend(ctx),
            available = registry.filterValues { runCatching { it.available(ctx) }.getOrDefault(false) }.keys,
            fallback = OfflineEnhance.DEFAULT_BACKEND,
        )
        return registry[id] ?: SuperResBackend
    }

    /** 当前后端 id —— 落盘路径与读取路径**必须**用同一个值。 */
    fun currentId(ctx: Context): String = current(ctx).id

    /**
     * 选择规则（纯逻辑，可单测）：
     * 1. 首选可用就用首选；
     * 2. 首选不可用 / 没指定 → 用兜底（`cpu`，它永远可用）；
     * 3. 连兜底都不在可用集合里（理论上不会发生）→ 仍然返回兜底，
     *    让上层拿到一个确定的值，而不是 null 造成空指针。
     */
    fun choose(preferred: String?, available: Set<String>, fallback: String = OfflineEnhance.DEFAULT_BACKEND): String {
        if (preferred != null && preferred in available) return preferred
        return fallback
    }
}
