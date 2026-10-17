package com.dsh.comic

import java.io.File

/**
 * 原子写文件（先写临时文件、再 rename 覆盖）。文本与二进制两个入口共用同一套替换逻辑。
 *
 * 为什么需要：这些文件装的是**用户数据**（书架合集/标签/显示标题、离线缓存索引、
 * 追更列表、书源）和**订阅源 XML 缓存**。直接 `writeText` / `writeBytes` 的话，
 * 写到一半被系统杀进程 / 存储写满，留下的就是**截断的内容** ——
 * 下次解析失败，用户的合集和标签全没了，或订阅源读到坏 XML。
 *
 * `rename` 在同一文件系统内是原子的（POSIX 语义），所以要么是旧内容、要么是新内容，
 * 不会出现"半截"。
 *
 * 也顺带处理两件小事：
 * - 父目录不存在时先建（避免无谓失败）；
 * - 写完删掉临时文件（成功时它已经被 rename 走了，失败时它是垃圾）。
 */
object AtomicWrite {

    /**
     * 同一文件被并发写时，两个线程会用**同一个临时文件名**互相踩，
     * 甚至出现"A 把 B 写了一半的临时文件 rename 成正式文件"。
     * 这些文件都很小、写入频率也低（进度保存、索引更新、订阅缓存），所以直接用一把全局锁最简单可靠。
     */
    private val lock = Any()
    private val counter = java.util.concurrent.atomic.AtomicLong()

    /**
     * 原子移动的重试次数。
     *
     * 为什么需要：Windows 上只要目标文件被别的读者打开着，
     * `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` 就会抛 `AccessDeniedException`
     * （见下面 [replace] 里的实测说明）。重试几次基本都能过 —— 文件的占用窗口是微秒级。
     *
     * ★ 2026-10-17（P1 收尾跑全量单测）：12 次不够——`AtomicWriteTest` 的"热读者"
     *   线程（无间隔地 `readText`）在机器高负载下能把占用窗口连成片，12 次全部失败后
     *   掉进**非原子直写**退路，测试如实抓到半截内容（本文件开头要消除的正是这个）。
     *   预算提到 ~1 秒级（40 次、退避封顶 32ms）：正常场景第一次就成功，开销为零；
     *   持续占用场景下也几乎总能等到一个微秒级空隙，不再退化成直写。
     */
    private const val MOVE_RETRIES = 40

    /**
     * 原子写文本。内容没变时不写（省闪存寿命）。
     * @return true 表示已成功写入（或内容没变、无需写）
     */
    fun write(target: File, text: String): Boolean {
        // 目标是目录（异常情况）：直接失败，**绝不能把它删掉**（下面覆盖逻辑会先 delete）
        if (target.isDirectory) return false
        synchronized(lock) {
            val parent = target.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) return false
            // 内容没变就不写：这类文件经常被整份重写（如每次滚动保存进度），省点闪存寿命
            if (target.exists() && runCatching { target.readText() }.getOrNull() == text) return true
            return replace(target, parent) { tmp -> tmp.writeText(text) }
        }
    }

    /**
     * 原子写二进制（订阅源 XML 缓存等）。
     *
     * 为什么需要单独的字节入口：`RssParser` 拿到的是**原始 XML 字节**，源站编码可能是
     * GBK/UTF-8。若先 `String(bytes)` 再 `writeText`，会按平台默认编码解码、再用它编码回去，
     * 中文标题直接变乱码。所以这里**原样落字节**，只借用同一套原子替换机制。
     */
    fun writeBytes(target: File, bytes: ByteArray): Boolean {
        if (target.isDirectory) return false
        synchronized(lock) {
            val parent = target.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) return false
            if (target.exists() && runCatching { target.readBytes().contentEquals(bytes) }.getOrDefault(false)) return true
            return replace(target, parent) { tmp -> tmp.writeBytes(bytes) }
        }
    }

    /**
     * 把内容交给 [wrote]，再原子地让它就位。
     *
     * ★ 2026-10-11：这里用**真·原子替换**（java.nio 的 ATOMIC_MOVE）。
     *   旧写法是「先 target.delete() 再 renameTo」—— 那中间有一个**空窗**：
     *   文件被删了、新文件还没就位。此刻被系统杀进程 / 掉电，用户数据（合集、
     *   标签、离线索引、追更列表）就直接没了 —— 恰好是这文件的注释开头说要避免的事。
     *
     *   ⚠ 实测（Windows 11 + Temurin 17）：**只要有别的线程/进程正把 target
     *     打开着读，`ATOMIC_MOVE` 就会抛 `AccessDeniedException`**
     *     （Windows 的 `MoveFileEx(REPLACE_EXISTING)` 在目标被占用时的行为）。
     *     压测 500 次：约 4 成失败。因此**必须重试**，而不是失败就退化成直写 ——
     *     直写（`writeText`）是「截断 + 覆盖」，非原子，正好会把上面要消除的
     *     空窗/半截重新引回来（实测半截可读）。
     *     重试期间别 sleep 太久：这些文件都是小文件、等待窗口是微秒级。
     */
    private inline fun replace(target: File, parent: File?, wrote: (File) -> Unit): Boolean {
        // 临时名带序号：即便将来放宽这把锁，也不会两个写入者共用同一个临时文件
        val tmp = File(parent ?: File("."), "${target.name}.tmp${counter.incrementAndGet()}")
        return try {
            wrote(tmp)

            repeat(MOVE_RETRIES) { attempt ->
                if (attempt > 0) {
                    // ★ 2026-10-11 修正：这里原先是 `if (!target.exists()) return true`。
                    //   **那是错的** —— `target` 不存在并不代表"我们这次要写的内容已就位"：
                    //   它可能只是被别的线程删掉了，而我们手里 tmp 的内容还没落盘。
                    //   直接 return true 会 ① 丢掉这次写入（下次写才补上）② 跳过下面
                    //   catch 里的 `tmp.delete()`，把 `xxx.tmpN` 永久留在用户目录里。
                    //   正确做法：继续重试移动（目标不存在时移动一定成功）。
                    runCatching { Thread.sleep(1L shl (attempt - 1).coerceAtMost(5)) }
                }
                val ok = runCatching {
                    java.nio.file.Files.move(
                        tmp.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                    true
                }.getOrDefault(false)
                if (ok) return true
            }

            // 退路 1：普通 rename（目标已存在时行为依平台；失败再走退路 2）
            if (tmp.renameTo(target)) return true

            // 退路 2：rename 不被支持（少数文件系统）→ 只能直写。
            //   直写是**非原子**的（截断 + 覆盖），是这里唯一会留下半截的路径，
            //   所以放在最后，且只在前面两条路都走不通时才用。
            target.writeBytes(tmp.readBytes())
            tmp.delete()
            true
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }
}
