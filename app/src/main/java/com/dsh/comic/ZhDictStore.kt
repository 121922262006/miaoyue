package com.dsh.comic

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * R85 / D-12：繁简显示词典的外部存储（可选、按需下载后原子更新；不进备份）。
 *
 * 目录结构：
 * - `tw2s.txt`    当前生效词典（每行 `繁<tab>简`，只接受单字等长条目）
 * - `active.meta` 版本信息：version / revision / sha256 / size
 * - `tw2s.bak` / `active.meta.bak` 上一版备份：新词典损坏时自动回退
 *
 * 安装采用「临时文件 → 校验 → 备份旧版 → 原子替换」；任何一步失败保留旧版不崩。
 */
object ZhDictStore {

    const val DIR_NAME = "zh_dict"
    const val ACTIVE_FILE = "tw2s.txt"
    const val META_FILE = "active.meta"
    const val BACKUP_FILE = "tw2s.bak"
    const val META_BACKUP_FILE = "active.meta.bak"
    private const val TMP_FILE = "tw2s.tmp"
    private const val META_TMP_FILE = "active.meta.tmp"

    data class Meta(val version: String, val revision: Int, val sha256: String, val size: Long)

    data class InstallResult(val ok: Boolean, val reason: String = "")

    fun sha256Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append("%02x".format(b.toInt() and 0xFF))
        return sb.toString()
    }

    fun formatMeta(meta: Meta): String {
        val ver = meta.version.replace("\n", " ").replace("\r", " ").trim()
        return "version=$ver\nrevision=${meta.revision}\nsha256=${meta.sha256.lowercase()}\nsize=${meta.size}\n"
    }

    fun parseMeta(text: String): Meta? {
        val map = HashMap<String, String>()
        for (line in text.split('\n')) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val i = t.indexOf('=')
            if (i <= 0) continue
            map[t.substring(0, i).trim()] = t.substring(i + 1).trim()
        }
        val ver = map["version"]?.takeIf { it.isNotEmpty() } ?: return null
        val rev = map["revision"]?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val sha = map["sha256"]?.lowercase()?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: return null
        val size = map["size"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Meta(ver, rev, sha, size)
    }

    /** 解析词典文本为字表；注释 / 空行 / 非单字或非法行跳过，不抛异常。 */
    fun parseDict(text: String): Map<Char, Char> {
        val out = HashMap<Char, Char>(1024)
        for (raw in text.split('\n')) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = if (line.contains('\t')) line.split('\t') else line.trim().split(Regex("\\s+"))
            if (parts.size < 2) continue
            val a = parts[0].trim()
            val b = parts[1].trim()
            if (a.length != 1 || b.length != 1) continue
            val ca = a[0]
            val cb = b[0]
            if (ca == cb) continue
            out[ca] = cb
        }
        return out
    }

    /**
     * 安装新词典：先校验 sha256 / size / 可解析条目，再备份旧版并原子替换。
     * 失败时旧版保持可读。
     */
    fun install(dir: File, bytes: ByteArray, meta: Meta): InstallResult {
        if (meta.size != bytes.size.toLong()) return InstallResult(false, "size mismatch")
        val actual = sha256Hex(bytes)
        if (!actual.equals(meta.sha256, ignoreCase = true)) return InstallResult(false, "sha256 mismatch")
        val text = String(bytes, Charsets.UTF_8)
        val dict = parseDict(text)
        if (dict.isEmpty()) return InstallResult(false, "empty or invalid dictionary")
        return try {
            if (!dir.exists() && !dir.mkdirs()) return InstallResult(false, "mkdir failed")
            val tmp = File(dir, TMP_FILE)
            writeFlush(tmp, bytes)
            val metaTmp = File(dir, META_TMP_FILE)
            writeFlush(metaTmp, formatMeta(meta).toByteArray(Charsets.UTF_8))
            val active = File(dir, ACTIVE_FILE)
            val metaFile = File(dir, META_FILE)
            val bak = File(dir, BACKUP_FILE)
            val metaBak = File(dir, META_BACKUP_FILE)
            if (active.exists()) {
                if (bak.exists()) bak.delete()
                if (!active.renameTo(bak)) return InstallResult(false, "backup failed")
            }
            if (metaFile.exists()) {
                if (metaBak.exists()) metaBak.delete()
                metaFile.renameTo(metaBak)
            }
            if (!tmp.renameTo(active)) {
                // 回滚旧版
                if (bak.exists()) bak.renameTo(active)
                if (metaBak.exists()) metaBak.renameTo(metaFile)
                return InstallResult(false, "commit failed")
            }
            if (!metaTmp.renameTo(metaFile)) {
                if (metaBak.exists()) metaBak.renameTo(metaFile)
                return InstallResult(false, "meta commit failed")
            }
            InstallResult(true)
        } catch (e: Exception) {
            InstallResult(false, e.message ?: "io error")
        }
    }

    private fun writeFlush(f: File, bytes: ByteArray) {
        FileOutputStream(f).use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
    }

    /** 读取当前词典；当前损坏 / 缺失时自动退回备份；都不可用返回空表（调用方用内置表）。 */
    fun loadActiveDict(dir: File): Map<Char, Char> {
        loadVerified(File(dir, ACTIVE_FILE), File(dir, META_FILE))?.let { return it }
        return loadVerified(File(dir, BACKUP_FILE), File(dir, META_BACKUP_FILE)) ?: emptyMap()
    }

    private fun loadVerified(data: File, metaFile: File): Map<Char, Char>? {
        if (!data.isFile || !metaFile.isFile) return null
        return try {
            val meta = parseMeta(metaFile.readText(Charsets.UTF_8)) ?: return null
            val bytes = data.readBytes()
            if (bytes.size.toLong() != meta.size) return null
            if (!sha256Hex(bytes).equals(meta.sha256, ignoreCase = true)) return null
            val dict = parseDict(String(bytes, Charsets.UTF_8))
            if (dict.isEmpty()) null else dict
        } catch (e: Exception) {
            null
        }
    }
}
