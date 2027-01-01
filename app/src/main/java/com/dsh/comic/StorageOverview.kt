package com.dsh.comic

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * R78 / A-10：按域扫描应用存储（后台线程），供缓存页「存储分域」展示与清理入口使用。
 *
 * 只做一次浅层聚合：枚举 `filesDir` / `cacheDir` 的顶层条目，目录逐文件累计字节与个数；
 * 归类全部交给纯逻辑 [StorageDomains]（唯一口径）。异常一律吞掉（统计失败不该让缓存页崩），
 * 失败时返回全 0 的 [StorageDomains.normalize] 列表。
 *
 * 与 [ComicCache.orphans] / [StorageAudit] 的分工：它们管「索引与磁盘对账 / 孤儿回收」；
 * 这里只负责「每个域占了多少」，不做任何删除判断。
 */
object StorageOverview {

    /** 后台扫描一次，返回固定顺序（[StorageDomains.ORDER]）的域占用列表。 */
    suspend fun scan(ctx: Context): List<StorageDomains.Slice> = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val acc = HashMap<StorageDomains.Zone, LongArray>() // [bytes, files]
        fun add(zone: StorageDomains.Zone, bytes: Long, files: Int) {
            val cur = acc.getOrPut(zone) { LongArray(2) }
            cur[0] += bytes
            cur[1] += files.toLong()
        }
        fun walkRoot(root: File?, classify: (String) -> StorageDomains.Zone) {
            val kids = runCatching { root?.listFiles() }.getOrNull() ?: return
            for (k in kids) {
                val zone = classify(k.name)
                runCatching {
                    if (k.isDirectory) {
                        var bytes = 0L
                        var files = 0
                        k.walkTopDown().forEach { f ->
                            if (f.isFile) {
                                bytes += f.length()
                                files++
                            }
                        }
                        add(zone, bytes, files)
                    } else if (k.isFile) {
                        add(zone, k.length(), 1)
                    }
                }
            }
        }
        runCatching {
            acc.clear()
            walkRoot(app.filesDir, StorageDomains::classifyFilesRoot)
            walkRoot(app.cacheDir, StorageDomains::classifyCacheRoot)
        }
        StorageDomains.normalize(
            acc.map { (z, v) -> StorageDomains.Slice(z, v[0], v[1].toInt()) }
        )
    }

    /**
     * 清空**某一个**可再生成缓存域，返回释放的字节数。
     * - [StorageDomains.Zone.EXPORTS]：只删 `cacheDir/exports`；
     * - [StorageDomains.Zone.TEMP]：删 `cacheDir` 下除 `exports` 外的其余临时文件；
     * - 其它域一律不动（返回 0）—— **绝不**碰 `filesDir` 下任何用户数据（漫画 / 小说 / 译文 / 备份 / 封面）。
     */
    suspend fun clearZone(ctx: Context, zone: StorageDomains.Zone): Long = withContext(Dispatchers.IO) {
        if (!zone.cleanable || zone == StorageDomains.Zone.COVERS) return@withContext 0L
        val app = ctx.applicationContext
        val cacheDir = app.cacheDir ?: return@withContext 0L
        val root = if (zone == StorageDomains.Zone.EXPORTS) File(cacheDir, "exports") else cacheDir
        var freed = 0L
        runCatching {
            val kids = root.listFiles() ?: return@runCatching
            for (k in kids) {
                if (zone == StorageDomains.Zone.TEMP && k.name.equals("exports", ignoreCase = true)) continue
                var bytes = 0L
                runCatching {
                    if (k.isDirectory) {
                        k.walkTopDown().forEach { f -> if (f.isFile) bytes += f.length() }
                        k.deleteRecursively()
                    } else {
                        bytes = k.length()
                        k.delete()
                    }
                }
                freed += bytes
            }
        }
        freed
    }
}
