package com.dsh.comic.source

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * 源仓库订阅客户端。
 *
 * 移植自 comic-forge `engine/lib/src/store/repo_client.dart` + `ppcat_store.dart` +
 * `tolerant_inflate.dart`（MIT）。
 *
 * 兼容三种入口：
 * - **Track A**：明文仓库（`meta.json` + `store.json`）或直接的源列表 URL；
 * - **Track B**：ppcat 加密仓库（`meta` + `store`）—— 拿不到密钥，但写入方把
 *   deflate 流的**前缀**以明文留在 EOCD 之后，所以能**部分提取**出前若干条源
 *   （实测 `AcgLibrary/ppcat_store` 能解出 198 条）；
 * - 加密仓库连分片都没有时明确报错，不静默返回空。
 */
class RepoRef private constructor(
    val host: String,
    val user: String,
    val repo: String,
    val branch: String = "master",
    val listUrl: String? = null,
) {
    val isListUrl: Boolean get() = !listUrl.isNullOrEmpty()

    /** 一个仓库的多个 raw 候选地址（按优先级；GitHub 直连不通时会落到 jsdelivr）。 */
    fun rawCandidates(file: String): List<String> = when (host) {
        "github" -> listOf(
            "https://raw.githubusercontent.com/$user/$repo/$branch/$file",
            "https://cdn.jsdelivr.net/gh/$user/$repo@$branch/$file",
            "https://raw.githubusercontent.com/$user/$repo/main/$file",
            "https://cdn.jsdelivr.net/gh/$user/$repo@main/$file",
        )
        "gitee" -> listOf(
            "https://gitee.com/$user/$repo/raw/$branch/$file",
            "https://gitee.com/$user/$repo/raw/main/$file",
        )
        else -> emptyList()
    }

    val canonical: String get() = if (isListUrl) listUrl!! else "$host.com/$user/$repo"

    companion object {
        private val HOST_PREFIX = Regex("""^(?:www\.)?(?:gitee|github)\.com(?:/|$)""", RegexOption.IGNORE_CASE)
        private val SHORT = Regex("""^[\w.\-]+/[\w.\-]+/?$""")
        private val NAME = Regex("""^[\w.\-]+$""")

        /** 解析用户输入：`github.com/u/r`、`u/r`、`gitee.com/u/r`，或 http(s) 源列表 URL。 */
        fun parse(input: String): RepoRef? {
            var s = input.trim()
            if (s.isEmpty()) return null
            if (HOST_PREFIX.containsMatchIn(s)) {
                s = "https://$s"
            } else if (!s.contains("://")) {
                if (!SHORT.matches(s)) return null
                s = "https://github.com/$s"
            }
            val uri = try {
                java.net.URI(s)
            } catch (_: Throwable) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (!uri.userInfo.isNullOrEmpty()) return null
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            if (host == "github.com" || host == "gitee.com") {
                val segs = uri.path?.trim('/')?.split('/')?.filter { it.isNotEmpty() } ?: return null
                if (segs.size < 2) return null
                val user = segs[0]
                val repo = segs[1].removeSuffix(".git")
                if (!NAME.matches(user) || !NAME.matches(repo)) return null
                return RepoRef(host.substringBefore('.'), user, repo)
            }
            return RepoRef.list(uri.toString())
        }

        /** 直接订阅一个明文源列表 URL。 */
        fun list(url: String): RepoRef = RepoRef("url", "", "", listUrl = url)
    }
}

/** 仓库 meta（键名与 ppcat 一致）。 */
class StoreMeta(
    val ruleId: String = "0",
    val ruleVersion: Long = 0,
    val ruleContent: String = "",
    val ruleAuto: Boolean = true,
) {
    companion object {
        fun fromJson(j: Map<String, Any?>): StoreMeta = StoreMeta(
            ruleId = (j["ruleId"] as? String) ?: "0",
            ruleVersion = when (val v = j["ruleVersion"]) {
                is Number -> v.toLong()
                is String -> v.toLongOrNull() ?: 0L
                else -> 0L
            },
            ruleContent = (j["ruleContent"] as? String) ?: "",
            ruleAuto = (j["ruleAuto"] as? Boolean) ?: true,
        )
    }
}

/** 拉取结果：meta + 源列表。 */
class StoreBundle(
    val ref: RepoRef,
    val meta: StoreMeta,
    val sources: List<ComicSource>,
    /** `A` = 明文 JSON；`B-partial` = 加密仓库的明文分片部分提取。 */
    val track: String? = null,
)

class RepoClient(private val fetcher: Fetcher) {

    /**
     * 订阅仓库或远程源列表：自动识别明文（Track A）与加密分片（Track B-partial）。
     * 直接 URL 只走明文解析。
     */
    suspend fun subscribe(repoInput: String): StoreBundle {
        val ref = RepoRef.parse(repoInput)
            ?: throw IllegalArgumentException(UNRECOGNIZED)
        if (ref.isListUrl) {
            val text = fetcher.getString(ref.listUrl!!)
            val sources = parsePlainStore(text)
                ?: throw FetchException("源列表 ${ref.listUrl} 不是可识别的明文 store.json / 源数组 JSON")
            return StoreBundle(ref, StoreMeta(), sources, "A")
        }
        val meta = fetchMetaOf(ref)
        val sources = fetchStore(ref)
        return StoreBundle(ref, meta, sources, lastTrack)
    }

    /** 轻量版本检查：只拉 meta（不拉全量 store）。 */
    suspend fun fetchMeta(repoInput: String): StoreMeta {
        val ref = RepoRef.parse(repoInput) ?: throw IllegalArgumentException(UNRECOGNIZED)
        if (ref.isListUrl) return StoreMeta()
        return fetchMetaOf(ref)
    }

    var lastTrack: String? = null
        private set

    private suspend fun fetchMetaOf(ref: RepoRef): StoreMeta {
        for (name in listOf("meta.json", "meta")) {
            for (url in ref.rawCandidates(name)) {
                try {
                    val text = fetcher.getString(url)
                    val m = Json.decode(text) as? Map<*, *> ?: continue
                    return StoreMeta.fromJson(m.entries.associate { it.key.toString() to it.value })
                } catch (_: Exception) {
                    // 试下一个候选
                }
            }
        }
        return StoreMeta() // 仓库没有 meta = 版本 0
    }

    private suspend fun fetchStore(ref: RepoRef): List<ComicSource> {
        // Track A：明文 store.json
        for (url in ref.rawCandidates("store.json")) {
            try {
                val text = fetcher.getString(url)
                parsePlainStore(text)?.let {
                    lastTrack = "A"
                    return it
                }
            } catch (_: Exception) {
                // 试下一个候选
            }
        }
        // Track B：ppcat 加密 store → 明文分片部分提取
        for (url in ref.rawCandidates("store")) {
            try {
                val bytes = fetcher.getBytes(url)
                val partial = PpcatStoreInspector.partialJson(bytes)
                if (partial != null) {
                    val sources = parseEntriesPrefix(partial)
                    if (!sources.isNullOrEmpty()) {
                        lastTrack = "B-partial"
                        return sources
                    }
                }
            } catch (_: Exception) {
                // 试下一个候选
            }
        }
        throw FetchException("仓库 ${ref.canonical} 未找到可识别的 store.json（或加密 store 的明文分片）")
    }

    companion object {
        const val UNRECOGNIZED =
            "无法识别的订阅地址（支持 github.com/用户/仓库、gitee.com/用户/仓库，或 http(s) 源列表 URL）"

        /**
         * 明文 store.json → 源列表。结构宽松：顶层数组、`{sources:[…]}`、`{data:[…]}`、
         * 单条源对象都认；条目兼容嵌套与 ppcat 平铺两种形态。
         */
        fun parsePlainStore(text: String): List<ComicSource>? {
            val j = try {
                Json.decode(text)
            } catch (_: Throwable) {
                return null
            }
            val raw: List<*>? = when (j) {
                is List<*> -> j
                is Map<*, *> -> {
                    val nested = (j["sources"] ?: j["data"]) as? List<*>
                    if (nested != null) nested
                    else if (looksLikeSource(j)) listOf(j)
                    else null
                }
                else -> null
            }
            raw ?: return null
            return raw.mapNotNull { m ->
                (m as? Map<*, *>)?.let { toSource(it) }
            }
        }

        /**
         * 从**被截断**的 JSON 数组前缀里抽出完整条目（字符串感知的花括号扫描）。
         * 加密 store 的明文分片必然截断，尾部那条不完整就丢掉。
         */
        fun parseEntriesPrefix(text: String): List<ComicSource>? {
            val out = mutableListOf<ComicSource>()
            var depth = 0
            var start = -1
            var inStr = false
            var esc = false
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (inStr) {
                    when {
                        esc -> esc = false
                        c == '\\' -> esc = true
                        c == '"' -> inStr = false
                    }
                } else when (c) {
                    '"' -> inStr = true
                    '{' -> {
                        if (depth == 0) start = i
                        depth++
                    }
                    '}' -> {
                        depth--
                        if (depth == 0 && start >= 0) {
                            val slice = text.substring(start, i + 1)
                            val obj = try {
                                Json.decode(slice) as? Map<*, *>
                            } catch (_: Throwable) {
                                null
                            }
                            if (obj != null) out.add(toSource(obj))
                            start = -1
                        }
                    }
                }
                i++
            }
            return out.ifEmpty { null }
        }

        private fun toSource(m: Map<*, *>): ComicSource {
            val j = m.entries.associate { it.key.toString() to it.value }
            val flat = j.containsKey("ruleSearchList") || j.containsKey("ruleFindList") ||
                j.containsKey("ruleId") || j.containsKey("bookSourceName")
            return if (flat) ComicSource.fromPpcatFlat(j) else ComicSource.fromJson(j)
        }

        private fun looksLikeSource(m: Map<*, *>): Boolean {
            val name = (m["name"] ?: m["bookSourceName"] ?: "").toString().trim()
            val id = (m["id"] ?: m["url"] ?: m["bookSourceUrl"] ?: "").toString().trim()
            return name.isNotEmpty() && id.isNotEmpty()
        }
    }
}

/**
 * ppcat `.mh_rules` 加密 ZIP 的结构层（布局见 comic-forge 侦查结论）：
 *
 * ```
 * [0 .. cdOff)             加密区：本地文件头(LFH) + deflate 压缩数据
 * [cdOff .. cdOff+cdSize)  明文 ZIP 中央目录（单个 entry：.mh_rules）
 * [cdOff+cdSize .. )       EOCD，其后还留着**明文 deflate 分片**
 * ```
 *
 * 解密算法未知（流式密码、逐文件密钥流不同）。但写入方把 deflate 流的**前缀**
 * 以明文形式留在 EOCD 之后，所以能解出源列表 JSON 的前若干条。
 */
object PpcatStoreInspector {

    private const val SIG_CDH = 0x02014b50
    private val SIG_EOCD = byteArrayOf(0x50, 0x4b, 0x05, 0x06) // PK\x05\x06
    private val NAME_SIG = ".mh_rules".toByteArray(Charsets.US_ASCII)

    /** 不解密、只从 EOCD 之后的明文分片里解出 JSON 前缀；无分片返回 null。 */
    fun partialJson(bytes: ByteArray): String? {
        val eocd = lastIndexOf(bytes, SIG_EOCD, bytes.size - 22)
        if (eocd < 0) return null
        val tailStart = eocd + 22
        if (tailStart >= bytes.size) return null
        val frag = lastIndexOf(bytes, NAME_SIG, bytes.size - NAME_SIG.size, tailStart)
        if (frag < 0) return null
        val start = frag + NAME_SIG.size
        if (start >= bytes.size) return null
        val text = inflateTolerant(bytes.copyOfRange(start, bytes.size)) ?: return null
        // 明文分片里应该能看到源规则的特征键，否则不是我们要的东西
        return if (text.contains("bookSource") || text.contains("ruleSearch")) text else null
    }

    /** 中央目录里的 entry 元信息（调试/诊断用）。 */
    data class Entry(
        val name: String,
        val method: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val centralDirectoryOffset: Int,
    )

    fun inspect(bytes: ByteArray): Entry? {
        val cdh = lastIndexOf(bytes, byteArrayOf(0x50, 0x4b, 0x01, 0x02), bytes.size - 4)
        if (cdh < 0 || cdh + 46 > bytes.size) return null
        fun u16(off: Int) = (bytes[off].toInt() and 0xff) or ((bytes[off + 1].toInt() and 0xff) shl 8)
        fun u32(off: Int): Long =
            (bytes[off].toLong() and 0xff) or ((bytes[off + 1].toLong() and 0xff) shl 8) or
                ((bytes[off + 2].toLong() and 0xff) shl 16) or ((bytes[off + 3].toLong() and 0xff) shl 24)
        val nameLen = u16(cdh + 28)
        if (cdh + 46 + nameLen > bytes.size) return null
        val name = String(bytes, cdh + 46, nameLen, Charsets.ISO_8859_1)
        return Entry(name, u16(cdh + 10), u32(cdh + 20), u32(cdh + 24), cdh)
    }

    /**
     * 容错 raw-deflate：**输入被截断或后半段是密文时不抛异常**，返回已解出的部分。
     *
     * 与 Dart 版（手写位级 inflater）语义一致但实现更省事：
     * `java.util.zip.Inflater(nowrap = true)` 本身就能增量解压，喂完输入仍没结束
     * 就是「被截断」，`DataFormatException` 就是「碰到密文乱码」——两种情况都停。
     */
    fun inflateTolerant(input: ByteArray, maxOutput: Int = 64 shl 20): String? {
        if (input.isEmpty()) return null
        val inf = Inflater(true)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        try {
            inf.setInput(input)
            while (!inf.finished()) {
                val n = try {
                    inf.inflate(buf)
                } catch (_: DataFormatException) {
                    break // 坏块（多半是撞上密文）→ 保留已解出的部分
                }
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break // 截断
                    continue
                }
                out.write(buf, 0, n)
                if (out.size() > maxOutput) break
            }
        } catch (_: Throwable) {
            // 其他异常同样按「尽力而为」处理
        } finally {
            inf.end()
        }
        if (out.size() == 0) return null
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /** 从 [from] 位置向前找 [needle]；找不到返回 -1。 */
    private fun lastIndexOf(hay: ByteArray, needle: ByteArray, from: Int, floor: Int = 0): Int {
        val start = minOf(from, hay.size - needle.size)
        var i = start
        while (i >= floor) {
            var ok = true
            for (j in needle.indices) {
                if (hay[i + j] != needle[j]) {
                    ok = false
                    break
                }
            }
            if (ok) return i
            i--
        }
        return -1
    }
}
