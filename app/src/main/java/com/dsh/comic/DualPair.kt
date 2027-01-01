package com.dsh.comic

/**
 * 双页模式的「左右交换」（调研 的缺项「左右可交换」， 补）。
 *
 * 背景：横向连续 + 双页时，一「行」并排两页（RecyclerView 第 0/1 项、2/3 项……）。
 * 阅读方向（rtl）决定的是**行内哪边是先读的那页**（RTL 时第 1 页在右）；
 * 但扫描/打包顺序偶尔与阅读方向相反（日漫按左→右排版、或合集把两页拼反），
 * 此时一屏里的两页会左右颠倒，用户只能整本换阅读方向——顺带把单页模式的
 * 翻页方向也一起改坏。本开关只交换**双页配对的内容**，不动其它任何东西。
 *
 * 语义边界（写清楚，免得以后被"顺手改坏"）：
 * - 交换只发生在**成对的整对**内（0/1、2/3…；开了「封面独占」则从 1/2、3/4… 起）；
 * - 页数为奇数时落单的最后一页**不换**——半对没有"左右"可换，换了反而跳页感；
 * - 交换只影响**画面内容**，不动页号语义：进度、书签、跳页、预载仍以槽位
 * （= position = 页号）记账。这是双页交换的通行做法：换的是摆放，不是页序。
 *
 * R52 / C-01「按章双页配对边界」在此之上加了 [restarts]（0-based 配对重新起点）：
 * 除封面独占外，可对某章指定若干「从第 N 页起重新两页一组」（如卷首彩页 / 广告页
 * 插在中间，后续跨页整体错位一格，从这里起重新配对即可对齐）。规则：
 * - 边界去重排序，只保留有意义的起点（`(封面起点+1) .. (页数-2)`）——见 [normalizeRestarts]；
 * - 封面独占时第 0 页恒单独；每个段落 [起点, 下一界) 内按 `段首 + 2k` 两两成对；
 * - 段落长度为奇数时，段落最后一页落单（不参与交换、独占一行、页码显示单页）；
 * - 所有函数对 `restarts` 默认空表，与旧行为完全一致（纯逻辑，便于单测）。
 */
object DualPair {

    /**
     * R108：双页模式下实际用于 [pageAt] 的「交换」开关 = 用户「双页时交换左右」与阅读方向（rtl）异或。
     *
     * 连续双页网格按默认行向（槽位 0 在左、1 在右）摆放；右→左阅读时先读的一页应在右侧，
     * 因此 RTL 默认要把整对内容互换（`pageAt(..., swap = true)`）才能让页序从右往左。
     * 用户的「双页时交换左右」是相对当前阅读方向的反转开关：同时开启/同时关闭时两次反转抵消，
     * 画面回到从左往右（`userSwap == rtl` 时为 false）。只影响画面内容映射，不动槽位/页号语义。
     */
    fun effectiveSwap(userSwap: Boolean, rtl: Boolean): Boolean = userSwap != rtl

    /**
     * [position] 槽位该显示的页号（0-based）。
     *
     * 参数非法（越界 / 负页数）时原样返回 [position]，绝不产生越界下标——
     * 适配器会在回收/预载时拿各种边界 position 来问。
     */
    fun pageAt(
        position: Int,
        pageCount: Int,
        coverAlone: Boolean,
        swap: Boolean,
        restarts: List<Int> = emptyList(),
    ): Int {
        if (position < 0 || pageCount <= 0 || position >= pageCount) return position
        if (!swap) return position
        val base = pairBase(position, pageCount, coverAlone, restarts)
        // 封面独占的第 0 页 / 落单页：没有"左右"可换
        if (base < 0) return position
        val last = pairLast(base, pageCount, coverAlone, restarts)
        if (last == base) return position
        // 整对内互换：base ↔ base+1
        return base + last - position
    }

    /**
     * R49 / C-07：双页模式的页码显示文案（1-based）。
     *
     * - 非双页 / 总页数 ≤ 1 / 封面独占的第 0 页 / 落单的最后一页 → `"当前页 / 总页数"`；
     * - 双页且当前页属于完整的一对 → `"起始页–末页 / 总页数"`（如 `"3–4 / 51"`）。
     *
     * 槽位与页号在双页模式下 1:1（交换只换画面内容不动页号语义），所以直接按
     * [pageAt] 同一套分组（`段首 + ((cur - 段首) / 2) * 2`），与 [coverAlone] / [restarts] 口径一致。
     */
    fun pageLabel(
        current: Int,
        pageCount: Int,
        coverAlone: Boolean,
        dual: Boolean,
        restarts: List<Int> = emptyList(),
    ): String {
        val total = pageCount.coerceAtLeast(0)
        if (total == 0) return "0 / 0"
        val cur = current.coerceIn(0, total - 1)
        if (!dual || total <= 1) return "${cur + 1} / $total"
        val base = pairBase(cur, total, coverAlone, restarts)
        if (base < 0) return "${cur + 1} / $total"
        val last = pairLast(base, total, coverAlone, restarts)
        return if (last > base) "${base + 1}–${last + 1} / $total" else "${cur + 1} / $total"
    }

    // ================= R52 / C-01：按章配对边界 =================

    /**
     * 规范化配对重新起点列表：只保留**有意义**的起点并去重排序。
     *
     * 封面起点 `baseStart = coverAlone ? 1 : 0`；起点必须 `> baseStart`（等于默认起点无意义）
     * 且 `<= pageCount - 2`（要留出至少一页与它成对，否则等于"从这里起单页"没有意义）。
     */
    fun normalizeRestarts(restarts: List<Int>, pageCount: Int, coverAlone: Boolean): List<Int> {
        if (pageCount <= 0) return emptyList()
        val baseStart = if (coverAlone) 1 else 0
        val minB = baseStart + 1
        val maxB = pageCount - 2
        if (minB > maxB) return emptyList()
        return restarts.filter { it in minB..maxB }.distinct().sorted()
    }

    /**
     * 给"调整本章配页"的输入框算合法的**1-based**起页区间。
     * 页数太少（无合法起点）返回 [IntRange.EMPTY]。
     */
    fun restartInputRange(pageCount: Int, coverAlone: Boolean): IntRange {
        if (pageCount <= 0) return IntRange.EMPTY
        val baseStart = if (coverAlone) 1 else 0
        val minB = baseStart + 1
        val maxB = pageCount - 2
        return if (minB > maxB) IntRange.EMPTY else (minB + 1)..(maxB + 1)
    }

    /** 新增一个起点（0-based）并返回规范化后的列表；非法 / 无意义起点会被 [normalizeRestarts] 滤掉。 */
    fun addRestart(restarts: List<Int>, startIndex: Int, pageCount: Int, coverAlone: Boolean): List<Int> =
        normalizeRestarts(restarts + startIndex, pageCount, coverAlone)

    /** 移除一个起点（0-based），返回去重排序后的列表。 */
    fun removeRestart(restarts: List<Int>, startIndex: Int): List<Int> =
        restarts.filter { it != startIndex }.distinct().sorted()

    /**
     * GridLayoutManager 的 `getSpanSize`：双页网格里哪些页要**独占一行**（span=2）。
     *
     * - 封面独占的第 0 页；
     * - 各段落（`[封面起点, 界1)`、`[界1, 界2)`……）长度为奇数时，段落最后一页落单独占一行。
     *
     * 不独占一行的页返回 1（两页并排）。越界位置返回 1。
     */
    fun spanFor(position: Int, pageCount: Int, coverAlone: Boolean, restarts: List<Int>): Int {
        if (position < 0 || pageCount <= 0 || position >= pageCount) return 1
        if (coverAlone && position == 0) return 2
        val base = pairBase(position, pageCount, coverAlone, restarts)
        if (base < 0) return 1
        val last = pairLast(base, pageCount, coverAlone, restarts)
        return if (last == base) 2 else 1
    }

    /** 该页在双页网格中是否独占一行（封面独占第 0 页，或段落落单页）。 */
    fun isRowAlone(position: Int, pageCount: Int, coverAlone: Boolean, restarts: List<Int>): Boolean =
        spanFor(position, pageCount, coverAlone, restarts) == 2

    /**
     * R110：双页网格里「独占一行的落单页」（封面独占第 0 页 / 各段奇数尾页）的左右补白（px）。
     *
     * GridLayoutManager 给落单页 span=2（独占整行，下一段才能从新行重新配对）；若直接让它铺满整行：
     * - 画面会比成对页宽近一倍，与相邻行对不齐；
     * - 连续滚动 + 页间贴合时，item 高度仍按「半行宽 × 高宽比」占位，铺满整行会被竖向裁掉一半。
     * 因此落单页内容只占半行宽，另一半补成空白，并**贴近阅读起点边缘**（左→右贴左，右→左贴右）。
     * 非落单页 / 非法入参 / 宽度 ≤ 0 返回 `(0, 0)`。
     *
     * @param viewWidth 整行（屏幕）宽度 px
     * @param position 槽位（= 页号）
     * @return `Pair(左补白 px, 右补白 px)`；两值之和 = 整行宽 − 半行宽（奇数宽多出的 1px 落在补白侧），
     *        使内容宽度恒等于成对页的一列宽（`viewWidth / 2`）。
     */
    fun loneRowPadding(
        viewWidth: Int,
        position: Int,
        pageCount: Int,
        coverAlone: Boolean,
        restarts: List<Int> = emptyList(),
        rtl: Boolean = false,
    ): Pair<Int, Int> {
        if (viewWidth <= 0) return 0 to 0
        if (spanFor(position, pageCount, coverAlone, restarts) != 2) return 0 to 0
        val half = viewWidth / 2
        val gap = viewWidth - half
        if (gap <= 0) return 0 to 0
        return if (rtl) gap to 0 else 0 to gap
    }

    /**
     * 该页所属"对"的起点（0-based）。封面独占的第 0 页或非法入参返回 -1（没有对）。
     */
    fun pairBase(position: Int, pageCount: Int, coverAlone: Boolean, restarts: List<Int>): Int {
        if (position < 0 || pageCount <= 0 || position >= pageCount) return -1
        val baseStart = if (coverAlone) 1 else 0
        if (position < baseStart) return -1
        val rs = normalizeRestarts(restarts, pageCount, coverAlone)
        var seg = baseStart
        for (b in rs) {
            if (b > seg && b <= position) seg = b else if (b > position) break
        }
        return seg + ((position - seg) / 2) * 2
    }

    /**
     * 该页所属"对"的末页（0-based）：完整一对返回 `base + 1`，落单页 / 封面独占返回 [base]。
     * 非法入参（[pairBase] 返回 -1）原样返回 -1。
     */
    fun pairLast(base: Int, pageCount: Int, coverAlone: Boolean, restarts: List<Int>): Int {
        if (base < 0) return -1
        val rs = normalizeRestarts(restarts, pageCount, coverAlone)
        val next = rs.firstOrNull { it > base } ?: pageCount
        return if (base + 1 < next) base + 1 else base
    }

    // ---- 持久化编解码（纯逻辑；org.json 在 JVM 单测里可用） ----

    /**
     * `书 key -> (章 key -> 起点列表)` 编成紧凑 JSON。空列表 / 空章 / 空书不写入。
     * 列表按去重升序落盘，保证同一配置编码结果稳定。
     */
    fun encodeRestartStore(store: Map<String, Map<String, List<Int>>>): String {
        val root = org.json.JSONObject()
        for ((book, byCh) in store) {
            val bo = org.json.JSONObject()
            for ((ch, list) in byCh) {
                val clean = list.distinct().sorted()
                if (clean.isEmpty()) continue
                val arr = org.json.JSONArray()
                for (v in clean) arr.put(v)
                bo.put(ch, arr)
            }
            if (bo.length() > 0) root.put(book, bo)
        }
        return root.toString()
    }

    /**
     * 解析 [encodeRestartStore] 的输出。坏 JSON / 空串返回空表；
     * 单章脏数据（非数组、负值）跳过，不连累其它章；空列表丢弃。
     */
    fun decodeRestartStore(raw: String?): Map<String, Map<String, List<Int>>> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, Map<String, List<Int>>>()
        runCatching {
            val root = org.json.JSONObject(raw)
            val bookKeys = root.keys()
            while (bookKeys.hasNext()) {
                val bk = bookKeys.next()
                val bo = root.optJSONObject(bk) ?: continue
                val byCh = LinkedHashMap<String, List<Int>>()
                val chKeys = bo.keys()
                while (chKeys.hasNext()) {
                    val ck = chKeys.next()
                    val arr = bo.optJSONArray(ck) ?: continue
                    val list = ArrayList<Int>()
                    for (i in 0 until arr.length()) {
                        val v = arr.optInt(i, Int.MIN_VALUE)
                        if (v != Int.MIN_VALUE && v >= 0) list.add(v)
                    }
                    val clean = list.distinct().sorted()
                    if (clean.isNotEmpty()) byCh[ck] = clean
                }
                if (byCh.isNotEmpty()) out[bk] = byCh
            }
        }
        return out
    }
}