package com.dsh.comic.llm

/**
 * 云端通道的**多端点候选排序 + 熔断**（纯逻辑，无 Android / 无网络，单测直接跑）。
 *
 * ## 为什么需要（`）
 *
 * 改造前 `cloudLlm` 只认**当前选中的那一条**配置：它一失败，整条云端级就判死刑，
 * 直接降到彩云机翻。于是「保证完成」是假的 —— 商业 API 对成人向拒译时，
 * 用户拿到的是机翻质量，而不是「换一个好模型重试」。
 *
 * 网关侧能做服务端故障转移，但它只在**走网关**的那条路上生效。
 * 直连 DeepSeek、家里 Sakura 这两条根本不经过网关，所以必须由客户端自己做这件事。
 *
 * ## 两条规则，别混在一起
 *
 * 1. **排序**（[order]）：从当前选中的配置起，**轮转**遍历其余所有配置，
 * 当前这个放最前 —— 用户选它是有理由的（在家选 Sakura 因为快），
 * 不该因为「另一个端点理论上更强」就擅自换掉首选。
 * 2. **熔断**（[onTransportFailure] / [isOpen]）：某个端点连续失败后，在一段冷却期内
 * 排到最后。**刻意不剔除** —— 掉到彩云机翻比多试一次差得多，
 * 全端点都在冷却时也应该再撞一遍，只是排在后面。
 *
 * ## 为什么需要 sticky（[lastGoodKey]）
 *
 * 家里 Sakura 是局域网地址。出门之后它**必然**连不上，每次都要吃满 connectTimeout。
 * 一章 158 页、每页先白等 8 秒，就是 21 分钟的纯浪费。
 *
 * 所以「最近成功过的端点」会被提到最前：第一页撞一次 8 秒，之后整本都直接走通的那个。
 * 这也是为什么 [order] 用稳定排序 —— sticky 只调第一名的位置，其余仍保持轮转次序。
 *
 * ## 冷却为什么是指数
 *
 * 端点挂掉分两种：临时抖动（一两分钟后自己好）和真的挂了（欠费、域名过期）。
 * 固定冷却对前者太长（白等一整章）、对后者太短（每 90 秒撞一次）。
 * 所以第一次 90 秒，之后翻倍，封顶 10 分钟；成功一次就退一半，慢慢回到 90 秒。
 */
object CloudFailover {

    /**
     * 一个可尝试的端点。**不含 API Key** —— 这个对象会进日志和测试断言，
     * 密钥由调用方按 [index] 另行取出，保证 `toString` 里不会漏。
     */
    data class Endpoint(
        val name: String,
        val url: String,
        val model: String,
        /** 在 `Prefs.cloudProfiles` 里的原始下标，用于与 [Prefs.cloudProfileIndex] 对齐。 */
        val index: Int,
    ) {
        /** 身份标识：同一 URL + 同一模型算同一个端点（名字可以随便改，不影响熔断计数）。 */
        val id: String get() = "$url|$model"
    }

    /** 连续失败多少次判为挂掉。3 次 ≙ 连续 3 页，一页内不该重复惩罚同一端点。 */
    const val FAILURE_THRESHOLD = 3

    /** 首次冷却时长；之后每次翻倍。 */
    const val BASE_COOLDOWN_MS = 90_000L

    /** 冷却封顶。再长就等于永久剔除，而端点挂一天也是会回来的。 */
    const val MAX_COOLDOWN_MS = 10 * 60_000L

    /** 鉴权失败（401/403）的冷却：key 错了重试一万次也没用，等用户去改。 */
    const val AUTH_COOLDOWN_MS = 30 * 60_000L

    /** 端点 → 连续失败次数。 */
    private val failures = HashMap<String, Int>()

    /** 端点 → 冷却截止时刻（wall clock millis）。 */
    private val openUntil = HashMap<String, Long>()

    /** 端点 → 累计被熔断次数，用来算指数退避。 */
    private val openCount = HashMap<String, Int>()

    /** 最近一次成功的端点 [Endpoint.id]；null = 还没成功过。 */
    @Volatile
    private var lastGoodKey: String? = null

    /**
     * 按优先级排序候选端点。
     *
     * @param all 全部配置（顺序即用户在设置页看到的顺序）
     * @param activeIndex 当前选中的下标（[Prefs.cloudProfileIndex]），越界按 0 处理
     * @param now 当前时刻，注入而非内部取，方便单测钉死时间
     */
    @Synchronized
    fun order(all: List<Endpoint>, activeIndex: Int, now: Long = System.currentTimeMillis()): List<Endpoint> {
        // ① 去掉空 URL（用户新建配置时字段是留空的，见 0.13.76）与重复端点。
        // 重复会让同一个 key 被连撞两次，白白翻倍衰减。
        val seen = HashSet<String>(all.size)
        val uniq = ArrayList<Endpoint>(all.size)
        for (e in all) {
            if (e.url.isBlank()) continue
            if (seen.add(e.id)) uniq += e
        }
        if (uniq.isEmpty()) return emptyList()
        if (uniq.size == 1) return uniq

        // ② 轮转：从选中项开始。用原始下标算偏移（不是 uniq 下标），否则中间过滤掉
        // 空配置后，起点的位置会整体错位一格。
        val span = all.size
        val base = if (activeIndex in all.indices) activeIndex else 0
        val rotated = uniq.sortedBy { ((it.index - base) % span + span) % span }

        // ③ 活着的一律排前面，sticky 提到第一位（sortedBy 是稳定排序，其余保持轮转序）。
        val (alive, cooling) = rotated.partition { !isOpen(it.id, now) }
        val sticky = lastGoodKey
        return alive.sortedBy { if (it.id == sticky) 0 else 1 } + cooling
    }

    /** 该端点是否在冷却期内（**只影响排序**，调用方仍可强行尝试，见类注释）。 */
    @Synchronized
    fun isOpen(id: String, now: Long = System.currentTimeMillis()): Boolean =
        (openUntil[id] ?: 0L) > now

    /** 冷却还剩多久（毫秒）；不在冷却返回 0。 */
    @Synchronized
    fun cooldownLeft(id: String, now: Long = System.currentTimeMillis()): Long =
        ((openUntil[id] ?: 0L) - now).coerceAtLeast(0L)

    /**
     * 传输层失败：超时、连接被拒、DNS 失败、429、5xx。
     *
     * 这些是「端点不可用」，与「端点可用但拒译」必须分开计 ——
     * 后者换个模型就能过，惩罚前者才是对的。
     */
    @Synchronized
    fun onTransportFailure(id: String, now: Long = System.currentTimeMillis()) {
        val n = (failures[id] ?: 0) + 1
        failures[id] = n
        if (n < FAILURE_THRESHOLD) return
        val opened = (openCount[id] ?: 0)
        val cooldown = (BASE_COOLDOWN_MS shl opened.coerceIn(0, 4)).coerceAtMost(MAX_COOLDOWN_MS)
        openUntil[id] = now + cooldown
        openCount[id] = opened + 1
        failures[id] = 0
    }

    /** 鉴权失败：key 错 / 没权限。冷却直接给满，且不参与指数退避。 */
    @Synchronized
    fun onAuthFailure(id: String, now: Long = System.currentTimeMillis()) {
        failures[id] = 0
        openUntil[id] = now + AUTH_COOLDOWN_MS
    }

    /**
     * 成功一次：清空失败计数，并把累计熔断次数减半。
     *
     * 减半而不是清零：端点间歇性抖动时（比如每十几页超时一次），清零会让它永远停在
     * 90 秒冷却、每次都要重新撞；减半则逐步回到最长冷却，符合「这端点不稳」的事实。
     */
    @Synchronized
    fun onSuccess(id: String, now: Long = System.currentTimeMillis()) {
        failures.remove(id)
        openUntil.remove(id)
        val c = openCount[id] ?: 0
        if (c <= 1) openCount.remove(id) else openCount[id] = c / 2
        lastGoodKey = id
    }

    /** 最近成功的端点 id；null = 本次进程还没成功过任何端点。 */
    @Synchronized
    fun lastGood(): String? = lastGoodKey

    /** 清空全部状态（单测用；生产不调用，重启进程自然清空）。 */
    @Synchronized
    fun reset() {
        failures.clear()
        openUntil.clear()
        openCount.clear()
        lastGoodKey = null
    }
}
