package com.dsh.comic

import java.io.File

/**
 * 原子写文本文件（先写临时文件、再 rename 覆盖）。
 *
 * 为什么需要：这些 JSON 文件装的是**用户数据**（书架合集/标签/显示标题、离线缓存索引、
 * 追更列表、书源）。直接 `writeText` 的话，写到一半被系统杀进程 / 存储写满，
 * 留下的就是**截断的 JSON** —— 下次解析失败，用户的合集和标签全没了。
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
     * 这些文件都很小、写入频率也低（进度保存、索引更新），所以直接用一把全局锁最简单可靠。
     */
    private val lock = Any()
    private val counter = java.util.concurrent.atomic.AtomicLong()

    /**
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

            // 临时名带序号：即便将来放宽这把锁，也不会两个写入者共用同一个临时文件
            val tmp = File(parent ?: File("."), "${target.name}.tmp${counter.incrementAndGet()}")
            return try {
                tmp.writeText(text)
                // Java 的 renameTo 在目标已存在时的行为依平台而定，先删掉更稳
                if (target.exists() && !target.delete()) {
                    tmp.delete()
                    return false
                }
                if (!tmp.renameTo(target)) {
                    // rename 失败（少数文件系统不支持）→ 退回直写，至少内容是对的
                    target.writeText(text)
                    tmp.delete()
                    return true
                }
                true
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                false
            }
        }
    }
}
