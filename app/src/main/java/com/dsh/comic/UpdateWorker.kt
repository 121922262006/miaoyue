package com.dsh.comic

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dsh.comic.source.Book
import java.util.concurrent.TimeUnit

/**
 * 追更：后台定期检查新章（P1-⑩）。
 *
 * 设计取舍：
 * - **用 WorkManager**，不用前台服务：系统在 Doze 下也会给窗口，且不用常驻通知；
 * - **低频**（默认 12 小时）是刻意的：目标站按 IP 限速，追更这种「非即时」需求
 * 没必要高频打扰源站（也降低被封概率）；
 * - **只比对章节数**，不抓正文：省流量、快、失败面小；
 * - 检查完把 `lastCount` 回写，**下次只报新增**，不会重复通知。
 */
class UpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val items = Follow.list(ctx)
        if (items.isEmpty()) return Result.success()

        val sources = SourceStore.list(ctx).associateBy { it.id }
        val fresh = ArrayList<Pair<Follow.Item, Int>>()   // 有更新的：(条目, 新增数)
        // ★ 每轮只跑一批（最久没检查的优先）：WorkManager 给单个 worker 的上限是 10 分钟，
        // 原来"全部条目挨个请求"在名单大时会跑到一半被掐断，后面的书**永远不检查**，
        // 而且用户只看到"有的书会提醒、有的一直不提醒"。
        val batch = FollowPlan.select(items, System.currentTimeMillis())
        for (it in batch) {
            val src = sources[it.sourceId] ?: continue
            if (!src.enabled) continue
            val result = runCatching {
                val (_, chapters) = SourceEngine.detail(src, Book(name = it.title, bookUrl = it.bookUrl))
                chapters.size
            }
            val got = result.getOrNull()
            if (got == null) {
                // 源缺失/禁用在上面已 continue；这里只记 detail 抛错/拿不到结果的失败。
                FailureLog.record(ctx, "update", UpdateFailureMessage.format(it.title, result.exceptionOrNull()), -1, key = it.key)
                continue
            }
            // -1 表示第一次检查：只记基线，不报"更新了全部章"
            if (it.lastCount >= 0 && got > it.lastCount) {
                fresh.add(it to (got - it.lastCount))
            }
            Follow.update(ctx, it.key, got, if (it.lastCount >= 0 && got > it.lastCount) got - it.lastCount else 0)
        }

        if (fresh.isNotEmpty()) notifyUpdates(ctx, fresh)
        return Result.success()
    }

    private fun notifyUpdates(ctx: Context, fresh: List<Pair<Follow.Item, Int>>) {
        //）：锁定态不能把私密书的书名写进通知——
        // 通知会出现在**锁屏**上，比书架泄露得更直接。更新记账照旧（上面已做），只是不弹。
        val visible = fresh.filter { !PrivateShelf.isHidden(ctx, it.first.key) }
        if (visible.isEmpty()) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "追更提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "关注的漫画有新章节时提醒"
                }
            )
        }
        val parts = UpdateNotification.build(
            visible.map { it.first.title to it.second },
            singleSuffix = "更新了",
            multiNoun = "部漫画",
            moreNoun = "部",
        )

        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_discover)
            .setContentTitle(parts.title)
            .setContentText(parts.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(parts.body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFY_ID, n) }
    }

    companion object {
        const val CHANNEL = "follow_updates"
        private const val NOTIFY_ID = 1001
        private const val WORK_NAME = "follow_check"

        /** 重新按当前设置排期（设置里改间隔后调用） */
        fun reschedule(ctx: Context) {
            val interval = Prefs.followIntervalHours(ctx).coerceAtLeast(6).toLong()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (Prefs.followWifiOnly(ctx)) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .build()
            val req = PeriodicWorkRequestBuilder<UpdateWorker>(interval, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            runCatching {
                WorkManager.getInstance(ctx)
                    .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
            }
        }

        fun cancel(ctx: Context) {
            runCatching { WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME) }
        }
    }
}

/**
 * 追更 / 在线书更新通知的标题与条目摘要（纯逻辑，不绑 Context 与通知框架）。
 *
 * 两个 worker 原先各写一份拼接：条目上限、「…还有 N 部」后缀、书名兜底口径容易各漂
 * 一处。收口到这里，标题与正文由调用方按频道传后缀 / 总数词。空白书名兜底「未命名」，
 * 与全站书名口径一致，避免通知里出现「《》更新了」这种空书名。
 */
internal object UpdateNotification {
    data class Parts(val title: String, val body: String)

    /**
     * @param visible 已过可见性过滤的 (书名, 新增章数) 列表；调用方保证非空
     * @param singleSuffix 单本标题后缀（追更「更新了」/ 在线「有新章」）
     * @param multiNoun 多本标题的总数词（追更「部漫画」/ 在线「部在线漫画」）
     * @param moreNoun 正文尾行「还有 N」的单位（追更「部」/ 在线「部在线漫画」），
     *   与标题总数词同频道，避免标题写「在线漫画」、尾行仍泛称「部」
     */
    fun build(
        visible: List<Pair<String, Int>>,
        singleSuffix: String,
        multiNoun: String,
        moreNoun: String,
    ): Parts {
        val title = if (visible.size == 1) {
            "《${visible[0].first.ifBlank { "未命名" }}》$singleSuffix"
        } else {
            "${visible.size} ${multiNoun}更新了"
        }
        val body = visible.take(4).joinToString("\n") { (t, n) ->
            "《${t.ifBlank { "未命名" }}》 +$n 章"
        } + if (visible.size > 4) "\n…还有 ${visible.size - 4} $moreNoun" else ""
        return Parts(title, body)
    }
}
