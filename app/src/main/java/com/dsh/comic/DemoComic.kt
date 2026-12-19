package com.dsh.comic

import android.content.Context
import java.io.File

/**
 * 内置示例漫画：随包分发的 5 页演示图（assets/demo/001.png ~ 005.png）。
 *
 * ## 为什么要有它
 * 新用户装完 App、书架是空的 —— 「先导入漫画再来看」是一道前置门槛：
 * 手上没现成文件的人连阅读器长什么样都看不到。示例漫画让他**不准备任何文件**
 * 就能点开、翻页、呼出工具栏，先感受一遍再决定要不要导入自己的库。
 *
 * ## 为什么复制到 filesDir 而不是直接读 assets
 * 阅读器的 FOLDER 模式只认 `file://` 目录（ComicSession.open 直接列目录）或 SAF 树，
 * assets 不是真实目录。复制到私有目录 `filesDir/demo/` 后按普通文件夹打开，
 * 复用现有链路，不进书架、不占外部存储，也不怕用户误删。
 */
object DemoComic {
    private const val ASSET_DIR = "demo"
    private const val DIR_NAME = "demo"

    /** 书名（阅读器标题栏用） */
    const val TITLE = "示例漫画"

    /**
     * 确保示例图已复制到私有目录，返回目录；assets 里没有示例图时返回 null。
     * 幂等：已经完整落地（文件数一致且非空）就不重复写。
     */
    fun ensure(c: Context): File? {
        val names = runCatching {
            c.assets.list(ASSET_DIR)?.filter { it.endsWith(".png") || it.endsWith(".jpg") }?.sorted()
        }.getOrNull()
        if (names.isNullOrEmpty()) return null
        val dir = File(c.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        val done = names.count { File(dir, it).let { f -> f.isFile && f.length() > 0 } }
        if (done >= names.size) return dir
        for (name in names) {
            val out = File(dir, name)
            if (out.isFile && out.length() > 0) continue
            c.assets.open("$ASSET_DIR/$name").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return dir
    }
}
