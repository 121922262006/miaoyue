package com.dsh.comic.color

import android.content.Context
import com.dsh.comic.AtomicWrite
import com.dsh.comic.OfflineEnhance
import java.io.File

/**
 * 上色自检结果落盘（P2-7）：把 [BookQc] 每页的实测指标留下来。
 *
 * ## 为什么要有它
 *
 * P0-5 把 BookQc 从"只打日志"升级成门禁后，超标页会被静默挡下、退回原图。
 * 但结果**只打 logcat，跑完就丢**——用户不知道一本书 20 页里 9 页被挡了，
 * 还以为上色就是这样。这和 P2-1 的翻译失败是同一类问题：
 * **门禁做了决定，却不留证据。**
 *
 * ## 为什么不放翻译 manifest
 *
 * 路线图 P2-7 写"每页评分写入 manifest"，但那节在翻译章节里，
 * 而 BookQc 四项指标（纸白/暗部/暖偏/页边）量的是**上色质量**，跟翻译无关。
 * 塞进翻译 manifest 等于把两套关注点混进一个文件。这里放在上色自己的目录。
 *
 * ## 存哪、怎么活
 *
 * `filesDir/offline/<md5(comicKey)>/qc_<后端>_L<档位>.jsonl`，每本书、每个后端+档位一份，
 * 一行一页：`{"i":12,"paper":8.3,"dark":null,"darkWarm":2.1,"edge":5.0,"rejected":false}`
 * - NaN 写 null（样本不足的掩膜，如纯文字页没有暗部）；
 * - **跨轮累计、按页号去重**：worker 一轮 8 分钟只跑 20 来页、要几个充电窗口才跑完一本，
 *   每轮清空的话用户永远只看得到最后一轮那 20 页。而门禁拦下/成功落盘的页下一轮都会
 *   `skip`，同一页通常只测一次，所以累计天然不会膨胀；`save()` 失败导致重测的页会在
 *   [read] 里按页号去重（保留最新一条）；
 * - 清理跟着 `OfflineEnhanceStore.clearFor` 走（书移出书库/清预增强时整目录删除），
 *   所以这里**刻意放在书目录内**而不是 `offline/qc/` 平级目录——放外面会残留脏报告；
 * - 上限 500 行；超过 64KB 才压实一次（常态 O(1) 追加），截断保留最新的。
 */
object BookQcReport {

    private const val QC_FILE_PREFIX = "qc_"
    private const val MAX_LINES = 500

    /** 超过这个体积才压实，避免每条记录都读整个文件（与 FailureLog 同口径）。 */
    private const val COMPACT_BYTES = 64 * 1024

    /** 一行记录。NaN 用 null 表示，便于 JSON 序列化。 */
    data class Entry(
        val index: Int,
        val paper: Float?,
        val dark: Float?,
        val darkWarm: Float?,
        val edge: Float?,
        val rejected: Boolean,
    ) {
        /** 这一页是否超标（四项任一越线）。与 BookQc.PageQc.violations() 同口径。 */
        fun violated(): Boolean =
            (paper != null && paper > BookQc.PAPER_TH) ||
                (dark != null && dark > BookQc.DARK_TH) ||
                (darkWarm != null && darkWarm > BookQc.DARK_WARM_TH) ||
                (edge != null && edge > BookQc.EDGE_TH)

        fun describe(): String = buildString {
            append("第 ${index + 1} 页  ")
            append("纸白=${fmt(paper)} 暗部=${fmt(dark)} 暖偏=${fmt(darkWarm)} 页边=${fmt(edge)}")
            if (rejected) append("  ⚠ 已拦下（退回原图）")
        }

        private fun fmt(v: Float?) = if (v == null) "—" else v.toInt().toString()
    }

    /**
     * 报告文件位置：**书目录内**（与档位目录平级）。
     *
     * 为什么不建 `offline/qc/` 平级目录：`OfflineEnhanceStore.clearFor` 只删 `offline/<md5>/`，
     * 放外面会在清预增强后留下上一轮的旧报告，重跑时和本次结果混在一起。
     * 放里面则随书目录一起被清，且 `countFor` 只数 `.jpg`、阅读端只读档位目录，都不受影响。
     */
    fun fileFor(
        ctx: Context,
        comicKey: String,
        level: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): File = File(
        File(File(ctx.filesDir, OfflineEnhance.DIR), OfflineEnhance.dirName(comicKey)),
        "${QC_FILE_PREFIX}${backendId}_L$level.jsonl",
    )

    /** 从 PageQc 造一条记录。纯函数，便于单测。 */
    fun entryOf(index: Int, qc: BookQc.PageQc, rejected: Boolean): Entry = Entry(
        index = index,
        paper = qc.paper.takeIf { !it.isNaN() },
        dark = qc.dark.takeIf { !it.isNaN() },
        darkWarm = qc.darkWarm.takeIf { !it.isNaN() },
        edge = qc.edge.takeIf { !it.isNaN() },
        rejected = rejected,
    )

    /**
     * JSONL 单行序列化。**不用 org.json**：与 [com.dsh.comic.FailureLog] 同口径——
     * 写入端只有本类、格式固定，手写足够；更重要的是 org.json 会容忍尾部的多余字符
     * （`{"i":0}extra` 也能解析出来），而JSONL 被写坏时我们要的是"宁可不认，也别错认"。
     */
    internal fun encode(e: Entry): String =
        """{"i":${e.index},"paper":${num(e.paper)},"dark":${num(e.dark)},""" +
            """"darkWarm":${num(e.darkWarm)},"edge":${num(e.edge)},"rejected":${e.rejected}}"""

    private fun num(v: Float?): String = v?.toString() ?: "null"

    /** 坏行返回 null（跳过，不影响其它行）。字段顺序固定，多一个字符都不认。 */
    internal fun decode(line: String): Entry? {
        val m = LINE.matchEntire(line.trim()) ?: return null
        val idx = m.groupValues[1].toIntOrNull() ?: return null
        if (idx < 0) return null
        return runCatching {
            fun f(s: String) = if (s == "null") null else s.toFloat()
            Entry(
                index = idx,
                paper = f(m.groupValues[2]),
                dark = f(m.groupValues[3]),
                darkWarm = f(m.groupValues[4]),
                edge = f(m.groupValues[5]),
                rejected = m.groupValues[6] == "true",
            )
        }.getOrNull()
    }

    private val LINE = Regex(
        """^\{"i":(-?\d+),"paper":(null|-?[\d.Ee+-]+),"dark":(null|-?[\d.Ee+-]+),""" +
            """"darkWarm":(null|-?[\d.Ee+-]+),"edge":(null|-?[\d.Ee+-]+),"rejected":(true|false)\}$"""
    )

    /**
     * 追加一条记录。**不要每轮 [clear]**：worker 分多个充电窗口跑一本书，每轮清会把
     * 之前的证据抹掉（详见文件头「存哪、怎么活」）。
     *
     * 用 `appendText` 而不是整表重写：worker 每页都调一次，整表重写一本 200 页就是 O(n²)。
     * 与 `FailureLog.record` 同口径——加 synchronized 防同进程并发写串，超长才压实。
     */
    private val lock = Any()

    fun append(
        ctx: Context,
        comicKey: String,
        level: Int,
        backendId: String,
        entry: Entry,
    ) {
        runCatching {
            val f = fileFor(ctx, comicKey, level, backendId)
            synchronized(lock) {
                if (f.parentFile?.exists() == false) f.parentFile?.mkdirs()
                f.appendText(encode(entry) + "\n")
                // 只在体积超限时压实：每页都 readLines 数行数，一本 200 页又变回 O(n²) 读取
                if (f.length() > COMPACT_BYTES) compact(f)
            }
        }
    }

    /** 只保留最新 [MAX_LINES] 行。 */
    private fun compact(f: File) {
        val kept = runCatching { f.readLines() }.getOrDefault(emptyList()).takeLast(MAX_LINES)
        AtomicWrite.write(f, kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
    }

    /**
     * 读回累计报告，**同一页号只保留最后一条**（`save()` 失败会让该页下一轮重测并再记一条）。
     * 保持插入顺序，读出来就是页号顺序，设置页可以直接列。
     */
    fun read(
        ctx: Context,
        comicKey: String,
        level: Int,
        backendId: String,
    ): List<Entry> = runCatching {
        val f = fileFor(ctx, comicKey, level, backendId)
        if (!f.isFile) emptyList()
        else f.readLines().mapNotNull { decode(it) }
            .associateBy { it.index }.values.toList()
    }.getOrDefault(emptyList())

    /** 清空报告。生产路径不调用（清理走 `OfflineEnhanceStore.clearFor`），留给测试/手动重置。 */
    fun clear(
        ctx: Context,
        comicKey: String,
        level: Int,
        backendId: String,
    ) = runCatching { fileFor(ctx, comicKey, level, backendId).delete() }.getOrDefault(false)

    /**
     * 摘要：`20 页中 9 页被挡`。
     *
     * 按 [Entry.rejected]（门禁当时的实际决定）计数，不按 [Entry.violated]（拿**当前**阈值
     * 重算）——阈值以后调过的话两者会不一致，那时用户看到的历史记录应反映"当时真被挡了"。
     * `violated()` 留给审核方复核阈值口径是否一致。
     */
    fun summary(entries: List<Entry>): String {
        if (entries.isEmpty()) return "还没有自检记录"
        val flagged = entries.count { it.rejected }
        return "${entries.size} 页中 $flagged 页被挡" +
            if (flagged == 0) "（三项全过）" else "（已退回原图，不影响阅读）"
    }
}
