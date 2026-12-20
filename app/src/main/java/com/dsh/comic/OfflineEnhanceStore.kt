package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import java.io.File

/**
 * C1 离线预增强结果的**磁盘存储**（Android 胶水层）。
 *
 * 目录：`filesDir/offline/<md5(comicKey)>/<后端>_L<档位>/<页号>.jpg`
 * （默认后端 [OfflineEnhance.DEFAULT_BACKEND] 沿用旧路径 `L<档位>`，保证升级后已有结果继续有效）
 * 取名规则由 [OfflineEnhance] 的纯函数给出（有单测），这里只负责读写与清理。
 *
 * **后端 id 与档位都要进路径**：同页在「锐化 / CNN 超分 / 上色」下是三张完全不同的图，
 * 混在一个目录会互相覆盖。读写两端必须用**同一个后端 id**（都用 `EnhanceBackends.currentId`），
 * 否则表现为"离线预增强写了但读不到"。
 *
 * 格式选 **JPEG(q92)**：漫画线稿用 PNG 会膨胀到原图的数倍（磁盘吃不消），
 * 而 q92 的 JPEG 在阅读距离下与无损几乎无差。落盘走 `临时文件 → rename`
 * （与 [AtomicWrite] 同一套思路），写到一半被杀进程不会留下"半截图"。
 */
object OfflineEnhanceStore {

    /** 落盘 JPEG 质量。 */
    const val JPEG_QUALITY = 92

    /** 门禁拦下的页标记后缀（见 [isRejected]）。 */
    private const val REJECTED_SUFFIX = ".rejected"

    private fun root(ctx: Context): File = File(ctx.filesDir, OfflineEnhance.DIR)

    /** 某本书某后端某档位的目录（不保证存在）。 */
    fun dirFor(
        ctx: Context,
        comicKey: String,
        level: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): File = File(
        File(root(ctx), OfflineEnhance.dirName(comicKey)),
        OfflineEnhance.levelDir(backendId, level),
    )

    /** 某页的落盘文件（不保证存在）。 */
    fun fileFor(
        ctx: Context,
        comicKey: String,
        level: Int,
        index: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): File = File(dirFor(ctx, comicKey, level, backendId), OfflineEnhance.fileName(index))

    /** 这一页有没有已落盘的预增强结果。 */
    fun has(
        ctx: Context,
        comicKey: String,
        level: Int,
        index: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): Boolean = fileFor(ctx, comicKey, level, index, backendId).isFile

    /**
     * 这一页是否已被出书自检（[com.dsh.comic.color.BookQc]）判定「不落盘」。
     *
     * ## 为什么必须有这个标记
     * 门禁拦下的页不会产出 jpg，于是 `has` 恒为 false —— 下一轮会**重新增强一遍、
     * 再拦一次**。20 页样本里 9 页被挡，按一本 200 页、12s/页算，每轮白烧约 18 分钟算力，
     * 而且永远跑不完。标记存在即跳过，把"挡一次"变成"挡一次就记住"。
     *
     * ## 为什么是后缀而不是别的
     * 文件名形如 `12.jpg.rejected`：`countFor` 只数 `.jpg` 结尾、阅读端 `fileOrNull`
     * 也只看 `.jpg`，加这个后缀不会污染任何既有判据。清除预增强（[clearFor] / [clearAll]）
     * 会把它们一起删掉，所以换阈值重跑时不会残留。
     */
    fun isRejected(
        ctx: Context,
        comicKey: String,
        level: Int,
        index: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): Boolean = File(
        dirFor(ctx, comicKey, level, backendId),
        OfflineEnhance.fileName(index) + REJECTED_SUFFIX,
    ).isFile

    /** 记下「这页被门禁拦了」。空文件，只看存在性；写失败不影响主流程。 */
    fun markRejected(
        ctx: Context,
        comicKey: String,
        level: Int,
        index: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ) {
        runCatching {
            val dir = dirFor(ctx, comicKey, level, backendId)
            if (!dir.exists() && !dir.mkdirs()) return
            File(dir, OfflineEnhance.fileName(index) + REJECTED_SUFFIX).createNewFile()
        }
    }

    /**
     * 写入一页。**原子写**：先写 `.tmp` 再 rename，避免半截文件被当成有效结果读出来。
     *
     * @return 是否成功（失败不影响阅读——读不到就退回实时解码）
     */
    fun save(
        ctx: Context,
        comicKey: String,
        level: Int,
        index: Int,
        bmp: Bitmap,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): Boolean {
        val dir = dirFor(ctx, comicKey, level, backendId).apply { if (!exists() && !mkdirs()) return false }
        val dst = File(dir, OfflineEnhance.fileName(index))
        val tmp = File(dir, OfflineEnhance.fileName(index) + ".tmp")
        return try {
            tmp.outputStream().use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    // 压缩失败：临时文件不能留下，否则下次这页被跳过/拒绝时残片一直占磁盘。
                    runCatching { tmp.delete() }
                    return false
                }
            }
            // File.renameTo 在"目标已存在"时（部分系统）会失败：先删旧再改名
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.delete()
                return false
            }
            true
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    /**
     * 清掉上一次「写一半被杀」留下的 `.tmp` 残片（正常落盘的 `.jpg` / `.rejected` 不受影响）。
     *
     * 崩溃窗口：[save] 写完临时文件、rename 之前进程被杀，会留下半截 `.tmp`；读取端
     * [has] / [fileOrNull] / [countFor] 都只认 `.jpg`，不会误当有效结果，但残片会一直占
     * 磁盘、且被 [bytesFor] / [totalBytes] 计入占用。启动排期前顺手扫一遍即可。
     *
     * @return 删掉的 `.tmp` 个数
     */
    fun sweepOrphanTmp(ctx: Context): Int {
        val root = root(ctx)
        if (!root.isDirectory) return 0
        var removed = 0
        root.listFiles()?.forEach { comic ->
            comic.listFiles()?.forEach { tier ->
                tier.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".tmp")) {
                        if (runCatching { f.delete() }.getOrDefault(false)) removed++
                    }
                }
            }
        }
        return removed
    }

    /** 读一页的落盘文件（不解码，交给调用方；不存在返回 null）。 */
    fun fileOrNull(
        ctx: Context,
        comicKey: String,
        level: Int,
        index: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): File? = fileFor(ctx, comicKey, level, index, backendId).takeIf { it.isFile }

    /** 已落盘的页数（某后端某档位）。 */
    fun countFor(
        ctx: Context,
        comicKey: String,
        level: Int,
        backendId: String = OfflineEnhance.DEFAULT_BACKEND,
    ): Int = dirFor(ctx, comicKey, level, backendId)
        .listFiles()?.count { it.name.endsWith(".jpg") } ?: 0

    /** 某本书**全部档位**的占用字节。 */
    fun bytesFor(ctx: Context, comicKey: String): Long {
        val comicDir = File(root(ctx), OfflineEnhance.dirName(comicKey))
        if (!comicDir.isDirectory) return 0L
        var sum = 0L
        comicDir.listFiles()?.forEach { lvl ->
            lvl.listFiles()?.forEach { f -> sum += f.length() }
        }
        return sum
    }

    /** 全书占用（所有书）。 */
    fun totalBytes(ctx: Context): Long {
        val r = root(ctx)
        if (!r.isDirectory) return 0L
        var sum = 0L
        r.listFiles()?.forEach { comic ->
            comic.listFiles()?.forEach { lvl ->
                lvl.listFiles()?.forEach { f -> sum += f.length() }
            }
        }
        return sum
    }

    /** 删掉某本书的全部预增强结果（书被移出书库/换档位时调用）。返回释放的字节数。 */
    fun clearFor(ctx: Context, comicKey: String): Long {
        val comicDir = File(root(ctx), OfflineEnhance.dirName(comicKey))
        if (!comicDir.isDirectory) return 0L
        val freed = bytesFor(ctx, comicKey)
        comicDir.deleteRecursively()
        return freed
    }

    /** 删掉**全部**预增强结果（设置页「清除离线预增强」）。返回释放的字节数。 */
    fun clearAll(ctx: Context): Long {
        val r = root(ctx)
        if (!r.isDirectory) return 0L
        val freed = totalBytes(ctx)
        r.deleteRecursively()
        return freed
    }
}
