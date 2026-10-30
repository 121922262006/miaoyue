package com.dsh.comic

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃日志落盘（2026-10-30 新增）。
 *
 * ## 为什么需要
 * 这个 App 一直没有崩溃捕获 —— 排查全靠 `adb logcat -b crash`，而那要求
 * 「手机连着电脑 + 崩溃时正好在抓」。实际场景几乎不成立：用户在地铁上看漫画闪退，
 * 回家连上电脑时 logcat 早被冲掉了，最后只剩一句"刚才闪了一下"。
 *
 * 这里做三件最小的事：
 * 1. 装一个**串联**的 `UncaughtExceptionHandler` —— 先落盘，再交给系统原本的处理器
 *    （**必须交给它**，否则进程不会被正常杀掉、系统的崩溃对话框也不弹，
 *    表现成"卡住不动"，比崩溃更难查）；
 * 2. 落盘内容：时间、进程、线程、完整栈、版本号；
 * 3. 体积封顶（[MAX_BYTES]），超了从**最旧的**开始砍 —— 崩溃日志不是审计日志，
 *    留最近几次就够，不能反过来把用户存储吃掉。
 *
 * ## 为什么不用第三方（ACRA / Firebase Crashlytics）
 * 这个 App 的定位是「单机、无服务器、数据都在自己手机上」。上报到别人的服务器
 * 直接违背这条；ACRA 本地模式又要引一整套依赖。这里只要一个文件。
 */
object CrashLog {

    private const val FILE = "crash.log"

    /** 单文件上限：256 KB。一条完整栈通常 3~8 KB，够存几十次。 */
    const val MAX_BYTES = 256L * 1024

    /** 单次落盘最多保留多少字符（防某条异常栈里带巨大字符串把文件撑爆） */
    private const val MAX_ENTRY_CHARS = 32 * 1024

    @Volatile
    private var installed = false

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /** 在 `Application.onCreate` 里调用一次（幂等）。 */
    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            // 落盘这一步**绝不能再抛**：否则原始崩溃信息会丢，还会变成二次崩溃
            runCatching { record(app, e, thread) }
            // 交给系统原本的处理器（通常是 RuntimeInit 的 KillApplicationHandler）
            prev?.uncaughtException(thread, e)
        }
    }

    /**
     * 记一条（同步写盘）。
     *
     * 除了崩溃处理器，也可以给「捕获了但值得留证据」的地方用 —— 比如某个
     * `runCatching` 里吞掉的异常，事后想知道到底抛了什么。
     */
    fun record(ctx: Context, e: Throwable, thread: Thread = Thread.currentThread()) {
        val entry = format(
            thread, e, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
            System.currentTimeMillis()
        )
        val f = file(ctx)
        runCatching {
            if (f.exists() && f.length() + entry.length > MAX_BYTES) trim(f)
            f.appendText(entry)
        }
    }

    /** 超限时只保留后半段（最近的），并且从下一个条目边界开始，别把一条栈切两半。 */
    private fun trim(f: File) {
        runCatching {
            val text = f.readText()
            val half = text.substring(text.length / 2)
            // 从「===」分隔符处起，保证不截断半条栈
            val cut = half.indexOf(ENTRY_SEP).let { if (it >= 0) it else 0 }
            f.writeText(half.substring(cut))
        }
    }

    private const val ENTRY_SEP = "\n=== "

    /**
     * 生成一条日志文本。抽成纯函数是为了能单测（时间/栈格式不依赖 Android）。
     */
    fun format(
        thread: Thread,
        e: Throwable,
        versionName: String,
        versionCode: Int,
        now: Long,
    ): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(now))
        val sw = StringWriter()
        PrintWriter(sw).use { e.printStackTrace(it) }
        val stack = sw.toString().take(MAX_ENTRY_CHARS)
        return buildString {
            append(ENTRY_SEP)
            append(ts)
            append("  v").append(versionName).append(" (").append(versionCode).append(")")
            append("  sdk=").append(android.os.Build.VERSION.SDK_INT)
            append('\n')
            append("thread=").append(thread.name)
            append('\n')
            append(stack)
            if (!stack.endsWith("\n")) append('\n')
        }
    }

    /** 读全部日志（没有就是空串） */
    fun read(ctx: Context): String =
        runCatching { if (file(ctx).exists()) file(ctx).readText() else "" }.getOrDefault("")

    /** 日志里记了几次崩溃（按分隔符数） */
    fun count(ctx: Context): Int {
        val t = read(ctx)
        if (t.isBlank()) return 0
        return t.split(ENTRY_SEP).count { it.isNotBlank() }
    }

    fun bytes(ctx: Context): Long =
        runCatching { if (file(ctx).exists()) file(ctx).length() else 0L }.getOrDefault(0L)

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }
}
