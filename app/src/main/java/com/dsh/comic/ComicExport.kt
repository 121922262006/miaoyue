package com.dsh.comic

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * 导出健壮性构件（R59 / A-08）：多目标格式 + 同书并发租约 + 失败清理策略。
 *
 * - **租约**：按书 key 公平排队（同一本书的两笔导出串行，排队等待而不是并发写同一输出；不同书互不阻塞）。
 *   调用方在 IO 线程用 [withLease] 包住整次写出，异常也在 finally 里释放。
 * - **失败清理**：只清本次写到一半的输出（临时包 / 本次建的目录）；删不掉时返回路径让调用方给提示，
 *   不顺手删别人的文件。
 * - **格式**：[Format.CBZ] / [Format.ZIP] 都是单文件包（与 [CbzExport.write] 同一包结构，仅后缀不同，
 *   方便只认 `.zip` 的阅读器或自行解压）；[Format.FOLDER] 是原图文件夹（逐页落原始图片字节）。
 *
 * 纯 JVM：不碰 Android SDK，可直接单测。
 */
object ComicExport {

    enum class Format(val ext: String, val mime: String) {
        CBZ("cbz", "application/vnd.comicbook+zip"),
        ZIP("zip", "application/zip"),
        FOLDER("", ""),
    }

    /** 分享临时包落盘目录（`cacheDir/exports/`，与 `res/xml/file_paths.xml` 的 `exports` 对应）。 */
    const val SHARE_DIR = "exports"

    /** 按书 key 的公平锁表：同书串行、异书并发。 */
    class LeaseManager {
        private val locks = ConcurrentHashMap<String, ReentrantLock>()

        private fun lockOf(key: String): ReentrantLock =
            locks.computeIfAbsent(key) { ReentrantLock(true) }

        /** 阻塞取租约（排队等待）。同线程可重入。 */
        fun acquire(key: String) {
            lockOf(key).lock()
        }

        /** 释放租约（必须在 acquire 成功后调用）。 */
        fun release(key: String) {
            lockOf(key).unlock()
        }

        /** 不等待地试取（用于测试与「正在导出」判定）。 */
        fun tryAcquire(key: String): Boolean = lockOf(key).tryLock()

        /** 当前是否有人持有该书租约。 */
        fun isHeld(key: String): Boolean = lockOf(key).isLocked
    }

    val lease = LeaseManager()

    /** 取租约执行 [block]，无论成功或抛异常都在 finally 释放。 */
    fun <T> withLease(key: String, block: () -> T): T {
        lease.acquire(key)
        try {
            return block()
        } finally {
            lease.release(key)
        }
    }

    /** 失败清理结果：成功删掉 → `deleted=true`；删不掉 → 带 `leftoverPath` 给用户提示。 */
    data class Cleanup(val deleted: Boolean, val leftoverPath: String?)

    /**
     * 只删本次写到一半的输出。
     * @param path 本次输出的人可读定位（uri / 文件路径；null 表示没有需要清的东西）
     * @param delete 真正执行删除的回调（返回是否删掉）
     */
    fun cleanupOnFailure(path: String?, delete: () -> Boolean): Cleanup {
        if (path == null) return Cleanup(true, null)
        return try {
            if (delete()) Cleanup(true, null) else Cleanup(false, path)
        } catch (t: Throwable) {
            Cleanup(false, path)
        }
    }

    /**
     * 导出目标文件名：CBZ → `书名.cbz`、ZIP → `书名.zip`、FOLDER → `书名`（目录名）。
     *
     * R105：支持命名模板（[ExportNameTemplate]）；[template] 为空时等价于默认 `{title}`，
     * 与旧版命名完全一致。
     */
    fun fileName(
        title: String,
        format: Format,
        template: String = "",
        author: String = "",
        date: String = "",
    ): String {
        val base = ExportNameTemplate.render(
            template,
            ExportNameTemplate.Context(title = title, author = author, date = date),
            CbzExport.TITLE_SAFE_MAX,
        )
        return when (format) {
            Format.ZIP -> "$base.zip"
            Format.FOLDER -> base
            Format.CBZ -> "$base.cbz"
        }
    }

    /** 原图文件夹导出的页文件名（与 CBZ 包内页名同零填充口径，扩展名由页字节嗅探）。 */
    fun folderPageNames(total: Int, extOf: (Int) -> String): List<String> =
        (0 until total).map { CbzExport.pageName(it + 1, total, extOf(it)) }

    /** 导出失败提示：删掉了只说失败原因；没删掉补一句手动清理路径。 */
    fun failureMessage(err: String?, cleanup: Cleanup): String {
        val base = "导出失败：" + (err?.takeIf { it.isNotBlank() } ?: "文件不可读")
        if (cleanup.deleted) return base
        return "$base；半成品删不掉，请手动清理：${cleanup.leftoverPath ?: ""}"
    }
}
