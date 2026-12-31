package com.dsh.comic

import android.content.Context
import java.io.File

/**
 * 失败留痕（「失败可见化」的落点）。
 *
 * ## 为什么不能塞进 [CrashLog]
 *
 * `CrashLog` 记的是**进程崩了**，一份一份完整堆栈，用户点开是「粘给开发者」用的。
 * 而翻译失败是**业务性失败**：某一页 OCR 没认出来、某次请求 503、某个模型没下完。
 * 一本 200 页的书挂 30 页，就往崩溃日志里塞 30 条 —— 真正的崩溃会被冲掉，
 * 用户点开也看不懂。所以这里单独一个 sink，两个文件、两种用途。
 *
 * ## 为什么不用 `TranslateTask.message`
 *
 * 那个字段只存**最后一条**：跑完 200 页、失败 30 页，界面上只剩第 200 页的
 * 那句话。哪 30 页挂的、各自为什么挂，跑完就永久丢了 —— 这正是「看不见」的根源。
 *
 * ## 存哪、留多久
 *
 * `filesDir/failures.jsonl`，一行一条。上限 500 行 / 7 天，超出就压实
 * （[compact]）。不写进缓存目录：清缓存会把证据一起清掉。
 *
 * ## 格式
 *
 * 刻意不用 `org.json`：这个类的解析/裁剪逻辑要能在**纯 JVM 单测**里跑
 * （见 `FailureLogTest`），而 `org.json` 在 JVM 单测里是抛异常的桩。
 * 字段顺序固定，正则解析足够，且写入端只有本类。
 */
object FailureLog {

    private const val FILE = "failures.jsonl"

    /** 行数上限。500 条足够覆盖「最近一本失败较多的书」，再多用户也不会看。 */
    private const val MAX_LINES = 500

    /** 保留天数。超过就没诊断价值了（版本都换过了）。 */
    private const val MAX_AGE_MS = 7L * 24 * 3600 * 1000

    /** 单条消息上限。堆栈式的长文本对「一眼看出哪页挂了」没帮助。 */
    private const val MAX_MSG = 200

    /** 超过这个体积才压实，避免每条记录都读整个文件。 */
    private const val COMPACT_BYTES = 64 * 1024

    private val lock = Any()

    /**
     * 一条失败记录。
     *
     * @param area 失败发生在哪条链路上：`translate` / `ocr` / `render` / `persist`。
     * 用来在设置页分组（「翻译 12 处、渲染 3 处」比一个总数有用）。
     * @param page 章内页号（0 基）。不适用时 -1。
     * @param key 业务去重键（如「书+章」）；非空时同 area+key 只留首条，重复触发不再追加。
     * 落盘可缺失（旧条目反序列化按 null），不参与去重。
     */
    data class Entry(
        val ts: Long,
        val area: String,
        val page: Int,
        val msg: String,
        val key: String? = null,
    )

    /** 记一条。**绝不抛异常** —— 失败留痕本身失败，不能把调用方也带走。
     *
     * @param key 非空时按「同 area + key」去重：已有首条则跳过，不重复追加。
     */
    fun record(ctx: Context, area: String, msg: String, page: Int = -1, key: String? = null) {
        runCatching {
            val f = file(ctx)
            synchronized(lock) {
                val dup = alreadyRecorded(readEntries(f), area, key)
                if (!dup) {
                    val e = Entry(System.currentTimeMillis(), area, page, sanitize(msg), key)
                    f.appendText(encode(e) + "\n")
                    if (f.length() > COMPACT_BYTES) compact(f)
                }
            }
        }
    }

    /** 最近 [hours] 小时内的记录，新的在前。 */
    fun recent(ctx: Context, hours: Int = 24): List<Entry> {
        val since = System.currentTimeMillis() - hours * 3600_000L
        return runCatching {
            readEntries(file(ctx)).filter { it.ts >= since }.sortedByDescending { it.ts }
        }.getOrDefault(emptyList())
    }

    /** 最近 [hours] 小时内的条数（设置页副标题用）。 */
    fun count(ctx: Context, hours: Int = 24): Int = recent(ctx, hours).size

    /** 按 area 分组计数，供设置页显示「翻译 12 · 渲染 3」。 */
    fun summary(ctx: Context, hours: Int = 24): Map<String, Int> =
        recent(ctx, hours).groupingBy { it.area }.eachCount()

    /**
     * area 的中文显示名（设置页弹窗的分组行用）。
     * 落盘的是英文 key（`translate` / `persist` …），直接拼进文案会出现
     * 「共 1 处 · translate 1」这种中英混排；未知 key 原样返回 —— 以后新增
     * area 忘了加映射，也只是退回英文，不会显示成空白。
     */
    internal fun areaLabel(area: String): String = when (area) {
        "translate" -> "翻译"
        "ocr" -> "OCR"
        "render" -> "渲染"
        "persist" -> "断点"
        "download" -> "下载"
        "update" -> "更新"
        "probe" -> "图片诊断"
        else -> area
    }

    /** 清空（设置页「清空」按钮）。 */
    fun clear(ctx: Context) {
        runCatching { synchronized(lock) { file(ctx).writeText("") } }
    }

    /** 落盘路径。放在 filesDir：清缓存不该把失败证据一起清掉。 */
    fun file(ctx: Context): File = File(ctx.filesDir, FILE)

    // - ----- ---- 以下是纯逻辑，单测直接测 - ----- ----

    internal fun sanitize(msg: String): String =
        // 先吃掉 CRLF 整体：只逐个替换 \r 和 \n 会让一个换行变成两个空格，
        // 在设置页的等宽字体里显示成「a b c」，看着像排版坏了。
        msg.replace("\r\n", " ")
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .take(MAX_MSG)

    /**
     * 同 area + key 是否已有首条留痕。key 为 null（旧调用/不适用去重）时返回 false，
     * 不参与去重判定，保持既有语义。
     */
    internal fun alreadyRecorded(entries: List<Entry>, area: String, key: String?): Boolean =
        key != null && entries.any { it.area == area && it.key == key }

    internal fun encode(e: Entry): String {
        val keyPart = if (e.key.isNullOrEmpty()) "" else ",\"key\":\"" + esc(e.key) + "\""
        return """{"ts":${e.ts},"area":"${esc(e.area)}","page":${e.page},"msg":"${esc(e.msg)}"$keyPart}"""
    }

    internal fun decode(line: String): Entry? {
        val m = runCatching { LINE.matchEntire(line.trim()) }.getOrNull() ?: return null
        return Entry(
            ts = m.groupValues[1].toLongOrNull() ?: return null,
            area = unesc(m.groupValues[2]),
            page = m.groupValues[3].toIntOrNull() ?: -1,
            msg = unesc(m.groupValues[4]),
            key = m.groupValues.getOrNull(5)?.takeIf { it.isNotEmpty() },
        )
    }

    /** 读全文 → 解析。坏行直接跳过：日志文件被写坏不该让设置页打不开。 */
    internal fun readEntries(f: File): List<Entry> {
        if (!f.isFile) return emptyList()
        return runCatching { f.readLines() }.getOrDefault(emptyList())
            .mapNotNull { decode(it) }
    }

    /**
     * 压实：按时间与条数截断，返回保留下来的（旧→新）。
     *
     * 两个条件都要满足才留：没超龄、且在前 [max] 条之内。
     * 之所以「先按时间筛再取尾部」，是因为文件可能因时钟回拨或手改而乱序 ——
     * 直接取尾部会把最新的一条留在最前面那种异常顺序里丢掉。
     */
    internal fun trim(entries: List<Entry>, now: Long, max: Int = MAX_LINES): List<Entry> {
        val fresh = entries.filter { it.ts >= now - MAX_AGE_MS }.sortedBy { it.ts }
        return if (fresh.size <= max) fresh else fresh.takeLast(max)
    }

    private fun compact(f: File) {
        val kept = trim(readEntries(f), System.currentTimeMillis())
        AtomicWrite.write(f, kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n") { encode(it) })
    }

    private fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    private fun unesc(s: String): String {
        if ('\\' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> sb.append('\\')
                    '"' -> sb.append('"')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 一行记录的正则。
     *
     * **收尾必须写成 `\}`**：Android 的 `java.util.regex` 是 ICU 实现，裸 `}` 会抛
     * `PatternSyntaxException`（JVM 单测里是宽松的，不会报）。曾经就因为这个 `}` 少了
     * 转义，`FailureLog` 的 `<clinit>` 在真机上直接抛 `ExceptionInInitializerError`，
     * 整个失败留痕静默失效（设置页永远显示「近 24 小时无」）。
     * `FailureLogLinePatternTest` 会挡住这类退化。
     */
    internal const val LINE_PATTERN =
        """^\{"ts":(\d+),"area":"((?:[^"\\]|\\.)*)","page":(-?\d+),"msg":"((?:[^"\\]|\\.)*)"(?:,"key":"((?:[^"\\]|\\.)*)")?\}$"""

    /** 延迟编译：即使正则写坏了，也只影响 [decode]，不连累 [record] 的类初始化。 */
    private val LINE by lazy { Regex(LINE_PATTERN) }
}
