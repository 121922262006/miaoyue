package com.dsh.comic

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * 本地库元数据（P1-⑭）：读 / 写 ComicInfo.xml，并顺手补全离线副本的作者、系列与首图指纹。
 *
 * 为什么值得做：ComicInfo.xml 是本地漫画库的**事实标准**（Komga/Kavita/LANraragi 都认），
 * 读写它等于和整个生态交换元数据；而"刮削"的前置条件就是先能读这个文件。
 */
object ComicMeta {

    /**
     * 读取一本书的 ComicInfo。
     *
     * - ZIP/CBZ：读包内的 `ComicInfo.xml`（不同打包工具可能放在子目录里）；
     * - 文件夹：读目录下的 `ComicInfo.xml`；
     * - PDF：不支持（PDF 有自己的元数据体系，这里不做）。
     */
    fun readComicInfo(ctx: Context, comic: Comic): ComicInfo? {
        val xml = when (comic.kind) {
            Comic.Kind.ZIP, Comic.Kind.RAR -> runCatching {
                ZipArchive.open(ctx, comic.uri).use { z ->
                    z.readEntryByName(ComicInfoFile.FILE_NAME)?.toString(Charsets.UTF_8)
                }
            }.getOrNull()

            Comic.Kind.FOLDER -> runCatching {
                val dir = DocumentFile.fromTreeUri(ctx, comic.uri) ?: return@runCatching null
                val f = dir.findFile(ComicInfoFile.FILE_NAME) ?: return@runCatching null
                if (!f.isFile) return@runCatching null
                ctx.contentResolver.openInputStream(f.uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()

            else -> null
        }
        return ComicInfoFile.parse(xml)
    }

    /**
     * 给离线副本补元数据：作者/系列来自 ComicInfo，首图指纹用于重复检测。
     *
     * 全部**尽力而为**：任何一步失败都不影响导入本身（元数据是锦上添花，导入才是正事）。
     */
    fun enrichCache(ctx: Context, id: String, comic: Comic) {
        val info = runCatching { readComicInfo(ctx, comic) }.getOrNull()
        if (info != null) {
            val entry = ComicCache.list(ctx).firstOrNull { it.id == id }
            val shelfTitle = entry?.let { ShelfMeta.get(ctx, ComicCache.keyOfEntry(it)).title }
            val infoTitle = backfillTitle(
                entryTitle = entry?.title.orEmpty(),
                shelfTitle = shelfTitle.orEmpty(),
                sourceName = comic.title,
                infoTitle = info.title,
            )
            runCatching {
                ComicCache.updateMeta(
                    ctx, id,
                    author = info.writer,
                    series = info.series,
                    title = infoTitle,
                )
            }
        }
        // 指纹：拿封面小图算，纯色页会得到 0 → 不写（0 表示"无效"，见 Dedup 的约定）
        val h = runCatching { Dedup.firstPageHash(ctx, comic) }.getOrDefault(0L)
        if (h != 0L) {
            runCatching { ComicCache.updateMeta(ctx, id, dhash = PerceptualHash.toHex(h)) }
        }
    }

    /**
     * 判断 ComicInfo 的规范标题要不要回填索引（纯逻辑，便于单测）。
     *
     * 回填条件（同时满足）：
     * - [infoTitle] 去空白后非空；
     * - 没有用户手改的显示覆盖值（[shelfTitle] 为空；手改存在 ShelfMeta，不能被覆盖）；
     * - 索引标题仍是来源文件名占位（[entryTitle] 为空，或与 [sourceName] 去空白后一致）。
     *
     * 不满足时返回 null（保持原样）。
     */
    internal fun backfillTitle(
        entryTitle: String,
        shelfTitle: String,
        sourceName: String,
        infoTitle: String,
    ): String? {
        val cleanInfo = infoTitle.trim()
        if (cleanInfo.isEmpty()) return null
        if (shelfTitle.isNotEmpty()) return null
        val cur = entryTitle.trim()
        // 已是规范名（幂等）或仍是来源文件名占位 → 回填；其余视为手改，不动
        if (cur.isNotEmpty() && cur != sourceName.trim() && cur != cleanInfo) return null
        return cleanInfo
    }

    /**
     * 写 ComicInfo.xml。
     *
     * 优先写回**用户的原目录**（这样 Komga 之类的服务也能读到）；原目录不可写
     * （SAF 只读授权、网盘挂载等）就退到离线副本目录旁边，至少本地有据可查。
     *
     * @return 实际写入的位置描述；两处都失败返回 null
     */
    fun writeComicInfo(ctx: Context, comic: Comic, info: ComicInfo): String? {
        val xml = ComicInfoFile.toXml(info)
        // 1) 原目录（仅文件夹型来源能直接写）
        if (comic.kind == Comic.Kind.FOLDER) {
            val ok = runCatching {
                val dir = DocumentFile.fromTreeUri(ctx, comic.uri) ?: return@runCatching false
                val exist = dir.findFile(ComicInfoFile.FILE_NAME)
                val target = if (exist != null) exist else dir.createFile("text/xml", ComicInfoFile.FILE_NAME)
                ?: return@runCatching false
                ctx.contentResolver.openOutputStream(target.uri, "wt")?.use {
                    it.write(xml.toByteArray(Charsets.UTF_8))
                }
                true
            }.getOrDefault(false)
            if (ok) return "原目录/${ComicInfoFile.FILE_NAME}"
        }
        // 2) 离线副本旁边
        val e = ComicCache.list(ctx).firstOrNull { it.id == ComicCache.idOf(comic) } ?: return null
        val f = ComicCache.localFile(ctx, e)
        val sidecar = if (e.isDir) File(f, ComicInfoFile.FILE_NAME)
        else File(f.parentFile, f.nameWithoutExtension + "." + ComicInfoFile.FILE_NAME)
        return runCatching {
            AtomicWrite.write(sidecar, xml)
            sidecar.absolutePath.removePrefix(ctx.filesDir.absolutePath)
        }.getOrNull()
    }

    /** 为一个离线副本拼出「可写出」的 ComicInfo（缺字段用缓存里的信息补上）。 */
    fun buildFor(ctx: Context, e: ComicCache.Entry): ComicInfo {
        val cur = runCatching { readComicInfo(ctx, ComicCache.toComic(ctx, e)) }.getOrNull() ?: ComicInfo()
        return cur.apply {
            if (title.isEmpty()) title = e.title
            if (pageCount <= 0) pageCount = e.pageCount
            if (writer.isEmpty()) writer = e.author
            if (series.isEmpty()) series = e.series
        }
    }
}
