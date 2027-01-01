package com.dsh.comic

/**
 * R78 / A-10：存储分域（存储统计与配额隔离的**唯一口径**）。
 *
 * 背景：喵阅的数据都堆在 `filesDir` / `cacheDir` 下，之前缓存页只有「漫画离线副本」
 * 一个总数与清理入口；哪些是**用户主动留存的数据**（删了就没了）、哪些是**可再生成缓存**
 * （随时能清）、配额（`CacheLimit` + `OfflineTrim`）到底作用于谁，代码里没有一处说清。
 *
 * 这里把边界钉死成一张表：
 * - [Zone.COMIC_COPIES] 漫画离线副本：**唯一计入离线配额**的域（[Zone.quota] = true），
 *   自动清理仍走原有护栏（默认关 / 7 天宽限期 / 私密书保护 / 只删到刚好不超）；
 * - [Zone.NOVELS] 小说离线正文、[Zone.TRANSLATIONS] 译文成品、[Zone.BACKUPS] 自动备份：
 *   用户主动留存的数据，**不参与任何自动配额与自动清理**；
 * - [Zone.COVERS] 封面缓存、[Zone.EXPORTS] 分享临时包、[Zone.TEMP] 临时缓存：
 *   可再生成，界面给出各自的一键清理（[Zone.cleanable] = true）；
 * - [Zone.EXTENSIONS] / [Zone.MODELS] / [Zone.UPDATE] / [Zone.APP_DATA]：配置、扩展与模型，
 *   既不进配额也不给"一键清空"（要删走各自的管理入口）。
 *
 * 未来若做持久化在线图片缓存：落独立目录并在 [classifyFilesRoot] 里登记成新的可再生成域，
 * 届时需显式决定是否进配额（不在 [Zone.quota] 里就默认不进）。
 * 私密书与引用模式目录继续由 [ComicCache] / [PrivateShelf] 各自跳过，不在本表重复口径。
 */
object StorageDomains {

    enum class Zone(
        val key: String,
        val title: String,
        /** 计入离线配额（[CacheLimit] / [OfflineTrim]）？ */
        val quota: Boolean,
        /** 是否可再生成缓存（界面给一键清理）？ */
        val cleanable: Boolean,
        /** 一句话说明（点非清理行时提示 / 副文案用） */
        val note: String,
    ) {
        COMIC_COPIES(
            "comics", "漫画离线副本", quota = true, cleanable = false,
            note = "你主动留存的副本：离线配额只统计这一域；自动清理默认关闭，开启后也只删最久未打开且超过 7 天的，私密书不动",
        ),
        NOVELS(
            "novels", "小说离线正文", quota = false, cleanable = false,
            note = "你主动留存的离线正文：不参与任何自动配额与自动清理",
        ),
        TRANSLATIONS(
            "translate", "译文成品", quota = false, cleanable = false,
            note = "已烧录的中文译文成品：你的成果，不参与自动清理（要删请到翻译相关页面逐本处理）",
        ),
        COVERS(
            "covers", "封面缓存", quota = false, cleanable = true,
            note = "可再生成的封面缩略图，可随时清空",
        ),
        BACKUPS(
            "backups", "自动备份", quota = false, cleanable = false,
            note = "自动备份的 JSON：按保留份数自动轮换，不参与离线配额",
        ),
        EXPORTS(
            "exports", "分享临时包", quota = false, cleanable = true,
            note = "分享/导出时落到缓存目录的临时压缩包，可随时清空",
        ),
        TEMP(
            "temp", "临时缓存（其他）", quota = false, cleanable = true,
            note = "解码与网络临时文件，可随时清空",
        ),
        EXTENSIONS(
            "mihon_ext", "Mihon 扩展", quota = false, cleanable = false,
            note = "已安装的书源扩展，请在扩展管理页卸载",
        ),
        MODELS(
            "llm", "本地模型", quota = false, cleanable = false,
            note = "本地 LLM / 翻译模型文件，请在模型管理页删除",
        ),
        UPDATE(
            "update", "更新包", quota = false, cleanable = false,
            note = "下载的安装包，升级/安装后由更新流程自行清理",
        ),
        APP_DATA(
            "app_data", "配置与索引", quota = false, cleanable = false,
            note = "书源规则、术语表、配色、索引与设置等应用数据：不进配额也不提供一键清空",
        ),
    }

    /** 展示顺序：用户数据在前、可清理缓存居中、配置在后（界面按此顺序出）。 */
    val ORDER = listOf(
        Zone.COMIC_COPIES, Zone.NOVELS, Zone.TRANSLATIONS,
        Zone.COVERS, Zone.EXPORTS, Zone.TEMP,
        Zone.BACKUPS, Zone.EXTENSIONS, Zone.MODELS, Zone.UPDATE, Zone.APP_DATA,
    )

    /** 一个域的占用（bytes = 字节数，files = 文件数）。 */
    data class Slice(val zone: Zone, val bytes: Long, val files: Int)

    /**
     * `filesDir` 顶层条目归类。未知条目一律归 [Zone.APP_DATA]（保守：不给清理、不进配额）。
     */
    fun classifyFilesRoot(name: String): Zone = when (name.trim().lowercase()) {
        "comics" -> Zone.COMIC_COPIES
        "novels" -> Zone.NOVELS
        "translate" -> Zone.TRANSLATIONS
        "covers" -> Zone.COVERS
        "backups" -> Zone.BACKUPS
        "mihon_ext" -> Zone.EXTENSIONS
        "llm" -> Zone.MODELS
        "update" -> Zone.UPDATE
        else -> Zone.APP_DATA
    }

    /** `cacheDir` 顶层条目归类：只有 `exports` 是独立域，其余临时文件归 [Zone.TEMP]。 */
    fun classifyCacheRoot(name: String): Zone =
        if (name.trim().lowercase() == "exports") Zone.EXPORTS else Zone.TEMP

    /**
     * 配额口径：**只统计 [Zone.quota] 为真的域**（当前仅漫画离线副本）。
     * 小说 / 译文 / 备份 / 封面缓存 / 临时缓存一律不计入 —— 缓存清理与配额检查不会误伤用户数据。
     */
    fun quotaBytes(slices: List<Slice>): Long {
        var sum = 0L
        for (s in slices) if (s.zone.quota && s.bytes > 0) sum += s.bytes
        return sum
    }

    /** 可再生成缓存合计（仅 [Zone.cleanable] 域）。 */
    fun cleanableBytes(slices: List<Slice>): Long {
        var sum = 0L
        for (s in slices) if (s.zone.cleanable && s.bytes > 0) sum += s.bytes
        return sum
    }

    fun totalBytes(slices: List<Slice>): Long {
        var sum = 0L
        for (s in slices) if (s.bytes > 0) sum += s.bytes
        return sum
    }

    /** 把缺失的域补成 0（固定顺序、固定长度，界面行不会因扫描差异而跳动）。 */
    fun normalize(slices: List<Slice>): List<Slice> {
        val by = HashMap<Zone, Slice>()
        for (s in slices) {
            val old = by[s.zone]
            by[s.zone] = if (old == null) s else Slice(s.zone, old.bytes + s.bytes, old.files + s.files)
        }
        return ORDER.map { z -> by[z]?.copy(bytes = by[z]!!.bytes.coerceAtLeast(0), files = by[z]!!.files.coerceAtLeast(0)) ?: Slice(z, 0L, 0) }
    }

    /** 行的副标题：`N 项 · 12.3 MB`。 */
    fun subtitle(slice: Slice): String = "${slice.files} 项 · ${human(slice.bytes)}"

    /** 配额口径说明（存储分域列表下方那行）。 */
    fun quotaNote(): String = "离线配额只统计「漫画离线副本」；小说正文、译文与备份是你的数据，不参与任何自动清理；封面与临时缓存可随时清理，不计入配额。"

    /**
     * 人类可读的字节数（IEC 口径，1024 进制，1 位小数；纯函数，便于单测）。
     * 0 显示 `0 B`；负数按 0 处理。
     */
    fun human(bytes: Long): String {
        val b = if (bytes < 0) 0L else bytes
        if (b < 1024) return "$b B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = b.toDouble()
        var i = -1
        do {
            v /= 1024.0
            i++
        } while (v >= 1024.0 && i < units.size - 1)
        return String.format(java.util.Locale.US, "%.1f %s", v, units[i])
    }
}
