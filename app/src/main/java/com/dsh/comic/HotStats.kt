package com.dsh.comic

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 本地热度统计：记录用户「搜到某本书」与「点开某本书详情」的次数，作为发现页的**热度信号**
 * （替代源站拿不到的评分——`Book`/规则里都没有 rating 字段）。
 *
 * 约定：
 * - 按书名归一化（去空白、转小写）累加；搜索 +1，点开详情 +2（点击比搜索更能代表兴趣）。
 * - JSON 落盘到 `filesDir/hot_stats.json`，读缓存 5 秒，避免发现页每次刷新都读盘。
 * - 纯本地、无网络、无隐私外泄；不上报。
 */
object HotStats {

    private const val FILE = "hot_stats.json"
    private const val OPEN_WEIGHT = 2
    private const val CACHE_MS = 5_000L
    private val WS = Regex("\\s+")

    private var cache: MutableMap<String, Int>? = null
    private var cacheAt = 0L

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /**
     * 书名归一化（纯逻辑，可单测）：首尾空白剔除 → 转小写 → 移除所有空白。
     * 口径与原有 `key` 完全一致；空白判定沿用 [Char.isWhitespace]
     * （含全角空格 / 制表符 / 换行），内部全角空格是否被移除以现有 `\s+` 正则为准。
     * R30：小写固定 `Locale.ROOT`，避免土耳其等区域把 I 转成 ı 导致同一本书分成两条热度；
     * 正则预编译，避免每次归一化都重新构造 Pattern。
     */
    internal fun normalize(name: String): String =
        name.trim().lowercase(Locale.ROOT).replace(WS, "")

    private fun key(name: String): String = normalize(name)

    /** 某本书当前的累计热度（0 = 还没记录过）。 */
    @Synchronized
    fun hits(ctx: Context, bookName: String): Int = load(ctx)[key(bookName)] ?: 0

    /** 记一次热度。搜索用默认 1，点开详情用 [OPEN_WEIGHT]。 */
    @Synchronized
    fun hit(ctx: Context, bookName: String, weight: Int = 1) {
        val k = key(bookName)
        if (k.isEmpty()) return
        // R30：0 / 负数权重不应把已有热度减掉，直接忽略（保守兜底，正常调用只传正数）
        if (weight <= 0) return
        val m = load(ctx)
        m[k] = (m[k] ?: 0) + weight
        save(ctx, m)
    }

    @Synchronized
    private fun load(ctx: Context): MutableMap<String, Int> {
        val now = System.currentTimeMillis()
        cache?.let { if (now - cacheAt < CACHE_MS) return it }
        val m = HashMap<String, Int>()
        runCatching {
            val f = file(ctx)
            if (f.exists()) {
                val o = JSONObject(f.readText())
                for (k in o.keys()) m[k] = o.optInt(k)
            }
        }
        cache = m
        cacheAt = now
        return m
    }

    @Synchronized
    private fun save(ctx: Context, m: Map<String, Int>) {
        runCatching {
            val o = JSONObject()
            for ((k, v) in m) o.put(k, v)
            AtomicWrite.write(file(ctx), o.toString())
        }
        cache = HashMap(m)
        cacheAt = System.currentTimeMillis()
    }

    fun openWeight(): Int = OPEN_WEIGHT
}
