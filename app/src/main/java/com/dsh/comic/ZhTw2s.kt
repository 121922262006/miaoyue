package com.dsh.comic

import java.io.File

/**
 * R85 / D-12：繁体 → 简体**显示层**转换（纯逻辑、无 Android 依赖）。
 *
 * 只用于把正文显示成简体，不改原始章节缓存 / 搜索折叠 / 书签 / 进度下标：
 * - 内置表为高置信度常用字 1:1 映射（复用 [HanziFold] 对照表，不改变搜索行为）；
 * - 词级短语表只收**等长**替换（如「軟體→软件」），保证转换前后 UTF-16 长度完全一致，
 *   分页 / 字符偏移 / 标注区间不会错位；
 * - 可选外部词典来自 [ZhDictStore]（同样只接受等长条目），损坏时自动退回内置表。
 */
object ZhTw2s {

    private val BASE: Map<Char, Char> by lazy { buildMap(HanziFold.foldPairs) }

    /** 等长常用短语（繁体 → 简体），最长 3 字；不改变字符串长度。 */
    private val PHRASES: Map<String, String> = mapOf(
        "為什麼" to "为什么",
        "什麼" to "什么",
        "這樣" to "这样",
        "那樣" to "那样",
        "這裡" to "这里",
        "那裡" to "那里",
        "裡面" to "里面",
        "臺灣" to "台湾",
        "國際" to "国际",
        "軟體" to "软件",
        "網路" to "网络",
        "資訊" to "资讯",
        "電腦" to "电脑",
        "手機" to "手机",
        "螢幕" to "屏幕",
        "資料" to "资料",
        "系統" to "系统",
        "設定" to "设定",
        "時間" to "时间",
        "問題" to "问题",
        "應該" to "应该",
        "已經" to "已经",
    )

    @Volatile private var external: Map<Char, Char> = emptyMap()
    @Volatile private var dictLoaded: Boolean = false

    fun dictLoaded(): Boolean = dictLoaded

    /** 从词典目录加载 active 词典；读不到 / 损坏保持旧词典（首次为空）。 */
    fun loadDictionaryFrom(dir: File) {
        val loaded = runCatching { ZhDictStore.loadActiveDict(dir) }.getOrDefault(emptyMap())
        if (loaded.isNotEmpty()) external = loaded
        dictLoaded = true
    }

    /** 测试 / 更换词典用：直接注入外部字表。 */
    fun setExternalDictionary(map: Map<Char, Char>) {
        external = map
        dictLoaded = true
    }

    fun resetExternalDictionary() {
        external = emptyMap()
        dictLoaded = false
    }

    /** 内部：合并字表（外部优先，用于词典更新后覆盖内置）。 */
    private fun table(): Map<Char, Char> {
        val ext = external
        if (ext.isEmpty()) return BASE
        return BASE + ext
    }

    /**
     * 转换显示文本。`enabled=false` 原样返回（零分配）；没有可转换字符也原样返回。
     * 输出与输入**长度严格相等**。
     */
    fun convert(text: String, enabled: Boolean = true): String {
        if (!enabled || text.isEmpty()) return text
        val map = table()
        val n = text.length
        val sb = StringBuilder(n)
        var changed = false
        var i = 0
        while (i < n) {
            // 3 字短语优先，其次 2 字，最后单字
            if (i + 3 <= n) {
                val p = PHRASES[text.substring(i, i + 3)]
                if (p != null) {
                    sb.append(p)
                    i += 3
                    changed = true
                    continue
                }
            }
            if (i + 2 <= n) {
                val p = PHRASES[text.substring(i, i + 2)]
                if (p != null) {
                    sb.append(p)
                    i += 2
                    changed = true
                    continue
                }
            }
            val ch = text[i]
            val t = map[ch]
            if (t != null) {
                sb.append(t)
                changed = true
            } else {
                sb.append(ch)
            }
            i++
        }
        return if (changed) sb.toString() else text
    }

    /** 用给定字表做等长转换（词典解析 / 测试用）。 */
    fun convertWith(table: Map<Char, Char>, text: String): String {
        if (text.isEmpty() || table.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var changed = false
        for (ch in text) {
            val t = table[ch]
            if (t == null) sb.append(ch) else {
                sb.append(t)
                changed = true
            }
        }
        return if (changed) sb.toString() else text
    }

    private fun buildMap(pairs: String): Map<Char, Char> {
        val m = HashMap<Char, Char>(256)
        for (pair in pairs.split(' ')) {
            if (pair.length == 2) m[pair[0]] = pair[1]
        }
        return m
    }
}
