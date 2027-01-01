package com.dsh.comic

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 更新包（APK）的**应用内下载与安装**。
 *
 * ## 为什么要有它
 * 更新检查（[UpdateChecker]）只解决"知道有新版"，原来"去下载"是跳浏览器开
 * Release 页 —— 27 MB 的包国内直连 GitHub 实测 ~50 KB/s，用户多半下不完；
 * 镜像站（gh-proxy.com）实测 MB/s 级。检查更新的 API 早就配了镜像兜底，
 * 但大文件的 URL 选择策略与 API 相反（见 [UpdateChecker.downloadUrls]），
 * 所以下载必须单独一路，不能共用 API 的"直连优先"。
 *
 * ## 复用而不是抄 LlmModelManager
 * 下载主体（.part 续传 / 206 判断 / 协作式取消 / 校验后才改名）与
 * [com.dsh.comic.llm.LlmModelManager] 是同一套模式，但两边校验物不同
 * （GGUF 文件头 vs sha256+精确大小），且包名/目录/超时都不一样 ——
 * 与其抽一个"万能下载器"让两边都迁就，不如各自持有清晰的实现。
 * 进度文案（百分比+速度）直接复用 [com.dsh.comic.llm.LlmModelManager.fmtProgress]。
 *
 * ## 落盘位置与安装
 * `<files>/update/`（内部存储，免权限）。包留在这里直到被下一次下载覆盖
 * （同名 asset 名天然区分 ABI，校验通过才改名落盘）；授权后回来点版本能直接
 * 复用已校验的包安装，不用重下。FileProvider 只暴露 `update/` 这一个子目录
 * （见 res/xml/file_paths.xml），不把整个 filesDir 开给安装器。
 */
object UpdateDownloader {

    private const val PART_SUFFIX = ".part"

    /** 下载目录：<files>/update/。 */
    fun dir(ctx: Context): File = File(ctx.filesDir, "update")

    /** 正式落盘文件（以资产名命名，天然带版本号，旧版本包不会被新包覆盖混淆）。 */
    fun file(ctx: Context, asset: UpdateChecker.Apk): File = File(dir(ctx), asset.name)

    /**
     * 是否已经下载好（存在、大小与资产声明一致，且 sha256 匹配）。
     *
     * ★ 2026-12-20：原来只校验 size。一旦去掉「开新下载前 cleanup」，旧版本
     * 残留包（同名 app-<abi>-release.apk）若与新包大小恰好相同，就会被当成
     * 已下载装成旧版本。复用缓存必须先做完整校验，不能只信大小。
     */
    fun isReady(ctx: Context, asset: UpdateChecker.Apk): Boolean =
        contentMatches(file(ctx, asset), asset)

    /**
     * 落盘文件是否与资产声明一致（大小 + sha256）。抽成纯函数便于单测锁住
     * 「同大小不同内容必须判否」这条边界 —— 旧包误装就栽在这条上。
     */
    fun contentMatches(f: File, asset: UpdateChecker.Apk): Boolean {
        if (asset.size <= 0 || !f.isFile || f.length() != asset.size) return false
        if (asset.sha256.isBlank()) return true     // 资产没给摘要时退回只看大小
        return runCatching { sha256Hex(f).equals(asset.sha256, ignoreCase = true) }
            .getOrDefault(false)
    }

    /** .part 半截文件的已下载字节数（取消时给用户看"已保留多少"，可续传）。 */
    fun partBytes(ctx: Context, asset: UpdateChecker.Apk): Long {
        val p = File(file(ctx, asset).path + PART_SUFFIX)
        return if (p.isFile) p.length() else 0L
    }

    /** 下载结果。 */
    sealed interface Result {
        data class Ok(val file: File) : Result
        data class Failed(val reason: String, val keptPartial: Boolean) : Result
    }

    /** 当前活动的连接；「取消」按钮断开它，让阻塞在 read() 里的下载立刻退出。 */
    @Volatile
    private var activeConn: HttpURLConnection? = null

    fun cancelActiveDownload() {
        runCatching { activeConn?.disconnect() }
    }

    /**
     * 下载更新包。镜像在前、直连兜底（[UpdateChecker.downloadUrls]）；
     * 镜像返回 403/限流等非 2xx 时换下一个源，**不**把半截镜像数据留给直连续传
     * （两源内容相同，续传没有意义，还会让进度条从 90% 跳回 30% 显得像 bug）。
     */
    suspend fun download(
        ctx: Context,
        asset: UpdateChecker.Apk,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Result = withContext(Dispatchers.IO) {
        dir(ctx).mkdirs()
        val dest = file(ctx, asset)
        val part = File(dest.path + PART_SUFFIX)
        var conn: HttpURLConnection? = null
        try {
            for (url in UpdateChecker.downloadUrls(asset.url)) {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "miaoyue-android-update")
                }
                activeConn = conn

                val candidate = part.takeIf { it.exists() && it.length() > 0 }
                if (candidate != null) conn.setRequestProperty("Range", "bytes=${candidate.length()}-")

                val code = conn.responseCode
                // 镜像站限流/拦截常见 403/429；换源重试，清掉该源产生的半截数据
                if (code !in 200..299) {
                    if (candidate != null) runCatching { part.delete() }
                    conn.disconnect()
                    activeConn = null
                    continue
                }

                return@withContext streamToFile(conn, part, candidate != null, asset, onProgress)
            }
            Result.Failed("两个源都连不上（镜像限流或断网），稍后再试", false)
        } catch (t: Throwable) {
            // 取消（点「取消」断开连接）原样抛出，不伪装成下载失败
            currentCoroutineContext().ensureActive()
            Result.Failed("下载失败（${t.javaClass.simpleName}）", part.exists())
        } finally {
            if (activeConn === conn) activeConn = null
            conn?.disconnect()
        }
    }

    /** 把响应体写入 .part（续传判定见 [UpdateResumePlan]：206 且 Content-Range 起点与半截长度一致才接着写）。 */
    private suspend fun streamToFile(
        conn: HttpURLConnection,
        part: File,
        hasCandidate: Boolean,
        asset: UpdateChecker.Apk,
        onProgress: (Long, Long) -> Unit,
    ): Result {
        val plan = UpdateResumePlan.plan(
            hasPartial = hasCandidate,
            partialLength = if (hasCandidate) part.length() else 0L,
            responseCode = conn.responseCode,
            contentRangeStart = UpdateResumePlan.parseContentRangeStart(conn.getHeaderField("Content-Range")),
        )
        val resuming = plan.action == UpdateResumePlan.Action.APPEND
        if (hasCandidate && !resuming) runCatching { part.delete() }
        val resumeFrom = plan.resumeFrom

        val reported = conn.contentLengthLong
        val total = when {
            reported > 0 && resuming -> reported + resumeFrom
            reported > 0 -> reported
            else -> -1L
        }
        val totalForProgress = if (total > 0) total else maxOf(resumeFrom, asset.size)

        try {
            conn.inputStream.use { ins ->
                FileOutputStream(part, resuming).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var got = resumeFrom
                    onProgress(got, totalForProgress)
                    while (true) {
                        // 协作式取消：cancelActiveDownload 断开连接后 read() 抛 IOException，
                        // ensureActive 再兜住纯协程取消；.part 保留，重试可续传
                        currentCoroutineContext().ensureActive()
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        onProgress(got, totalForProgress)
                    }
                }
            }
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            return Result.Failed("下载中断（${t.javaClass.simpleName}），重试可续传", true)
        }

        // - ----- ---- 校验（全过才改名就位） - ----- ----
        if (asset.size > 0 && part.length() != asset.size) {
            runCatching { part.delete() }
            return Result.Failed(
                "下到 ${fmtBytes(part.length())}，预期 ${fmtBytes(asset.size)}（大小对不上，已删除）",
                false,
            )
        }
        if (asset.sha256.isNotBlank()) {
            val actual = sha256Hex(part)
            if (!actual.equals(asset.sha256, ignoreCase = true)) {
                runCatching { part.delete() }
                return Result.Failed("哈希校验不通过（文件已损坏，已删除）", false)
            }
        }

        val dest = File(part.path.removeSuffix(PART_SUFFIX))
        if (part.renameTo(dest)) return Result.Ok(dest)
        runCatching {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }.onFailure { return Result.Failed("写入失败（${it.javaClass.simpleName}）", true) }
        return Result.Ok(dest)
    }

    /** 流式 sha256。 */
    private fun sha256Hex(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return Hex.encode(md.digest())
    }

    /** 字节数 → 人话：直接复用 [Fmt.bytes]，口径与书架 / 缓存 / 模型下载各处一致，不再单独抄一份分级。 */
    fun fmtBytes(n: Long): String = Fmt.bytes(n)

    // - ----- ---- 安装 - ----- ----

    /**
     * 拉起系统安装器。
     *
     * @return true = 已把安装意图交给系统；false = 缺「安装未知应用」授权
     * （Android 8+），已引导用户去授权页 —— 授权是一次性的，回来重试即可。
     */
    fun install(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            runCatching {
                ctx.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ctx.packageName),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }

    /**
     * 清掉所有下载缓存（.part 残片 + 已落盘的正式包）。
     * 仅用于「换包 / 强制重下」的显式入口；日常流程不要再调 ——
     * 取消下载要留 .part 供续传、装完留正式包供授权后复用，见 [isReady]。
     */
    fun cleanup(ctx: Context) {
        runCatching { dir(ctx).listFiles()?.forEach { it.delete() } }
    }
}
