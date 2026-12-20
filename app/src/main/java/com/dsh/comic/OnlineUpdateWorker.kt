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
 * 在线书更新检查：替「你抓过章节的在线书」盯着有没有新章。
 *
 * 与 [UpdateWorker]（追更）的关系：**同一套机制、两个名单**。
 * 追更管"我主动关注的"，这里管"我下载过的"（见 [OnlineBooks] 的说明）。
 * 刻意分成两个 worker / 两个频道 / 两个间隔，用户能分别关：
 * 有人只想要自己关注的，不想被"下载过的书"打扰。
 *
 * 只比对**章节总数**，不抓正文（同追更的取舍：省流量、失败面小）。
 */
class OnlineUpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!Prefs.onlineUpdateEnabled(ctx)) return Result.success()
        val items = OnlineBooks.list(ctx)
        if (items.isEmpty()) return Result.success()

        val sources = SourceStore.list(ctx).associateBy { it.id }
        val fresh = ArrayList<Pair<OnlineBooks.Item, Int>>()
        val now = System.currentTimeMillis()
        // 最久没检查的优先 + 单轮上限（同 FollowPlan 的理由：防单轮 10 分钟超时 + 防饿死）。
        // 开了智能调度就按每本书的更新节奏筛——没到预测时间的不发请求（名单为空=本轮直接收工）。
        val smart = Prefs.onlineSmartUpdate(ctx)
        val intervalMs = Prefs.onlineUpdateIntervalHours(ctx).toLong() * 60 * 60 * 1000
        val batch = if (smart) OnlineBooks.selectSmart(items, now, intervalMs)
        else OnlineBooks.select(items, now)
        var checked = 0
        var failed = 0
        for (it in batch) {
            val src = sources[it.sourceId] ?: continue
            if (!src.enabled) continue
            val result = runCatching {
                val (_, chapters) = SourceEngine.detail(src, Book(name = it.title, bookUrl = it.bookUrl))
                chapters.size
            }
            val got = result.getOrNull()
            if (got == null) {
                failed++
                // 源缺失/禁用在上面已 continue；这里只记 detail 抛错/拿不到结果的失败。
                FailureLog.record(ctx, "update", UpdateFailureMessage.format(it.title, result.exceptionOrNull()), -1, key = it.key)
                continue
            }
            checked++
            val freshN = it.freshCount(got)
            if (freshN > 0) fresh.add(it to freshN)
            OnlineBooks.update(ctx, it.key, got, freshN)
        }

        // 回写摘要：设置页那行能看到"上次检查了几本、发现几本有更新"
        runCatching {
            Prefs.setOnlineLastSummary(
                ctx,
                OnlineUpdateSummary.compose(checked, failed, fresh.size, shortTime(), batch.isEmpty()),
            )
        }

        if (fresh.isNotEmpty()) notifyUpdates(ctx, fresh)
        return Result.success()
    }

    private fun shortTime(): String {
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        return fmt.format(java.util.Date())
    }

    private fun notifyUpdates(ctx: Context, fresh: List<Pair<OnlineBooks.Item, Int>>) {
        //）：锁定态不把私密在线书的书名写进通知（通知上锁屏，更直接）
        val visible = fresh.filter { !PrivateShelf.isHidden(ctx, it.first.key) }
        if (visible.isEmpty()) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "在线书更新", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "你下载过的在线漫画有新章节时提醒"
                }
            )
        }
        val title = if (visible.size == 1) "《${visible[0].first.title}》有新章" else "${visible.size} 部在线漫画更新了"
        val text = visible.take(4).joinToString("\n") { (it, n) -> "《${it.title}》 +$n 章" } +
            if (visible.size > 4) "\n…还有 ${visible.size - 4} 部" else ""

        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_discover)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFY_ID, n) }
    }

    companion object {
        const val CHANNEL = "online_updates"
        private const val NOTIFY_ID = 1002
        private const val WORK_NAME = "online_update_check"

        /** 按当前设置重新排期（改间隔/开关时调用）。关了就取消。 */
        fun reschedule(ctx: Context) {
            if (!Prefs.onlineUpdateEnabled(ctx)) {
                cancel(ctx)
                return
            }
            val interval = Prefs.onlineUpdateIntervalHours(ctx).coerceAtLeast(6).toLong()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<OnlineUpdateWorker>(interval, TimeUnit.HOURS)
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
 * 一轮在线书检查的摘要文案分拣（纯逻辑，不碰 Context / WorkManager）。
 *
 * 口径：
 * - 名单为空 / 智能调度全部未到期（[batchEmpty]）：沿用「按更新规律，暂无到期的书」；
 * - 全失败（checked=0, failed>0）：「检查 0 部 · K 部失败（稍后重试）」；
 * - 有成功无失败、无新章：沿用「检查 N 部 · 暂无新章」；
 * - 有成功、有失败、无新章：「检查 N 部 · 暂无新章 · K 部失败（稍后重试）」；
 * - 有成功、有新章（无论有无失败）：「检查 N 部 · M 部有新章」，有失败再追加「· K 部失败（稍后重试）」。
 *
 * 无失败两档（暂无新章 / 有新章）的文案与改前逐字一致，不回归。
 */
internal object OnlineUpdateSummary {

    fun compose(
        checked: Int,
        failed: Int,
        fresh: Int,
        stamp: String,
        batchEmpty: Boolean,
    ): String {
        // 计数钳位：负值按 0；有新章数不能超过成功检查数（checked=0 时 fresh 收敛为 0，
        // 绝不拼出「检查 0 部 · M 部有新章」这种自相矛盾的摘要）。
        val checkedC = checked.coerceAtLeast(0)
        val failedC = failed.coerceAtLeast(0)
        val freshC = fresh.coerceAtLeast(0).coerceAtMost(checkedC)
        if (batchEmpty) return "$stamp 按更新规律，暂无到期的书"
        if (checkedC == 0 && failedC > 0) return "$stamp 检查 0 部 · $failedC 部失败（稍后重试）"
        val freshPart = if (freshC > 0) " · ${freshC} 部有新章" else " · 暂无新章"
        val failPart = if (failedC > 0) " · ${failedC} 部失败（稍后重试）" else ""
        return "$stamp 检查 $checkedC 部$freshPart$failPart"
    }
}
