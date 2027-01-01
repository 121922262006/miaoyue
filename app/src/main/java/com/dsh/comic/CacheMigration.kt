package com.dsh.comic

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * R86 / A-11：离线缓存目录迁移（纯逻辑、无 Android 依赖）。
 *
 * 阶段：校验源/目标 → 复制（可断点续跑）→ 逐文件校验（size + sha256）→ 提交阶段记录 → 可选清理源。
 * 任何阶段失败都不删源目录；目标目录里已复制的文件保留，下次调用可接着跑（同大小文件跳过复制）。
 * 阶段记录写在 `target` 同级的 `<target名>.migrate`，不进入目标目录，避免污染缓存文件列表。
 */
object CacheMigration {

    enum class Phase { VALIDATE, COPY, VERIFY, COMMIT, CLEAN_SOURCE, DONE }

    data class State(val phase: Phase, val source: String, val target: String)

    data class Result(
        val ok: Boolean,
        val phase: Phase,
        val copiedFiles: Int = 0,
        val copiedBytes: Long = 0L,
        val error: String = "",
    )

    private const val STATE_SUFFIX = ".migrate"

    fun stateFile(target: File): File = File(target.parentFile, target.name + STATE_SUFFIX)

    fun readState(target: File): State? {
        val f = stateFile(target)
        if (!f.isFile) return null
        return try {
            val map = HashMap<String, String>()
            for (line in f.readText(Charsets.UTF_8).split('\n')) {
                val i = line.indexOf('=')
                if (i > 0) map[line.substring(0, i).trim()] = line.substring(i + 1).trim()
            }
            val p = map["phase"]?.let { runCatching { Phase.valueOf(it) }.getOrNull() } ?: return null
            val s = map["source"] ?: return null
            val t = map["target"] ?: return null
            State(p, s, t)
        } catch (e: Exception) {
            null
        }
    }

    private fun writeState(target: File, phase: Phase, source: File, to: File) {
        runCatching {
            val f = stateFile(to)
            f.parentFile?.mkdirs()
            f.writeText("phase=${phase.name}\nsource=${source.absolutePath}\ntarget=${to.absolutePath}\n", Charsets.UTF_8)
        }
    }

    /** 归一化路径比较（含不存在路径的 canonical 兜底）。 */
    private fun canonical(f: File): String = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)

    /** 校验源/目标是否可迁移；返回 null 表示通过，否则是给用户看的原因。 */
    fun validate(source: File, target: File): String? {
        val s = canonical(source)
        val t = canonical(target)
        if (s == t) return "源目录与目标目录相同"
        if (!source.isDirectory) return "源缓存目录不存在"
        if (t.startsWith(s + File.separator)) return "目标目录不能位于源目录内部"
        if (s.startsWith(t + File.separator)) return "源目录不能位于目标目录内部"
        if (target.exists() && !target.isDirectory) return "目标路径不是目录"
        return null
    }

    /**
     * 执行迁移。
     *
     * @param cleanSource true=校验通过后删除源目录；false=保留双份（调用方可提示「待清理旧目录」）
     * @param progress 阶段回调（主线程外调用，调用方如需更新 UI 自行切线程）
     */
    fun migrate(
        source: File,
        target: File,
        cleanSource: Boolean = false,
        progress: ((Phase) -> Unit)? = null,
    ): Result {
        progress?.invoke(Phase.VALIDATE)
        validate(source, target)?.let { return Result(false, Phase.VALIDATE, error = it) }
        return try {
            if (!target.exists() && !target.mkdirs()) {
                return Result(false, Phase.VALIDATE, error = "无法创建目标目录")
            }
            writeState(target, Phase.VALIDATE, source, target)

            // COPY：按相对路径复制；源目录里的文件（含 index.json 与各书文件/子目录）
            progress?.invoke(Phase.COPY)
            writeState(target, Phase.COPY, source, target)
            var copiedFiles = 0
            var copiedBytes = 0L
            for (src in source.walkTopDown().filter { it.isFile }) {
                val rel = src.relativeTo(source).path
                val dst = File(target, rel)
                // 断点续跑：目标已有同大小文件视为已复制（下一阶段仍会 sha256 校验）
                if (dst.isFile && dst.length() == src.length()) continue
                dst.parentFile?.mkdirs()
                copyFile(src, dst)
                copiedFiles++
                copiedBytes += src.length()
            }

            progress?.invoke(Phase.VERIFY)
            writeState(target, Phase.VERIFY, source, target)
            val bad = verifyMismatch(source, target)
            if (bad != null) {
                return Result(false, Phase.VERIFY, copiedFiles, copiedBytes, "校验失败：$bad")
            }

            progress?.invoke(Phase.COMMIT)
            writeState(target, Phase.COMMIT, source, target)
            if (cleanSource) {
                progress?.invoke(Phase.CLEAN_SOURCE)
                writeState(target, Phase.CLEAN_SOURCE, source, target)
                if (!source.deleteRecursively()) {
                    return Result(false, Phase.CLEAN_SOURCE, copiedFiles, copiedBytes, "旧缓存目录清理失败，可手动删除")
                }
            }
            writeState(target, Phase.DONE, source, target)
            progress?.invoke(Phase.DONE)
            Result(true, Phase.DONE, copiedFiles, copiedBytes)
        } catch (e: Exception) {
            Result(false, Phase.COPY, error = e.message ?: "迁移失败")
        }
    }

    /** 逐文件校验：目标存在、大小一致、sha256 一致；返回第一个不匹配的相对路径，全通过返回 null。 */
    fun verifyMismatch(source: File, target: File): String? {
        for (src in source.walkTopDown().filter { it.isFile }) {
            val rel = src.relativeTo(source).path
            val dst = File(target, rel)
            if (!dst.isFile) return rel
            if (dst.length() != src.length()) return rel
            if (!sha256(src).equals(sha256(dst), ignoreCase = true)) return rel
        }
        return null
    }

    fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                d.update(buf, 0, n)
            }
        }
        val out = d.digest()
        val sb = StringBuilder(out.size * 2)
        for (b in out) sb.append("%02x".format(b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun copyFile(src: File, dst: File) {
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        FileInputStream(src).use { inp ->
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
                runCatching { out.fd.sync() }
            }
        }
        if (dst.exists()) dst.delete()
        if (!tmp.renameTo(dst)) {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }
    }
}
