package com.dsh.comic

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 自动备份执行体（P0-8，2026-10-16）。
 *
 * 设计取舍：
 * - **WorkManager 周期任务**（默认 24h），不用前台服务/闹钟：系统会在合适的时间
 *   （充电、Wi-Fi、不卡 UI）批量执行，Doze 下也有窗口；杀进程也不丢排期。
 * - **不弹通知**：备份成功是"应该发生的事"，天天弹一次只会训练用户忽略通知。
 *   结果落在设置页「立即备份」那一行的副标题（上次：x 前），失败则时间戳不动，
 *   用户一看"上次：3 天前"就知道有问题。
 * - **写 App 内部目录**（见 [AutoBackup] 的说明）：永远可写、零权限。
 * - 失败返回 [Result.retry()]：WorkManager 会按退避策略重试，不需要自己做重试循环。
 */
class AutoBackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!Prefs.autoBackupOn(ctx)) return Result.success()
        return runCatching {
            // exportJson 只读 SharedPreferences 与几个 JSON 文件，几十毫秒级
            val text = Backup.exportJson(ctx)
            val dir = File(ctx.filesDir, DIR).apply { mkdirs() }
            // 原子写：写到一半被杀进程也不会留下"半截备份"（AtomicWrite 的既有保证）
            val f = File(dir, AutoBackup.fileName(System.currentTimeMillis()))
            if (!AtomicWrite.write(f, text)) error("写入失败：${f.path}")
            // 保留策略：只删自己的、超过保留份数的最旧文件
            val files = dir.listFiles()?.map { it.name to it.lastModified() } ?: emptyList()
            AutoBackup.selectPrune(files).forEach { name ->
                runCatching { File(dir, name).delete() }
            }
            Prefs.setLastAutoBackupAt(ctx, System.currentTimeMillis())
            Result.success()
        }.getOrElse {
            Result.retry()
        }
    }

    companion object {
        private const val DIR = "backups"
        private const val WORK_NAME = "auto_backup"

        /**
         * 按当前偏好排期（开 = 每 24h；关 = 取消）。
         *
         * 从未备份过时**顺手立即跑一次**：用户刚打开开关不该等 24 小时才知道它好不好用。
         * 失败时 lastAutoBackupAt 一直是 0，下次开 App 会再补一次（退避由 WorkManager 管）。
         *
         * ⚠ 必须是 **KEEP** 而不是 UPDATE：UPDATE 在"排期已存在"时会用新请求**顶掉**旧的，
         * 等于把 24 小时计时器**重置**。用户每天开 App 的话计时器天天归零，
         * 周期任务永远轮不到执行（只有"从未备份"那一次性任务跑过一次，之后再也不跑）。
         * 本任务的周期是固定的 24h，不存在"改设置要换排期"的场景，KEEP 语义正好。
         */
        fun reschedule(ctx: Context) {
            if (!Prefs.autoBackupOn(ctx)) {
                cancel(ctx)
                return
            }
            val req = PeriodicWorkRequestBuilder<AutoBackupWorker>(24, TimeUnit.HOURS)
                .build()
            runCatching {
                WorkManager.getInstance(ctx)
                    .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
            }
            if (Prefs.lastAutoBackupAt(ctx) <= 0L) runNow(ctx)
        }

        /** 立即备份一次（设置页「立即备份」入口；也用于开启时的第一次）。 */
        fun runNow(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<AutoBackupWorker>().build()
            runCatching { WorkManager.getInstance(ctx).enqueue(req) }
        }

        fun cancel(ctx: Context) {
            runCatching { WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME) }
        }
    }
}
