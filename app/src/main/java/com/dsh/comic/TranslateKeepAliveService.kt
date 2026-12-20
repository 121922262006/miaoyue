package com.dsh.comic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 整章翻译的**前台保活服务**。
 *
 * 它本身不跑任务：任务跑在 [AppScope] 里，本服务只把进程提到前台优先级，
 * 让用户切走 / 锁屏后系统不回收进程，整章翻译不会被「退出 App 即中断」打断。
 * 进度通过同一个 [NOTIF_ID] 的通知原地更新（[update]），不额外弹通知。
 *
 * 断点仍由 [com.dsh.comic.tasks.TranslateRunner] 每页原子写 `task.json`：
 * 就算进程真被系统杀掉，重进阅读器也能从断点继续。
 */
class TranslateKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        // **必须在 onCreate 里就 startForeground**。
        //
        // 真机崩溃（0.13.79）：`ForegroundServiceDidNotStartInTimeException:
        // Context.startForegroundService did not then call Service.startForeground`。
        // 系统给 5 秒窗口，原来放在 onStartCommand 里；冷启动（刚 force-stop 完）
        // 主线程还在装载 Activity/列表，onStartCommand 被推迟 → 窗口过 → 进程被杀。
        //
        // 挪到 onCreate 是最早能调的位置，窗口内几乎必然完成。
        // onStartCommand 里保留一次（幂等），兼容「服务已存在再 start 一次」的情况。
        goForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        return START_NOT_STICKY
    }

    /** 提前台 + 发通知；幂等，重复调用无副作用。 */
    private fun goForeground() {
        val n = buildNotification(this, "整章翻译进行中…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    companion object {
        private const val CHANNEL = "translate_task"
        private const val NOTIF_ID = 0x7A11

        /**
         * 保活引用计数：队列 Runner 与阅读器章节翻译是两条独立链路，可能同时在跑。
         * 任一条收尾都调 [stop]，只有计数从 1→0（最后一个消费者结束）才真停服务，
         * 避免一侧收尾把另一侧还在跑的保活服务误停掉。
         */
        private val refLock = Any()
        @Volatile private var keepAliveRefs = 0

        /** 引用计数纯转移：acquire 加一，release 减一并夹到非负。便于单测钉边界。 */
        internal fun nextKeepAliveCount(current: Int, acquire: Boolean): Int =
            if (acquire) current + 1 else (current - 1).coerceAtLeast(0)

        /**
         * 在**任务开始前**由阅读器调用（此时在前台，允许启前台服务）。
         *
         * Android 13+ **通知权限未授时不启服务**：部分 ROM 会在系统权限对话框弹出期间
         * 推迟前台服务的创建，`startForeground` 的 ~5s 窗口一过直接
         * `ForegroundServiceDidNotStartInTimeException` 闪退（真机 17:25 实录）。
         * 此时降级为纯进程内运行 —— 任务照跑，被杀靠 `task.json` 断点续；
         * 用户授权过一次之后，后续整章都能享受保活。
         */
        fun start(ctx: Context) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            synchronized(refLock) { keepAliveRefs = nextKeepAliveCount(keepAliveRefs, acquire = true) }
            runCatching {
                ContextCompat.startForegroundService(
                    ctx, Intent(ctx, TranslateKeepAliveService::class.java)
                )
            }
        }

        /** 任务结束 / 取消 / 异常时调用；幂等。引用计数归 0 才真停服务。 */
        fun stop(ctx: Context) {
            val last = synchronized(refLock) {
                keepAliveRefs = nextKeepAliveCount(keepAliveRefs, acquire = false)
                keepAliveRefs
            }
            if (last == 0) runCatching { ctx.stopService(Intent(ctx, TranslateKeepAliveService::class.java)) }
        }

        /** 原地更新进度通知（无通知权限时静默失败，不影响任务本身）。 */
        fun update(ctx: Context, text: String) {
            runCatching {
                ensureChannel(ctx)
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(ctx, text))
            }
        }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL) != null) return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "整章翻译", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }

        private fun buildNotification(ctx: Context, text: String): Notification =
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle("喵阅 · 整章翻译")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
    }
}
