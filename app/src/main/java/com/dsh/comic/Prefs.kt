package com.dsh.comic

import android.content.Context
import android.net.Uri

/** 轻量持久化：用户选的目录、每本的阅读进度、阅读偏好、书架视图设置 */
object Prefs {
    private const val NAME = "comic_reader"
    private const val K_TREE = "tree_uri"
    private const val K_LAST = "last_page_"
    private const val K_OPEN = "opened_at_"
    private const val K_FIT = "fit_mode"
    private const val K_RTL = "rtl"
    private const val K_CONT = "continuous"
    private const val K_SORT = "sort_mode"
    private const val K_SPAN = "span_count"
    private const val K_DARK = "dark_mode"
    private const val K_WATER = "waterfall"
    private const val K_HCOVER = "header_cover"
    private const val K_RES = "resolution"
    private const val K_CLEAN = "auto_clean"
    private const val K_LASTCLEAN = "last_clean_at"
    private const val K_ONBOARD = "onboarded"
    private const val K_PPCAT_CLEAN = "ppcat_clean_after_import"
    private const val K_NOTIFY_ASKED = "notify_permission_asked"
    private const val K_CACHE_LIMIT_MB = "cache_limit_mb"
    private const val K_AUTO_TRIM = "cache_auto_trim"
    private const val K_SYNC_SUMMARY = "sync_last_summary"
    private const val K_HEALTH_KEY = "source_health_keyword"

    // 排序模式
    const val SORT_NAME_ASC = 0
    const val SORT_NAME_DESC = 1
    const val SORT_RECENT = 2
    const val SORT_SIZE = 3

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // ---- 用户选定的漫画根目录 ----
    fun treeUri(c: Context): Uri? = sp(c).getString(K_TREE, null)?.let(Uri::parse)

    fun setTreeUri(c: Context, uri: Uri?) {
        val e = sp(c).edit()
        if (uri == null) e.remove(K_TREE) else e.putString(K_TREE, uri.toString())
        e.apply()
    }

    // ---- 每本进度 ----
    fun lastPage(c: Context, key: String): Int = sp(c).getInt(K_LAST + key, 0)

    fun setLastPage(c: Context, key: String, page: Int) {
        sp(c).edit().putInt(K_LAST + key, page).apply()
    }

    /** 最近打开时间戳（用于"最近"标签与排序） */
    fun openedAt(c: Context, key: String): Long = sp(c).getLong(K_OPEN + key, 0L)

    /**
     * 把两本漫画的进度**双向合并**（哪边有进度就补给另一边）。
     * 用在「换源」：漫画换了位置后 documentId 会变，靠这个把进度接回来。
     * @return 是否发生了迁移
     */
    fun mergeProgress(c: Context, keyA: String, keyB: String): Boolean {
        if (keyA == keyB) return false
        // ⚠ 两边都有进度时必须**比一比**（时间新的赢、时间相同取更远的页）。
        //   原实现只在"一边为 0"时才搬运，两边都有就各留各的页码 ——
        //   于是换源后用户会莫名回到更早的一页（"换源"这件事的意义就没了）。
        //   规则与跨设备同步的 ProgressSync.merge 保持一致，避免两处各写一套。
        val d = ProgressMerge.decide(
            pageA = lastPage(c, keyA), atA = openedAt(c, keyA),
            pageB = lastPage(c, keyB), atB = openedAt(c, keyB),
        )
        if (!d.changed) return false
        sp(c).edit()
            .putInt(K_LAST + keyA, d.page)
            .putInt(K_LAST + keyB, d.page)
            .putLong(K_OPEN + keyA, d.at)
            .putLong(K_OPEN + keyB, d.at)
            .apply()
        return true
    }

    /** 删除某一本的进度（换源出错时回滚用） */
    fun clearProgress(c: Context, key: String) {
        sp(c).edit().remove(K_LAST + key).remove(K_OPEN + key).apply()
    }

    fun setOpenedAt(c: Context, key: String, ts: Long) {
        sp(c).edit().putLong(K_OPEN + key, ts).apply()
    }

    fun clearAllProgress(c: Context) {
        val e = sp(c).edit()
        sp(c).all.keys
            .filter { it.startsWith(K_LAST) || it.startsWith(K_OPEN) }
            .forEach { e.remove(it) }
        e.apply()
    }

    // ================= 书籍级设置覆盖（P1-⑮） =================
    //
    // 为什么需要：一部条漫 + 一部页漫混着看时，「全局一套设置」必然有一边难受
    // （条漫要纵向连续 + 适宽，页漫要左右翻页 + 整页）。
    //
    // 做法：ReaderActivity 打开书时把 `scopeKey` 设成本书的 key；
    // 若这本书开了覆盖（`bk_<key>_override_enabled`），读写就落到 `bk_<key>_<name>`；
    // 否则照旧走全局键。**作用域是进程级静态字段**——阅读器同一时刻只有一本在开，
    // 这样不用把 scope 参数一路透传到 ReaderSettings / PageAdapter。

    @Volatile
    private var scopeKey: String? = null

    /** 阅读器打开某本书时调用；退出时传 null 还原全局 */
    fun setReaderScope(key: String?) {
        scopeKey = key
    }

    fun readerScope(): String? = scopeKey

    private fun bookKey(name: String): String? = scopeKey?.let { "bk_${it}_$name" }

    /** 本书是否开启覆盖 */
    fun bookOverrideOn(c: Context): Boolean {
        val k = bookKey(OVERRIDE_ENABLED) ?: return false
        return sp(c).getBoolean(k, false)
    }

    /**
     * 开关本书覆盖。
     *
     * 打开时把**当前全局值复制一份**进本书作用域：用户是从「现在的样子」开始调的，
     * 而不是从默认值开始。关闭时把本书的键清干净，避免留下"看不见的旧值"。
     */
    fun setBookOverride(c: Context, on: Boolean) {
        val key = scopeKey ?: return
        val e = sp(c).edit()
        if (on) {
            e.putBoolean("bk_${key}_$OVERRIDE_ENABLED", true)
            e.putInt("bk_${key}_fit", sp(c).getInt(K_FIT, ZoomImageView.FitMode.FIT_SCREEN.ordinal))
            e.putBoolean("bk_${key}_rtl", sp(c).getBoolean(K_RTL, false))
            e.putBoolean("bk_${key}_cont", sp(c).getBoolean(K_CONT, false))
            e.putBoolean("bk_${key}_dual", sp(c).getBoolean(K_DUAL, false))
            e.putInt("bk_${key}_dirmode", sp(c).getInt(K_DIRMODE, 0))
            e.putInt("bk_${key}_slice", sp(c).getInt(K_SLICE, 0))
            e.putBoolean("bk_${key}_crop", sp(c).getBoolean(K_CROP, false))
            e.putInt("bk_${key}_superres", sp(c).getInt(K_SUPER_RES, SuperRes.DEFAULT_LEVEL))
            e.putBoolean("bk_${key}_wide", sp(c).getBoolean(K_WIDE_SPLIT, true))
            e.putInt("bk_${key}_tapzone", sp(c).getInt(K_TAP_ZONE, TAP_ZONE_DEFAULT))
            e.putInt("bk_${key}_dim", sp(c).getInt(K_DIM, 0))
            e.putInt("bk_${key}_eink", sp(c).getInt(K_EINK, 0))
            e.putBoolean("bk_${key}_gray", sp(c).getBoolean(K_EINK_GRAY, false))
            e.putInt("bk_${key}_res", sp(c).getInt(K_RES, 1))
            e.putBoolean("bk_${key}_dualcover", sp(c).getBoolean(K_DUAL_COVER, true))
        } else {
            val prefix = "bk_${key}_"
            sp(c).all.keys.filter { it.startsWith(prefix) }.forEach { e.remove(it) }
        }
        e.apply()
    }

    private fun getIntSetting(c: Context, globalKey: String, name: String, def: Int): Int {
        val bk = bookKey(name)
        return if (bk != null && bookOverrideOn(c)) sp(c).getInt(bk, sp(c).getInt(globalKey, def))
        else sp(c).getInt(globalKey, def)
    }

    private fun setIntSetting(c: Context, globalKey: String, name: String, v: Int) {
        val bk = bookKey(name)
        val key = if (bk != null && bookOverrideOn(c)) bk else globalKey
        sp(c).edit().putInt(key, v).apply()
    }

    private fun getBoolSetting(c: Context, globalKey: String, name: String, def: Boolean): Boolean {
        val bk = bookKey(name)
        return if (bk != null && bookOverrideOn(c)) sp(c).getBoolean(bk, sp(c).getBoolean(globalKey, def))
        else sp(c).getBoolean(globalKey, def)
    }

    private fun setBoolSetting(c: Context, globalKey: String, name: String, v: Boolean) {
        val bk = bookKey(name)
        val key = if (bk != null && bookOverrideOn(c)) bk else globalKey
        sp(c).edit().putBoolean(key, v).apply()
    }

    // ---- 阅读器偏好 ----
    fun fitMode(c: Context): Int =
        getIntSetting(c, K_FIT, "fit", ZoomImageView.FitMode.FIT_SCREEN.ordinal)

    fun setFitMode(c: Context, v: Int) = setIntSetting(c, K_FIT, "fit", v)

    /** 是否右→左（日漫）；默认 true */
    /**
     * 翻页方向：true = 右→左（日漫习惯），false = 左→右（默认）。
     * 默认取左→右：中文条漫/国漫都是这个方向，而且 RTL 下"点右侧翻页"在第 1 页
     * 会表现为"没反应"，容易被误判成坏了。
     */
    fun rtl(c: Context): Boolean = getBoolSetting(c, K_RTL, "rtl", false)
    fun setRtl(c: Context, v: Boolean) = setBoolSetting(c, K_RTL, "rtl", v)

    /** 是否上下连续滚动（条漫） */
    fun continuous(c: Context): Boolean = getBoolSetting(c, K_CONT, "cont", false)
    fun setContinuous(c: Context, v: Boolean) = setBoolSetting(c, K_CONT, "cont", v)

    // ---- 2026-10-09 阅读器增强 ----
    /** 音量键翻页：true = 音量键翻页，false = 音量键调音量（默认关，避免误触） */
    fun volKeyPage(c: Context): Boolean = sp(c).getBoolean(K_VOLKEY, false)
    fun setVolKeyPage(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_VOLKEY, v).apply() }

    /** 双页模式（横屏/平板并排两页） */
    fun dualPage(c: Context): Boolean = getBoolSetting(c, K_DUAL, "dual", false)
    fun setDualPage(c: Context, v: Boolean) = setBoolSetting(c, K_DUAL, "dual", v)

    /** 左缘上下滑调亮度是否启用 */
    fun slideBrightness(c: Context): Boolean = sp(c).getBoolean(K_SLIDE_BRIGHT, true)
    fun setSlideBrightness(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_SLIDE_BRIGHT, v).apply() }

    /**
     * 阅读方向：0=系统默认（不强制）1=左→右 2=右→左。
     * 比单独的 rtl 布尔更贴近「皮皮猫设置面板」里那种三选一的方向项。
     */
    fun dirMode(c: Context): Int = getIntSetting(c, K_DIRMODE, "dirmode", 0)
    fun setDirMode(c: Context, v: Int) = setIntSetting(c, K_DIRMODE, "dirmode", v)

    /**
     * 切割长图（纵切）：把「一张超长图」按 N 份切开分屏显示。
     * 0 = 不切割（默认）；>0 = 切成该份数。
     */
    fun sliceCount(c: Context): Int = getIntSetting(c, K_SLICE, "slice", 0)
    fun setSliceCount(c: Context, v: Int) = setIntSetting(c, K_SLICE, "slice", v)

    /** 预加载页数：翻页时向后预取多少页（0 = 关） */
    fun preloadPages(c: Context): Int = sp(c).getInt(K_PRELOAD, 1)
    fun setPreloadPages(c: Context, v: Int) { sp(c).edit().putInt(K_PRELOAD, v).apply() }

    /** 自动裁边：裁掉扫描件四周的白边/黑边（默认关，避免误裁彩页）。 */
    fun cropBorders(c: Context): Boolean = getBoolSetting(c, K_CROP, "crop", false)
    fun setCropBorders(c: Context, v: Boolean) = setBoolSetting(c, K_CROP, "crop", v)

    /**
     * 画质增强（超分）档位，见 [SuperRes]。
     * 默认关：这是**耗电**功能，不能默认给所有人开；只在"放大到超过原图分辨率"时才真正跑。
     */
    fun superResLevel(c: Context): Int =
        getIntSetting(c, K_SUPER_RES, "superres", SuperRes.DEFAULT_LEVEL)

    fun setSuperResLevel(c: Context, v: Int) = setIntSetting(c, K_SUPER_RES, "superres", v)

    // ---- 点击翻页区 ----
    const val TAP_ZONE_DEFAULT = 0
    const val TAP_ZONE_L = 1
    const val TAP_ZONE_KINDLE = 2
    const val TAP_ZONE_EDGE = 3
    const val TAP_ZONE_HALF = 4
    const val TAP_ZONE_OFF = 5

    fun tapZone(c: Context): Int = getIntSetting(c, K_TAP_ZONE, "tapzone", TAP_ZONE_DEFAULT)
    fun setTapZone(c: Context, v: Int) = setIntSetting(c, K_TAP_ZONE, "tapzone", v)

    fun tapInvertH(c: Context): Boolean = sp(c).getBoolean(K_TAP_INV_H, false)
    fun setTapInvertH(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_TAP_INV_H, v).apply() }

    fun tapInvertV(c: Context): Boolean = sp(c).getBoolean(K_TAP_INV_V, false)
    fun setTapInvertV(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_TAP_INV_V, v).apply() }

    // ---- 夜间调光 / 墨水屏刷新 ----
    /** 夜间调光档位（0=关，1..5 = 20%~80% 遮罩）。 */
    fun dimLevel(c: Context): Int = getIntSetting(c, K_DIM, "dim", 0)
    fun setDimLevel(c: Context, v: Int) = setIntSetting(c, K_DIM, "dim", v)

    /** 墨水屏刷新间隔（0=关，1/3/5/10 = 每 N 页闪一次）。 */
    fun einkRefresh(c: Context): Int = getIntSetting(c, K_EINK, "eink", 0)
    fun setEinkRefresh(c: Context, v: Int) = setIntSetting(c, K_EINK, "eink", v)

    /** 双页模式：第 1 页（封面）是否独占一行，让后面的跨页对齐。 */
    fun dualCoverAlone(c: Context): Boolean = getBoolSetting(c, K_DUAL_COVER, "dualcover", true)
    fun setDualCoverAlone(c: Context, v: Boolean) = setBoolSetting(c, K_DUAL_COVER, "dualcover", v)

    /**
     * 墨水屏单色：页面渲染成灰度。
     *
     * 依据用户调研（r/ereader 的 overlay 帖 + Mihon #1747 单色主题）：
     * 黑白电纸书上灰度能减少「彩色抖动成噪点」的观感，也让残影更不明显。
     */
    fun einkGray(c: Context): Boolean = getBoolSetting(c, K_EINK_GRAY, "gray", false)
    fun setEinkGray(c: Context, v: Boolean) = setBoolSetting(c, K_EINK_GRAY, "gray", v)

    /** 宽页拆分：宽高比 ≥1.25 的页面（双页扫描图）自动横拆成左右两屏。 */
    fun wideSplit(c: Context): Boolean = getBoolSetting(c, K_WIDE_SPLIT, "wide", true)
    fun setWideSplit(c: Context, v: Boolean) = setBoolSetting(c, K_WIDE_SPLIT, "wide", v)
    /** 自动滚动档位（0=关闭，1~5 由慢到快） */
    fun autoScrollLevel(c: Context): Int = sp(c).getInt(K_AUTO_SCROLL, 0)
    fun setAutoScrollLevel(c: Context, v: Int) { sp(c).edit().putInt(K_AUTO_SCROLL, v).apply() }
    /** 页内偏移比例（0~0.98）：条漫一页多屏，只记页号会丢位置 */
    fun pageOffset(c: Context, key: String): Float = sp(c).getFloat("off_$key", 0f)

    fun setPageOffset(c: Context, key: String, v: Float) {
        sp(c).edit().putFloat("off_$key", v.coerceIn(0f, PageProgress.MAX_RATIO)).apply()
    }
    // ---- 条漫自动识别（阅读体验）----

    /** 自动识别条漫并切到连续+适宽（默认开；关掉就完全手动） */
    fun autoWebtoon(c: Context): Boolean = sp(c).getBoolean(K_AUTO_WEBTOON, true)
    fun setAutoWebtoon(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_AUTO_WEBTOON, v).apply() }

    /** 这本书是否已经自动切过（或用户手动改过）——避免每次打开都动人家的设置 */
    fun webtoonAutoApplied(c: Context, key: String): Boolean =
        sp(c).getBoolean("webtoon_auto_$key", false)

    fun setWebtoonAutoApplied(c: Context, key: String, v: Boolean) {
        sp(c).edit().putBoolean("webtoon_auto_$key", v).apply()
    }
    // ---- 跨设备进度同步（P2-⑯）----
    //
    // 只存用户自己的 WebDAV 凭据，且**只在本机**；App 不参与任何中转。

    fun syncUrl(c: Context): String = sp(c).getString(K_SYNC_URL, "") ?: ""
    fun setSyncUrl(c: Context, v: String) { sp(c).edit().putString(K_SYNC_URL, v.trim()).apply() }

    fun syncUser(c: Context): String = sp(c).getString(K_SYNC_USER, "") ?: ""
    fun setSyncUser(c: Context, v: String) { sp(c).edit().putString(K_SYNC_USER, v.trim()).apply() }

    /**
     * WebDAV 密码：**加密存储**（见 [SecretStore]）。
     *
     * 读取时顺带把历史明文迁移成密文——老用户不用做任何事。
     * 解密失败（换设备 / Keystore 密钥被清 / 备份文件搬到新机）返回空串，
     * 由 UI 提示重填：这是刻意的，凭据就不该跟着备份跑。
     */
    fun syncPass(c: Context): String = SecretStore.readAndMigrate(
        K_SYNC_PASS,
        get = { k: String -> sp(c).getString(k, "") },
        put = { k: String, v: String -> sp(c).edit().putString(k, v).apply() },
    )

    fun setSyncPass(c: Context, v: String) {
        val stored = if (v.isEmpty()) "" else SecretStore.encrypt(v)
        sp(c).edit().putString(K_SYNC_PASS, stored).apply()
    }

    /** 存储里是否有一份**解不开**的密码（换设备/恢复备份后的典型情况），UI 用它给提示 */
    fun syncPassUnreadable(c: Context): Boolean {
        val raw = sp(c).getString(K_SYNC_PASS, "") ?: ""
        return raw.isNotEmpty() && SecretEnvelope.isEncrypted(raw) && SecretStore.decrypt(raw) == null
    }

    fun syncDir(c: Context): String = sp(c).getString(K_SYNC_DIR, "miaoyue") ?: "miaoyue"
    fun setSyncDir(c: Context, v: String) { sp(c).edit().putString(K_SYNC_DIR, v.trim()).apply() }

    /** 启动时自动同步一次（默认开：多设备用户不上心手动点） */
    fun syncAuto(c: Context): Boolean = sp(c).getBoolean(K_SYNC_AUTO, true)
    fun setSyncAuto(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_SYNC_AUTO, v).apply() }

    /** 本机设备标识（首次使用时生成） */
    fun syncDeviceId(c: Context): String = sp(c).getString(K_SYNC_DEVICE, "") ?: ""
    fun setSyncDeviceId(c: Context, v: String) { sp(c).edit().putString(K_SYNC_DEVICE, v).apply() }

    fun syncLastAt(c: Context): Long = sp(c).getLong(K_SYNC_LAST, 0L)
    fun setSyncLastAt(c: Context, v: Long) { sp(c).edit().putLong(K_SYNC_LAST, v).apply() }
    // ---- 追更（P1-⑩）----

    /** 追更检查间隔（小时）；WorkManager 下限 15 分钟，这里从 6 小时起（低频防封）。 */
    fun followIntervalHours(c: Context): Int = sp(c).getInt(K_FOLLOW_INTERVAL, 12)
    fun setFollowIntervalHours(c: Context, v: Int) { sp(c).edit().putInt(K_FOLLOW_INTERVAL, v).apply() }

    /** 追更只在 Wi-Fi（不计费网络）下检查 */
    fun followWifiOnly(c: Context): Boolean = sp(c).getBoolean(K_FOLLOW_WIFI, false)
    fun setFollowWifiOnly(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_FOLLOW_WIFI, v).apply() }

    // ---- 在线书更新检查（自动登记已入库的在线书；与追更各有各的开关/间隔）----

    /** 是否开启「在线书更新检查」。默认**开**：自动登记的书本来就少，替用户盯着更省心。 */
    fun onlineUpdateEnabled(c: Context): Boolean = sp(c).getBoolean(K_ONLINE_UPDATE, true)
    fun setOnlineUpdateEnabled(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_ONLINE_UPDATE, v).apply() }

    /** 在线书更新检查间隔（小时）；默认 24（比追更更省，防封）。 */
    fun onlineUpdateIntervalHours(c: Context): Int = sp(c).getInt(K_ONLINE_INTERVAL, 24)
    fun setOnlineUpdateIntervalHours(c: Context, v: Int) { sp(c).edit().putInt(K_ONLINE_INTERVAL, v).apply() }

    /** 上次在线书更新检查的结果摘要（设置页那行显示用）。 */
    fun onlineLastSummary(c: Context): String = sp(c).getString(K_ONLINE_SUMMARY, "") ?: ""
    fun setOnlineLastSummary(c: Context, v: String) { sp(c).edit().putString(K_ONLINE_SUMMARY, v).apply() }

    // ---- 源订阅启动检查 ----

    /** 是否在启动时静默检查源订阅的新版本（默认开）。 */
    fun repoAutoCheck(c: Context): Boolean = sp(c).getBoolean(K_REPO_AUTO, true)
    fun setRepoAutoCheck(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_REPO_AUTO, v).apply() }

    /** 上次检查源订阅的时间戳（用于限制"一天最多一次"）。 */
    fun repoCheckAt(c: Context): Long = sp(c).getLong(K_REPO_CHECK_AT, 0L)
    fun setRepoCheckAt(c: Context, v: Long) { sp(c).edit().putLong(K_REPO_CHECK_AT, v).apply() }

    // ---- 阅读统计 ----
    /** 某天的阅读秒数（key 形如 `stat_sec_20261009`）。 */
    fun addReadingSeconds(c: Context, day: String, seconds: Long) {
        val k = "stat_sec_$day"
        sp(c).edit().putLong(k, sp(c).getLong(k, 0L) + seconds).apply()
    }

    fun readingSeconds(c: Context, day: String): Long = sp(c).getLong("stat_sec_$day", 0L)

    /** 某天翻过的页数。 */
    fun addPagesRead(c: Context, day: String, pages: Int) {
        val k = "stat_pages_$day"
        sp(c).edit().putInt(k, sp(c).getInt(k, 0) + pages).apply()
    }

    fun pagesRead(c: Context, day: String): Int = sp(c).getInt("stat_pages_$day", 0)

    /** 累计（建号以来）阅读秒数与页数。 */
    fun totalReadingSeconds(c: Context): Long = sp(c).getLong("stat_sec_total", 0L)
    fun totalPagesRead(c: Context): Int = sp(c).getInt("stat_pages_total", 0)

    fun addTotals(c: Context, seconds: Long, pages: Int) {
        val e = sp(c).edit()
        if (seconds > 0) e.putLong("stat_sec_total", totalReadingSeconds(c) + seconds)
        if (pages > 0) e.putInt("stat_pages_total", totalPagesRead(c) + pages)
        e.apply()
    }

    /** 有阅读记录的日期（降序，最多 [limit] 天）。 */
    fun readingDays(c: Context, limit: Int = 30): List<String> =
        sp(c).all.keys.filter { it.startsWith("stat_sec_") && !it.endsWith("_total") }
            .map { it.removePrefix("stat_sec_") }
            .sortedDescending()
            .take(limit)

    /** 状态栏：阅读时是否显示系统状态栏（默认关 = 全屏沉浸） */
    fun showStatusBar(c: Context): Boolean = sp(c).getBoolean(K_STATUSBAR, false)
    fun setShowStatusBar(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_STATUSBAR, v).apply() }

    /** 指示栏：是否显示底部页码 / 进度条 */
    fun showIndicator(c: Context): Boolean = sp(c).getBoolean(K_INDICATOR, true)
    fun setShowIndicator(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_INDICATOR, v).apply() }

    /** 阅读器手动亮度 -1 = 跟随系统；0..255 = 覆盖值（不落盘，每次进入重置为 -1） */
    private const val K_VOLKEY = "reader_volkey_page"
    private const val K_DUAL = "reader_dual_page"
    private const val K_SLIDE_BRIGHT = "reader_slide_brightness"
    private const val K_DIRMODE = "reader_dir_mode"
    private const val K_SLICE = "reader_slice_count"
    private const val K_PRELOAD = "reader_preload_pages"
    private const val OVERRIDE_ENABLED = "override_enabled"
    private const val K_CROP = "reader_crop_borders"
    private const val K_SUPER_RES = "reader_super_res"
    private const val K_TAP_ZONE = "reader_tap_zone"
    private const val K_TAP_INV_H = "reader_tap_invert_h"
    private const val K_TAP_INV_V = "reader_tap_invert_v"
    private const val K_DIM = "reader_dim_level"
    private const val K_EINK = "reader_eink_refresh"
    private const val K_DUAL_COVER = "reader_dual_cover_alone"
    private const val K_EINK_GRAY = "reader_eink_gray"
    private const val K_WIDE_SPLIT = "reader_wide_split"
    private const val K_AUTO_SCROLL = "auto_scroll_level"
    private const val K_AUTO_WEBTOON = "auto_webtoon"
    private const val K_SYNC_URL = "sync_webdav_url"
    private const val K_SYNC_USER = "sync_webdav_user"
    private const val K_SYNC_PASS = "sync_webdav_pass"
    private const val K_SYNC_DIR = "sync_webdav_dir"
    private const val K_SYNC_AUTO = "sync_auto"
    private const val K_SYNC_DEVICE = "sync_device_id"
    private const val K_SYNC_LAST = "sync_last_at"
    private const val K_FOLLOW_INTERVAL = "follow_interval_hours"
    private const val K_FOLLOW_WIFI = "follow_wifi_only"
    private const val K_ONLINE_UPDATE = "online_update_enabled"
    private const val K_ONLINE_INTERVAL = "online_update_interval_hours"
    private const val K_ONLINE_SUMMARY = "online_update_summary"
    private const val K_REPO_AUTO = "repo_auto_check"
    private const val K_REPO_CHECK_AT = "repo_check_at"
    private const val K_STATUSBAR = "reader_show_statusbar"
    private const val K_INDICATOR = "reader_show_indicator"

    // ---- 书架视图 ----
    fun sortMode(c: Context): Int = sp(c).getInt(K_SORT, SORT_NAME_ASC)
    fun setSortMode(c: Context, v: Int) { sp(c).edit().putInt(K_SORT, v).apply() }

    fun spanCount(c: Context): Int = sp(c).getInt(K_SPAN, 3)
    fun setSpanCount(c: Context, v: Int) { sp(c).edit().putInt(K_SPAN, v).apply() }

    // ---- 外观 / 性能（对应皮皮猫设置页的同类项）----
    /** 暗黑模式：-1=跟随系统 0=关 1=开 */
    fun darkMode(c: Context): Int = sp(c).getInt(K_DARK, -1)
    fun setDarkMode(c: Context, v: Int) { sp(c).edit().putInt(K_DARK, v).apply() }

    /** 书架瀑布流（两列错落）*/
    fun waterfall(c: Context): Boolean = sp(c).getBoolean(K_WATER, false)
    fun setWaterfall(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_WATER, v).apply() }

    /** 头图是否显示"上次阅读"卡片 */
    fun showHeaderCover(c: Context): Boolean = sp(c).getBoolean(K_HCOVER, true)
    fun setShowHeaderCover(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_HCOVER, v).apply() }

    /** 图片解码分辨率档位：0=省流量(1x屏宽) 1=默认(2x) 2=高清(3x) */
    fun resolution(c: Context): Int = getIntSetting(c, K_RES, "res", 1)
    fun setResolution(c: Context, v: Int) = setIntSetting(c, K_RES, "res", v)

    /**
     * 分辨率档位 → 解码目标倍率（屏幕宽 × 倍率）。
     *
     * - 0 省流量 = 1×；
     * - 1 默认 = 2×；
     * - 2 高清 = 3×；
     * - 3 **原图** = 100×（等价于不降采样，`inSampleSize` 恒为 1）。
     *
     * 「原图」是用户调研里的一条硬诉求（venera#646「导入本地漫画到 app 中观看时发现画质变低」）：
     * 宽 > 屏幕×3 的扫描件在默认档下会被二次采样。代价是内存——超大页建议配合「省流量」以外的
     * 机型自行权衡（解码仍在解码阶段做 bounds 预读，不会盲解）。
     */
    fun resolutionScale(c: Context): Int = when (resolution(c)) {
        0 -> 1
        2 -> 3
        3 -> 100
        else -> 2
    }

    /** 自动清理封面缓存：0=从不 1=超过1天 2=超过3天 3=超过7天 */
    fun autoClean(c: Context): Int = sp(c).getInt(K_CLEAN, 2)
    fun setAutoClean(c: Context, v: Int) { sp(c).edit().putInt(K_CLEAN, v).apply() }

    fun autoCleanDays(c: Context): Int = when (autoClean(c)) { 0 -> -1; 1 -> 1; 3 -> 7; else -> 3 }

    fun lastClean(c: Context): Long = sp(c).getLong(K_LASTCLEAN, 0L)
    fun setLastClean(c: Context, ts: Long) { sp(c).edit().putLong(K_LASTCLEAN, ts).apply() }

    /** 从皮皮猫导入后，是否顺手清掉那边的源缓存（省一半空间） */
    fun ppcatClean(c: Context): Boolean = sp(c).getBoolean(K_PPCAT_CLEAN, false)
    fun setPpcatClean(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_PPCAT_CLEAN, v).apply() }

    /**
     * 是否已经为"追更通知"申请过一次权限。
     *
     * 为什么要记：Android 13+ 的运行时权限，系统只愿意弹一次窗；
     * 用户点过"不允许"之后再申请会**静默返回拒绝**（用户看不到任何反应）。
     * 记下来就能在第二次起改成"引导去系统设置"，而不是假装又申请了一次。
     */
    fun notifyAsked(c: Context): Boolean = sp(c).getBoolean(K_NOTIFY_ASKED, false)
    fun setNotifyAsked(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_NOTIFY_ASKED, v).apply() }

    /** 书源体检用的搜索关键词（随便一个有结果的书名即可）。 */
    fun healthKeyword(c: Context): String = sp(c).getString(K_HEALTH_KEY, "漫画") ?: "漫画"
    fun setHealthKeyword(c: Context, v: String) { sp(c).edit().putString(K_HEALTH_KEY, v).apply() }

    /** 上次同步的一句话摘要（设置页展示"上次同步发生了什么"） */
    fun syncLastSummary(c: Context): String = sp(c).getString(K_SYNC_SUMMARY, "") ?: ""
    fun setSyncLastSummary(c: Context, v: String) { sp(c).edit().putString(K_SYNC_SUMMARY, v).apply() }

    /**
     * 离线缓存上限（MB）；0 = 不限制。
     *
     * 为什么要有：离线副本以前**没有上限**，看久了只会一直涨（大库用户迟早撞上）。
     * 默认为 0（不限制）是刻意的 —— 删副本是危险动作，不能让用户"升级完发现东西少了"。
     */
    fun cacheLimitMb(c: Context): Int = sp(c).getInt(K_CACHE_LIMIT_MB, 0)
    fun setCacheLimitMb(c: Context, v: Int) { sp(c).edit().putInt(K_CACHE_LIMIT_MB, v).apply() }

    /** 超限时是否自动清理最久没打开的副本（默认关：必须用户显式同意才自动删） */
    fun autoTrimCache(c: Context): Boolean = sp(c).getBoolean(K_AUTO_TRIM, false)
    fun setAutoTrimCache(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_AUTO_TRIM, v).apply() }

    /** 是否看过首启引导 */
    fun onboarded(c: Context): Boolean = sp(c).getBoolean(K_ONBOARD, false)
    fun setOnboarded(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_ONBOARD, v).apply() }

    // ---- 订阅源（以本地为准：可自由添加 / 禁用 / 删除）----
    private const val K_SOURCES = "rss_sources_v1"

    /** 读取全部来源；首次运行用内置源初始化 */
    fun sources(c: Context): MutableList<RssSource> {
        val raw = sp(c).getString(K_SOURCES, null)
        if (raw == null) {
            val seed = RssSources.BUILTIN.toMutableList()
            saveSources(c, seed)
            return seed
        }
        val out = ArrayList<RssSource>()
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    RssSource(
                        name = o.optString("name"),
                        url = o.optString("url"),
                        category = o.optString("category", "自定义"),
                        desc = o.optString("desc"),
                        enabled = o.optBoolean("enabled", true),
                        builtin = o.optBoolean("builtin", false),
                        locked = o.optBoolean("locked", false)
                    )
                )
            }
        }
        return out
    }

    fun saveSources(c: Context, list: List<RssSource>) {
        val arr = org.json.JSONArray()
        for (s in list) {
            arr.put(org.json.JSONObject().apply {
                put("name", s.name); put("url", s.url)
                put("category", s.category); put("desc", s.desc)
                put("enabled", s.enabled); put("builtin", s.builtin)
                put("locked", s.locked)
            })
        }
        sp(c).edit().putString(K_SOURCES, arr.toString()).apply()
    }

    /** 添加自定义来源；URL 已存在则返回 false */
    fun addSource(c: Context, s: RssSource): Boolean {
        val list = sources(c)
        if (list.any { it.url.equals(s.url, ignoreCase = true) }) return false
        list.add(s)
        saveSources(c, list)
        return true
    }

    /** 删除单个来源；锁定中的不会删，返回是否真的删掉了 */
    fun deleteSource(c: Context, url: String): Boolean {
        val list = sources(c)
        val e = list.firstOrNull { it.url == url } ?: return false
        if (e.locked) return false
        list.removeAll { it.url == url }
        saveSources(c, list)
        return true
    }

    /** 切换锁定状态，返回切换后的状态 */
    fun toggleLock(c: Context, url: String): Boolean {
        val list = sources(c)
        val idx = list.indexOfFirst { it.url == url }
        if (idx < 0) return false
        val now = !list[idx].locked
        list[idx] = list[idx].copy(locked = now)
        saveSources(c, list)
        return now
    }

    fun lockedCount(c: Context): Int = sources(c).count { it.locked }

    /** 批量加锁 / 解锁；返回受影响条数 */
    fun setLock(c: Context, urls: Collection<String>, on: Boolean): Int {
        val set = urls.toHashSet()
        val list = sources(c)
        var n = 0
        for (i in list.indices) {
            if (list[i].url in set && list[i].locked != on) {
                list[i] = list[i].copy(locked = on)
                n++
            }
        }
        if (n > 0) saveSources(c, list)
        return n
    }

    /** 切换启用状态，返回切换后的状态 */
    fun toggleSource(c: Context, url: String): Boolean {
        val list = sources(c)
        var now = true
        val idx = list.indexOfFirst { it.url == url }
        if (idx >= 0) {
            now = !list[idx].enabled
            list[idx] = list[idx].copy(enabled = now)
            saveSources(c, list)
        }
        return now
    }

    fun enabledSources(c: Context): List<RssSource> = sources(c).filter { it.enabled }

    // ---- 批量操作 ----

    /** 批量添加；返回真正新增的条数（已存在同 URL 的跳过） */
    fun addSources(c: Context, list: List<RssSource>): Int {
        val cur = sources(c)
        val have = cur.map { it.url.lowercase() }.toMutableSet()
        var n = 0
        for (s in list) {
            if (have.add(s.url.lowercase())) { cur.add(s); n++ }
        }
        if (n > 0) saveSources(c, cur)
        return n
    }

    /** 批量启用 / 禁用；返回受影响条数 */
    fun setEnabled(c: Context, urls: Collection<String>, on: Boolean): Int {
        val set = urls.toHashSet()
        val list = sources(c)
        var n = 0
        for (i in list.indices) {
            if (list[i].url in set && list[i].enabled != on) {
                list[i] = list[i].copy(enabled = on)
                n++
            }
        }
        if (n > 0) saveSources(c, list)
        return n
    }

    /** 批量删除（跳过锁定的）；返回删除条数 */
    fun deleteSources(c: Context, urls: Collection<String>): Int {
        val set = urls.toHashSet()
        val list = sources(c)
        val before = list.size
        list.removeAll { it.url in set && !it.locked }
        val n = before - list.size
        if (n > 0) saveSources(c, list)
        return n
    }

    /** 这批 url 里有几个是锁定的（用来提示用户） */
    fun lockedAmong(c: Context, urls: Collection<String>): Int {
        val set = urls.toHashSet()
        return sources(c).count { it.url in set && it.locked }
    }

    /** 把被删掉的内置源补回来（已有的保留原启用状态） */
    fun restoreBuiltins(c: Context): Int {
        val list = sources(c)
        val have = list.map { it.url }.toSet()
        val add = RssSources.BUILTIN.filter { it.url !in have }
        list.addAll(add)
        saveSources(c, list)
        return add.size
    }

    // ---- 网络来源（自己的 WebDAV / HTTP 服务器）----
    private const val K_REMOTE = "remote_sources_v1"

    fun remoteSources(c: Context): MutableList<RemoteSource> {
        val raw = sp(c).getString(K_REMOTE, null) ?: return ArrayList()
        val out = ArrayList<RemoteSource>()
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    RemoteSource(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        type = runCatching {
                            RemoteSource.Type.valueOf(o.optString("type", "WEBDAV"))
                        }.getOrDefault(RemoteSource.Type.WEBDAV),
                        baseUrl = o.optString("baseUrl"),
                        user = o.optString("user"),
                        pass = o.optString("pass")
                    )
                )
            }
        }
        return out
    }

    fun saveRemoteSources(c: Context, list: List<RemoteSource>) {
        val arr = org.json.JSONArray()
        for (s in list) {
            arr.put(org.json.JSONObject().apply {
                put("id", s.id); put("name", s.name); put("type", s.type.name)
                put("baseUrl", s.baseUrl); put("user", s.user); put("pass", s.pass)
            })
        }
        sp(c).edit().putString(K_REMOTE, arr.toString()).apply()
    }

    fun addRemoteSource(c: Context, s: RemoteSource): Boolean {
        val list = remoteSources(c)
        if (list.any { it.baseUrl.equals(s.baseUrl, true) }) return false
        list.add(s)
        saveRemoteSources(c, list)
        return true
    }

    fun deleteRemoteSource(c: Context, id: String) {
        val list = remoteSources(c)
        list.removeAll { it.id == id }
        saveRemoteSources(c, list)
    }

    // ---- 已读标记（按订阅源分别存）----
    private const val K_READ = "read_"

    fun readSet(c: Context, feedUrl: String): Set<String> =
        sp(c).getStringSet(K_READ + feedUrl, emptySet()) ?: emptySet()

    fun markRead(c: Context, feedUrl: String, guid: String) {
        if (guid.isEmpty()) return
        val s = readSet(c, feedUrl).toMutableSet()
        if (s.add(guid)) sp(c).edit().putStringSet(K_READ + feedUrl, s).apply()
    }

    fun markAllRead(c: Context, feedUrl: String, guids: List<String>) {
        val s = readSet(c, feedUrl).toMutableSet()
        s.addAll(guids)
        sp(c).edit().putStringSet(K_READ + feedUrl, s).apply()
    }

    fun unreadCount(c: Context, feedUrl: String, guids: List<String>): Int =
        guids.count { it.isNotEmpty() && it !in readSet(c, feedUrl) }
}
