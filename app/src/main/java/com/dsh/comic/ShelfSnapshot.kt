package com.dsh.comic

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 上次扫描结果的**快照**（`shelf_snapshot.json`）。
 *
 * ## 为什么需要它
 * 书架的数据来源是 `LibraryScanner.scan()` —— 一次 **SAF 目录树遍历**：
 * 每个 `DocumentFile` 的方法（`name`/`isDirectory`/`length`）都是一次
 * ContentResolver 查询，500 本书就是上千次。这个代价**每次冷启动都要付一遍**，
 * 而首屏在那之前是空的 —— 用户看到的是「空白书架 + 一个"正在扫描漫画…"的模态框」。
 *
 * 快照把"上次扫描到的书单"落盘，启动时先拿它把书架画出来（封面走 `CoverLoader`
 * 的磁盘缓存，秒出），真正的扫描在后台跑完再替换。用户感受从
 * 「等扫描」变成「书架直接在那儿」。
 *
 * ## 它不是数据源，只是缓存
 * - **只在扫描成功后写**，所以永远不会比真实书架更"新"；
 * - 读失败 / 文件损坏 / 版本不符 → 返回空列表，行为与没有快照时完全一致；
 * - 过期条目（书被删了）会多显示一会儿，扫描完成后自然消失。
 *   这比"启动先空一屏"好得多，也是所有漫画阅读器的通行做法。
 *
 * ## 为什么不用 `ComicCache`
 * `ComicCache` 记的是**已收进应用私有目录**的副本，而这里要的是
 * "用户那个文件夹里有什么" —— 两回事。合并逻辑仍在 `mergeLibrary` 里，
 * 快照只是喂给它的 `scanned` 参数。
 */
object ShelfSnapshot {

    private const val FILE = "shelf_snapshot.json"
    private const val VERSION = 1

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /** 扫描成功后调用。失败静默：快照丢了只是下次启动慢一点。 */
    fun save(ctx: Context, comics: List<Comic>) {
        runCatching {
            val arr = JSONArray()
            for (c in comics) {
                arr.put(
                    JSONObject().apply {
                        put("uri", c.uri.toString())
                        put("title", c.title)
                        put("kind", c.kind.name)
                        put("pageCount", c.pageCount)
                        put("bytes", c.sizeBytes)
                    }
                )
            }
            AtomicWrite.write(
                file(ctx),
                JSONObject().apply {
                    put("version", VERSION)
                    put("items", arr)
                }.toString()
            )
        }
    }

    /**
     * 读快照。任何异常/缺字段/版本不符都返回空列表 ——
     * 调用方拿到空列表时的行为必须与"没有这个功能"一致。
     */
    fun load(ctx: Context): List<Comic> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            val root = JSONObject(f.readText())
            if (root.optInt("version") != VERSION) return emptyList()
            val arr = root.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<Comic>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val uri = o.optString("uri")
                if (uri.isEmpty()) continue
                val kind = runCatching { Comic.Kind.valueOf(o.optString("kind")) }.getOrNull() ?: continue
                out.add(
                    Comic(
                        uri = Uri.parse(uri),
                        title = o.optString("title"),
                        kind = kind,
                        pageCount = o.optInt("pageCount"),
                        sizeBytes = o.optLong("bytes"),
                        cached = false,
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }
}
