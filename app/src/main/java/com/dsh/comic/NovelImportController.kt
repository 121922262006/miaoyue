package com.dsh.comic

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.LifecycleCoroutineScope
import com.dsh.comic.novel.NovelImporter
import com.dsh.comic.novel.NovelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 小说导入控制器（N1 / v0.13.461）：SAF 多选 → 逐本复制解析 → 汇总提示 + 失败清单。
 *
 * 失败清单的文案 / 复制格式直接复用 [ImportFailure] / [formatImportFailureLines] /
 * [formatImportFailureCopy]，与漫画导入保持同一套交互；但底层完全走 [NovelImporter]，
 * 不触碰 `ComicCache` / `Dedup` / `ShelfMeta`。
 */
class NovelImportController(
    private val activity: Activity,
    private val scope: LifecycleCoroutineScope,
    private val onFinished: () -> Unit,
) {

    /** 查询 SAF 文档的显示名；失败退回 uri 最后一段。 */
    internal fun displayNameOf(uri: Uri): String {
        val fromProvider = runCatching {
            activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return fromProvider?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "未命名.txt"
    }

    fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val loader = Feedback.loading(activity, "正在导入 ${uris.size} 本小说…")
        scope.launch {
            // R7：显示名查询（contentResolver.query）与索引读取一起放 IO 线程，批量导入不再阻塞主线程
            val (existing, names) = withContext(Dispatchers.IO) {
                NovelStore.list(activity).map { it.id }.toMutableSet<String>() to uris.map { displayNameOf(it) }
            }
            var duplicates = 0
            var ok = 0
            val failed = ArrayList<ImportFailure>()
            var idx = 0
            for ((i, uri) in uris.withIndex()) {
                val name = names[i]
                val id = NovelStore.idOf(uri.toString())
                if (id in existing) {
                    duplicates++
                    continue
                }
                idx++
                loader.setText("($idx/${uris.size})  $name")
                // R7：协程取消原样抛出（不用 runCatching 吞成失败项），离开页面即停止后续导入
                val result = try {
                    Result.success(
                        withContext(Dispatchers.IO) {
                            NovelImporter.import(activity, name, uri.toString()) {
                                activity.contentResolver.openInputStream(uri)
                            }
                        }
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (result.isSuccess) {
                    ok++
                    existing += id
                } else {
                    val t = result.exceptionOrNull()
                    val reason = when {
                        t is com.dsh.comic.novel.NovelParseException && !t.message.isNullOrBlank() -> t.message!!
                        t?.message?.isNotBlank() == true -> t.message!!
                        else -> "文件不可读或已损坏"
                    }
                    // 内容指纹命中的重复（同文件不同 URI / 同批重复）按「已存在」计数，不算失败
                    if (reason == NovelImporter.FAIL_EXISTS) {
                        duplicates++
                        existing += id
                    } else {
                        failed.add(ImportFailure(name, reason))
                    }
                }
            }
            loader.dismiss()
            onFinished()
            val dupSuffix = if (duplicates > 0) "（${duplicates} 本已存在）" else ""
            when {
                ok > 0 -> Feedback.ok(
                    activity,
                    if (failed.isEmpty()) "导入完成：$ok 本已加入小说书架$dupSuffix"
                    else "导入 $ok 本，${failed.size} 本失败$dupSuffix",
                )
                failed.isEmpty() -> Feedback.info(activity, importNoNewSummary(uris.size, duplicates))
                else -> Feedback.err(activity, "导入失败：${failed.size} 本没导进来")
            }
            if (failed.isNotEmpty()) showFailures(failed.toList())
        }
    }

    private fun showFailures(all: List<ImportFailure>) {
        val builder = AlertDialog.Builder(activity)
            .setTitle("这些小说没导进来（${all.size} 本）")
            .setMessage(formatImportFailureLines(all))
            .setPositiveButton("复制清单") { _, _ ->
                copyFailureList(all)
                Feedback.ok(activity, "已复制 ${all.size} 本失败清单")
            }
            .setNegativeButton("关闭", null)
        if (all.size > IMPORT_FAILURE_SHOW_LIMIT) {
            builder.setNeutralButton("查看全部") { _, _ ->
                AlertDialog.Builder(activity)
                    .setTitle("全部失败文件（${all.size} 本）")
                    .setMessage(formatImportFailureCopy(all))
                    .setPositiveButton("关闭", null)
                    .show()
            }
        }
        builder.show()
    }

    private fun copyFailureList(failures: List<ImportFailure>) {
        runCatching {
            val cm = activity.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(
                ClipData.newPlainText("小说导入失败清单", formatImportFailureCopy(failures))
            )
        }
    }
}
