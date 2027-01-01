package com.dsh.comic

import android.content.Context
import android.net.Uri

/** 轻量持久化：用户选的目录、每本的阅读进度、阅读偏好、书架视图设置 */
object Prefs {
    private const val NAME = "comic_reader"
    private const val K_TREE = "tree_uri"
    private const val K_LAST = "last_page_"
    private const val K_LAST_POS = "last_pos_"
    private const val K_OPEN = "opened_at_"
    private const val K_FIT = "fit_mode"
    private const val K_RTL = "rtl"
    private const val K_CONT = "continuous"
    private const val K_SEAMLESS = "seamless_scroll"
    private const val K_FIT_NOCROP = "fit_width_no_crop"
    private const val K_SORT = "sort_mode"
    private const val K_SPAN = "span_count"
    private const val K_DARK = "dark_mode"
    private const val K_WATER = "waterfall"
    private const val K_HCOVER = "header_cover"
    private const val K_RES = "resolution"
    private const val K_CLEAN = "auto_clean"
    private const val K_LASTCLEAN = "last_clean_at"
    private const val K_ONBOARD = "onboarded"
    private const val K_READER_ONBOARD = "reader_onboarded"
    private const val K_TRANSLATE_TIP = "translate_tip_seen"
    private const val K_FIRST_IMPORT_HINT = "first_import_hint"
    private const val K_NOTIFY_ASKED = "notify_permission_asked"
    private const val K_CACHE_LIMIT_MB = "cache_limit_mb"
    private const val K_AUTO_TRIM = "cache_auto_trim"
    private const val K_SYNC_SUMMARY = "sync_last_summary"
    private const val K_HEALTH_KEY = "source_health_keyword"
    private const val K_TRANSLATE_DIAG = "translate_diag"

    // 排序模式
    const val SORT_NAME_ASC = 0
    const val SORT_NAME_DESC = 1
    const val SORT_RECENT = 2
    const val SORT_SIZE = 3
    /** 加入时间（新→旧）：数据源是 ShelfMeta.firstSeen（首见时间） */
    const val SORT_ADDED = 4
    private const val K_AUTO_PIN = "shelf_auto_pin_recent"
    /** 未读优先：未读 → 进行中 → 已读，组内按最近阅读 */
    const val SORT_UNREAD = 5

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /**
     * 提前把 prefs 的 XML 加载**踢起来**（本身不阻塞）。
     *
     * 这个 App 把「每本书的阅读进度 / 阅读统计 / 书籍级设置覆盖」
     * 全塞进同一个 `comic_reader` prefs —— 书多、章多的时候这份 XML 有几千个键，
     * 解析是实打实的几十毫秒。
     *
     * `getSharedPreferences` 是**立即返回**的：真正的解析在 SharedPreferencesImpl
     * 自己的后台线程上做，但**谁第一个 `get*` 谁就等它解析完**。而本 App 的第一个
     * `get*` 出现在 `App.onCreate` 里（读超分档位）—— 也就是说这段解析
     * 是**串在 Application.onCreate 中间**的，首帧白白等它。
     *
     * 在 `onCreate` 最前面调一次本方法，解析就能与后面的崩溃落盘安装、Rhino 安装、
     * 追更/备份排期、LLM 后端注册**重叠**掉。代价是零（只是把一次
     * `getSharedPreferences` 提前到更早的位置）。
     */
    fun warm(c: Context) {
        sp(c)
    }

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

    // ---- 每本书「读到哪里」（进度双写） ----
    //
    // 跨章连续滚动后一本书的进度是 (章, 页, 页内比例) 三元组：
    // - 章级 [lastPage] 的键是**章 key**，一本书下每一章各记各的；
    // - 这一层 [lastPos] 的键是**书 key**，只记"最后停在哪"。
    // 「继续阅读」读后者，才能在跨章之后退出再进时直接落到对的章。
    //
    // 键空间不同（书 key ≠ 章 key），所以 [clearProgress] 之类的按章 key 清理
    // 不会碰到它 —— 这是有意的：换源只搬章级进度，书级那条由新章自然覆盖。
    fun lastPos(c: Context, bookKey: String): ReadingPos? =
        ReadingPos.parse(sp(c).getString(K_LAST_POS + bookKey, null))

    fun setLastPos(c: Context, bookKey: String, pos: ReadingPos) {
        sp(c).edit().putString(K_LAST_POS + bookKey, pos.format()).apply()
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
        // 原实现只在"一边为 0"时才搬运，两边都有就各留各的页码 ——
        // 于是换源后用户会莫名回到更早的一页（"换源"这件事的意义就没了）。
        // 规则与跨设备同步的 ProgressSync.merge 保持一致，避免两处各写一套。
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

    /** 删除某一本的进度（换源出错时回滚用）；总量键一并清，避免残留旧总量 */
    fun clearProgress(c: Context, key: String) {
        sp(c).edit()
            .remove(K_LAST + key)
            .remove(K_OPEN + key)
            .remove(SyncEngine.TOTAL_PREFIX + key)
            .apply()
    }

    fun setOpenedAt(c: Context, key: String, ts: Long) {
        sp(c).edit().putLong(K_OPEN + key, ts).apply()
    }

    /**
     * 一次写掉「读到第几页」+「什么时候读的」。
     *
     * 阅读器里原来是 `setLastPage` + `setOpenedAt` **两连调用**，
     * 也就是两次 `apply` —— 而 `apply` 每次都要把**整份 prefs 序列化成 XML**
     * 交给后台线程落盘（这个 App 把全部书的进度/统计/书级设置塞在同一个 prefs 里，
     * 几千个键很常见）。合进一个 `edit` 后，这条最热的写路径开销直接减半，
     * 也少一次 `QueuedWork` 记账（`onPause` 的 `waitToFinish` 要等它们）。
     *
     * 两个键**必须同时更新**：`ProgressMerge` 靠 `opened_at_*` 判断"哪边的进度更新"，
     * 只写页码不写时间会让换源/跨设备合并选错方向。
     */
    fun setProgress(c: Context, key: String, page: Int, ts: Long) {
        sp(c).edit().putInt(K_LAST + key, page).putLong(K_OPEN + key, ts).apply()
    }

    /**
     * 清除全部阅读进度。
     *
     * @param mayRemove 可选过滤：返回 false 的 key **保留**。
     *）用它跳过锁定态的私密书——
     * 设置页文案按"可见的书"报数，清除动作必须是同一集合，
     * 否则用户以为只清了自己看得见的书，私密书的进度却被悄悄抹掉。
     */
    fun clearAllProgress(c: Context, mayRemove: ((String) -> Boolean)? = null) {
        val e = sp(c).edit()
        val progressPrefixes = listOf(K_LAST, K_OPEN, SyncEngine.TOTAL_PREFIX)
        sp(c).all.keys
            .filter { k -> progressPrefixes.any { k.startsWith(it) } }
            .filter { k ->
                if (mayRemove == null) true
                else {
                    val bookKey = progressPrefixes.first { k.startsWith(it) }.let { p -> k.removePrefix(p) }
                    mayRemove(bookKey)
                }
            }
            .forEach { e.remove(it) }
        e.apply()
    }

    // ================= 书籍级设置覆盖（P1-⑮） =================
    //
    // 为什么需要：一部条漫 + 一部页漫混着看时，「全局一套设置」必然有一边难受
    // （条漫要纵向连续 + 适宽，页漫要左右翻页 + 整页）。
    //
    // 做法：ReaderActivity 打开书时把作用域（[Scope]）设成本书的 key；
    // 若这本书开了覆盖（`bk_<key>_override_enabled`），读写就落到 `bk_<key>_<name>`；
    // 否则照旧走全局键。**作用域是进程级静态字段**——阅读器同一时刻只有一本在开，
    // 这样不用把 scope 参数一路透传到 ReaderSettings / PageAdapter。

    /**
     * 当前阅读作用域的**快照**：书 key / `bk_` 前缀 / 覆盖开关缓存。
     *
     * 这三样必须**一起**换。分开存的话，换书的瞬间别的线程可能读到
     * 「新书的前缀 + 旧书的开关」，于是把上一本的画面设置套到这一本上 ——
     * 这种 bug 只在"换书正好撞上另一个线程读设置"时出现，几乎不可能复现。
     * 打包成一个不可变对象后，一次 volatile 读就拿到全部，天然一致。
     */
    private class Scope(val key: String?, val prefix: String?, @Volatile var on: Boolean?)

    @Volatile
    private var scope = Scope(null, null, null)

    /** 阅读器打开某本书时调用；退出时传 null 还原全局 */
    fun setReaderScope(key: String?) {
        // 前缀在这里拼**一次**就够了：原来每个 getter 都现拼 `"bk_${key}_$name"`，
        // 而阅读器一次绑定要读十几个设置（见 PageAdapter.bindPage）。
        // 覆盖关闭（绝大多数情况）时，下面连一次拼接都不会发生。
        scope = Scope(key, key?.let { "bk_${it}_" }, null)
    }

    fun readerScope(): String? = scope.key

    /** 本书是否开启覆盖 */
    fun bookOverrideOn(c: Context): Boolean = overrideActive(scope, c)

    /**
     * 本书覆盖是否生效。
     *
     * 未进阅读器（前缀为 null）时恒 false，**不碰 SP** —— 这是阅读器之外
     * 所有界面的路径，它们本来就没有本书层。
     *
     * 开关本身缓存进 [Scope.on]：原来每读一个设置要碰两遍 SharedPreferences
     * （一遍查开关、一遍查值）。开关在一次会话里只可能被用户手动翻一次，
     * 写入点只有 [setBookOverride] 与 [resetReadingSettings]，两处都会更新本缓存。
     */
    private fun overrideActive(s: Scope, c: Context): Boolean {
        val prefix = s.prefix ?: return false
        s.on?.let { return it }
        val v = sp(c).getBoolean(prefix + OVERRIDE_ENABLED, false)
        s.on = v
        return v
    }

    /**
     * 开关本书覆盖。
     *
     * 打开时把**当前对本书生效的值**复制进本书作用域：用户是从「现在的样子」开始调的，
     * 而不是从默认值开始。
     *
     * 修正两处：
     * ① **关闭时不再抹掉 `bk_*` 值**，只把 enabled 标志翻成 false。
     * 原实现是 `sp.all.keys.filter { it.startsWith(prefix) }.forEach { e.remove(it) }` ——
     * 用户「关掉 → 再打开」时，本书设置**必然**被重置成全局值（数据已经被删了），
     * 表现为"我刚调好的本书画面设置莫名其妙没了"。保留成"休眠"值，
     * 重新打开就能原样恢复；`bookOverrideOn` 为 false 时这些键不会被读取。
     * ② 播种**只在本书还没有这个键时**发生（`!contains(bk)`），播的是**全局键**的
     * 当前值。两件事合起来就是：新开的覆盖从"用户现在看到的样子"起步；
     * 而关过一次（休眠值还在）的书重新打开时，走的是"已有键 → 跳过"分支，
     * 休眠值原样恢复，不会被全局值覆盖。
     * （原注释写成"走 getter 读当前生效值"，与实现对不上 —— 实现读的是全局键，
     * 行为是对的，注释错了。 更正。）
     */
    fun setBookOverride(c: Context, on: Boolean) {
        val key = scope.key ?: return
        val e = sp(c).edit()
        e.putBoolean("bk_${key}_$OVERRIDE_ENABLED", on)
        if (on) {
            // 播种规则：本书还没有这个键时，从**全局键**的当前值起步。
            // 覆盖关闭时"生效值"就等于全局值，所以这正是"从现在的样子开始"；
            // 而已有休眠值的键会被 `contains` 挡住，重新打开时原样恢复。
            seedBookSettings(c, key, e)
        }
        // 关闭时不删任何 bk_* —— 见上面 ① 的说明。
        e.apply()
        // 这次写入就是权威答案：开关缓存同步掉，下次 getter 不必再读一遍 SP。
        scope.on = on
    }

    /**
     * R82 / C-14：把全局阅读设置的当前值播种到本书作用域（`bk_<key>_*`）。
     * 只补缺失键：已存在（休眠值 / 已调过的本书值）一律不覆盖。
     */
    private fun seedBookSettings(c: Context, key: String, e: android.content.SharedPreferences.Editor) {
        val p = sp(c)
        fun seedInt(name: String, globalKey: String, def: Int) {
            val bk = "bk_${key}_$name"
            if (!p.contains(bk)) e.putInt(bk, p.getInt(globalKey, def))
        }
        fun seedBool(name: String, globalKey: String, def: Boolean) {
            val bk = "bk_${key}_$name"
            if (!p.contains(bk)) e.putBoolean(bk, p.getBoolean(globalKey, def))
        }
        seedInt("fit", K_FIT, ZoomImageView.FitMode.FIT_SCREEN.ordinal)
        seedBool("rtl", K_RTL, false)
        seedBool("cont", K_CONT, false)
        seedBool("dual", K_DUAL, false)
        // 播种 -1（未设置哨兵）：本书以后读 pageLayout 仍回落到旧 dual 布尔，不会把老的「横向连续」书变成单页
        seedInt("pagelayout", K_PAGE_LAYOUT, -1)
        seedInt("dirmode", K_DIRMODE, 0)
        seedInt("slice", K_SLICE, 0)
        seedBool("crop", K_CROP, false)
        seedInt("superres", K_SUPER_RES, SuperRes.DEFAULT_LEVEL)
        seedInt("gpumingain", K_GPU_MIN_GAIN, (SuperRes.GPU_MIN_GAIN_DEFAULT * 10).toInt())
        seedInt("sharpenpct", K_SHARPEN_PCT, SuperRes.SHARPEN_PCT_DEFAULT)
        seedBool("wide", K_WIDE_SPLIT, true)
        seedBool("autozoomwide", K_AUTO_ZOOM_WIDE, true)
        seedBool("zoomstartedge", K_ZOOM_START_EDGE, true)
        seedInt("tapzone", K_TAP_ZONE, TAP_ZONE_DEFAULT)
        seedInt("dim", K_DIM, 0)
        seedInt("eink", K_EINK, 0)
        seedBool("gray", K_EINK_GRAY, false)
        seedInt("res", K_RES, 1)
        seedBool("dualcover", K_DUAL_COVER, true)
        seedBool("dualswap", K_DUAL_SWAP, false)
    }

    /** R82 / C-14：首次进书自动快照基线开关（默认关；关时行为与旧版完全一致）。 */
    private const val K_BASELINE_ON_OPEN = "reader_baseline_on_open"
    private const val BASELINE_FLAG = "baseline"

    fun baselineOnOpen(c: Context): Boolean = sp(c).getBoolean(K_BASELINE_ON_OPEN, false)
    fun setBaselineOnOpen(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_BASELINE_ON_OPEN, v).apply() }

    /**
     * R82 / C-14：「首次进书即快照基线」播种模型。
     *
     * 在阅读器打开书、[setReaderScope] 切到本书之后调用：
     * - 开关关（默认）→ 什么都不做；
     * - 开关开 → 本书还没有 `baseline` 基线标记且没有休眠的 `bk_*` 值时，把当前全局阅读设置
     *   播种进 `bk_<key>_*` 并自动开启本书覆盖；已有基线 / 已有休眠值（例如用户上次手动关掉了覆盖）
     *   只补标记、不改覆盖状态。之后全局设置再改也不会回溯影响这本书；
     * - 「恢复默认阅读设置」会清掉基线标记与 `bk_*`，下次进书重新按当时全局值快照。
     */
    fun maybeSeedBaseline(c: Context) {
        val s = scope
        val key = s.key ?: return
        val p = sp(c)
        if (!p.getBoolean(K_BASELINE_ON_OPEN, false)) return
        val prefix = "bk_${key}_"
        val flagKey = prefix + BASELINE_FLAG
        if (p.getBoolean(flagKey, false)) return
        val enabledKey = prefix + OVERRIDE_ENABLED
        val alreadyOn = p.getBoolean(enabledKey, false)
        val hasDormant = p.all.keys.any { it.startsWith(prefix) && it != enabledKey && it != flagKey }
        val e = p.edit()
        e.putBoolean(flagKey, true)
        if (!alreadyOn && !hasDormant) {
            seedBookSettings(c, key, e)
            e.putBoolean(enabledKey, true)
            s.on = true
        }
        e.apply()
    }

    private fun getIntSetting(c: Context, globalKey: String, name: String, def: Int): Int {
        val s = scope
        val prefix = s.prefix
        return if (prefix != null && overrideActive(s, c)) {
            sp(c).getInt(prefix + name, sp(c).getInt(globalKey, def))
        } else {
            sp(c).getInt(globalKey, def)
        }
    }

    private fun setIntSetting(c: Context, globalKey: String, name: String, v: Int) {
        val s = scope
        val prefix = s.prefix
        val key = if (prefix != null && overrideActive(s, c)) prefix + name else globalKey
        sp(c).edit().putInt(key, v).apply()
    }

    private fun getBoolSetting(c: Context, globalKey: String, name: String, def: Boolean): Boolean {
        val s = scope
        val prefix = s.prefix
        return if (prefix != null && overrideActive(s, c)) {
            sp(c).getBoolean(prefix + name, sp(c).getBoolean(globalKey, def))
        } else {
            sp(c).getBoolean(globalKey, def)
        }
    }

    private fun setBoolSetting(c: Context, globalKey: String, name: String, v: Boolean) {
        val s = scope
        val prefix = s.prefix
        val key = if (prefix != null && overrideActive(s, c)) prefix + name else globalKey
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

    /**
     * 连续滚动时「页间贴合」：**所有页**都按宽度撑高、页页首尾相接（消除页间黑幕）。
     *
     * 默认 **开** —— 不开时，普通比例的页（4 格漫画约 1.4~1.8）在连续滚动下仍占一整屏，
     * 图片居中后上下露底，页与页之间就是用户看到的"大段黑幕"。
     * 关掉则回到旧行为：长条页无缝、普通页一屏一页。
     */
    fun seamlessScroll(c: Context): Boolean = getBoolSetting(c, K_SEAMLESS, "seamless", true)
    fun setSeamlessScroll(c: Context, v: Boolean) = setBoolSetting(c, K_SEAMLESS, "seamless", v)

    /**
     * 适宽时若画面**纵向溢出**（会裁掉顶部/底部的对话框）是否退为「完整显示」。
     *
     * 默认 **开** —— 用户的要求是"适宽下不手动移动也能看到全部内容"。
     * 关掉则恢复"宽度撑满、上下超出可拖动查看"（见 `ZoomImageView.canPanVertically`）。
     */
    fun fitWidthNoCrop(c: Context): Boolean = getBoolSetting(c, K_FIT_NOCROP, "fitnocrop", true)
    fun setFitWidthNoCrop(c: Context, v: Boolean) = setBoolSetting(c, K_FIT_NOCROP, "fitnocrop", v)

    // ---- 阅读器增强 ----
    /** 音量键翻页：true = 音量键翻页，false = 音量键调音量（默认关，避免误触） */
    fun volKeyPage(c: Context): Boolean = sp(c).getBoolean(K_VOLKEY, false)
    fun setVolKeyPage(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_VOLKEY, v).apply() }

    /**
     * 音量键到章末自动跳上/下一章（仅当「音量键翻页」开启时有效）。
     * 依据用户调研 venera#250：按键不易误触，看完一话再按一下就进下一话最顺手。
     */
    fun volKeyChapter(c: Context): Boolean = sp(c).getBoolean(K_VOLKEY_CHAPTER, false)
    fun setVolKeyChapter(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_VOLKEY_CHAPTER, v).apply() }

    /** 双页模式（横屏/平板并排两页） */
    fun dualPage(c: Context): Boolean = getBoolSetting(c, K_DUAL, "dual", false)
    fun setDualPage(c: Context, v: Boolean) = setBoolSetting(c, K_DUAL, "dual", v)
    /**
     * R77 / C-06 页面布局（[PageLayout.SINGLE] / [PageLayout.DOUBLE] / [PageLayout.AUTO]）：
     * 布局维度与阅读模式正交，走书级覆盖（同 [dualPage]）。
     * 旧版没有该键 → 按旧 `dual` 布尔迁移（旧「横向连续」= 双页开），不丢老用户的设置。
     */
    fun pageLayout(c: Context): Int {
        val v = getIntSetting(c, K_PAGE_LAYOUT, "pagelayout", -1)
        if (v >= 0) return PageLayout.sanitize(v)
        return if (dualPage(c)) PageLayout.DOUBLE else PageLayout.SINGLE
    }

    fun setPageLayout(c: Context, v: Int) = setIntSetting(c, K_PAGE_LAYOUT, "pagelayout", PageLayout.sanitize(v))

    /** 左缘上下滑调亮度是否启用 */
    fun slideBrightness(c: Context): Boolean = sp(c).getBoolean(K_SLIDE_BRIGHT, true)
    fun setSlideBrightness(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_SLIDE_BRIGHT, v).apply() }

    /**
     * 手动亮度覆盖：[ReaderBrightness.FOLLOW_SYSTEM] = 跟随系统；0..100 = 覆盖亮度百分比。
     * 阅读器在离开前台时落一次；从未覆盖过时保持跟随系统，不写有效亮度。
     */
    fun readerBrightnessOverride(c: Context): Int =
        getIntSetting(c, K_BRIGHTNESS_OVERRIDE, "bright", ReaderBrightness.FOLLOW_SYSTEM)

    fun setReaderBrightnessOverride(c: Context, v: Int) {
        if (ReaderBrightness.followSystem(v)) {
            // 跟随系统：清掉覆盖值，避免残留一个 0 被当成有效亮度
            val s = scope
            val prefix = s.prefix
            val key = if (prefix != null && overrideActive(s, c)) prefix + "bright" else K_BRIGHTNESS_OVERRIDE
            sp(c).edit().remove(key).apply()
        } else {
            setIntSetting(c, K_BRIGHTNESS_OVERRIDE, "bright", v.coerceIn(0, 100))
        }
    }

    /** 阅读时保持屏幕常亮。 */
    fun keepScreenOn(c: Context): Boolean = sp(c).getBoolean(K_KEEP_SCREEN, true)
    fun setKeepScreenOn(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_KEEP_SCREEN, v).apply() }

    /**
     * 自动备份开关。默认**开**：
     * 每天往内部目录写一份整库备份（几百 KB，零权限、零网络、零用户打扰），
     * 是"误恢复/误清数据"时的安全网 —— 这种兜底功能默认关等于没有。
     */
    fun autoBackupOn(c: Context): Boolean = sp(c).getBoolean(K_AUTO_BACKUP, true)
    fun setAutoBackupOn(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_AUTO_BACKUP, v).apply() }

    /** 上次自动备份成功的时间戳；0 = 从来没有过（设置页据此显示"上次：x 前"）。 */
    fun lastAutoBackupAt(c: Context): Long = sp(c).getLong(K_LAST_AUTO_BACKUP, 0L)
    fun setLastAutoBackupAt(c: Context, ts: Long) { sp(c).edit().putLong(K_LAST_AUTO_BACKUP, ts).apply() }

    /**
     * C1：整本离线预增强（充电时把书库里的书提前增强好落盘）。
     *
     * 默认**关**：它会占可观磁盘（按页存 JPEG）与后台算力，属于"高级优化"，
     * 不该新装即悄悄打开（同 [autoBackupOn] 相反的理由——那个几乎零成本）。
     */
    fun offlineEnhanceOn(c: Context): Boolean = sp(c).getBoolean(K_OFFLINE_ENHANCE, false)
    fun setOfflineEnhanceOn(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_OFFLINE_ENHANCE, v).apply() }

    /**
     * 批量翻译队列在**充电时自动续跑**。
     *
     * 默认**关**：翻译会调云端 OCR / LLM、耗电也耗流量，不能像备份那样默认打开。
     * 开了之后 WorkManager 只在充电窗口触发队列执行器；用户手动点「开始」仍然立即跑，
     * 不受这个开关影响（见 `TranslateNightWorker` 的类注释）。
     */
    fun translateNightOn(c: Context): Boolean = sp(c).getBoolean(K_TRANSLATE_NIGHT, false)
    fun setTranslateNightOn(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_TRANSLATE_NIGHT, v).apply() }

    /**
     * 连续滚动时「长条两侧留白」：dp 值。
     * 0 = 不留（默认，保持既有行为）；8/16/24 = 左右各留这么多。
     * 依据：条漫撑满宽度时两侧贴边，长时间阅读/单手捏持都累，
     * 一点留白明显舒服。只对连续滚动生效（翻页模式一页一屏，没有"长条"）。
     */
    fun longStripPadDp(c: Context): Int = sp(c).getInt(K_LONGSTRIP_PAD, 0)
    fun setLongStripPadDp(c: Context, v: Int) { sp(c).edit().putInt(K_LONGSTRIP_PAD, v.coerceIn(0, 48)).apply() }

    /**
     * 阅读方向：0=系统默认（不强制）1=左→右 2=右→左。
     * 比单独的 rtl 布尔更贴近设置面板里那种三选一的方向项。
     */
    fun dirMode(c: Context): Int = getIntSetting(c, K_DIRMODE, "dirmode", 0)
    fun setDirMode(c: Context, v: Int) = setIntSetting(c, K_DIRMODE, "dirmode", v)

    /**
     * 切割长图（纵切）：把「一张超长图」按 N 份切开分屏显示。
     * 0 = 不切割（默认）；>0 = 切成该份数。
     */
    fun sliceCount(c: Context): Int = getIntSetting(c, K_SLICE, "slice", 0)
    fun setSliceCount(c: Context, v: Int) = setIntSetting(c, K_SLICE, "slice", v)

    /**
     * 预加载页数（0 = 关）。
     *
     * ⚠ 当前版本阅读器**未消费**该档位：邻页预取跨度由宿主按系统 lowRam 信号经
     * [DecodeSizing.prefetchSpan] 给定（低内存 1 / 普通 2），[ReaderActivity] /
     * [PageLoader] / [PageAdapter] 都不读取本键。设置页入口已下线；这里的 getter/setter
     * 与备份白名单键 `reader_preload_pages` 仅为兼容旧版本已存值与备份恢复而保留，
     * 新代码不要再读取。
     */
    fun preloadPages(c: Context): Int = sp(c).getInt(K_PRELOAD, 1)
    fun setPreloadPages(c: Context, v: Int) { sp(c).edit().putInt(K_PRELOAD, v).apply() }

    /**
     * R70 / C-13：图片加载 —— 失败后的重试次数（额外重试，不含首次）。
     *
     * 默认 [DEFAULT_IMAGE_RETRIES]（2 → 首发 1 次 + 重试 2 次 = 3 次尝试，与旧 MAX_ATTEMPTS 一致）。
     * 写入后由 [SourceEngine.applyImageTuning] 同步进 `RetryPolicy` 并重建 HTTP 客户端；
     * 只影响图片档（在线源取图 / 下载），不改搜索 / 目录 / 订阅页面的请求策略。
     */
    fun imageRetries(c: Context): Int =
        sp(c).getInt(K_IMG_RETRIES, DEFAULT_IMAGE_RETRIES).coerceIn(0, MAX_IMAGE_RETRIES)

    fun setImageRetries(c: Context, v: Int) {
        sp(c).edit().putInt(K_IMG_RETRIES, v.coerceIn(0, MAX_IMAGE_RETRIES)).apply()
    }

    /**
     * R70 / C-13：图片加载 —— 请求超时基准秒数。
     *
     * 默认 [DEFAULT_IMAGE_TIMEOUT_SEC]（15 → 连接 15s / 读取 30s / 整通 60s，与旧口径逐项一致）。
     * 超出 `[MIN_IMAGE_TIMEOUT_SEC], [MAX_IMAGE_TIMEOUT_SEC]` 一律夹取。
     */
    fun imageTimeoutSec(c: Context): Int = sp(c).getInt(K_IMG_TIMEOUT, DEFAULT_IMAGE_TIMEOUT_SEC)
        .coerceIn(MIN_IMAGE_TIMEOUT_SEC, MAX_IMAGE_TIMEOUT_SEC)

    fun setImageTimeoutSec(c: Context, v: Int) {
        sp(c).edit().putInt(K_IMG_TIMEOUT, v.coerceIn(MIN_IMAGE_TIMEOUT_SEC, MAX_IMAGE_TIMEOUT_SEC)).apply()
    }

    /** R70 / C-13 默认值 / 边界（供 `RetryPolicy` 与设置页共用口径）。 */
    const val DEFAULT_IMAGE_RETRIES: Int = 2
    const val MAX_IMAGE_RETRIES: Int = 4
    const val DEFAULT_IMAGE_TIMEOUT_SEC: Int = 15
    const val MIN_IMAGE_TIMEOUT_SEC: Int = 5
    const val MAX_IMAGE_TIMEOUT_SEC: Int = 60

    /** 自动裁边：裁掉扫描件四周的白边/黑边（默认关，避免误裁彩页）。 */
    fun cropBorders(c: Context): Boolean = getBoolSetting(c, K_CROP, "crop", false)
    fun setCropBorders(c: Context, v: Boolean) = setBoolSetting(c, K_CROP, "crop", v)

    /**
     * 画质增强（超分）档位，见 [SuperRes]。
     * 默认**锐化**（从「关」改，A2）：锐化门槛 0.95 几乎总触发、开销低，
     * "开了没感觉"的反馈才会消失。真正耗电的 AI 档仍要用户自己选。
     */
    fun superResLevel(c: Context): Int =
        getIntSetting(c, K_SUPER_RES, "superres", SuperRes.DEFAULT_LEVEL)

    fun setSuperResLevel(c: Context, v: Int) = setIntSetting(c, K_SUPER_RES, "superres", v)

    /**
     * R53 / C-05：锐化强度（0~100%，5% 步进）。
     *
     * 与档位（[superResLevel]，键 `reader_super_res`）**分键持久化**：档位决定走哪种算法
     * （锐化 / 增强 / AI），强度只缩放锐化 USM 系数（见 [SuperRes.sharpenStrength]）。
     * 走书级覆盖层（`sharpenpct`）——同一本书的扫描清晰度是固定的；默认 100%（= 历史行为）。
     */
    fun sharpenPct(c: Context): Int =
        SuperRes.normalizeSharpenPct(getIntSetting(c, K_SHARPEN_PCT, "sharpenpct", SuperRes.SHARPEN_PCT_DEFAULT))

    fun setSharpenPct(c: Context, v: Int) =
        setIntSetting(c, K_SHARPEN_PCT, "sharpenpct", SuperRes.normalizeSharpenPct(v))

    /**
     * 「离线预增强」用哪个后端：`cpu` = 锐化/放大，`color` = AI 上色。
     *
     * 这里是**唯一来源**：离线任务写、阅读端读都走 [EnhanceBackends.currentId] → 本值。
     * 存为空字符串表示"没选过"，由 [EnhanceBackends.choose] 兜底到 `cpu`
     * （老用户升级不该因为多了个选项就换后端）。
     */
    fun enhanceBackend(c: Context): String? =
        sp(c).getString(K_ENHANCE_BACKEND, null)?.takeIf { it.isNotEmpty() }

    fun setEnhanceBackend(c: Context, id: String?) =
        sp(c).edit().putString(K_ENHANCE_BACKEND, id.orEmpty()).apply()

    /**
     * 「服务端上色」的 PC 地址，例如 `http://192.168.1.8:8765`（见 [ServerColorizeBackend]）。
     *
     * 为什么是地址而不是开关：同一个后端可能部署在多台机器/多个端口上（家里 PC、公司 PC、
     * 临时换了端口），写死一个默认值只会在换机时表现为"功能坏了"。空串 = 没配置 = 后端不可用，
     * 这比"配置了但连不上"要好判断得多。
     *
     * 地址必须是**局域网内网 IP 或域名**：`CleartextPolicy` 已放行私网明文 HTTP，
     * 公网明文会被系统拦掉（这是对的，别为它开后门）。
     */
    fun serverColorizeUrl(c: Context): String =
        sp(c).getString(K_SERVER_COLORIZE_URL, "").orEmpty().trim()

    fun setServerColorizeUrl(c: Context, url: String?) =
        sp(c).edit().putString(K_SERVER_COLORIZE_URL, url.orEmpty().trim()).apply()

    /**
     * 服务端上色的质量档（[ServerColorizeBackend.Quality] 的 ordinal）。
     *
     * 默认 **2 = 「高（推荐）」= 576 单 seed**：真值实测 ΔE 14.8，比旧生产（512，16.2）
     * 好 9%、只慢 14%，且 8 GB 显存不溢出（640 会掉进共享内存，68 秒/页）。
     *
     * 存的是裸 Int，取用**必须**走 `Quality.of`（越界钳制）——这里是底层，不引用后端类型，
     * 所以默认值写死数字，两边一致性由 `ServerColorizeBackendTest.qualityDefaultsStayInSync` 钉住。
     */
    fun serverColorizeQuality(c: Context): Int = sp(c).getInt(K_SERVER_QUALITY, 2)

    fun setServerColorizeQuality(c: Context, q: Int) =
        sp(c).edit().putInt(K_SERVER_QUALITY, q).apply()

    /**
     * 彩云小译 API Token（生肉翻译的在线译文来源，见 [PageTranslator]）。
     *
     * 默认 = 彩云官方公开的**测试 Token**，不保证长期可用；用户可在设置里换成自己在
     * https://platform.caiyunapp.com 申请的 Token（新用户免费 100 万字/月）。
     * 存空串时按默认 Token 处理（彩云挂了还有 Google gtx 兜底，见 [PageTranslator]）。
     */
    fun caiyunToken(c: Context): String = SecretStore.readAndMigrate(
        K_CAIYUN_TOKEN,
        get = { k: String -> sp(c).getString(k, "") },
        put = { k: String, v: String -> sp(c).edit().putString(k, v).apply() },
    ).ifEmpty { PageTranslator.PUBLIC_TOKEN }

    fun setCaiyunToken(c: Context, v: String?) {
        val t = v?.trim().orEmpty()
        sp(c).edit().putString(K_CAIYUN_TOKEN, if (t.isEmpty()) "" else SecretStore.encrypt(t)).apply()
    }

    // ---- 云端 LLM 翻译通道 ----
    //
    // 与彩云/Google 那两级「通用机翻」不同：这一级走 OpenAI 兼容的 chat/completions，
    // prompt / 术语表 / 掩码 / 跨页上下文 / 质量闸门**全套沿用本地 LLM 那套**
    // 。本地模型仍是第一优先，云通道只接管。

    /**
     * 总开关，**默认关**。
     *
     * ★ 为什么开关和 url 分开：只填了 URL 但没开开关时必须**不生效**，
     * 否则用户填一半配置就开始把日文原文发到第三方了。
     */
    /** 公开版默认关：只填 URL 不开开关不生效；填好 Profile + Key 后手动打开。 */
    fun cloudLlmOn(c: Context): Boolean = sp(c).getBoolean(K_CLOUD_LLM_ON, false)

    fun setCloudLlmOn(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_CLOUD_LLM_ON, v).apply()

    /** 用户可选：翻译优先走云端大模型（true = 云端 LLM → 本地 LLM → 彩云 → Google）；公开版默认 false（本地优先）。 */
    fun translateCloudFirst(c: Context): Boolean = sp(c).getBoolean(K_TRANSLATE_CLOUD_FIRST, false)

    fun setTranslateCloudFirst(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_TRANSLATE_CLOUD_FIRST, v).apply()

    /**
     * **多套配置 + 一键切换**。
     *
     * 原来的设计是「URL / Key / 模型」三个独立字段，换端点（家里 Sakura ↔ 出门 DeepSeek）
     * 就得把三个字段全改一遍；漏改一个就静默降级到彩云，用户根本不知道是自己填错。
     * 现在改成一份「配置列表」，每条自带 URL/Key/模型，切换只是换下标。
     *
     * 存法：JSON 数组 + activeIndex。旧的三字段保留，作为**首次迁移来源**。
     */
    data class CloudProfile(
        val name: String,
        val url: String,
        val key: String,
        val model: String,
    )

    fun cloudProfiles(c: Context): List<CloudProfile> {
        val raw = sp(c).getString(K_CLOUD_PROFILES, "").orEmpty()
        if (raw.isNotEmpty()) {
            runCatching {
                val arr = org.json.JSONArray(raw)
                val out = ArrayList<CloudProfile>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out += CloudProfile(
                        name = o.optString("name", ""),
                        url = o.optString("url", ""),
                        key = o.optString("key", ""),
                        model = o.optString("model", ""),
                    )
                }
                if (out.isNotEmpty()) return out
            }
        }
        // 迁移：把旧三字段包成一条（只在还没写过列表时发生一次）
        val legacyUrl = sp(c).getString(K_CLOUD_LLM_URL, "").orEmpty().trim()
        if (legacyUrl.isEmpty()) return emptyList()
        return listOf(
            CloudProfile(
                name = "默认",
                url = legacyUrl,
                key = sp(c).getString(K_CLOUD_LLM_KEY, "").orEmpty().trim(),
                model = sp(c).getString(K_CLOUD_LLM_MODEL, "").orEmpty().trim(),
            )
        )
    }

    fun setCloudProfiles(c: Context, list: List<CloudProfile>) {
        val arr = org.json.JSONArray()
        for (p in list) {
            arr.put(org.json.JSONObject().apply {
                put("name", p.name); put("url", p.url)
                put("key", p.key); put("model", p.model)
            })
        }
        sp(c).edit().putString(K_CLOUD_PROFILES, arr.toString()).apply()
    }

    /** 当前选中的配置下标；没有配置返回 -1。 */
    fun cloudProfileIndex(c: Context): Int {
        val n = cloudProfiles(c).size
        if (n == 0) return -1
        return sp(c).getInt(K_CLOUD_PROFILE_INDEX, 0).coerceIn(0, n - 1)
    }

    fun setCloudProfileIndex(c: Context, i: Int) =
        sp(c).edit().putInt(K_CLOUD_PROFILE_INDEX, i).apply()

    fun activeCloudProfile(c: Context): CloudProfile? =
        cloudProfiles(c).getOrNull(cloudProfileIndex(c))

    /** OpenAI 兼容端点，如 `https://api.example.com/v1/chat/completions`；空 = 未配置。 */
    fun cloudLlmUrl(c: Context): String =
        activeCloudProfile(c)?.url?.trim().orEmpty()
            .ifEmpty { sp(c).getString(K_CLOUD_LLM_URL, "").orEmpty().trim() }

    fun setCloudLlmUrl(c: Context, v: String?) =
        sp(c).edit().putString(K_CLOUD_LLM_URL, v?.trim().orEmpty()).apply()

    /** API Key；空 = 请求不带 Authorization 头（自建端点常见）。 */
    fun cloudLlmKey(c: Context): String =
        activeCloudProfile(c)?.key?.trim().orEmpty()
            .ifEmpty { sp(c).getString(K_CLOUD_LLM_KEY, "").orEmpty().trim() }

    fun setCloudLlmKey(c: Context, v: String?) =
        sp(c).edit().putString(K_CLOUD_LLM_KEY, v?.trim().orEmpty()).apply()

    /** 模型名；空 = 用默认 `sakura`。 */
    fun cloudLlmModel(c: Context): String =
        sp(c).getString(K_CLOUD_LLM_MODEL, "").orEmpty().trim().ifEmpty { DEFAULT_CLOUD_LLM_MODEL }

    fun setCloudLlmModel(c: Context, v: String?) =
        sp(c).edit().putString(K_CLOUD_LLM_MODEL, v?.trim().orEmpty()).apply()

    /** 云通道是否**真的**可用：开关打开 + 端点非空（key 允许为空）。 */
    fun cloudLlmReady(c: Context): Boolean = cloudLlmOn(c) && cloudLlmUrl(c).isNotEmpty()

    /**
     * 用户自定义翻译风格（追加到 system prompt 末尾的一句要求）。
     *
     * ★ 为什么不是"让用户输入完整 system prompt"：
     * `LlmPrompt` 的措辞是反复踩坑调出来的（删掉"要求："或改开放结尾 →
     * 1.5B 模型复述整段 system prompt，18→86 token，整页降级）。
     * 开放完整 prompt 等于把用户直接扔进这个雷区。这里只开放**风格后缀**：
     * 三条硬规则和结构标记全部锁死，用户只能追加一句如"用敬语""更口语"。
     * 换行会被清洗（见 LlmPrompt.sanitizeStyleSuffix），防止注入伪段落。
     */
    fun llmStyleSuffix(c: Context): String =
        sp(c).getString(K_LLM_STYLE_SUFFIX, "").orEmpty().trim()

    fun setLlmStyleSuffix(c: Context, v: String?) =
        sp(c).edit().putString(K_LLM_STYLE_SUFFIX, v?.trim().orEmpty()).apply()

    /**
     * 云端 **OCR** 服务地址（PC 上的 comic-text-detector + manga-ocr），空 = 只用本机 ML Kit。
     *
     * 为什么不从翻译端点推导：两者常常**不同端口**（本机实测：翻译 Ollama 11434、
     * 识别服务 8770），推导出来的地址必然错。留空即行为与改造前完全一致。
     */
    fun cloudOcrUrl(c: Context): String =
        sp(c).getString(K_CLOUD_OCR_URL, "").orEmpty().trim()

    fun setCloudOcrUrl(c: Context, v: String?) =
        sp(c).edit().putString(K_CLOUD_OCR_URL, v?.trim().orEmpty()).apply()

    // OCR 端点改成**三级**（在家 / 短暂外出 / 保底）。
    //
    // 单值满足不了真实使用：
    // ① 在家走局域网最快（实测 1.3 秒/页）
    // ② 短暂外出时电脑还开着，但手机不在同一网络 → 只能走 VPS 反向隧道（约 6 秒/页）
    // ③ 长期在外且电脑关机 → 两个都连不上，硬中止会让队列一页都跑不了
    //
    // 所以拆成两个地址 + 一个回退开关：
    // LAN 短超时先试 → WAN 长超时再试 → 都失败时按开关决定用 ML Kit 还是中止
    fun cloudOcrUrlLan(c: Context): String =
        sp(c).getString(K_CLOUD_OCR_LAN, "").orEmpty().trim()

    fun setCloudOcrUrlLan(c: Context, v: String?) =
        sp(c).edit().putString(K_CLOUD_OCR_LAN, v?.trim().orEmpty()).apply()

    fun cloudOcrUrlWan(c: Context): String =
        sp(c).getString(K_CLOUD_OCR_WAN, "").orEmpty().trim()

    fun setCloudOcrUrlWan(c: Context, v: String?) =
        sp(c).edit().putString(K_CLOUD_OCR_WAN, v?.trim().orEmpty()).apply()

    /** 两个地址都连不上时是否允许回退本机 ML Kit（默认开：批量任务不至于一页不跑）。 */
    fun cloudOcrFallbackLocal(c: Context): Boolean =
        sp(c).getBoolean(K_CLOUD_OCR_FALLBACK, true)

    fun setCloudOcrFallbackLocal(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_CLOUD_OCR_FALLBACK, v).apply()

    /**
     * 云端 OCR **手动总开关**（默认关，与旧个人线 cloudOcrManualOn 对齐）。
     * 配了地址不等于自动上传：必须显式打开，未开时一律走本机 ML Kit。
     */
    fun cloudOcrManualOn(c: Context): Boolean =
        sp(c).getBoolean(K_CLOUD_OCR_MANUAL_ON, false)

    fun setCloudOcrManualOn(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_CLOUD_OCR_MANUAL_ON, v).apply()

    /** 按优先级返回可试的 OCR 端点（LAN → WAN；两个新字段都空时用旧的单值）。 */
    fun cloudOcrEndpoints(c: Context): List<String> {
        // 总开关默认关：没手动打开前不上传整页（隐私/流量保护）。
        if (!cloudOcrManualOn(c)) return emptyList()
        val out = ArrayList<String>(2)
        val lan = cloudOcrUrlLan(c)
        val wan = cloudOcrUrlWan(c)
        if (lan.isNotEmpty()) out += lan
        if (wan.isNotEmpty()) out += wan
        if (out.isEmpty()) {
            val old = cloudOcrUrl(c)
            if (old.isNotEmpty()) out += old
        }
        return out
    }

    /**
     * 本地翻译模型 id（空 = 不启用本地 LLM，翻译全走在线）。
     * 选中 ≠ 可用：还要模型文件下载完整（LlmModelManager.isDownloaded）
     * 且加载成功（LlamaCppTranslator.isReady），否则自动走在线降级。
     */
    fun llmModelId(c: Context): String =
        sp(c).getString(K_LLM_MODEL, "").orEmpty()

    fun setLlmModelId(c: Context, id: String?) =
        sp(c).edit().putString(K_LLM_MODEL, id.orEmpty()).apply()

    /**
     * 术语表 A/B 度量：临时停用内置术语表，用于同页对比、量化收益。
     * 默认**关**（正常翻译用内置表）。开启后翻译按「无术语表」进行，
     * 且缓存前缀独立（见 [MangaOcr.translateBatch] 的 ver=-1），两套译文互不命中。
     */
    fun glossaryAbOff(c: Context): Boolean = sp(c).getBoolean(K_GLOSSARY_AB_OFF, false)
    fun setGlossaryAbOff(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_GLOSSARY_AB_OFF, v).apply() }

    /**
     * 翻译诊断开关（默认**关**）。
     *
     * 收进来的是排查期加的三类观测：OCR 二次测量、逐块/逐页 JSONL 转储、
     * 耗时覆盖写。它们当初定位过问题，但**每一页都跑**的代价是实打实的：
     * 二次测量会对第一遍几乎没认到字的页再跑一遍 ML Kit 并放大临时位图，
     * 转储每页一次序列化 + 同步写盘。这些数据不参与翻译/渲染的任何决策，
     * 关掉之后功能一点不少；需要复盘时再打开即可。
     */
    fun translateDiag(c: Context): Boolean = sp(c).getBoolean(K_TRANSLATE_DIAG, false)
    fun setTranslateDiag(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_TRANSLATE_DIAG, v).apply()
    }

    /** 跨源搜索并发度：1..12，默认 6（实测较稳；越大越快、越易被源站限流）。 */
    fun searchConcurrency(c: Context): Int = sp(c).getInt(K_SEARCH_CONCURRENCY, 6).coerceIn(1, 12)
    fun setSearchConcurrency(c: Context, n: Int) {
        sp(c).edit().putInt(K_SEARCH_CONCURRENCY, n.coerceIn(1, 12)).apply()
    }

    /** 元数据刮削节流并发（B-07）：1..4，默认 2（同时最多几个元数据/封面请求）。 */
    fun metaThrottleConcurrency(c: Context): Int =
        MetaThrottle.sanitizeConcurrency(sp(c).getInt(K_META_THROTTLE_CONCURRENCY, MetaThrottle.DEFAULT_CONCURRENCY))

    fun setMetaThrottleConcurrency(c: Context, n: Int) {
        sp(c).edit().putInt(K_META_THROTTLE_CONCURRENCY, MetaThrottle.sanitizeConcurrency(n)).apply()
        Scraper.configureThrottle(metaThrottleConcurrency(c), metaThrottleIntervalMs(c))
    }

    /** 元数据相邻请求最小间隔（毫秒，B-07）：0..5000，默认 600；0 = 不限。 */
    fun metaThrottleIntervalMs(c: Context): Long =
        MetaThrottle.sanitizeIntervalMs(sp(c).getLong(K_META_THROTTLE_INTERVAL_MS, MetaThrottle.DEFAULT_INTERVAL_MS))

    fun setMetaThrottleIntervalMs(c: Context, ms: Long) {
        sp(c).edit().putLong(K_META_THROTTLE_INTERVAL_MS, MetaThrottle.sanitizeIntervalMs(ms)).apply()
        Scraper.configureThrottle(metaThrottleConcurrency(c), metaThrottleIntervalMs(c))
    }

    /** 跨页上下文：把上一页末两句「原文→译文」喂给本地模型；默认关。 */
    fun crossPageContext(c: Context): Boolean = sp(c).getBoolean(K_CROSS_PAGE_CONTEXT, false)
    fun setCrossPageContext(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_CROSS_PAGE_CONTEXT, v).apply()
    }

    // 详情页展示项（默认全显，保持旧行为）
    const val DETAIL_AUTHOR = 0
    const val DETAIL_KIND = 1
    const val DETAIL_LAST = 2
    const val DETAIL_UPDATE = 3
    const val DETAIL_SOURCE = 4

    fun detailFieldVisible(c: Context, field: Int): Boolean =
        sp(c).getBoolean("detail_show_$field", true)

    fun setDetailFieldVisible(c: Context, field: Int, v: Boolean) {
        sp(c).edit().putBoolean("detail_show_$field", v).apply()
    }

    /**
     * AI 超分档的触发倍率阈值（A4，0.10 步进存整数：12 = 1.2）。
     *
     * 为什么可调：固定 1.5 时，"中度放大"（0.9~1.35）的页面永远走不到 AI 档
     * （实测"开了没感觉"的主因）。默认 1.2，范围 1.0~1.5。
     */
    fun gpuMinGainTenths(c: Context): Int = getIntSetting(
        c, K_GPU_MIN_GAIN, "gpumingain", (SuperRes.GPU_MIN_GAIN_DEFAULT * 10).toInt()
    )

    fun setGpuMinGainTenths(c: Context, v: Int) {
        val tenths = v.coerceIn(
            (SuperRes.GPU_MIN_GAIN_MIN * 10).toInt(),
            (SuperRes.GPU_MIN_GAIN_MAX * 10).toInt()
        )
        setIntSetting(c, K_GPU_MIN_GAIN, "gpumingain", tenths)
    }

    /** 触发阈值的浮点形式（喂给 SuperRes / ZoomImageView）。 */
    fun gpuMinGain(c: Context): Float = gpuMinGainTenths(c) / 10f

    // ---- 点击翻页区 ----
    const val TAP_ZONE_DEFAULT = 0
    const val TAP_ZONE_L = 1
    const val TAP_ZONE_KINDLE = 2
    const val TAP_ZONE_EDGE = 3
    const val TAP_ZONE_HALF = 4
    const val TAP_ZONE_OFF = 5

    /**
     * 上下半区（用户体验轮）：**与阅读方向无关**的竖切方案——
     * 上半屏=上一页、下半屏=下一页（拇指够得着），中间窄带唤出工具栏。
     * 给「左手勾不到右半区」的用户一个不用进设置反转的选项。
     */
    const val TAP_ZONE_VHALF = 6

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
     * 双页时交换左右（缺项）：扫描顺序与阅读方向相反时，
     * 把每个配对内的两页对调。只影响画面摆放，进度/书签仍按槽位记账（见 [DualPair]）。
     * 按书覆盖（`dualswap`）——同一本书的扫描顺序是固定的。
     */
    fun dualSwap(c: Context): Boolean = getBoolSetting(c, K_DUAL_SWAP, "dualswap", false)
    fun setDualSwap(c: Context, v: Boolean) = setBoolSetting(c, K_DUAL_SWAP, "dualswap", v)

    // ---- R52 / C-01：按章双页配对边界（书 key → 章 key → 0-based 重新起点列表） ----
    // 不是开关而是每本书每章的"数据"（像书签 / 阅读进度校验一样按书隔离），用单一全局键存
    // JSON，不进书级覆盖层 bk_* 播种表，也不随 resetReadingSettings 清掉（用户配一次很费劲）。
    /**
     * 这本书全部章的配对重新起点（章 key → 已去重升序的 0-based 起点）。
     * 读坏数据 / 无数据返回空表。
     */
    fun pairingRestartsForBook(c: Context, bookKey: String): Map<String, List<Int>> =
        DualPair.decodeRestartStore(sp(c).getString(K_PAIRING_RESTARTS, null))[bookKey].orEmpty()

    /** 某一章的双页配对重新起点（0-based 有序去重）；未配置返回空表（走默认配对）。 */
    fun pairingRestartsForChapter(c: Context, bookKey: String, chapterKey: String): List<Int> =
        pairingRestartsForBook(c, bookKey)[chapterKey].orEmpty()

    /**
     * 给某章新增一个重新配对起点（0-based），按 [pageCount] / [coverAlone] 规范化后落盘，
     * 返回该章规范化后的完整起点列表；非法 / 无意义起点不会落盘（返回原列表）。
     */
    fun addPairingRestart(
        c: Context,
        bookKey: String,
        chapterKey: String,
        startIndex: Int,
        pageCount: Int,
        coverAlone: Boolean,
    ): List<Int> {
        val all = DualPair.decodeRestartStore(sp(c).getString(K_PAIRING_RESTARTS, null))
        val before = all[bookKey]?.get(chapterKey).orEmpty()
        val after = DualPair.addRestart(before, startIndex, pageCount, coverAlone)
        saveChapterPairingRestarts(c, all, bookKey, chapterKey, after)
        return after
    }

    /** 移除某章的一个重新配对起点，返回移除后该章的起点列表。 */
    fun removePairingRestart(c: Context, bookKey: String, chapterKey: String, startIndex: Int): List<Int> {
        val all = DualPair.decodeRestartStore(sp(c).getString(K_PAIRING_RESTARTS, null))
        val before = all[bookKey]?.get(chapterKey).orEmpty()
        val after = DualPair.removeRestart(before, startIndex)
        saveChapterPairingRestarts(c, all, bookKey, chapterKey, after)
        return after
    }

    /** 恢复某章默认配对：清掉该章全部起点，返回空表。 */
    fun clearPairingRestarts(c: Context, bookKey: String, chapterKey: String): List<Int> {
        val all = DualPair.decodeRestartStore(sp(c).getString(K_PAIRING_RESTARTS, null))
        saveChapterPairingRestarts(c, all, bookKey, chapterKey, emptyList())
        return emptyList()
    }

    private fun saveChapterPairingRestarts(
        c: Context,
        all: Map<String, Map<String, List<Int>>>,
        bookKey: String,
        chapterKey: String,
        chapterList: List<Int>,
    ) {
        val next = LinkedHashMap<String, Map<String, List<Int>>>()
        for ((bk, byCh) in all) next[bk] = LinkedHashMap(byCh)
        val byCh = LinkedHashMap(next[bookKey].orEmpty())
        if (chapterList.isEmpty()) byCh.remove(chapterKey) else byCh[chapterKey] = chapterList
        if (byCh.isEmpty()) next.remove(bookKey) else next[bookKey] = byCh
        sp(c).edit().putString(K_PAIRING_RESTARTS, DualPair.encodeRestartStore(next)).apply()
    }

    /**
     * 墨水屏单色：页面渲染成灰度。
     *
     * 依据用户调研（阅读器社区对单色主题的反馈）：
     * 黑白电纸书上灰度能减少「彩色抖动成噪点」的观感，也让残影更不明显。
     */
    fun einkGray(c: Context): Boolean = getBoolSetting(c, K_EINK_GRAY, "gray", false)
    fun setEinkGray(c: Context, v: Boolean) = setBoolSetting(c, K_EINK_GRAY, "gray", v)

    /** 宽页拆分：宽高比 ≥1.25 的页面（双页扫描图）自动横拆成左右两屏。 */
    fun wideSplit(c: Context): Boolean = getBoolSetting(c, K_WIDE_SPLIT, "wide", true)
    fun setWideSplit(c: Context, v: Boolean) = setBoolSetting(c, K_WIDE_SPLIT, "wide", v)

    /**
     * 宽图自动放大：宽页在整页适配下放大到高度撑满，横向拖动看两半。
     * 默认**开**——不开时双页扫描图缩成屏幕中间一条，字看不清（见 [WideZoom]）。
     * 只对翻页模式生效；已启用宽页拆分时以拆分为准。
     */
    fun autoZoomWide(c: Context): Boolean = getBoolSetting(c, K_AUTO_ZOOM_WIDE, "autozoomwide", true)
    fun setAutoZoomWide(c: Context, v: Boolean) = setBoolSetting(c, K_AUTO_ZOOM_WIDE, "autozoomwide", v)

    /**
     * 缩放起始位置对齐阅读起点：溢出时从"该读的那一边"开始而不是居中。
     * 默认**开**——居中必然停在双页接缝上，每次都要多拖一次。
     */
    fun zoomStartEdge(c: Context): Boolean = getBoolSetting(c, K_ZOOM_START_EDGE, "zoomstartedge", true)
    fun setZoomStartEdge(c: Context, v: Boolean) = setBoolSetting(c, K_ZOOM_START_EDGE, "zoomstartedge", v)

    /**
     * R76 / C-11 翻页保持缩放：放大后翻到下一页仍保持倍率与大致焦点（见 [ZoomKeep]）。
     * 默认**关**——默认每页回适配视图（老行为），需要的用户自己开。
     */
    fun keepZoomOnPaging(c: Context): Boolean = sp(c).getBoolean(K_KEEP_ZOOM_PAGE, false)
    fun setKeepZoomOnPaging(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_KEEP_ZOOM_PAGE, v).apply() }

    /** R87：双击缩放倍率百分数（150/200/250/300，默认 250 与旧版 2.5× 一致）。 */
    fun doubleTapZoomPct(c: Context): Int = ZoomTaps.normalizePct(sp(c).getInt(K_DOUBLE_TAP_ZOOM, ZoomTaps.DEFAULT_PCT))
    fun setDoubleTapZoomPct(c: Context, v: Int) { sp(c).edit().putInt(K_DOUBLE_TAP_ZOOM, ZoomTaps.normalizePct(v)).apply() }
    fun doubleTapZoom(c: Context): Float = ZoomTaps.factor(doubleTapZoomPct(c))

    /** R90：左右翻页淡入+轻微位移过渡（默认关，关时保持默认滑动）。 */
    fun readerPageFade(c: Context): Boolean = sp(c).getBoolean(K_READER_PAGE_FADE, false)
    fun setReaderPageFade(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_READER_PAGE_FADE, v).apply() }
    /** R91：页码是否追加百分比（默认关，全局键，不进书级播种）。 */
    fun readerPagePercent(c: Context): Boolean = sp(c).getBoolean(K_READER_PAGE_PERCENT, false)
    fun setReaderPagePercent(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_READER_PAGE_PERCENT, v).apply() }
    /** R92：翻页时是否轻震一下（默认关，全局键，不进书级播种）。 */
    fun readerPageHaptic(c: Context): Boolean = sp(c).getBoolean(K_READER_PAGE_HAPTIC, false)
    fun setReaderPageHaptic(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_READER_PAGE_HAPTIC, v).apply() }

    /** 自动滚动档位（0=关闭，1~5 由慢到快） */
    fun autoScrollLevel(c: Context): Int = sp(c).getInt(K_AUTO_SCROLL, 0)
    fun setAutoScrollLevel(c: Context, v: Int) { sp(c).edit().putInt(K_AUTO_SCROLL, v).apply() }
    /** R93：自动滚动到章末后是否自动进入下一章（默认关，全局键）。 */
    fun autoScrollNextChapter(c: Context): Boolean = sp(c).getBoolean(K_AUTO_SCROLL_NEXT, false)
    fun setAutoScrollNextChapter(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_AUTO_SCROLL_NEXT, v).apply() }

    /**
     * 菜单自动收起秒数（残余）：显示工具栏后多少秒自动隐藏。
     * 0 = 不自动收起（保持旧行为：一直显示到用户再点中间区）。
     * 全局习惯而非书的属性 → 不用书级覆盖。
     */
    fun menuAutoHideSec(c: Context): Int = sp(c).getInt(K_MENU_AUTOHIDE, 0)
    fun setMenuAutoHideSec(c: Context, v: Int) { sp(c).edit().putInt(K_MENU_AUTOHIDE, v).apply() }

    /**
     * 阅读器屏幕方向（0=跟随系统，1=锁定竖屏，2=锁定横屏）。
     * 躺着/侧卧看时手机跟着重力翻来翻去很烦；这里只锁本阅读页，不动系统旋转锁定。
     */
    fun readerOrientation(c: Context): Int =
        OrientationLock.sanitize(sp(c).getInt(K_READER_ORIENT, OrientationLock.FOLLOW))

    fun setReaderOrientation(c: Context, v: Int) { sp(c).edit().putInt(K_READER_ORIENT, v).apply() }
    /** 页内偏移比例（0~0.98）：条漫一页多屏，只记页号会丢位置 */
    fun pageOffset(c: Context, key: String): Float = sp(c).getFloat("off_$key", 0f)

    fun setPageOffset(c: Context, key: String, v: Float) {
        sp(c).edit().putFloat("off_$key", v.coerceIn(0f, PageProgress.MAX_RATIO)).apply()
    }
    // ---- 条漫自动识别（阅读体验） ----

    /** 自动识别条漫并切到连续+适宽（默认开；关掉就完全手动） */
    fun autoWebtoon(c: Context): Boolean = sp(c).getBoolean(K_AUTO_WEBTOON, true)
    fun setAutoWebtoon(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_AUTO_WEBTOON, v).apply() }

    /** 这本书是否已经自动切过（或用户手动改过）——避免每次打开都动人家的设置 */
    fun webtoonAutoApplied(c: Context, key: String): Boolean =
        sp(c).getBoolean("webtoon_auto_$key", false)

    fun setWebtoonAutoApplied(c: Context, key: String, v: Boolean) {
        sp(c).edit().putBoolean("webtoon_auto_$key", v).apply()
    }
    // ---- 跨设备进度同步（P2-⑯） ----
    //
    // 只存用户自己的 WebDAV 凭据，且**只在本机**；App 不参与任何中转。

    // URL / 用户名 / Token 全部走 [SecretStore] 加密。
    // 原来只有密码加密，而 `allowBackup=true` 下整个 `comic_reader.xml` 会被云备份带走 ——
    // 服务器地址 + 用户名 + 彩云 Token 明文躺在备份包里，等于密码加密白做。
    // Keystore 密钥是设备绑定的，所以换机后这几项解不开 → 返回空串 → UI 当"未配置"处理，
    // 用户重填即可。凭据本来就不该跟着备份跑。
    fun syncUrl(c: Context): String = SecretStore.readAndMigrate(
        K_SYNC_URL,
        get = { k: String -> sp(c).getString(k, "") },
        put = { k: String, v: String -> sp(c).edit().putString(k, v).apply() },
    )

    fun setSyncUrl(c: Context, v: String) {
        val t = v.trim()
        sp(c).edit().putString(K_SYNC_URL, if (t.isEmpty()) "" else SecretStore.encrypt(t)).apply()
    }

    fun syncUser(c: Context): String = SecretStore.readAndMigrate(
        K_SYNC_USER,
        get = { k: String -> sp(c).getString(k, "") },
        put = { k: String, v: String -> sp(c).edit().putString(k, v).apply() },
    )

    fun setSyncUser(c: Context, v: String) {
        val t = v.trim()
        sp(c).edit().putString(K_SYNC_USER, if (t.isEmpty()) "" else SecretStore.encrypt(t)).apply()
    }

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
    // ---- 追更（P1-⑩） ----

    /** 追更检查间隔（小时）；WorkManager 下限 15 分钟，这里从 6 小时起（低频防封）。 */
    fun followIntervalHours(c: Context): Int = sp(c).getInt(K_FOLLOW_INTERVAL, 12)
    fun setFollowIntervalHours(c: Context, v: Int) { sp(c).edit().putInt(K_FOLLOW_INTERVAL, v).apply() }

    /** 追更只在 Wi-Fi（不计费网络）下检查 */
    fun followWifiOnly(c: Context): Boolean = sp(c).getBoolean(K_FOLLOW_WIFI, false)
    fun setFollowWifiOnly(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_FOLLOW_WIFI, v).apply() }

    /**
     * 仅 Wi-Fi 下载（A-03，R42）：打开后下载队列在蜂窝 / 无网时把任务转入「等待 Wi-Fi」，
     * 不发请求；切回 Wi-Fi 自动续跑。默认关闭（与旧行为一致）。
     */
    fun downloadWifiOnly(c: Context): Boolean = sp(c).getBoolean(K_DOWNLOAD_WIFI, false)
    fun setDownloadWifiOnly(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_DOWNLOAD_WIFI, v).apply() }
    /** 下载跨源并发数（A-04）：1–10，默认 3；同源始终串行。 */
    fun downloadConcurrency(c: Context): Int = sp(c).getInt(K_DOWNLOAD_CONC, 3).coerceIn(1, 10)
    fun setDownloadConcurrency(c: Context, v: Int) { sp(c).edit().putInt(K_DOWNLOAD_CONC, v.coerceIn(1, 10)).apply() }

    /** 下载总带宽限速（A-04）：KiB/s，0 = 不限；上限 102400 KiB/s（100 MiB/s）。 */
    fun downloadLimitKib(c: Context): Int = sp(c).getInt(K_DOWNLOAD_LIMIT, 0).coerceIn(0, 102400)
    fun setDownloadLimitKib(c: Context, v: Int) { sp(c).edit().putInt(K_DOWNLOAD_LIMIT, v.coerceIn(0, 102400)).apply() }

    // ---- 网络代理（B-01）：直连 / HTTP 代理 + 绕过列表；凭据加密存储 ----

    /** 代理模式：`direct` / `http`（socks5/pac 未实现，读取时按不支持处理）。 */
    fun proxyMode(c: Context): String = sp(c).getString(K_PROXY_MODE, "direct") ?: "direct"
    fun setProxyMode(c: Context, v: String) { sp(c).edit().putString(K_PROXY_MODE, v.trim().lowercase()).apply() }
    fun proxyHost(c: Context): String = sp(c).getString(K_PROXY_HOST, "") ?: ""
    fun setProxyHost(c: Context, v: String) { sp(c).edit().putString(K_PROXY_HOST, v.trim()).apply() }
    fun proxyPort(c: Context): Int = sp(c).getInt(K_PROXY_PORT, 0)
    fun setProxyPort(c: Context, v: Int) { sp(c).edit().putInt(K_PROXY_PORT, v.coerceIn(0, 65535)).apply() }
    fun proxyBypass(c: Context): String = sp(c).getString(K_PROXY_BYPASS, "") ?: ""
    fun setProxyBypass(c: Context, v: String) { sp(c).edit().putString(K_PROXY_BYPASS, v.trim()).apply() }
    fun proxyUser(c: Context): String = sp(c).getString(K_PROXY_USER, "") ?: ""
    fun setProxyUser(c: Context, v: String) { sp(c).edit().putString(K_PROXY_USER, v.trim()).apply() }
    fun proxyPass(c: Context): String =
        runCatching { SecretStore.decrypt(sp(c).getString(K_PROXY_PASS, "")) ?: "" }.getOrDefault("")
    fun setProxyPass(c: Context, v: String) {
        val enc = if (v.isEmpty()) "" else runCatching { SecretStore.encrypt(v) }.getOrDefault("")
        sp(c).edit().putString(K_PROXY_PASS, enc).apply()
    }

    // ---- 在线书更新检查（自动登记已入库的在线书；与追更各有各的开关/间隔） ----

    /** 是否开启「在线书更新检查」。默认**开**：自动登记的书本来就少，替用户盯着更省心。 */
    fun onlineUpdateEnabled(c: Context): Boolean = sp(c).getBoolean(K_ONLINE_UPDATE, true)
    fun setOnlineUpdateEnabled(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_ONLINE_UPDATE, v).apply() }

    /** 在线书更新检查间隔（小时）；默认 24（比追更更省，防封）。 */
    fun onlineUpdateIntervalHours(c: Context): Int = sp(c).getInt(K_ONLINE_INTERVAL, 24)
    fun setOnlineUpdateIntervalHours(c: Context, v: Int) { sp(c).edit().putInt(K_ONLINE_INTERVAL, v).apply() }

    /** 上次在线书更新检查的结果摘要（设置页那行显示用）。 */
    fun onlineLastSummary(c: Context): String = sp(c).getString(K_ONLINE_SUMMARY, "") ?: ""
    fun setOnlineLastSummary(c: Context, v: String) { sp(c).edit().putString(K_ONLINE_SUMMARY, v).apply() }

    /**
     * 智能调度：按每本书的历史更新间隔预测"下次该看的时间"，没到期就不请求源站。
     * 默认**开**——这是纯粹的省请求（源站少挨打）、省电，只可能推迟请求，不会多发。
     */
    fun onlineSmartUpdate(c: Context): Boolean = sp(c).getBoolean(K_ONLINE_SMART, true)
    fun setOnlineSmartUpdate(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_ONLINE_SMART, v).apply() }

    // ---- 源订阅启动检查 ----

    /** 是否在启动时静默检查源订阅的新版本（默认开）。 */
    fun repoAutoCheck(c: Context): Boolean = sp(c).getBoolean(K_REPO_AUTO, true)
    fun setRepoAutoCheck(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_REPO_AUTO, v).apply() }

    /** 上次检查源订阅的时间戳（用于限制"一天最多一次"）。 */
    fun repoCheckAt(c: Context): Long = sp(c).getLong(K_REPO_CHECK_AT, 0L)
    fun setRepoCheckAt(c: Context, v: Long) { sp(c).edit().putLong(K_REPO_CHECK_AT, v).apply() }

    // ---- 启动检查更新 ----

    /**
     * 是否在启动时静默检查新版本（默认开）。
     * 只发一次 GET 查 GitHub Release 的最新 tag（带 gh-proxy 兜底），不带任何设备标识；
     * 关掉后只有手动点设置页「版本」才会联网检查。
     */
    fun updateAutoCheck(c: Context): Boolean = sp(c).getBoolean(K_UPDATE_AUTO, true)
    fun setUpdateAutoCheck(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_UPDATE_AUTO, v).apply() }

    /** 上次启动静默检查更新的时间戳（用于限制"一天最多一次"）。 */
    fun updateCheckAt(c: Context): Long = sp(c).getLong(K_UPDATE_CHECK_AT, 0L)
    fun setUpdateCheckAt(c: Context, v: Long) { sp(c).edit().putLong(K_UPDATE_CHECK_AT, v).apply() }

    /**
     * 最近一次检查更新发现的新版本 tag（如 `v0.13.349`）；空串 = 没有已知新版本。
     *
     * 启动静默检查和设置页手动检查都会写这里：设置页「版本」行据此显示
     * 「有新版本 vX」，不用等用户点进去再查一次。是否仍比当前版本新由
     * [UpdateChecker.hasNewerTag] 判定 —— 升级之后旧记录自动失效，不必手动清。
     */
    fun updateAvailableTag(c: Context): String = sp(c).getString(K_UPDATE_AVAILABLE, "").orEmpty()
    fun setUpdateAvailableTag(c: Context, v: String) { sp(c).edit().putString(K_UPDATE_AVAILABLE, v).apply() }

    // ---- 阅读统计 ----
    //
    // 写入口**只有 [addStats] 一个**。
    // 原来这里有 `addReadingSeconds` / `addPagesRead` / `addTotals` 三个，
    // 阅读器每次都成对调用（当日 + 累计）= 每次翻页/结算**两次 `apply`**，
    // 而 `apply` 会把整份 prefs 序列化成 XML。三个函数已随合并删除，
    // 免得以后有人照着旧写法再写成两遍。

    fun readingSeconds(c: Context, day: String): Long = sp(c).getLong("stat_sec_$day", 0L)

    fun pagesRead(c: Context, day: String): Int = sp(c).getInt("stat_pages_$day", 0)

    /** 累计（建号以来）阅读秒数与页数。 */
    fun totalReadingSeconds(c: Context): Long = sp(c).getLong("stat_sec_total", 0L)
    fun totalPagesRead(c: Context): Int = sp(c).getInt("stat_pages_total", 0)

    /**
     * 记一次阅读统计：当日 + 累计，**一次 `apply` 写掉**。
     *
     * 原来阅读器是「当日」和「累计」两次调用（`addReadingSeconds` +
     * `addTotals`，或 `addPagesRead` + `addTotals`），也就是**两次 `apply`**
     * —— 而每次 `apply` 都要把**整份 prefs 序列化成 XML**。
     * 翻页是阅读器里最高频的动作（[ReaderActivity.countPageRead] 每翻一页一次），
     * 合并之后这条路径的序列化次数直接减半。
     *
     * @param seconds 本次结算的阅读秒数；0 = 只记页数
     * @param pages 本次翻过的页数；0 = 只记时长
     */
    fun addStats(c: Context, day: String, seconds: Long, pages: Int) {
        if (seconds <= 0 && pages <= 0) return   // 没有要记的，别白写一次盘
        val e = sp(c).edit()
        if (seconds > 0) {
            e.putLong("stat_sec_$day", readingSeconds(c, day) + seconds)
            e.putLong("stat_sec_total", totalReadingSeconds(c) + seconds)
        }
        if (pages > 0) {
            e.putInt("stat_pages_$day", pagesRead(c, day) + pages)
            e.putInt("stat_pages_total", totalPagesRead(c) + pages)
        }
        e.apply()
    }

    /** 有阅读记录的日期（降序，最多 [limit] 天）。 */
    fun readingDays(c: Context, limit: Int = 30): List<String> =
        sp(c).all.keys.filter { it.startsWith("stat_sec_") && !it.endsWith("_total") }
            .map { it.removePrefix("stat_sec_") }
            .sortedDescending()
            .take(limit)

    // ---- 小说阅读统计（R63 / D-07）----
    // 漫画沿用上面的 stat_sec_* / stat_pages_*；小说独立记 stat_novel_*，弹窗分区展示。

    fun novelReadingSeconds(c: Context, day: String): Long = sp(c).getLong("stat_novel_sec_$day", 0L)

    fun totalNovelReadingSeconds(c: Context): Long = sp(c).getLong("stat_novel_sec_total", 0L)

    fun novelChars(c: Context, day: String): Int = sp(c).getInt("stat_novel_chars_$day", 0)

    fun totalNovelChars(c: Context): Int = sp(c).getInt("stat_novel_chars_total", 0)

    /** 当日小说已读字符区间编码（`章:起-止;...`，见 `NovelReadingStat`）。 */
    fun novelRanges(c: Context, day: String): String = sp(c).getString("stat_novel_ranges_$day", "").orEmpty()

    /**
     * 记一次小说阅读统计：当日 + 累计 + 区间编码，**一次 `apply` 写掉**。
     *
     * @param seconds 本次结算的阅读秒数；0 = 不记时长
     * @param chars 本次去重后新增字数；0 = 不记字数
     * @param ranges 合并后的当日区间编码；null = 不更新区间
     */
    fun addNovelStats(c: Context, day: String, seconds: Long, chars: Int, ranges: String? = null) {
        val hasSec = seconds > 0
        val hasChars = chars > 0 && ranges != null
        val hasRanges = ranges != null
        if (!hasSec && !hasChars && !hasRanges) return
        val e = sp(c).edit()
        if (hasSec) {
            e.putLong("stat_novel_sec_$day", novelReadingSeconds(c, day) + seconds)
            e.putLong("stat_novel_sec_total", totalNovelReadingSeconds(c) + seconds)
        }
        if (hasChars) {
            e.putInt("stat_novel_chars_$day", novelChars(c, day) + chars)
            e.putInt("stat_novel_chars_total", totalNovelChars(c) + chars)
        }
        if (ranges != null) e.putString("stat_novel_ranges_$day", ranges)
        e.apply()
    }

    /** 状态栏：阅读时是否显示系统状态栏（默认关 = 全屏沉浸） */
    fun showStatusBar(c: Context): Boolean = sp(c).getBoolean(K_STATUSBAR, false)
    fun setShowStatusBar(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_STATUSBAR, v).apply() }

    /** 指示栏：是否显示底部页码 / 进度条 */
    fun showIndicator(c: Context): Boolean = sp(c).getBoolean(K_INDICATOR, true)
    fun setShowIndicator(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_INDICATOR, v).apply() }

    // ---- R81 / C-12：阅读信息浮层（时钟 / 电量 / 章节名 / 页码 + 样式） ----
    private const val K_INFO_ENABLED = "reader_info_enabled"
    private const val K_INFO_CLOCK = "reader_info_clock"
    private const val K_INFO_BATTERY = "reader_info_battery"
    private const val K_INFO_CHAPTER = "reader_info_chapter"
    private const val K_INFO_PAGE = "reader_info_page"
    private const val K_INFO_FONT = "reader_info_font_sp"
    private const val K_INFO_STROKE = "reader_info_stroke_dp"
    private const val K_INFO_COLOR = "reader_info_color"
    private const val K_INFO_MARGIN = "reader_info_margin_dp"
    private const val K_INFO_CORNER = "reader_info_corner"

    /** 读取整组阅读信息浮层配置（越界值自动钳回合法范围）。 */
    fun readerInfoConfig(c: Context): ReaderInfoConfig {
        val p = sp(c)
        return ReaderInfoConfig(
            enabled = p.getBoolean(K_INFO_ENABLED, false),
            clock = p.getBoolean(K_INFO_CLOCK, true),
            battery = p.getBoolean(K_INFO_BATTERY, true),
            chapter = p.getBoolean(K_INFO_CHAPTER, true),
            page = p.getBoolean(K_INFO_PAGE, true),
            fontSizeSp = p.getInt(K_INFO_FONT, ReaderInfoSettings.DEFAULT_FONT_SP),
            strokeDp = p.getInt(K_INFO_STROKE, ReaderInfoSettings.DEFAULT_STROKE_DP),
            colorIndex = p.getInt(K_INFO_COLOR, ReaderInfoSettings.DEFAULT_COLOR_INDEX),
            marginDp = p.getInt(K_INFO_MARGIN, ReaderInfoSettings.DEFAULT_MARGIN_DP),
            corner = p.getInt(K_INFO_CORNER, ReaderInfoSettings.DEFAULT_CORNER),
        ).normalized()
    }

    fun readerInfoEnabled(c: Context): Boolean = sp(c).getBoolean(K_INFO_ENABLED, false)
    fun setReaderInfoEnabled(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_INFO_ENABLED, v).apply() }
    fun readerInfoClock(c: Context): Boolean = sp(c).getBoolean(K_INFO_CLOCK, true)
    fun setReaderInfoClock(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_INFO_CLOCK, v).apply() }
    fun readerInfoBattery(c: Context): Boolean = sp(c).getBoolean(K_INFO_BATTERY, true)
    fun setReaderInfoBattery(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_INFO_BATTERY, v).apply() }
    fun readerInfoChapter(c: Context): Boolean = sp(c).getBoolean(K_INFO_CHAPTER, true)
    fun setReaderInfoChapter(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_INFO_CHAPTER, v).apply() }
    fun readerInfoPage(c: Context): Boolean = sp(c).getBoolean(K_INFO_PAGE, true)
    fun setReaderInfoPage(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_INFO_PAGE, v).apply() }
    fun readerInfoFontSp(c: Context): Int = ReaderInfoSettings.normalizeFontSp(
        sp(c).getInt(K_INFO_FONT, ReaderInfoSettings.DEFAULT_FONT_SP)
    )
    fun setReaderInfoFontSp(c: Context, v: Int) {
        sp(c).edit().putInt(K_INFO_FONT, ReaderInfoSettings.normalizeFontSp(v)).apply()
    }
    fun readerInfoStrokeDp(c: Context): Int = ReaderInfoSettings.normalizeStrokeDp(
        sp(c).getInt(K_INFO_STROKE, ReaderInfoSettings.DEFAULT_STROKE_DP)
    )
    fun setReaderInfoStrokeDp(c: Context, v: Int) {
        sp(c).edit().putInt(K_INFO_STROKE, ReaderInfoSettings.normalizeStrokeDp(v)).apply()
    }
    fun readerInfoColor(c: Context): Int = ReaderInfoSettings.normalizeColorIndex(
        sp(c).getInt(K_INFO_COLOR, ReaderInfoSettings.DEFAULT_COLOR_INDEX)
    )
    fun setReaderInfoColor(c: Context, v: Int) {
        sp(c).edit().putInt(K_INFO_COLOR, ReaderInfoSettings.normalizeColorIndex(v)).apply()
    }
    fun readerInfoMarginDp(c: Context): Int = ReaderInfoSettings.normalizeMarginDp(
        sp(c).getInt(K_INFO_MARGIN, ReaderInfoSettings.DEFAULT_MARGIN_DP)
    )
    fun setReaderInfoMarginDp(c: Context, v: Int) {
        sp(c).edit().putInt(K_INFO_MARGIN, ReaderInfoSettings.normalizeMarginDp(v)).apply()
    }
    fun readerInfoCorner(c: Context): Int = ReaderInfoSettings.normalizeCorner(
        sp(c).getInt(K_INFO_CORNER, ReaderInfoSettings.DEFAULT_CORNER)
    )
    fun setReaderInfoCorner(c: Context, v: Int) {
        sp(c).edit().putInt(K_INFO_CORNER, ReaderInfoSettings.normalizeCorner(v)).apply()
    }
    private const val K_VOLKEY = "reader_volkey_page"
    private const val K_VOLKEY_CHAPTER = "reader_volkey_chapter"
    private const val K_DUAL = "reader_dual_page"
    private const val K_PAGE_LAYOUT = "reader_page_layout"
    private const val K_SLIDE_BRIGHT = "reader_slide_brightness"
    /** 手动亮度覆盖：-1 = 跟随系统；0..100 = 覆盖亮度百分比（见 [ReaderBrightness]） */
    private const val K_BRIGHTNESS_OVERRIDE = "reader_brightness_override"
    private const val K_KEEP_SCREEN = "reader_keep_screen_on"
    private const val K_AUTO_BACKUP = "auto_backup_on"
    private const val K_OFFLINE_ENHANCE = "offline_enhance_on"
    private const val K_TRANSLATE_NIGHT = "translate_night_on"
    private const val K_LAST_AUTO_BACKUP = "auto_backup_last_at"
    private const val K_LONGSTRIP_PAD = "reader_longstrip_pad"
    private const val K_DIRMODE = "reader_dir_mode"
    private const val K_SLICE = "reader_slice_count"
    private const val K_PRELOAD = "reader_preload_pages"
    /** R70 / C-13：图片下载失败后的额外重试次数（不含首次；默认 2 → 总尝试 3 次，与旧口径一致）。 */
    private const val K_IMG_RETRIES = "reader_image_retries"
    /** R70 / C-13：图片请求超时基准秒数（默认 15 → 连接 15s / 读取 30s / 整通 60s，与旧口径一致）。 */
    private const val K_IMG_TIMEOUT = "reader_image_timeout_sec"
    private const val OVERRIDE_ENABLED = "override_enabled"
    private const val K_CROP = "reader_crop_borders"
    private const val K_SUPER_RES = "reader_super_res"
    /** R53 / C-05：锐化强度（0~100%，5% 步进），与档位分键。 */
    private const val K_SHARPEN_PCT = "reader_sharpen_pct"
    /** 离线预增强后端 id（空 = 未选过，走默认 `cpu`）。 */
    private const val K_ENHANCE_BACKEND = "enhance_backend"

    /** 服务端上色的 PC 地址（空串 = 未配置，见 [serverColorizeUrl]）。 */
    private const val K_SERVER_COLORIZE_URL = "server_colorize_url"
    /** 服务端上色的质量档 ordinal（见 [serverColorizeQuality]；默认 2 = 576 单 seed）。 */
    private const val K_SERVER_QUALITY = "server_colorize_quality"
    /** 彩云小译 API Token（生肉翻译在线译文；空 = 用默认测试 Token）。 */
    private const val K_CAIYUN_TOKEN = "caiyun_token"
    /** 本地翻译模型 id（LlmModelManager.bundledModels 的 id；空 = 不用本地 LLM，走在线）。 */
    private const val K_LLM_MODEL = "llm_model_id"
    /** 术语表 A/B 度量：临时停用内置术语表（默认 false）。 */
    private const val K_GLOSSARY_AB_OFF = "glossary_ab_off"

    // ---- 云端 LLM 翻译通道（） ----
    /** 总开关，默认关。只填 URL 不开开关**不生效**（避免填一半就往云端发原文）。 */
    private const val K_CLOUD_LLM_ON = "cloud_llm_on"
    /** 用户可选：翻译优先走云端大模型（默认 false = 本地模型优先）。 */
    private const val K_TRANSLATE_CLOUD_FIRST = "translate_cloud_first"
    /** OpenAI 兼容端点；空 = 未配置。 */
    private const val K_CLOUD_LLM_URL = "cloud_llm_url"
    /** 云端 OCR 服务地址（空 = 用本机 ML Kit）。 */
    private const val K_CLOUD_OCR_URL = "cloud_ocr_url"
    /** OCR 三级端点：在家（LAN）/ 短暂外出（WAN）/ 都连不上时是否回退本机。 */
    private const val K_CLOUD_OCR_LAN = "cloud_ocr_lan"
    private const val K_CLOUD_OCR_WAN = "cloud_ocr_wan"
    private const val K_CLOUD_OCR_FALLBACK = "cloud_ocr_fallback_local"
    private const val K_CLOUD_OCR_MANUAL_ON = "cloud_ocr_manual_on"
    /** 多套云端配置（JSON 数组）+ 当前选中下标。 */
    private const val K_CLOUD_PROFILES = "cloud_profiles"
    private const val K_CLOUD_PROFILE_INDEX = "cloud_profile_index"
    /** API Key；空 = 不带 Authorization（自建端点常见）。 */
    private const val K_CLOUD_LLM_KEY = "cloud_llm_key"
    /** 模型名；空 = 用 [DEFAULT_CLOUD_LLM_MODEL]。 */
    private const val K_CLOUD_LLM_MODEL = "cloud_llm_model"
    /** 自定义翻译风格后缀，追加到 system prompt 末尾；空 = 用默认。 */
    private const val K_LLM_STYLE_SUFFIX = "llm_style_suffix"

    /** 没填模型名时的默认值（Sakura 系端点的常用别名）。 */
    const val DEFAULT_CLOUD_LLM_MODEL = "sakura"

    /** 跨源搜索并发度（3/6/9 档，默认 6）。 */
    private const val K_SEARCH_CONCURRENCY = "search_concurrency"

    /** 元数据刮削节流（R79 / B-07）：并发上限与相邻请求最小间隔。 */
    private const val K_META_THROTTLE_CONCURRENCY = "meta_throttle_concurrency"
    private const val K_META_THROTTLE_INTERVAL_MS = "meta_throttle_interval_ms"
    /** 跨页上下文：翻译时带上一页末两句（默认关，便于 A/B 衡量 prefill 代价）。 */
    private const val K_CROSS_PAGE_CONTEXT = "cross_page_context"
    /** AI 超分档的触发倍率阈值，按「十分之一」存整数（12 = 1.2）。见 SuperRes.GPU_MIN_GAIN_* */
    private const val K_GPU_MIN_GAIN = "reader_gpu_min_gain"
    private const val K_TAP_ZONE = "reader_tap_zone"
    private const val K_TAP_INV_H = "reader_tap_invert_h"
    private const val K_TAP_INV_V = "reader_tap_invert_v"
    private const val K_DIM = "reader_dim_level"
    private const val K_EINK = "reader_eink_refresh"
    private const val K_DUAL_COVER = "reader_dual_cover_alone"
    private const val K_DUAL_SWAP = "reader_dual_swap"
    private const val K_PAIRING_RESTARTS = "reader_pairing_restarts_v1"
    private const val K_EINK_GRAY = "reader_eink_gray"
    private const val K_WIDE_SPLIT = "reader_wide_split"
    private const val K_AUTO_ZOOM_WIDE = "reader_auto_zoom_wide"
    private const val K_ZOOM_START_EDGE = "reader_zoom_start_edge"

    /**
     * R76 / C-11 翻页保持缩放（可选开关，默认关）。
     * 全局习惯而非书的属性 → 不用书级覆盖（同 [K_MENU_AUTOHIDE]）。
     * 只对横向翻页生效；连续滚动没有"翻页"，宿主传 false。
     */
    private const val K_KEEP_ZOOM_PAGE = "reader_keep_zoom_page"
    private const val K_DOUBLE_TAP_ZOOM = "reader_double_tap_zoom"
    private const val K_READER_PAGE_FADE = "reader_page_fade"
    private const val K_READER_PAGE_PERCENT = "reader_page_percent"
    private const val K_READER_PAGE_HAPTIC = "reader_page_haptic"
    private const val K_AUTO_SCROLL = "auto_scroll_level"
    private const val K_AUTO_SCROLL_NEXT = "auto_scroll_next_chapter"
    private const val K_MENU_AUTOHIDE = "reader_menu_autohide"
    private const val K_READER_ORIENT = "reader_orientation"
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
    private const val K_DOWNLOAD_WIFI = "download_wifi_only"
    private const val K_DOWNLOAD_CONC = "download_concurrency"
    private const val K_DOWNLOAD_LIMIT = "download_limit_kib"
    private const val K_PROXY_MODE = "proxy_mode"
    private const val K_PROXY_HOST = "proxy_host"
    private const val K_PROXY_PORT = "proxy_port"
    private const val K_PROXY_BYPASS = "proxy_bypass"
    private const val K_PROXY_USER = "proxy_user"
    private const val K_PROXY_PASS = "proxy_pass"
    private const val K_ONLINE_UPDATE = "online_update_enabled"
    private const val K_ONLINE_INTERVAL = "online_update_interval_hours"
    private const val K_ONLINE_SUMMARY = "online_update_summary"
    private const val K_ONLINE_SMART = "online_smart_update"
    private const val K_REPO_AUTO = "repo_auto_check"
    private const val K_REPO_CHECK_AT = "repo_check_at"
    private const val K_UPDATE_AUTO = "update_auto_check"
    private const val K_UPDATE_CHECK_AT = "update_check_at"
    private const val K_UPDATE_AVAILABLE = "update_available_tag"
    private const val K_STATUSBAR = "reader_show_statusbar"
    private const val K_INDICATOR = "reader_show_indicator"

    // ---- 书架视图 ----
    fun sortMode(c: Context): Int = sp(c).getInt(K_SORT, SORT_NAME_ASC)
    fun setSortMode(c: Context, v: Int) { sp(c).edit().putInt(K_SORT, v).apply() }

    /**
     * 「最近看过的书自动置顶」（默认开）：72 小时内打开过的书浮到手动置顶之下、
     * 其余之上。关掉则书架完全按所选排序静态排列。
     * 时间窗（72h）刻意定死不做成设置 —— 再加一层"窗口多长"就是选择过载。
     */
    fun autoPinRecent(c: Context): Boolean = sp(c).getBoolean(K_AUTO_PIN, true)
    fun setAutoPinRecent(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_AUTO_PIN, v).apply() }

    /**
     * R75 / E-01：书架当前标签（全部 / 最近 / 未读 / 私密 / 有更新）独立持久化，
     * 重启后回到上次看的标签。键值语义见 [ShelfUpdates.TAB_ALL]…[ShelfUpdates.TAB_MAX]，
     * 读回时钳位到合法范围（脏值按「全部」）。
     */
    private const val K_SHELF_TAB = "shelf_tab"
    fun shelfTab(c: Context): Int =
        sp(c).getInt(K_SHELF_TAB, ShelfUpdates.TAB_ALL).coerceIn(ShelfUpdates.TAB_ALL, ShelfUpdates.TAB_MAX)
    fun setShelfTab(c: Context, v: Int) {
        sp(c).edit().putInt(K_SHELF_TAB, v.coerceIn(ShelfUpdates.TAB_ALL, ShelfUpdates.TAB_MAX)).apply()
    }

    fun spanCount(c: Context): Int = sp(c).getInt(K_SPAN, 3)
    fun setSpanCount(c: Context, v: Int) { sp(c).edit().putInt(K_SPAN, v).apply() }

    // ---- 外观 / 性能 ----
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

    /** R86 / A-11：离线缓存根目录 0=应用私有 filesDir/comics 1=应用外置存储 getExternalFilesDir/comics */
    fun cacheRootMode(c: Context): Int = sp(c).getInt("cache_root_mode", 0).coerceIn(0, 1)
    fun setCacheRootMode(c: Context, v: Int) { sp(c).edit().putInt("cache_root_mode", v.coerceIn(0, 1)).apply() }

    /** 是否看过首启引导 */
    fun onboarded(c: Context): Boolean = sp(c).getBoolean(K_ONBOARD, false)
    fun setOnboarded(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_ONBOARD, v).apply() }

    /**
     * 是否看过「阅读习惯引导」（首次进阅读器时按习惯选一套预设，弹一次）。
     * ⚠ 与书架首启引导 [onboarded] 是两回事：那是"怎么把漫画弄进来"，
     * 这个是"看漫画的手感"，触发时机与内容都不同，分开记。
     */
    fun readerOnboarded(c: Context): Boolean = sp(c).getBoolean(K_READER_ONBOARD, false)
    fun setReaderOnboarded(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_READER_ONBOARD, v).apply() }

    /**
     * 阅读器首次「翻译在哪」非侵入提示是否已看过（v0.13.458）。
     * 与 [readerOnboarded] 分开：一个管阅读手感，一个管翻译入口/模型下载入口。
     */
    fun translateTipSeen(c: Context): Boolean = sp(c).getBoolean(K_TRANSLATE_TIP, false)
    fun setTranslateTipSeen(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_TRANSLATE_TIP, v).apply() }

    /**
     * 首次成功导入后的「怎么开始读」轻提示是否已弹过。
     *
     * 与另两个引导标志分开：书架首启引导管「把漫画弄进来」，阅读习惯引导管「手感」，
     * 这个管「书已经进来了，下一步点哪」—— 触发时机是导入成功，不是启动。
     */
    fun firstImportHinted(c: Context): Boolean = sp(c).getBoolean(K_FIRST_IMPORT_HINT, false)
    fun setFirstImportHinted(c: Context, v: Boolean) {
        sp(c).edit().putBoolean(K_FIRST_IMPORT_HINT, v).apply()
    }

    /**
     * 「恢复默认阅读设置」：**删掉**阅读相关的键，让所有 getter 落回出厂默认。
     *
     * 为什么删而不是挨个写默认值：默认值散落在几十个 getter 签名里，挨个写
     * 必然漏（漏一个 = "恢复了但这项还是旧值"）；删键后 getter 的 def 参数
     * 就是唯一事实来源，永远不会漂。
     *
     * 作用层：
     * - **总是**清全局阅读键；
     * - 有书级作用域（[readerScope] 非空，即正在读书时）则连 `bk_<key>_*`
     * （含覆盖开关本身）一起清 —— 这本书完全回到默认。清空覆盖开关与
     * [setBookOverride] 关闭时的"休眠不删"语义不同：**恢复默认是显式销毁**，
     * 不留休眠值。
     *
     * 刻意**不含** `dark_mode`：那个键同时驱动**整个 App** 的主题（书架设置页
     * 也在写它），"恢复阅读设置"不应该顺手把用户的深色偏好翻掉。
     * 也不含书签/进度类键（`last_page_*` 等）——那是数据不是设置。
     */
    fun resetReadingSettings(c: Context) {
        val e = sp(c).edit()
        listOf(
            K_FIT, K_RTL, K_CONT, K_SEAMLESS, K_FIT_NOCROP, K_RES,
            K_VOLKEY, K_VOLKEY_CHAPTER, K_DUAL, K_PAGE_LAYOUT, K_SLIDE_BRIGHT, K_BRIGHTNESS_OVERRIDE, K_KEEP_SCREEN,
            K_LONGSTRIP_PAD, K_DIRMODE, K_SLICE, K_PRELOAD, K_CROP, K_SUPER_RES,
            K_SHARPEN_PCT, K_GPU_MIN_GAIN, K_TAP_ZONE, K_TAP_INV_H, K_TAP_INV_V, K_DIM, K_EINK,
            K_DUAL_COVER, K_DUAL_SWAP, K_EINK_GRAY, K_WIDE_SPLIT, K_AUTO_ZOOM_WIDE,
            K_ZOOM_START_EDGE, K_KEEP_ZOOM_PAGE, K_DOUBLE_TAP_ZOOM, K_READER_PAGE_FADE, K_READER_PAGE_PERCENT, K_READER_PAGE_HAPTIC, K_AUTO_SCROLL, K_AUTO_SCROLL_NEXT, K_MENU_AUTOHIDE, K_READER_ORIENT,
            K_AUTO_WEBTOON, K_STATUSBAR, K_INDICATOR,
            K_IMG_RETRIES, K_IMG_TIMEOUT,
        ).forEach { e.remove(it) }
        // 书级覆盖层：名字集合 = setBookOverride 播种的那批 + 覆盖开关（见其注释）
        readerScope()?.let { key ->
            listOf(
                "fit", "rtl", "cont", "seamless", "fitnocrop", "dual", "pagelayout", "dirmode", "slice", "crop", "superres",
                "sharpenpct", "gpumingain", "wide", "autozoomwide", "zoomstartedge", "tapzone",
                "dim", "bright", "eink", "gray", "res", "dualcover", "dualswap", OVERRIDE_ENABLED, BASELINE_FLAG,
            ).forEach { e.remove("bk_${key}_$it") }
        }
        e.apply()
        // 覆盖开关本身也被删掉了 → 缓存必须跟着变成"关"，否则本次会话里
        // 还会继续读那些刚被删的 bk_* 键（读到的是 def，表现为"恢复了但没生效"）。
        scope.on = false
    }

    // ---- 订阅源（以本地为准：可自由添加 / 禁用 / 删除） ----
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

    /** 删除单个来源；锁定中的不会删，返回是否真的删掉了；删除后一并清理该源的已读标记 SP 残留。 */
    fun deleteSource(c: Context, url: String): Boolean {
        val list = sources(c)
        val e = list.firstOrNull { it.url == url } ?: return false
        if (e.locked) return false
        list.removeAll { it.url == url }
        saveSources(c, list)
        sp(c).edit().remove(readKeyFor(url)).apply()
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

    // ---- 已保存的书架搜索 ----
    // 存原始查询串（含引号/排除词），归一化只用于去重判等——保存的是用户写的样子。

    private const val K_SAVED_SEARCHES = "shelf_saved_searches_v1"

    /** 已保存上限：chips 一行能滑到头，再多了管理对话框自己都难找。 */
    const val MAX_SAVED_SEARCHES = 20

    fun savedSearches(c: Context): MutableList<String> {
        val raw = sp(c).getString(K_SAVED_SEARCHES, null) ?: return ArrayList()
        val out = ArrayList<String>()
        // 存储损坏/旧格式时返回空表而不是崩：搜索入口不值得让书架起不来
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotBlank()) out.add(s)
            }
        }
        return out
    }

    fun saveSearches(c: Context, list: List<String>) {
        val arr = org.json.JSONArray()
        for (s in list) arr.put(s)
        sp(c).edit().putString(K_SAVED_SEARCHES, arr.toString()).apply()
    }

    /** 保存一条搜索；归一化后已存在则返回 false（不重复存）。最新保存的排最前。 */
    fun addSavedSearch(c: Context, query: String): Boolean {
        val q = query.trim()
        val key = ShelfSearch.norm(q)
        if (key.isEmpty()) return false
        val list = savedSearches(c)
        if (list.any { ShelfSearch.norm(it) == key }) return false
        list.add(0, q)
        while (list.size > MAX_SAVED_SEARCHES) list.removeAt(list.size - 1)
        saveSearches(c, list)
        return true
    }

    /** 按原始串精确删除；返回是否真的删掉了一条。 */
    fun removeSavedSearch(c: Context, query: String): Boolean {
        val list = savedSearches(c)
        val removed = list.removeAll { it == query }
        if (removed) saveSearches(c, list)
        return removed
    }

    // ---- 章节级跳过 ----
    // 默认三条全开：不跳过的话「下载全部」对追更用户就是重复劳动（见 ChapterSkip 顶部说明）。

    private const val K_CH_SKIP_READ = "ch_skip_read_v1"
    private const val K_CH_SKIP_DUP = "ch_skip_dup_v1"
    private const val K_CH_FILTER_KW = "ch_filter_keywords_v1"

    fun chapterSkipRead(c: Context): Boolean = sp(c).getBoolean(K_CH_SKIP_READ, true)

    fun setChapterSkipRead(c: Context, on: Boolean) = sp(c).edit().putBoolean(K_CH_SKIP_READ, on).apply()

    fun chapterSkipDuplicate(c: Context): Boolean = sp(c).getBoolean(K_CH_SKIP_DUP, true)

    fun setChapterSkipDuplicate(c: Context, on: Boolean) = sp(c).edit().putBoolean(K_CH_SKIP_DUP, on).apply()

    /** 过滤关键词（标题命中任一即跳过）。 */
    fun chapterFilterKeywords(c: Context): MutableList<String> {
        val raw = sp(c).getString(K_CH_FILTER_KW, null) ?: return ArrayList()
        val out = ArrayList<String>()
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotBlank()) out.add(s)
            }
        }
        return out
    }

    fun setChapterFilterKeywords(c: Context, list: List<String>) {
        val arr = org.json.JSONArray()
        for (s in list.map { it.trim() }.filter { it.isNotEmpty() }.distinct()) arr.put(s)
        sp(c).edit().putString(K_CH_FILTER_KW, arr.toString()).apply()
    }

    /** 打包成 [ChapterSkip.Rules]，下载路径只认这一个入口，避免三处分别读、口径漂移。 */
    fun chapterSkipRules(c: Context): ChapterSkip.Rules = ChapterSkip.Rules(
        skipRead = chapterSkipRead(c),
        skipDuplicate = chapterSkipDuplicate(c),
        keywords = chapterFilterKeywords(c),
    )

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

    /** 批量删除（跳过锁定的）；返回删除条数；被删来源的已读标记 SP 残留一并清理。 */
    fun deleteSources(c: Context, urls: Collection<String>): Int {
        val set = urls.toHashSet()
        val list = sources(c)
        val before = list.size
        val deleted = list.filter { it.url in set && !it.locked }.map { it.url }
        list.removeAll { it.url in set && !it.locked }
        val n = before - list.size
        if (n > 0) {
            saveSources(c, list)
            val ed = sp(c).edit()
            deleted.forEach { ed.remove(readKeyFor(it)) }
            ed.apply()
        }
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

    // ---- 网络来源（自己的 WebDAV / HTTP 服务器） ----
    private const val K_REMOTE = "remote_sources_v1"
    private const val K_REMOTE_SORT = "remote_sort"

    /**
     * 远程目录的排序方式：0 = 名称（默认）1 = 最近修改。
     *
     * 为什么不复用书架那套 [K_SORT]：书架的排序项是「加入时间 / 阅读进度 / 大小」，
     * 语义是"ShelfMeta 上的字段"；远程目录手上只有服务器给的 mtime 和体积，
     * 拿书架的枚举来套会得到几个根本算不出来的档位。这里只需要两档。
     *
     * 也不用 `getIntSetting` 那套带默认值的引擎：那个引擎要求先播种、
     * 还要维护 resetReadingSettings 的白名单，一个浏览器的排序偏好不值得牵动它们。
     */
    fun remoteSort(c: Context): Int = sp(c).getInt(K_REMOTE_SORT, 0)
    fun setRemoteSort(c: Context, v: Int) { sp(c).edit().putInt(K_REMOTE_SORT, v.coerceIn(0, 1)).apply() }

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

    // ---- 已读标记（按订阅源分别存） ----
    private const val K_READ = "read_"

    /** 已读标记 SP 键：前缀 + 订阅源 URL；抽出纯函数便于单测钉键口径。 */
    internal fun readKeyFor(url: String): String = K_READ + url

    fun readSet(c: Context, feedUrl: String): Set<String> =
        sp(c).getStringSet(readKeyFor(feedUrl), emptySet()) ?: emptySet()

    fun markRead(c: Context, feedUrl: String, guid: String) {
        if (guid.isEmpty()) return
        val s = readSet(c, feedUrl).toMutableSet()
        if (s.add(guid)) sp(c).edit().putStringSet(readKeyFor(feedUrl), s).apply()
    }

    fun markAllRead(c: Context, feedUrl: String, guids: List<String>) {
        val s = readSet(c, feedUrl).toMutableSet()
        s.addAll(guids)
        sp(c).edit().putStringSet(readKeyFor(feedUrl), s).apply()
    }

    fun unreadCount(c: Context, feedUrl: String, guids: List<String>): Int =
        guids.count { it.isNotEmpty() && it !in readSet(c, feedUrl) }
}
