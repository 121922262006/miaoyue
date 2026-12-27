package com.dsh.comic.source

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.dsh.comic.R
import kotlinx.coroutines.CompletableDeferred

/**
 * R44 / A-02：下载队列的**前台保活服务 + 唤醒锁**。
 *
 * - 服务本身不跑下载：任务跑在 [com.dsh.comic.DownloadQueue] 的进程级作用域里；本服务只把进程提到
 *   前台优先级（带常驻进度通知），并在首个任务开始到最后一个任务结束之间持有一把
 *   `PARTIAL_WAKE_LOCK`，避免锁屏后 CPU 休眠把下载协程挂住。
 * - 引用计数：多条任务并行时各自 [begin] / [stop]，只有计数 1→0（最后一个任务收尾）才真正
 *   `stopService` 并释放唤醒锁；队列清空即退出，不残留通知。
 * - **就绪门控**：首个任务 [begin] 返回一个 [CompletableDeferred]，服务在 `onCreate` 里
 *   调 `startForeground` 成功后 complete 它；队列侧 `withTimeoutOrNull(GATE_TIMEOUT_MS)` 等它，
 *   成功后才开始真正联网 IO —— 保证「进程还没提到前台就被系统冻结」的窗口尽量短；
 *   10s 超时（或服务启动失败 / 通知权限未授）则降级为进程内继续跑，不因系统限制把用户下载判失败。
 * - 服务被系统销毁（onDestroy）时释放唤醒锁并放行门控，避免队列协程永久等待。
 */
class DownloadKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        acquireLock(this)
        // 与整章翻译服务同理：onCreate 里立刻 startForeground，避免 5s 窗口超时崩溃。
        goForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseLock()
        markReady()
        super.onDestroy()
    }

    /** 提前台 + 更新通知；成功后放行就绪门控。幂等。 */
    private fun goForeground() {
        val n = buildNotification(this, statusText)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, n)
            }
        }.isSuccess
        // 成功或失败都放行门控：不能让下载协程空等 10s。
        markReady()
    }

    companion object {
        private const val CHANNEL = "download_task"
        private const val NOTIF_ID = 0x7A12
        private const val WAKE_TAG = "miaoyue:download"
        /** 唤醒锁兜底超时：即使某条异常路径漏了 stop，最长 2 小时后也会被系统收回。 */
        private const val WAKE_TIMEOUT_MS = 2 * 60 * 60 * 1000L
        /** 就绪门控超时：服务 `startForeground` 10s 内没回执就降级继续。 */
        const val GATE_TIMEOUT_MS = 10_000L

        private val lock = Any()
        @Volatile private var refs = 0
        @Volatile private var wakeLock: PowerManager.WakeLock? = null
        @Volatile private var gate: CompletableDeferred<Unit>? = null
        @Volatile private var statusText: String = ""
        @Volatile private var lastNotifiedText: String = ""

        /** 引用计数纯转移：acquire 加一，release 减一并夹到非负。便于单测钉边界。 */
        internal fun nextRefCount(current: Int, acquire: Boolean): Int =
            if (acquire) current + 1 else (current - 1).coerceAtLeast(0)

        /**
         * 是否应该启动前台服务（纯函数，便于单测）：Android 13+ 未授通知权限时不启，
         * 否则会因系统权限弹窗推迟前台服务创建而闪退（与翻译保活同一策略）。
         */
        internal fun shouldStartService(sdkInt: Int, notificationsGranted: Boolean): Boolean =
            sdkInt < 33 || notificationsGranted

        private fun canStartService(ctx: Context): Boolean {
            val granted = ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            return shouldStartService(Build.VERSION.SDK_INT, granted)
        }

        /**
         * 一条下载任务开始前调用：引用计数 +1；若是首条任务则启动前台服务并返回就绪门控。
         * 返回 null 表示无需等待（已有服务在跑 / 通知权限未授 / 启动失败，直接进程内跑）。
         */
        fun begin(ctx: Context, text: String = "正在准备下载…"): CompletableDeferred<Unit>? {
            synchronized(lock) {
                val first = refs == 0
                refs = nextRefCount(refs, acquire = true)
                statusText = text
                if (!first) return gate
                val d = CompletableDeferred<Unit>()
                gate = d
                lastNotifiedText = ""
                if (!canStartService(ctx)) {
                    // 未授通知权限：不启服务、直接放行（降级为进程内下载），仍可持有唤醒锁。
                    acquireLock(ctx)
                    d.complete(Unit)
                    return d
                }
                val started = runCatching {
                    ContextCompat.startForegroundService(
                        ctx.applicationContext, Intent(ctx.applicationContext, DownloadKeepAliveService::class.java)
                    )
                }.isSuccess
                if (!started) {
                    // Android 12+ 后台启动前台服务受限等：降级，不阻塞下载。
                    acquireLock(ctx)
                    d.complete(Unit)
                }
                return d
            }
        }

        /** 一条下载任务结束后调用；计数归 0 时停服务并释放唤醒锁。幂等。 */
        fun stop(ctx: Context) {
            val last = synchronized(lock) {
                refs = nextRefCount(refs, acquire = false)
                refs
            }
            if (last == 0) {
                releaseLock()
                synchronized(lock) {
                    gate = null
                    statusText = ""
                    lastNotifiedText = ""
                }
                runCatching { ctx.applicationContext.stopService(Intent(ctx.applicationContext, DownloadKeepAliveService::class.java)) }
            }
        }

        /** 原地更新进度通知（文本未变不重复 notify；无通知权限静默失败）。 */
        fun update(ctx: Context, text: String) {
            synchronized(lock) {
                statusText = text
                if (text == lastNotifiedText) return
                lastNotifiedText = text
            }
            runCatching {
                ensureChannel(ctx)
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(ctx, text))
            }
        }

        private fun markReady() {
            synchronized(lock) { gate?.complete(Unit) }
        }

        private fun acquireLock(ctx: Context) {
            synchronized(lock) {
                if (wakeLock?.isHeld == true) return
                runCatching {
                    val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                    val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)
                    wl.setReferenceCounted(false)
                    wl.acquire(WAKE_TIMEOUT_MS)
                    wakeLock = wl
                }
            }
        }

        private fun releaseLock() {
            synchronized(lock) {
                runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
                wakeLock = null
            }
        }

        /** 当前是否持有唤醒锁（仅测试/诊断用）。 */
        internal fun isWakeLockHeld(): Boolean = wakeLock?.isHeld == true

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL) != null) return
            val name = runCatching { ctx.getString(R.string.download_channel_name) }.getOrDefault("下载任务")
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }

        private fun buildNotification(ctx: Context, text: String): Notification {
            val title = runCatching { ctx.getString(R.string.download_notification_title) }.getOrDefault("喵阅 · 下载任务")
            val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            val pi = launch?.let {
                PendingIntent.getActivity(
                    ctx, 0, it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .apply { if (pi != null) setContentIntent(pi) }
                .build()
        }
    }
}