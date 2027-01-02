package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.Json
import org.json.JSONArray
import org.json.JSONObject
import com.dsh.comic.novel.Novel
import com.dsh.comic.novel.NovelFormat
import com.dsh.comic.novel.NovelStore
import java.io.File

/**
 * 整库备份 / 恢复（本地优先的刚需）。
 *
 * 备份内容（一个 JSON 文件，不含漫画本体）：
 * - **阅读进度**（`last_page_*` / `opened_at_*`）与全部阅读偏好 —— 直接搬 SharedPreferences；
 * - **书源**（用户自己导入的，含健康分与锁定状态）；
 * - **源订阅表**（仓库 → 已应用版本，恢复后「检查更新」能接着用）；
 * - **离线副本索引**（只恢复「文件还在」的那些，避免恢复出一堆打不开的书）；
 * - **书架元数据**（合集 / 标签 / 显示标题 / 作者 / 私密标记）；
 * - 私密库 PIN 的 salt/hash **不导出**，避免备份文件被拿到后离线猜 PIN。
 *
 * 为什么不做云同步：定位是「本地优先、进度属于你自己」——导出成文件，
 * 用户想放 NAS/网盘/另一台手机都行，App 不碰服务器。
 */
object Backup {

    const val VERSION = 1
    /** 备份文件结构 schema 版本（顶层字段 `schemaVersion`；旧备份缺省按 0 读取）。R45 / A-09。 */
    const val SCHEMA = 1
    /** 备份里 `novels` 数组的 schema 版本（顶层可选字段 `novels` + `novelSchema`）。 */
    const val NOVEL_SCHEMA = BackupNovelSchema.CURRENT

    /**
     * R45 / A-09：**不随备份导出、也不随恢复写回**的凭据类偏好键。
     *
     * 涵盖：私密书架 PIN salt/hash（防离线穷举）、WebDAV 同步地址/账号/口令、彩云 token、
     * 云端 LLM 多套配置（JSON 内含各端点 API key）与索引、遗留 cloud_llm_key、HTTP 代理密码。
     * 这些值在 SharedPreferences 里多为 SecretStore 密文，但密文本身仍不应进用户可读的备份文件；
     * 换机后由用户重新填写即可。旧备份里可能带着明文/密文凭据，恢复时同样跳过，不覆盖本机凭据。
     */
    internal val SECRET_PREFS_KEYS: Set<String> = setOf(
        "private_shelf_pin_salt", "private_shelf_pin_hash",
        "sync_webdav_url", "sync_webdav_user", "sync_webdav_pass",
        "caiyun_token", "cloud_profiles", "cloud_profile_index", "cloud_llm_key",
        "proxy_pass",
    )

    /** 该偏好键是否属于凭据类（导出跳过 / 恢复跳过）。纯函数，便于单测钉清单。 */
    internal fun shouldSkipSecretPref(key: String): Boolean = key in SECRET_PREFS_KEYS

    /**
     * 备份 schema 是否可被当前版本读取（纯函数）：旧备份缺省 0 → 可读；高于 [SCHEMA] → 拒绝。
     */
    internal fun schemaCompatible(schemaVersion: Int): Boolean = schemaVersion in 0..SCHEMA

    /** R46 / A-09：备份导出分类（弹窗勾选；凭据永不随备份）。 */
    enum class Category(val label: String) {
        READING("阅读偏好"), PROGRESS("阅读进度"), BOOKMARKS("书签与摘录"),
        STATS("阅读统计"), SOURCES("书源与订阅"), SHELF("书架元数据"),
    }

    /**
     * 导出范围（默认全选）。纯数据 + 纯函数：
     * - `acceptsPref(key)` 对凭据键永远返回 false；
     * - `categoryOfPref(key)` 按键前缀归入进度 / 书签 / 统计 / 书源订阅，其余归阅读偏好。
     */
    data class ExportScope(val categories: Set<Category> = Category.values().toSet()) {
        fun includes(c: Category): Boolean = c in categories
        fun acceptsPref(key: String): Boolean =
            !shouldSkipSecretPref(key) && includes(categoryOfPref(key))
    }

    /** 偏好键归类（纯函数，便于单测钉前缀口径）。 */
    internal fun categoryOfPref(key: String): Category = when {
        key.startsWith("last_page_") || key.startsWith("last_pos_") || key.startsWith("opened_at_") ||
            key.startsWith("novel_progress_") || key.startsWith("novel_opened_at_") -> Category.PROGRESS
        key.startsWith("page_bookmarks_") || key.startsWith("novel_bookmarks_") ||
            key.startsWith("novel_annotations_") -> Category.BOOKMARKS
        key.startsWith("stat_") -> Category.STATS
        key == "rss_sources_v1" || key == "remote_sources_v1" || key == "source_repo_subs_v1" ||
            key == "remote_sort" || key == "source_health_keyword" -> Category.SOURCES
        else -> Category.READING
    }
    private const val PREFS = "comic_reader"

    /**
     * 真快照恢复时**保留**的本机键白名单。
     *
     * 这些键不该随备份回滚，分四类（键名与 [Prefs]、`PrivateShelfLock` 的实际 SP 键
     * 逐一核对，没有按前缀臆造；2026-12-21 已按 Prefs 全量键反向核对一轮）：
     *  - 引导 / 权限一次性标记：看过引导、阅读器引导、首次导入提示、通知权限询问标记；
     *  - 设备绑定 / 本机身份：SAF 目录授权 URI、同步设备 id；
     *  - 上次运行时间戳 / 结果摘要：上次清理、自动备份、同步、仓库检查、更新检查的时间，
     *    上次在线更新 / 同步结果摘要、可用更新标签；
     *  - 凭据 / 私密校验：WebDAV 地址账号口令、彩云 token、云端 LLM 多套配置（含各端点
     *    API key/url/model）与遗留 cloud_llm_key、私密书架 PIN salt/hash。
     *
     * 其余用户设置（阅读偏好、书源、章节过滤、云端资料等）属于「被管理键」，真快照口径下
     * 若备份里没有则应清掉；此处不收录，避免把旧值错误回滚到新设备。
     *
     * ⚠ 当前 [importJson] 是「只写不删」口径，本清单只固化规则、未接入恢复流程。
     */
    internal val SNAPSHOT_RETAIN_KEYS: Set<String> = setOf(
        // 引导 / 权限标记
        "onboarded", "reader_onboarded", "first_import_hint", "notify_permission_asked",
        // 设备绑定 / 本机身份（SAF 目录授权、同步设备 id）
        "tree_uri", "sync_device_id",
        // 运行时间戳 / 上次结果摘要
        "last_clean_at", "auto_backup_last_at", "sync_last_at", "repo_check_at",
        "update_check_at", "update_available_tag", "online_update_summary", "sync_last_summary",
        // 凭据 / 私密校验
        "sync_webdav_url", "sync_webdav_user", "sync_webdav_pass",
        "caiyun_token", "cloud_profiles", "cloud_llm_key",
        "private_shelf_pin_salt", "private_shelf_pin_hash",
    )

    /**
     * `comic_reader` SharedPreferences 里全部**确切全局键**清单（人工对照 [Prefs] 与
     * [PrivateShelfLock] 源码维护；按书 / 按源 / 按天的前缀键——`last_page_*`、`opened_at_*`、
     * `stat_sec_*`、`page_bookmarks_*` 等——不在本清单内）。
     *
     * 用途：保留白名单与「被管理键」抽样做**双向差集**核对——白名单 ⊆ 本清单，挡住源码里
     * 不存在的臆造 / 拼写错误键；被管理键抽样也必须落在本清单内。新增全局键时在此登记，
     * 否则测试里的差集对照识别不出来。
     *
     * ⚠ 写入口是分散的：除 [Prefs] 外，`SourceSubs`、`PageBookmarks`、`PrivateShelfLock`
     * 等包装类也直接读写 `comic_reader` SP。任何新增全局键（包括落在这些非 Prefs 包装类里的）
     * 都必须同步登记本清单，并由 `BackupSnapshotKeysTest` 的双向断言核对；前缀键照旧排除。
     *
     * ⚠ 本清单只是核对基准，**不接入** [importJson] 的恢复流程（方案 B 只写不删不变）。
     */
    internal val ALL_GLOBAL_PREFS_KEYS: Set<String> = setOf(
        // 引导 / 权限标记
        "onboarded", "reader_onboarded", "first_import_hint", "notify_permission_asked",
        // 设备绑定 / 本机身份
        "tree_uri", "sync_device_id",
        // 运行时间戳 / 上次结果摘要
        "last_clean_at", "auto_backup_last_at", "sync_last_at", "repo_check_at",
        "update_check_at", "update_available_tag", "online_update_summary", "sync_last_summary",
        // 凭据 / 私密校验
        "sync_webdav_url", "sync_webdav_user", "sync_webdav_pass", "sync_webdav_dir",
        "caiyun_token", "cloud_profiles", "cloud_profile_index", "cloud_llm_key",
        "cloud_llm_url", "cloud_llm_model", "private_shelf_pin_salt", "private_shelf_pin_hash",
        // 全局阅读 / 外观 / 书架偏好（被管理键，不应进白名单）
        "fit_mode", "rtl", "continuous", "seamless_scroll", "fit_width_no_crop",
        "sort_mode", "span_count", "dark_mode", "waterfall", "header_cover", "resolution",
        "auto_clean", "cache_limit_mb", "cache_auto_trim", "cache_root_mode", "source_health_keyword",
        "translate_diag", "shelf_auto_pin_recent", "shelf_tab", "reader_volkey_page", "reader_volkey_chapter",
        "reader_dual_page", "reader_page_layout", "reader_slide_brightness", "reader_brightness_override", "reader_keep_screen_on",
        "auto_backup_on", "offline_enhance_on", "translate_night_on", "reader_longstrip_pad",
        "reader_dir_mode", "reader_slice_count", "reader_preload_pages", "reader_crop_borders",
        "reader_super_res", "enhance_backend", "server_colorize_url", "server_colorize_quality",
        "llm_model_id", "glossary_ab_off", "cloud_llm_on", "cloud_ocr_url", "cloud_ocr_lan",
        "cloud_ocr_wan", "cloud_ocr_fallback_local", "llm_style_suffix", "export_name_template", "search_concurrency", "meta_throttle_concurrency", "meta_throttle_interval_ms",
        "cross_page_context", "reader_gpu_min_gain", "reader_tap_zone", "reader_tap_invert_h",
        "reader_tap_invert_v", "reader_dim_level", "reader_eink_refresh",
        "reader_dual_cover_alone", "reader_dual_swap", "reader_eink_gray", "reader_wide_split",
        "reader_pairing_restarts_v1", "reader_sharpen_pct",
        "reader_auto_zoom_wide", "reader_zoom_start_edge", "reader_keep_zoom_page", "reader_double_tap_zoom", "reader_page_fade", "reader_page_percent", "reader_page_haptic", "auto_scroll_level", "auto_scroll_next_chapter", "reader_auto_turn_level",
        "reader_menu_autohide", "reader_orientation", "auto_webtoon", "sync_auto",
        // R70 / C-13 图片加载（重试次数 / 请求超时秒数）
        "reader_image_retries", "reader_image_timeout_sec",
        "follow_interval_hours", "follow_wifi_only", "download_wifi_only", "download_concurrency", "download_limit_kib", "online_update_enabled",
        "online_update_interval_hours", "online_smart_update", "repo_auto_check",
        "proxy_mode", "proxy_host", "proxy_port", "proxy_bypass", "proxy_user", "proxy_pass",
        "update_auto_check", "stat_sec_total", "stat_pages_total",
    "stat_novel_sec_total", "stat_novel_chars_total", "reader_show_statusbar",
        "reader_show_indicator", "rss_sources_v1", "shelf_saved_searches_v1",
        // R81 / C-12 阅读信息浮层（开关 / 四项 / 字号 / 描边 / 颜色 / 边距 / 位置）
        "reader_info_enabled", "reader_info_clock", "reader_info_battery", "reader_info_chapter", "reader_info_page",
        "reader_info_font_sp", "reader_info_stroke_dp", "reader_info_color", "reader_info_margin_dp", "reader_info_corner",
        // R82 / C-14 首次进书自动快照基线（可选开关，默认关）
        "reader_baseline_on_open",
        "ch_skip_read_v1", "ch_skip_dup_v1", "ch_filter_keywords_v1", "remote_sources_v1",
        "remote_sort", "source_repo_subs_v1",
        // 小说模式全局键（v0.13.461）：进度/书签/最近打开是按书前缀键，不在本清单；
        // 这里只登记全局的阅读设置与书架排序（被管理键，不进保留白名单）。
        "novel_reader_font_size", "novel_reader_line_gap", "novel_reader_para_gap",
        "novel_reader_margin", "novel_reader_bg", "novel_reader_mode", "novel_reader_volkey",
        "novel_shelf_sort", "novel_shelf_filter",
        // R113 小说左右翻页模式定时自动翻页间隔档位（默认关）
        "novel_reader_auto_turn_level",
        // R55 / D-02 小说排版增强：字体族 / 字重 / 内容宽度 / 隐藏空行 / 分栏 / 常亮 / 自定义配色
        "novel_reader_font_family", "novel_reader_font_weight", "novel_reader_content_width",
        "novel_reader_hide_blank", "novel_reader_columns", "novel_reader_keep_screen_on",
        "novel_reader_theme_custom",
        "novel_reader_zh_convert",
        // R58 / D-05 小说朗读：语速 / 自动续读 / 睡眠定时档位
        "novel_tts_speed", "novel_tts_auto_continue", "novel_tts_sleep",
        "novel_dialogue_style", "novel_dialogue_quotes",
    )

    /**
     * 备份文件大小上限。
     *
     * 恢复时用户是从系统文件选择器里挑文件的，**完全可能挑错**（一段视频、一张大图）。
     * 原来直接 `readBytes` 会把整个文件读进内存 → 几百 MB 的文件直接把 App 撑爆。
     * 64 MB 对"纯文本 JSON 备份"来说已经非常宽裕（正常备份几百 KB 到几 MB）。
     */
    const val MAX_BACKUP_BYTES = 64 * 1024 * 1024

    /**
     * 从输入流读备份文本，超过 [maxBytes] 返回 null（调用方据此给出"文件太大"的提示）。
     * 抽成独立函数是为了能单测：边界、超限、空流、IO 异常。
     */
    fun readBackupText(input: java.io.InputStream, maxBytes: Int = MAX_BACKUP_BYTES): String? {
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(chunk, 0, n)
        }
        return out.toString("UTF-8")
    }

    /** 生成备份 JSON；[scope] 为导出分类范围（默认全选；凭据类键无论范围如何都不导出）。 */
    fun exportJson(ctx: Context, scope: ExportScope = ExportScope()): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefs = JSONObject()
        for ((k, v) in sp.all) {
            // A-09：PIN salt/hash 与全部凭据类键（WebDAV / 彩云 / 云端 LLM / 代理密码）不随备份导出，
            // 避免备份文件泄露口令或给 4 位 PIN 提供离线穷举机会；换机后由用户重新填写。
            // R46：再按勾选分类过滤（进度 / 书签 / 统计 / 书源订阅 / 阅读偏好）。
            if (!scope.acceptsPref(k)) continue
            runCatching { prefs.put(k, encodeValue(v)) }
        }

        val sources = JSONArray()
        val subs = JSONObject()
        // R101：未勾选「书源与订阅」时 sources/subs 整节省略（不能写空数组——恢复端会把
        // 显式 `sources: []` 当成「用户备份时确实没有书源」，把本机书源清空），与书架段缺省口径一致。
        val withSources = BackupSections.writesSources(scope)
        if (withSources) {
            SourceStore.list(ctx).forEach { sources.put(JSONObject(it.toJson() as Map<*, *>)) }
            SourceSubs.all(ctx).forEach { (repo, ver) -> subs.put(repo, ver) }
        }

        val index = JSONArray()
        ComicCache.list(ctx).forEach { e ->
            index.put(
                JSONObject().apply {
                    put("id", e.id); put("title", e.title); put("kind", e.kind)
                    put("pageCount", e.pageCount); put("bytes", e.bytes)
                    put("isDir", e.isDir); put("addedAt", e.addedAt); put("originUri", e.originUri)
                    put("refPath", e.refPath)
                    // 书级标题要一起备份：丢了之后「清除本书译文」对恢复回来的
                    // 在线章只能靠标题前缀猜，书名互为前缀的两本书会互相误删。
                    if (e.bookTitle.isNotEmpty()) put("bookTitle", e.bookTitle)
                }
            )
        }

        val dq = downloadQueueJson(DownloadQueuePersist.load(ctx))

        // 小说索引独立存档（不进 comicIndex / shelfMeta）；进度/书签/设置随 prefs（novel_* 键）走。
        val novels = JSONArray()
        NovelStore.list(ctx).forEach { n ->
            novels.put(
                JSONObject().apply {
                    put("id", n.id); put("title", n.title); put("author", n.author)
                    put("format", n.format.name); put("localFile", n.localFile)
                    put("sizeBytes", n.sizeBytes); put("chapterCount", n.chapterCount)
                    put("totalChars", n.totalChars)
                    if (n.encoding != null) put("encoding", n.encoding)
                    put("addedAt", n.addedAt); put("originUri", n.originUri)
                    put("hasCover", n.hasCover)
                }
            )
        }

        return JSONObject().apply {
            put("version", VERSION)
            put("schemaVersion", SCHEMA)
            put("exportedAt", System.currentTimeMillis())
            // R101：仅勾选「书源与订阅」时写出 sources/subs（未勾选缺省 = 恢复端跳过保留本机）
            if (withSources) {
                put("sources", sources)
                put("subs", subs)
            }
            // R46：未勾选「书架元数据」时整段省略（恢复端遇缺省字段跳过，不会清空本机书架）；
            // 旧版本读取新备份时缺省字段同样跳过，向后兼容。
            if (BackupSections.writesShelf(scope)) {
                put("comicIndex", index)
                if (novels.length() > 0) {
                    put("novels", novels)
                    put("novelSchema", NOVEL_SCHEMA)
                }
                // 合集/标签/显示标题/私密标记存在独立 files/shelf_meta.json，也必须进备份。
                put("shelfMeta", ShelfMetaCodec.encode(ShelfMeta.all(ctx)))
                //手动声明的（可能为空的）合集与收藏位同样进备份 ——
                // 都是用户在书架上花时间组织出来的东西，换机丢了要骂人。
                put("shelfCollections", org.json.JSONArray(ShelfMeta.declaredCollections(ctx)))
                val ghosts = JSONObject()
                for ((k, ghost) in ShelfGhosts.all(ctx)) {
                    ghosts.put(
                        k,
                        JSONObject().apply {
                            put("id", ghost.id); put("title", ghost.title); put("kind", ghost.kind)
                            put("pageCount", ghost.pageCount); put("bytes", ghost.bytes)
                            put("addedAt", ghost.addedAt); put("originUri", ghost.originUri)
                        }
                    )
                }
                put("shelfGhosts", ghosts)
                // 排队待下载章节：随备份一起带走，恢复时与本机现有待办合并去重，不覆盖在途任务。
                put("downloadQueue", dq)
            }
            put("prefs", prefs)
        }.toString()
    }

    data class Result(
        val sources: Int,
        val subs: Int,
        val index: Int,
        val prefs: Int,
        /** 备份里记录、但本机找不到对应文件而未恢复的离线副本条目数（含小说） */
        val missing: Int = 0,
        /** 从备份合并进来的下载待办条目数（与本机重复的不计） */
        val downloadQueue: Int = 0,
        val note: String = "",
        /** 从备份恢复的小说索引条目数 */
        val novels: Int = 0,
        /** 备份里记录、但本机找不到正文文件而未恢复的小说条目数 */
        val novelMissing: Int = 0,
        /** 备份文件顶层 schemaVersion（旧备份缺省 0）。R45 / A-09。 */
        val schemaVersion: Int = 0,
    )

    /**
     * 备份索引条目 → 本机文件的配对（恢复时判定文件是否还在）。
     */
    internal data class IndexRecord(val entry: ComicCache.Entry, val file: java.io.File)

    /** 索引恢复分拣结果：文件仍在本机的条目 + 找不到文件被跳过的条数。 */
    internal data class IndexRestore(val restored: List<ComicCache.Entry>, val missing: Int)

    /**
     * 从备份条目里挑出文件仍在本机的；文件不存在的计入 [IndexRestore.missing]，
     * 不再静默跳过。纯分拣逻辑（存在性由调用方按 [IndexRecord.file] 判断），便于单测。
     */
    internal fun restoreIndexEntries(records: List<IndexRecord>): IndexRestore {
        val restored = ArrayList<ComicCache.Entry>()
        var missing = 0
        for (r in records) {
            if (r.file.exists()) restored.add(r.entry) else missing++
        }
        return IndexRestore(restored, missing)
    }

    /** 把下载待办记录拼成备份 JSON 数组（导出用）。 */
    internal fun downloadQueueJson(records: List<DownloadQueuePersist.Record>): JSONArray {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("sourceId", r.sourceId)
                    put("bookTitle", r.bookTitle)
                    put("chapterUrl", r.chapterUrl)
                    put("chapterTitle", r.chapterTitle)
                    put("state", r.state.name)
                    if (r.retries > 0) put("retries", r.retries)
                    if (r.nextRetryAt > 0L) put("nextRetryAt", r.nextRetryAt)
                }
            )
        }
        return arr
    }

    /**
     * 从备份 JSON 数组解析下载待办：缺源/章 url、未知或非在途状态的脏记录直接丢弃。
     * 纯解析逻辑，不碰 Context，便于单测。
     */
    internal fun downloadQueueRecords(arr: JSONArray): List<DownloadQueuePersist.Record> {
        val out = ArrayList<DownloadQueuePersist.Record>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val sid = m.optString("sourceId")
            val url = m.optString("chapterUrl")
            if (sid.isEmpty() || url.isEmpty()) continue
            val state = runCatching { DownloadQueue.State.valueOf(m.optString("state")) }.getOrNull() ?: continue
            if (!DownloadQueuePersist.isPending(state)) continue
            out.add(
                DownloadQueuePersist.Record(
                    sourceId = sid,
                    bookTitle = m.optString("bookTitle"),
                    chapterUrl = url,
                    chapterTitle = m.optString("chapterTitle"),
                    state = state,
                    retries = m.optInt("retries", 0),
                    nextRetryAt = m.optLong("nextRetryAt", 0L),
                )
            )
        }
        return out
    }

    /**
     * 只保留源在本机仍存在的待办记录；源已被删的条目直接剔除，不残留落盘。
     * 纯函数（源 id 集合由调用方读盘传入），保持原有顺序。
     */
    internal fun filterPresentSources(
        records: List<DownloadQueuePersist.Record>,
        sourceIds: Set<String>,
    ): List<DownloadQueuePersist.Record> = records.filter { it.sourceId in sourceIds }

    /**
     * 拼装「恢复完成」弹窗文案。纯函数便于单测。
     *
     * 锁定态（私密库未解锁，`unlocked = false`）不报离线副本 / 下载待办的具体条数，
     * 避免借数字反推私密书副本；条数为 0 的行整行省略。
     */
    internal fun restoreSummaryText(res: Result, unlocked: Boolean): String {
        val lines = mutableListOf<String>()
        if (res.sources > 0) lines += "书源 ${res.sources} 个"
        if (res.subs > 0) lines += "订阅 ${res.subs} 条"
        if (res.index > 0) {
            lines += if (unlocked)
                "离线副本 ${res.index} 本（只恢复文件还在的）"
            else "离线副本：已恢复（只恢复文件还在的）"
        }
        if (res.novels > 0) lines += "小说 ${res.novels} 本（正文需在本机）"
        if (res.missing > 0) {
            lines += if (unlocked) {
                if (res.novelMissing > 0 && res.novelMissing == res.missing)
                    "另有 ${res.missing} 本小说备份里有记录但本机没有文件，未恢复"
                else "另有 ${res.missing} 本在备份里有记录但本机没有文件，未恢复"
            } else "另有部分备份记录在本机找不到文件，未恢复"
        }
        if (res.downloadQueue > 0) {
            lines += if (unlocked) "下载待办 ${res.downloadQueue} 条已恢复"
            else "下载待办已恢复"
        }
        if (res.prefs > 0) lines += "偏好 ${res.prefs} 项"
        return lines.joinToString("\n") + "\n\n重启一次 App 让阅读设置完全生效。"
    }

    /**
     * 备份保存成功后的提示文案：体积走 [Fmt.bytes] 的 B/KB/MB 分级，
     * 不再用 KB 整数除法把小备份压成「0 KB」。
     */
    internal fun savedMessage(bytes: Long): String = "备份已保存（${Fmt.bytes(bytes)}）"

    /**
     * 恢复：书源/订阅/偏好按备份**覆盖写入**，离线副本索引按 `id` 合并且只保留文件仍在的条目。
     *
     * 口径（刻意为「保留本机新增」，不是干净快照）：
     * - 备份里有的键 → 写回本机（覆盖本机当前值）；
     * - 备份里没有的本机新增偏好 / 进度 → **保留旧值，不被清掉**。
     *
     * 原因：`comic_reader` 这份 prefs 混着全局设置、每本书进度、运行态 / 设备绑定键与加密
     * 凭据，备份导出是整份 `all` 转储、没有可枚举的「被管理键」注册表；此时若按真快照
     * 清掉本机多余键，白名单一旦漏列就会把用户设置弄丢。将来要改真快照恢复，用
     * [keysToRemoveForSnapshot] 先把清理规则钉成单测，再在恢复前调用。
     *
     * @return 各项恢复条数；失败抛异常交给调用方提示。
     */
    /**
     * 恢复时是否用备份里的 sources 覆盖当前列表（含键存在时的判定）。
     * 显式 `[]` = 用户备份时确实没有书源 → 允许清空；
     * 非空但全部解析失败（脏数据/旧格式）→ 保守跳过，不能把本机可用书源清没。
     *
     * R101：键缺省（未勾选书源导出 / 旧备份）由 `optJSONArray` 返回 null 直接跳过；
     * 本函数只回答「键存在时是否应用」，委托 [BackupSections.sourcesAction] 保持口径一致。
     */
    internal fun shouldApplySources(arrayLen: Int, parsedCount: Int): Boolean =
        BackupSections.sourcesAction(hasSourcesKey = true, arrayLen = arrayLen, parsedCount = parsedCount) !=
            BackupSections.SourcesAction.SKIP_KEEP_LOCAL

    // ---- R72 / E-02：备份恢复四阶段接缝（prepared → applying → committed / rolled-back） ----

    /**
     * 恢复阶段（纯状态机）。终态 [COMMITTED] / [ROLLED_BACK] 不可再迁移。
     * 中断判定只看「是否停在 [PREPARED] / [APPLYING]」——那说明恢复没走完，需要回滚。
     */
    enum class RestorePhase { PREPARED, APPLYING, COMMITTED, ROLLED_BACK }

    /** 阶段迁移是否合法（纯判定，便于单测钉死）。 */
    fun canTransit(from: RestorePhase, to: RestorePhase): Boolean = when (from) {
        RestorePhase.PREPARED -> to == RestorePhase.APPLYING || to == RestorePhase.ROLLED_BACK
        RestorePhase.APPLYING -> to == RestorePhase.COMMITTED || to == RestorePhase.ROLLED_BACK
        RestorePhase.COMMITTED, RestorePhase.ROLLED_BACK -> false
    }

    /** 上次恢复停在半路（[PREPARED] / [APPLYING]）→ 需要回滚；终态或没有日志 → false。纯判定。 */
    fun needsRecovery(phase: RestorePhase?): Boolean =
        phase == RestorePhase.PREPARED || phase == RestorePhase.APPLYING

    /** 接缝日志的独立 SP 文件：不混进 `comic_reader`、不进备份，清数据即消失。 */
    private const val RESTORE_SP = "comic_reader_restore_seam"
    private const val RK_PHASE = "phase"
    private const val RK_AT = "prepared_at"
    private const val RK_PREFS = "prefs_snapshot"
    private const val RK_SOURCES = "sources_snapshot"

    private fun restoreSp(ctx: Context) = ctx.getSharedPreferences(RESTORE_SP, Context.MODE_PRIVATE)

    /** 当前未完成的恢复阶段（无日志 → null）。 */
    fun pendingRestorePhase(ctx: Context): RestorePhase? =
        restoreSp(ctx).getString(RK_PHASE, null)?.let { n ->
            runCatching { RestorePhase.valueOf(n) }.getOrNull()
        }

    /**
     * R72 / E-02：纯快照编码 —— 对 [keys] 里的每个键，若 [existing] 里有旧值就记下编码值，
     * 没有就只记键名（回滚时识别为「原本不存在 → remove」）。
     */
    internal fun snapshotOf(keys: List<String>, existing: Map<String, Any?>): String {
        val arr = JSONArray()
        val values = JSONObject()
        for (k in keys) {
            arr.put(k)
            if (existing.containsKey(k)) values.put(k, encodeValue(existing[k]))
        }
        return JSONObject().apply {
            put("keys", arr)
            put("values", values)
        }.toString()
    }

    /** R72 / E-02：解快照 —— 键 → 应还原的旧值；值为 null 表示「原本没有该键 → remove」。纯函数。 */
    internal fun decodePrefsSnapshot(snapshot: String): Map<String, Any?> {
        val o = runCatching { JSONObject(snapshot) }.getOrNull() ?: return emptyMap()
        val keys = o.optJSONArray("keys") ?: JSONArray()
        val values = o.optJSONObject("values") ?: JSONObject()
        val out = LinkedHashMap<String, Any?>()
        for (i in 0 until keys.length()) {
            val k = keys.optString(i)
            if (k.isEmpty()) continue
            out[k] = if (values.has(k)) decodeValue(values.opt(k)) else null
        }
        return out
    }

    /** R72 / E-02：应用前快照 —— 备份 `prefs` 将要覆盖的非凭据键的本机旧值（凭据不随备份写回，无需快照）。 */
    internal fun snapshotPrefsForRollback(sp: android.content.SharedPreferences, backupPrefs: JSONObject?): String {
        val keys = ArrayList<String>()
        backupPrefs?.keys()?.forEach { k -> if (!shouldSkipSecretPref(k)) keys.add(k) }
        return snapshotOf(keys, sp.all)
    }

    /** R72 / E-02：按快照把偏好写回旧值（有旧值 → 还原；原本没有 → remove）。返回处理的键数。 */
    internal fun restorePrefsFromSnapshot(sp: android.content.SharedPreferences, snapshot: String): Int {
        val entries = decodePrefsSnapshot(snapshot)
        if (entries.isEmpty()) return 0
        val edit = sp.edit()
        for ((k, v) in entries) {
            when (v) {
                is String -> edit.putString(k, v)
                is Boolean -> edit.putBoolean(k, v)
                is Int -> edit.putInt(k, v)
                is Long -> edit.putLong(k, v)
                is Float -> edit.putFloat(k, v)
                is Set<*> -> edit.putStringSet(k, v.map { it.toString() }.toSet())
                is Number -> {
                    val d = v.toDouble()
                    if (d == Math.floor(d) && !d.isInfinite()) edit.putInt(k, d.toInt())
                    else edit.putFloat(k, d.toFloat())
                }
                else -> edit.remove(k)
            }
        }
        edit.commit()
        return entries.size
    }

    /** R72 / E-02：PREPARED（只落阶段，尚未改任何数据）→ 快照偏好 / 书源 → APPLYING。 */
    private fun prepareRestore(ctx: Context, root: JSONObject) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        restoreSp(ctx).edit()
            .putString(RK_PHASE, RestorePhase.PREPARED.name)
            .putLong(RK_AT, System.currentTimeMillis())
            .remove(RK_PREFS)
            .remove(RK_SOURCES)
            .commit()
        val prefsSnap = snapshotPrefsForRollback(sp, root.optJSONObject("prefs"))
        val sourcesSnap = runCatching { SourceStore.exportJson(ctx, SourceStore.list(ctx)) }.getOrDefault("")
        restoreSp(ctx).edit()
            .putString(RK_PREFS, prefsSnap)
            .putString(RK_SOURCES, sourcesSnap)
            .putString(RK_PHASE, RestorePhase.APPLYING.name)
            .commit()
    }

    /** R72 / E-02：成功提交 —— 清掉快照，阶段置 [COMMITTED]。 */
    private fun commitRestore(ctx: Context) {
        restoreSp(ctx).edit()
            .putString(RK_PHASE, RestorePhase.COMMITTED.name)
            .remove(RK_PREFS)
            .remove(RK_SOURCES)
            .commit()
    }

    /**
     * R72 / E-02：回滚 —— 有快照就写回旧偏好 / 旧书源并重载内存缓存，阶段置 [ROLLED_BACK]。
     * 幂等：终态 / 无日志直接返回 0；阶段日志与快照在结束时清掉。
     *
     * @return 回滚动作数（还原的偏好键数 + 书源还原 1 项）
     */
    internal fun rollbackRestore(ctx: Context): Int {
        val phase = pendingRestorePhase(ctx) ?: return 0
        if (!needsRecovery(phase)) return 0
        val sp = restoreSp(ctx)
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var n = 0
        sp.getString(RK_PREFS, null)?.let { snap ->
            n += runCatching { restorePrefsFromSnapshot(prefs, snap) }.getOrDefault(0)
        }
        sp.getString(RK_SOURCES, null)?.takeIf { it.isNotEmpty() }?.let { js ->
            runCatching { SourceStore.save(ctx, SourceStore.parseImport(js)) }.let { if (it.isSuccess) n++ }
        }
        runCatching { reloadAfterRestore(ctx) }
        sp.edit()
            .putString(RK_PHASE, RestorePhase.ROLLED_BACK.name)
            .remove(RK_PREFS)
            .remove(RK_SOURCES)
            .commit()
        return n
    }

    /**
     * R72 / E-02：启动时检查上次恢复是否被中断（prepared / applying 留在日志里）：
     * 有则按快照回滚（幂等），返回回滚动作数；无 / 已终态返回 0。
     *
     * 只读一个小 SP + 至多还原偏好 / 书源，不做全库扫描，放 `App.onCreate` 里也是轻量操作。
     */
    fun recoverInterruptedRestore(ctx: Context): Int {
        val phase = pendingRestorePhase(ctx) ?: return 0
        if (!needsRecovery(phase)) return 0
        android.util.Log.w("MiaoYue", "检测到中断的备份恢复（$phase），按快照回滚")
        return rollbackRestore(ctx)
    }

    /**
     * R72 / E-02：外层入口 = 校验 → 暂存（prepared）→ 应用（applying）→ 提交 / 回滚。
     * 应用阶段任一异常 → 回滚快照后原样重抛（调用方仍按旧约定拿到异常提示）；
     * 进程被杀 → 下次启动 [recoverInterruptedRestore] 回滚。
     */
    fun importJson(ctx: Context, text: String): Result {
        val root = JSONObject(text)
        val version = root.optInt("version", 0)
        if (version <= 0 || version > VERSION) {
            throw IllegalArgumentException("备份版本不兼容（v$version）")
        }
        val schema = root.optInt("schemaVersion", 0)
        if (!schemaCompatible(schema)) {
            throw IllegalArgumentException("备份格式过新（schema $schema）")
        }
        prepareRestore(ctx, root)
        val result = try {
            applyImport(ctx, root, schema)
        } catch (e: Throwable) {
            runCatching { rollbackRestore(ctx) }
            throw e
        }
        commitRestore(ctx)
        return result
    }

    /** [importJson] 的「应用」段（R72 / E-02 从外层抽出，原逻辑逐行未改；异常由外层回滚后重抛）。 */
    private fun applyImport(ctx: Context, root: JSONObject, schema: Int): Result {
        // 1) 书源（R101：缺省键 = 跳过保留本机；显式空数组 = 清空；非空至少解析出 1 个才覆盖）
        var nSources = 0
        val sourceArr = root.optJSONArray("sources")
        val parsedSources = ArrayList<ComicSource>()
        if (sourceArr != null) {
            for (i in 0 until sourceArr.length()) {
                val o = sourceArr.optJSONObject(i) ?: continue
                runCatching { sourceFrom(o) }.getOrNull()?.let { parsedSources.add(it) }
            }
        }
        when (BackupSections.sourcesAction(sourceArr != null, sourceArr?.length() ?: 0, parsedSources.size)) {
            BackupSections.SourcesAction.CLEAR -> {
                // 显式空数组 = 用户备份时确实没有书源（导出未勾选书源类时整节省略，不会走到这里）
                SourceStore.save(ctx, emptyList())
                nSources = 0
            }
            BackupSections.SourcesAction.APPLY -> {
                SourceStore.save(ctx, parsedSources)
                nSources = parsedSources.size
            }
            BackupSections.SourcesAction.SKIP_KEEP_LOCAL -> Unit
        }

        // 2) 订阅表
        var nSubs = 0
        root.optJSONObject("subs")?.let { o ->
            o.keys().forEach { repo ->
                SourceSubs.set(ctx, repo, o.optLong(repo, 0L))
                nSubs++
            }
        }

        // 3) 书架元数据（合集 / 标签 / 显示标题 / 作者 / 私密标记）。
        // 旧版备份没有 shelfMeta，遇到时不覆盖当前值，避免"恢复旧备份"意外清空本机分组。
        if (root.has("shelfMeta") && !root.isNull("shelfMeta")) {
            val meta = ShelfMetaCodec.decode(root.optString("shelfMeta"))
            ShelfMeta.replaceAll(ctx, meta)
        }

        // 3.5) 声明式合集 + 收藏位（新增字段；旧备份没有就跳过）
        root.optJSONArray("shelfCollections")?.let { arr ->
            for (i in 0 until arr.length()) {
                val name = arr.optString(i)
                if (name.isNotEmpty()) ShelfMeta.declareCollection(ctx, name)
            }
        }
        root.optJSONObject("shelfGhosts")?.let { gobj ->
            for (key in gobj.keys()) {
                val m = gobj.optJSONObject(key) ?: continue
                val id = m.optString("id")
                if (id.isEmpty()) continue
                ShelfGhosts.restore(
                    ctx,
                    ShelfGhosts.Ghost(
                        id = id, title = m.optString("title"), kind = m.optString("kind", "ZIP"),
                        pageCount = m.optInt("pageCount"), bytes = m.optLong("bytes"),
                        addedAt = m.optLong("addedAt"), originUri = m.optString("originUri"),
                    ),
                    key,
                )
            }
        }

        // 3.6) 下载待办：先剔除源已被删的记录，再与本机现有待办按 源+章 合并去重
        //（本机已有优先，不覆盖在途任务）；坏记录/缺字段/非在途状态先过滤。
        var nDq = 0
        root.optJSONArray("downloadQueue")?.let { arr ->
            val sourceIds = runCatching { SourceStore.list(ctx) }.getOrDefault(emptyList())
                .map { it.id }.toSet()
            val incoming = filterPresentSources(downloadQueueRecords(arr), sourceIds)
            val local = DownloadQueuePersist.load(ctx)
            val merged = DownloadQueuePersist.merge(local, incoming)
            DownloadQueuePersist.save(ctx, merged)
            nDq = merged.size - local.size
        }

        // 4) 离线副本索引（只保留文件还在的；找不到文件的条目计入 missing 随结果回报）
        var nIndex = 0
        var nMissing = 0
        root.optJSONArray("comicIndex")?.let { arr ->
            val existing = ComicCache.list(ctx).associateBy { it.id }.toMutableMap()
            val dir = ComicCache.dir(ctx)
            val records = ArrayList<IndexRecord>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isEmpty()) continue
                val isDir = o.optBoolean("isDir", false)
                val kind = o.optString("kind")
                // 引用条目没有私有副本，只能按原路径判断还在不在
                val refPath = o.optString("refPath")
                val f = if (refPath.isNotEmpty()) {
                    java.io.File(refPath)
                } else if (isDir) {
                    java.io.File(dir, id)
                } else {
                    ComicCache.localFile(
                        ctx,
                        ComicCache.Entry(id, "", kind, 0, 0L, false, 0L, "")
                    )
                }
                records.add(
                    IndexRecord(
                        entry = ComicCache.Entry(
                            id = id,
                            title = o.optString("title"),
                            kind = kind,
                            pageCount = o.optInt("pageCount"),
                            bytes = o.optLong("bytes"),
                            isDir = isDir,
                            addedAt = o.optLong("addedAt"),
                            originUri = o.optString("originUri"),
                            refPath = refPath,
                            bookTitle = o.optString("bookTitle"),
                        ),
                        file = f,
                    )
                )
            }
            val restored = restoreIndexEntries(records)
            nMissing = restored.missing
            restored.restored.forEach { existing[it.id] = it }
            nIndex = restored.restored.size
            if (nIndex > 0) ComicCache.replaceIndex(ctx, existing.values.toList())
        }

        // 4.5) 小说索引（独立于 comicIndex；旧备份没有 novels 字段就跳过，不动本机小说）
        // R103：嵌套 `novelSchema` 版本守卫——高于当前支持的版本整段跳过并保留本机小说，
        // 不按旧字段口径把未来结构误读进索引。
        var nNovels = 0
        var nNovelMissing = 0
        var novelNote = ""
        val novelArr = root.optJSONArray("novels")
        val novelSchema = root.optInt("novelSchema", 0)
        when (BackupNovelSchema.action(novelArr != null, novelSchema)) {
            BackupNovelSchema.Action.APPLY -> {
                val (incoming, miss) = parseNovelEntries(novelArr!!, NovelStore.booksDir(ctx))
                nNovelMissing = miss
                if (incoming.isNotEmpty()) {
                    // R7：读-合并-写放进 NovelStore 索引锁内，避免与并发导入/删除互相覆盖
                    if (NovelStore.merge(ctx, incoming)) nNovels = incoming.size
                    NovelStore.clearMemory()
                }
            }
            BackupNovelSchema.Action.SKIP_TOO_NEW -> {
                novelNote = BackupNovelSchema.tooNewNote(novelSchema)
            }
            BackupNovelSchema.Action.SKIP_ABSENT -> Unit
        }

        // 5) 偏好（进度、阅读设置、RSS 源都在这里）
        var nPrefs = 0
        root.optJSONObject("prefs")?.let { o ->
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val edit = sp.edit()
            o.keys().forEach { k ->
                // A-09：凭据类键不随恢复写回（旧备份即便带着也不覆盖本机凭据）
                if (shouldSkipSecretPref(k)) return@forEach
                when (val v = decodeValue(o.opt(k))) {
                    is String -> edit.putString(k, v)
                    is Boolean -> edit.putBoolean(k, v)
                    is Int -> edit.putInt(k, v)
                    is Long -> edit.putLong(k, v)
                    is Float -> edit.putFloat(k, v)
                    is Set<*> -> edit.putStringSet(k, v.map { it.toString() }.toSet())
                    null -> edit.remove(k)
                    // 无标记的旧备份里的数字（可能是 Int/Long/Double 任一实现）：
                    // 统一按「整数值 → Int，其余 → Float」兜底，绝不因为类型不认识就丢键
                    is Number -> {
                        val d = v.toDouble()
                        if (d == Math.floor(d) && !d.isInfinite()) edit.putInt(k, d.toInt())
                        else edit.putFloat(k, d.toFloat())
                    }
                }
                nPrefs++
            }
            // 批量恢复用 commit（同步）：几千个键的 apply 是异步的，
            // 用户恢复完立刻杀进程 / 系统回收，就会留下"只恢复了一半"的状态。
            edit.commit()
        }

        // R45 / A-09：恢复完显式重载进程内单例/缓存（逐项容错，互不影响）
        val reloaded = reloadAfterRestore(ctx)

        val notes = buildList {
            if (novelNote.isNotEmpty()) add(novelNote)
            if (reloaded > 0) add("已重载 $reloaded 项内存缓存")
        }
        return Result(
            nSources, nSubs, nIndex, nPrefs,
            missing = nMissing + nNovelMissing,
            downloadQueue = nDq,
            novels = nNovels,
            novelMissing = nNovelMissing,
            schemaVersion = schema,
        ).let { it.copy(note = notes.joinToString("；")) }
    }

    /**
     * R45 / A-09：恢复后显式重载进程内单例 / 缓存，逐项独立容错（某一项失败不影响其余）。
     *
     * 覆盖：书架元数据（合集/标签/私密标记，按文件时间戳重读）、书架幽灵条目、小说书架内存缓存、
     * 代理配置（恢复可能改回代理偏好）、下载队列调度（网络/调度重评）。
     *
     * @return 成功重载的条目数
     */
    fun reloadAfterRestore(ctx: Context): Int {
        val steps: List<() -> Unit> = listOf(
            { ShelfMeta.all(ctx, revalidate = true) },
            { ShelfGhosts.all(ctx, revalidate = true) },
            { NovelStore.clearMemory() },
            { com.dsh.comic.source.ProxyConfig.refresh(ctx) },
            { DownloadQueue.onNetworkChanged() },
        )
        var ok = 0
        for (s in steps) if (runCatching(s).isSuccess) ok++
        return ok
    }

    /**
     * 备份 `novels` 数组 → 本机可恢复的小说条目（纯分拣，便于单测）。
     *
     * 只保留「正文文件仍在本机 `books/` 下」的条目；缺失文件计入第二个返回值；
     * 字段非法（无 id / localFile 带路径分隔符 / 未知格式）的脏条目直接跳过。
     */
    internal fun parseNovelEntries(arr: JSONArray, booksDir: File): Pair<List<Novel>, Int> {
        val out = ArrayList<Novel>()
        var missing = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val local = o.optString("localFile")
            if (id.isEmpty() || local.isEmpty() || local.contains('/') || local.contains('\\')) continue
            val fmt = runCatching { NovelFormat.valueOf(o.optString("format")) }.getOrNull() ?: continue
            if (!File(booksDir, local).exists()) {
                missing++
                continue
            }
            out.add(
                Novel(
                    id = id,
                    title = o.optString("title"),
                    author = o.optString("author"),
                    format = fmt,
                    localFile = local,
                    sizeBytes = o.optLong("sizeBytes"),
                    chapterCount = o.optInt("chapterCount"),
                    totalChars = o.optInt("totalChars"),
                    encoding = o.optString("encoding").takeIf { it.isNotEmpty() },
                    addedAt = o.optLong("addedAt"),
                    originUri = o.optString("originUri"),
                    hasCover = o.optBoolean("hasCover", false),
                )
            )
        }
        return out to missing
    }

    /**
     * 计算「真快照恢复」应从本机清掉的键：本机有、备份没有、且不在保留白名单内的键。
     *
     * 保留白名单 [retainKeys] 装**不该随备份回滚**的运行态 / 设备绑定 / 凭据 / 引导标记：
     * 通知或权限申请标记、引导看过标记、本机设备 id、上次运行时间戳、上次结果摘要、
     * 加密凭据与私密 PIN salt/hash。
     *
     * ⚠ 当前 [importJson] **刻意不调用**本函数（保留本机新增口径，见其 KDoc）；抽出纯函数
     * 是为了将来若改真快照恢复，清理规则可以单测钉住，而不是散落在 SP 读写里。
     */
    internal fun keysToRemoveForSnapshot(
        localKeys: Set<String>,
        backupKeys: Set<String>,
        retainKeys: Set<String> = SNAPSHOT_RETAIN_KEYS,
    ): Set<String> = localKeys - backupKeys - retainKeys

    // - ----- ---- SharedPreferences 值的 JSON 化 - ----- ----

    private fun encodeValue(v: Any?): Any = BackupValues.encode(v)

    private fun decodeValue(v: Any?): Any? = BackupValues.decode(v)

    /**
     * 备份里的一个源对象 → [ComicSource]。
     *
     * ⚠ 不能直接 `JSONObject.opt(k)` 拼 Map：嵌套的 `rules` 会是 **JSONObject**，
     * 而 `ComicSource.fromJson` 只认 `Map`，结果**规则全被静默丢掉**
     * （恢复后源还在、但一个都搜不出东西——实测踩到，sources.json 从 5.2 MB 缩成 114 KB）。
     * 统一走我们自己的 `Json.decodeMap`，嵌套结构才会还原成 Map/List。
     */
    internal fun sourceFrom(o: JSONObject): ComicSource? {
        val m = Json.decodeMap(o.toString()) ?: return null
        val flat = m.containsKey("ruleSearchList") || m.containsKey("ruleFindList") ||
            m.containsKey("ruleId") || m.containsKey("bookSourceName")
        return if (flat) ComicSource.fromFlatJson(m) else ComicSource.fromJson(m)
    }
}

/**
 * SharedPreferences 值的 JSON 编解码（抽出来单独放，好写单测）。
 *
 * 为什么**必须带类型标记**：
 * 1. `all` 里有 **StringSet**（订阅已读标记），`org.json` 不认识 Set；
 * 2. `SharedPreferences` 把 Int / Long / Float 分开存，**读错类型会抛 ClassCastException**；
 * 3. JSON 解析器对「数字」的还原不统一——实测 `org.json:json:20240303` 把小数解析成
 * **`java.math.BigDecimal`**（不是 Double），Android 自带实现则是 Double。
 * 靠「猜类型」一定会丢值，所以干脆写成 `{"__t":"i| l|f|s","v":…}`。
 */
object BackupValues {

    fun encode(v: Any?): Any = when (v) {
        is String -> v
        is Boolean -> v
        is Int -> tag("i", v)
        is Long -> tag("l", v)
        is Float -> tag("f", v.toDouble())
        is Double -> tag("f", v)
        is Set<*> -> tag("s", JSONArray(v.map { it?.toString() ?: "" }))
        null -> JSONObject.NULL
        else -> v.toString()
    }

    private fun tag(t: String, v: Any): JSONObject = JSONObject().apply {
        put("__t", t)
        put("v", v)
    }

    /** 还原成可直接喂给 `SharedPreferences.Editor` 的类型；null = 无法识别（调用方应 remove）。 */
    fun decode(v: Any?): Any? = when (v) {
        is JSONObject -> when (v.optString("__t")) {
            "i" -> v.optInt("v")
            "l" -> v.optLong("v")
            "f" -> v.optDouble("v", 0.0).toFloat()
            "s" -> {
                val arr = v.optJSONArray("v") ?: JSONArray()
                (0 until arr.length()).map { arr.optString(it) }.toSet()
            }
            else -> null
        }
        // 兼容「无标记」的旧/手改备份：标量原样用，数字交给调用方按需处理
        is String, is Boolean, is Number -> v
        else -> null
    }
}
