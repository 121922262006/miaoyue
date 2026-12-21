package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 追更名单（P1-⑩）。
 *
 * 只存「跟哪些书」和「上次看到多少章」，真正的检查逻辑在 [UpdateWorker]。
 * 存文件而不是 prefs：名单会随书增长，且需要一个稳定的「上次章节数」做增量判断。
 */
object Follow {

    private const val FILE = "follows.json"
    private const val VERSION = 1

    data class Item(
        val key: String,              // sourceId|bookUrl
        val sourceId: String,
        val bookUrl: String,
        val title: String,
        val coverUrl: String = "",
        /** 上次检查到的章节数；-1 = 还没检查过 */
        val lastCount: Int = -1,
        val lastCheckAt: Long = 0L,
        /** 上次发现新章的时间 */
        val lastNewAt: Long = 0L,
        /** 累计发现过多少新章 */
        val totalNew: Int = 0,
    ) {
        companion object {
            fun keyOf(sourceId: String, bookUrl: String) = "$sourceId|$bookUrl"
        }
    }

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    @Synchronized
    fun list(ctx: Context): List<Item> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        val text = runCatching { f.readText() }.getOrNull() ?: return emptyList()
        return parseList(text)
    }

    /**
     * 解析名单 JSON 纯函数：根对象 `items` 数组逐条归一；坏 JSON / 缺段 / 非对象条目返空。
     * 与落盘路径解耦，便于 JVM 单测容错分支。
     */
    internal fun parseList(json: String): List<Item> {
        val root = runCatching { Json.decode(json) as? Map<*, *> }.getOrNull() ?: return emptyList()
        val arr = root["items"] as? List<*> ?: return emptyList()
        return arr.mapNotNull { (it as? Map<*, *>)?.let(::parseItem) }
    }

    /**
     * 归一单条名单记录；sid/url 缺失或为空返 null（跳过）。数值字段类型错配时兜底默认值
     * （`lastCount=-1`，其余时间/计数为 0），与原 `list` 口径逐字符一致。
     */
    internal fun parseItem(m: Map<*, *>): Item? {
        val sid = m["sourceId"]?.toString() ?: return null
        val url = m["bookUrl"]?.toString() ?: return null
        if (sid.isEmpty() || url.isEmpty()) return null
        return Item(
            key = m["key"]?.toString() ?: Item.keyOf(sid, url),
            sourceId = sid,
            bookUrl = url,
            title = m["title"]?.toString() ?: "",
            coverUrl = m["coverUrl"]?.toString() ?: "",
            lastCount = (m["lastCount"] as? Number)?.toInt() ?: -1,
            lastCheckAt = (m["lastCheckAt"] as? Number)?.toLong() ?: 0L,
            lastNewAt = (m["lastNewAt"] as? Number)?.toLong() ?: 0L,
            totalNew = (m["totalNew"] as? Number)?.toInt() ?: 0,
        )
    }

    @Synchronized
    private fun save(ctx: Context, items: List<Item>) {
        val arr = JSONArray()
        for (i in items) {
            arr.put(
                JSONObject().apply {
                    put("key", i.key); put("sourceId", i.sourceId); put("bookUrl", i.bookUrl)
                    put("title", i.title); put("coverUrl", i.coverUrl)
                    put("lastCount", i.lastCount); put("lastCheckAt", i.lastCheckAt)
                    put("lastNewAt", i.lastNewAt); put("totalNew", i.totalNew)
                }
            )
        }
        runCatching {
            AtomicWrite.write(
                file(ctx),
                JSONObject().apply {
                    put("version", VERSION); put("items", arr)
                }.toString()
            )
        }
    }

    fun isFollowed(ctx: Context, sourceId: String, bookUrl: String): Boolean =
        list(ctx).any { it.key == Item.keyOf(sourceId, bookUrl) }

    /** 合并标题/封面字段：新值为空白（含纯空格）时沿用旧值，避免一次空响应把旧标题清空。纯函数，便于单测。 */
    internal fun mergeField(old: String, new: String): String = new.ifBlank { old }

    /**
     * 「上次检查」的时间分组文案（纯函数，便于单测）。
     * lastCheckAt 为 0 = 还没检查过；其余按分钟 / 小时 / 天分组，未来时间按刚刚处理。
     */
    internal fun lastCheckText(lastCheckAt: Long, now: Long): String {
        if (lastCheckAt == 0L) return "还没检查过"
        val min = (now - lastCheckAt) / 60_000
        val hour = min / 60
        return when {
            min < 1 -> "刚刚检查过"
            min < 60 -> "$min 分钟前检查过"
            hour < 24 -> "$hour 小时前检查过"
            else -> "${hour / 24} 天前检查过"
        }
    }

    /** 追更设置弹窗标题（纯函数）：空名单不挂「（0 部）」，避免空态显得别扭。 */
    internal fun settingsTitle(count: Int): String =
        if (count <= 0) "追更" else "追更（$count 部）"

    /** 加入追更；[chapterCount] 是当前已知章节数（作为基线，避免刚关注就报"更新了 N 章"）。 */
    @Synchronized
    fun add(ctx: Context, sourceId: String, bookUrl: String, title: String, coverUrl: String, chapterCount: Int) {
        val cur = list(ctx).toMutableList()
        val key = Item.keyOf(sourceId, bookUrl)
        val old = cur.firstOrNull { it.key == key }
        cur.removeAll { it.key == key }
        cur.add(
            Item(
                key = key, sourceId = sourceId, bookUrl = bookUrl,
                title = mergeField(old?.title ?: "", title),
                coverUrl = mergeField(old?.coverUrl ?: "", coverUrl),
                lastCount = chapterCount, lastCheckAt = System.currentTimeMillis(),
            )
        )
        save(ctx, cur)
    }

    @Synchronized
    fun remove(ctx: Context, sourceId: String, bookUrl: String) {
        val key = Item.keyOf(sourceId, bookUrl)
        save(ctx, list(ctx).filterNot { it.key == key })
    }

    @Synchronized
    fun clear(ctx: Context) = save(ctx, emptyList())

    /** 检查完一本后回写结果。 */
    @Synchronized
    fun update(ctx: Context, key: String, count: Int, newCount: Int) {
        save(
            ctx,
            list(ctx).map {
                if (it.key != key) it
                else it.copy(
                    lastCount = count,
                    lastCheckAt = System.currentTimeMillis(),
                    lastNewAt = if (newCount > 0) System.currentTimeMillis() else it.lastNewAt,
                    totalNew = it.totalNew + newCount,
                )
            }
        )
    }

    // ================= 设置页入口 =================

    /**
     * 追更设置：间隔 / 仅 Wi-Fi / 立即检查。
     *
     * 「立即检查」直接排一次 OneTimeWork：改完设置马上能看到结果，
     * 否则第一次通知要等 12 小时，体验上像没生效。
     */
    fun showSettings(a: android.app.Activity) {
        val all = list(a)
        //）：标题里「多少部」不把私密书算进去；
        // 但"最近检查时间"不算隐私，仍按**全部**名单算，免得锁定态下误报"还没检查过"。
        val items = all.filter { !PrivateShelf.isHidden(a, it.key) }
        val intervals = intArrayOf(6, 12, 24, 48)
        val labels = intervals.map { "${it} 小时" }.toTypedArray()
        val cur = intervals.indexOf(Prefs.followIntervalHours(a)).coerceAtLeast(0)
        val wifi = Prefs.followWifiOnly(a)
        val lastCheck = all.maxOfOrNull { it.lastCheckAt } ?: 0L
        val lastText = lastCheckText(lastCheck, System.currentTimeMillis())

        androidx.appcompat.app.AlertDialog.Builder(a)
            .setTitle(settingsTitle(items.size))
            .setMessage(
                "按固定间隔静默比对章节数，有新章才通知。\n" +
                    "低频是刻意的：目标站按 IP 限速，追更没必要高频打扰源站。\n\n$lastText" + notifyNote(a)
            )
            .setSingleChoiceItems(labels, cur) { d, which ->
                Prefs.setFollowIntervalHours(a, intervals[which])
                UpdateWorker.reschedule(a)
                Feedback.ok(a, "已改为每 ${intervals[which]} 小时检查", 20)
                d.dismiss()
            }
            .setPositiveButton(if (wifi) "仅 Wi-Fi：开" else "仅 Wi-Fi：关") { _, _ ->
                Prefs.setFollowWifiOnly(a, !wifi)
                UpdateWorker.reschedule(a)
                Feedback.ok(a, if (!wifi) "只在 Wi-Fi 下检查" else "允许移动数据检查", 20)
            }
            .setNeutralButton("立即检查") { _, _ -> checkNow(a) }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 追更页里那句"通知没开"的提醒（没开才显示，开了不啰嗦）。 */
    private fun notifyNote(a: android.app.Activity): String {
        val enabled = androidx.core.app.NotificationManagerCompat.from(a).areNotificationsEnabled()
        val action = NotifyGate.plan(android.os.Build.VERSION.SDK_INT, enabled, mayAsk = !Prefs.notifyAsked(a))
        return if (action == NotifyGate.Action.NONE) "" else "\n\n⚠ ${NotifyGate.hint(action)}（点「立即检查」会帮你处理）"
    }

    /** 立即跑一次检查（交给 WorkManager，不占当前页面）。 */
    fun checkNow(a: android.app.Activity) {
        val items = list(a)
        if (items.isEmpty()) {
            Feedback.info(a, "追更名单是空的：在在线漫画详情页点「追更」", 26)
            return
        }
        // 先确保通知能发出来：否则"检查完了但什么都没提醒"，用户会以为功能坏了
        (a as? LibraryActivity)?.ensureNotify()
        runCatching {
            val req = androidx.work.OneTimeWorkRequest.Builder(UpdateWorker::class.java).build()
            androidx.work.WorkManager.getInstance(a).enqueue(req)
        }
        Feedback.ok(a, "已在后台检查 ${items.size} 部，有新章会通知你", 24)
    }

    /** 详情页「追更」按钮的开关逻辑 */
    fun toggle(a: android.app.Activity, sourceId: String, bookUrl: String, title: String, coverUrl: String, chapterCount: Int) {
        if (isFollowed(a, sourceId, bookUrl)) {
            remove(a, sourceId, bookUrl)
            Feedback.info(a, "已取消追更《$title》", 20)
        } else {
            add(a, sourceId, bookUrl, title, coverUrl, chapterCount)
            UpdateWorker.reschedule(a)
            // 刚订阅就是"最需要通知"的时刻：这时把权限要到，别等第一次检查才发现发不出通知
            (a as? LibraryActivity)?.ensureNotify()
            Feedback.ok(a, "已追更《$title》，有新章会通知", 22)
        }
    }
}
