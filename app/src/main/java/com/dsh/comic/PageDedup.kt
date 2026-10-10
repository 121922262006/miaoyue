package com.dsh.comic

/**
 * **页级**重复检测（P1-⑬ 的补完；此前只做到"书级"）。
 *
 * ## 解决什么
 * 扫描件/合辑经常出现**同一页被扫了两遍**（相邻两页一模一样），读起来就是"卡住不动"。
 * 书级去重（[Dedup]）只看首图，管不到页内部。
 *
 * ## 为什么阈值比书级更严
 * [Dedup.THRESHOLD] 是 8 —— 封面判重只是"提示你可能重复了"，误报的代价是多看一眼。
 * 而页级结论会被用户当成"这页确实是重复的"，误报的代价是**误导用户以为内容有问题**。
 * 所以这里用更严的 [THRESHOLD]（6）：同一页重新编码/轻微压缩差异通常 ≤2 位，
 * 6 位仍留有余量，同时把"结构相似但不是同一页"（实测 16 位以上）挡在外面。
 *
 * ## 为什么不做"自动跳过重复页"
 * 页号被进度、书签、预加载、双页配对一整套逻辑依赖（见 HANDOFF 坑：宽页拆分为什么
 * 复用"切段"而不加虚拟页）。在读取链路上偷偷跳过页会让页码与用户认知错位。
 * 所以这里**只报告、不改变阅读行为**，由用户自己决定要不要处理原文件。
 */
object PageDedup {

    /**
     * 判定"同一页"的汉明距离上限。
     * 比书级的 8 更严，理由见类注释（页级误报会误导用户）。
     */
    const val THRESHOLD = 6

    /** 一页重复项。 */
    data class Dup(
        /** 重复页的 0-based 下标 */
        val index: Int,
        /** 与保留页的汉明距离（0 = 完全一致） */
        val distance: Int,
        /** 是否与"组内前一页"相邻 —— 相邻重复是最典型的扫描事故，置信度最高 */
        val adjacent: Boolean,
    )

    /** 一组重复页：[keep] 是保留的那页（组内最小下标），[dups] 是其余。 */
    data class Group(
        val keep: Int,
        val dups: List<Dup>,
    )

    /**
     * 找出重复页。
     *
     * @param hashes 逐页指纹（下标 = 页号）。**0L 表示"指纹无效"**（纯色/空白页，
     *   见 [Dedup.hashOf]），一律跳过 —— 否则所有空白页会互相配成一对，
     *   而"连续几页纯黑"在漫画里完全正常（转场、章节间隔）。
     * @param threshold 距离上限，默认 [THRESHOLD]
     * @return 按"保留页下标"升序的重复组；没有重复时返回空表
     */
    fun findDuplicates(hashes: List<Long>, threshold: Int = THRESHOLD): List<Group> {
        val groups = ArrayList<Group>()
        val consumed = HashSet<Int>()

        for (i in hashes.indices) {
            if (i in consumed) continue
            val h = hashes[i]
            if (h == 0L) continue

            val dups = ArrayList<Dup>()
            // 组内"前一页"用于判断相邻性：一开始是保留页，之后跟着已入组的重复页
            var prev = i
            for (j in i + 1 until hashes.size) {
                if (j in consumed) continue
                val hj = hashes[j]
                if (hj == 0L) continue
                val d = PerceptualHash.hamming(h, hj)
                if (d <= threshold) {
                    dups.add(Dup(j, d, adjacent = j == prev + 1))
                    consumed.add(j)
                    prev = j
                }
            }
            if (dups.isNotEmpty()) {
                consumed.add(i)
                groups.add(Group(i, dups))
            }
        }
        return groups
    }

    /** 一共查出多少重复页（不含被保留的那些）。 */
    fun totalDups(groups: List<Group>): Int = groups.sumOf { it.dups.size }

    /**
     * 这一组是否**高置信度**（组内每个重复页都与前一个相邻）。
     *
     * 相邻重复基本只有一个成因：扫描/合并事故。而"隔了几十页又出现一张很像的图"
     * 更可能是作者有意为之（扉页、角色介绍页），所以低置信度的组要在文案里说清楚。
     */
    fun confident(g: Group): Boolean = g.dups.all { it.adjacent }

    /**
     * 供对话框展示的一行摘要，例如 `第 3 页 ← 第 4、5 页（完全一致）`。
     *
     * "完全一致" 与 "相隔较远" 是**两个独立的维度**，必须能同时出现：
     * 一页可以既与保留页逐位相同、又隔了几十页（典型的"整段被重复粘贴"）。
     * 早期写成 `when { distance==0 -> "完全一致"; !adjacent -> "相隔较远" }`，
     * 后者被前者吃掉，用户就看不到"它离得很远"这个关键信息了。
     */
    fun describe(g: Group): String {
        val dupText = g.dups.joinToString("、") { d ->
            val body = if (d.distance == 0) "完全一致" else "差异 ${d.distance}"
            val tail = if (d.adjacent) body else "$body·相隔较远"
            "第 ${d.index + 1} 页（$tail）"
        }
        return "第 ${g.keep + 1} 页 ← $dupText"
    }

    /** 对话框标题（刻意短）。 */
    fun title(groups: List<Group>): String {
        val t = totalDups(groups)
        return if (t == 0) "没有发现重复页" else "发现 $t 处重复页"
    }

    /**
     * 整份报告的详细说明（给 toast / 说明文字用，比 [title] 长）。
     *
     * 刻意把"高置信度"和"需要自己看"分开说：用户看到"发现 5 处重复"第一反应是
     * "内容坏了"，但实际上低置信度的那几处很可能只是相似页面。
     */
    fun summary(groups: List<Group>): String {
        val total = totalDups(groups)
        if (total == 0) return "没有发现重复页"
        val confidentCount = groups.filter { confident(it) }.sumOf { it.dups.size }
        val rest = total - confidentCount
        return buildString {
            append("发现 $total 处重复页")
            if (rest > 0) {
                append("：$confidentCount 处相邻（基本可确定是扫描事故），")
                append("$rest 处相隔较远（可能只是画面相似，请自行判断）")
            } else {
                append("（均为相邻重复，基本可确定是扫描事故）")
            }
        }
    }
}
