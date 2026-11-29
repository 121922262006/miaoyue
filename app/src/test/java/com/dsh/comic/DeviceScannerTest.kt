package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 设备扫描（纯逻辑部分，用临时目录驱动）。
 *
 * 为什么重点测这里：扫描一旦出错，用户看到的是"我的漫画扫不出来"或"扫出一堆不是漫画的东西"，
 * 人工点几下很难覆盖（真机上要造一整套目录结构）。这里的用例全部对应**实测踩过的坑**：
 * 小说 zip 被当漫画、补丁备份目录塞着 zip 被误收、零散 pixiv 图被当一本。
 *
 * `Environment` 依赖已抽到 [DeviceScanner.scan] 里，测试直接调 [DeviceScanner.scanRoots]。
 */
class DeviceScannerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun images(dir: File, count: Int, ext: String = "jpg"): File {
        dir.mkdirs()
        for (i in 1..count) {
            File(dir, String.format("%03d.$ext", i)).writeText("x")
        }
        return dir
    }

    /** 造一个真 zip（内容是纯 Java 的），用于"必须验内容而不能只看扩展名"的用例 */
    private fun zip(file: File, entries: List<String>): File {
        file.parentFile?.mkdirs()
        ZipOutputStream(file.outputStream()).use { z ->
            for (e in entries) {
                z.putNextEntry(ZipEntry(e))
                z.write(ByteArray(16))
                z.closeEntry()
            }
        }
        return file
    }

    // ---------------- 图片文件夹：阈值 8 张 ----------------

    @Test
    fun folderWithEnoughImagesIsOneBook() {
        val root = tmp.newFolder("root")
        images(File(root, "E1-漫画B"), 12)
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals(Comic.Kind.FOLDER, found[0].kind)
        assertEquals(12, found[0].pageCount)
        assertEquals("E1-漫画B", found[0].title)
    }

    @Test
    fun folderBelowThresholdIsNotABook() {
        // 实测误报：`[Pixiv] abmayo` 3 张、ONS 游戏目录 5 张 —— 都不是漫画
        val root = tmp.newFolder("root")
        images(File(root, "PixivAbmayo"), 3)
        images(File(root, "GameOns"), 5)
        images(File(root, "AlmostEnough"), 7)
        assertTrue("7 张及以下都不该被当成漫画", DeviceScanner.scanRoots(listOf(root)).isEmpty())
    }

    @Test
    fun exactlyEightImagesIsTheBoundary() {
        val root = tmp.newFolder("root")
        images(File(root, "Boundary"), 8)
        assertEquals(1, DeviceScanner.scanRoots(listOf(root)).size)
    }


    @Test
    fun realBookWithASmallSubdirIsStillOneBook() {
        // ★ 修"吞掉子树"那个 bug 时**差点引入的回归**：真漫画目录常带 `特典/`、`scans/`
        //   这类小子目录。如果简单改成"有子目录就往下钻"，整本书会被弄丢
        //   （父目录 200 张图被忽略，子目录又不满 8 张 → 什么都不剩）。
        val root = tmp.newFolder("root")
        val book = images(File(root, "真漫画"), 200)
        images(File(book, "特典"), 3)
        File(book, "info.txt").writeText("x")
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals("真漫画", found[0].title)
        assertEquals(200, found[0].pageCount)
    }

    @Test
    fun subdirThatIsItselfABookWins() {
        val root = tmp.newFolder("root")
        val outer = images(File(root, "外层"), 20)
        images(File(outer, "内层真漫画"), 50)
        assertEquals(listOf("内层真漫画"), DeviceScanner.scanRoots(listOf(root)).map { it.title })
    }

    @Test
    fun recursesIntoFoldersThatAreNotBooks() {
        val root = tmp.newFolder("root")
        val deep = File(root, "A")
        deep.mkdirs()
        images(File(deep, "B"), 9)
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals("B", found[0].title)
    }

    @Test
    fun respectsDepthLimit() {
        // maxDepth = 6（2026-11-09 从 3 放宽）：用户的 `/sdcard/本子` 实测有
        // `本子/_delA1/<批次>/<书>/`（深度 3）和 `本子/本子/本子/<书>`，
        // 还有 3 本在深度 4 —— 按 3 会漏，按 6 才收得全。
        val root = tmp.newFolder("root")
        var d = root
        for (i in 1..6) { d = File(d, "L$i"); d.mkdirs() }
        images(d, 10)
        assertEquals("第 6 层应该被扫到", 1, DeviceScanner.scanRoots(listOf(root)).size)

        // 再深一层就该停：防止有人把整张卡当根目录扫
        val root2 = tmp.newFolder("root2")
        var e = root2
        for (i in 1..7) { e = File(e, "L$i"); e.mkdirs() }
        images(e, 10)
        assertTrue("第 7 层不该被扫到", DeviceScanner.scanRoots(listOf(root2)).isEmpty())
    }

    // ---------------- 跳过的目录 / 隐藏项 ----------------

    @Test
    fun skipsBackupAndJunkDirs() {
        // 实测：`所有补丁备份` 里塞着 zip 补丁（内容是 json），按扩展名会被误收
        val root = tmp.newFolder("root")
        images(File(root, "所有补丁备份"), 20)
        images(File(root, "备份"), 20)
        zip(File(File(root, "补丁备份"), "patch.zip"), (1..8).map { "$it.jpg" })
        assertTrue("补丁/备份目录整个都该跳过", DeviceScanner.scanRoots(listOf(root)).isEmpty())
    }

    @Test
    fun skipsDotEntries() {
        val root = tmp.newFolder("root")
        images(File(root, ".hidden"), 20)
        File(root, ".nomedia").writeText("")
        zip(File(root, ".hidden.cbz"), (1..8).map { "$it.jpg" })
        assertTrue(DeviceScanner.scanRoots(listOf(root)).isEmpty())
    }

    @Test
    fun doesNotBlanketSkipUnderscoreDirs() {
        // 实测钉子：`/本子/_delA1` 里装着 6 部真漫画，用"下划线前缀"一刀切会误伤
        val root = tmp.newFolder("root")
        images(File(root, "_delA1"), 10)
        assertEquals(1, DeviceScanner.scanRoots(listOf(root)).size)
    }

    // ---------------- 压缩包：必须验内容 ----------------

    @Test
    fun zipWithEnoughImagesIsABook() {
        val root = tmp.newFolder("root")
        zip(File(root, "Comic.cbz"), (1..6).map { String.format("%03d.jpg", it) })
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals(Comic.Kind.ZIP, found[0].kind)
        assertEquals("Comic", found[0].title)
        assertEquals(6, found[0].pageCount)
    }

    @Test
    fun zipWithTooFewImagesIsRejected() {
        // 实测：`N2-小说打包.zip`（90MB 纯 txt）曾被按扩展名收成漫画
        val root = tmp.newFolder("root")
        zip(File(root, "Novel.zip"), (1..40).map { "chapter$it.txt" })
        zip(File(root, "Almost.zip"), (1..4).map { "$it.jpg" })
        assertTrue("纯 txt 包与页数不足的包都该被拒", DeviceScanner.scanRoots(listOf(root)).isEmpty())
    }

    @Test
    fun pdfIsCollectedWithoutOpeningIt() {
        val root = tmp.newFolder("root")
        File(root, " doujinshi.pdf".trim()).writeText("x")
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals(Comic.Kind.PDF, found[0].kind)
        assertEquals(0, found[0].pageCount)
    }

    @Test
    fun looseImagesDoNotSwallowRealBooksBelow() {
        // ★ 这是写测试时抓出来的真 bug：原实现只看"图片数 ≥ 8"就判定成一本并**停止递归**，
        //   于是「下载根目录里有几张散图 + 若干本漫画子目录」时，用户会看到
        //   "我明明有一堆漫画，扫出来只剩一个叫迅雷下载的东西"。
        //   修复：判定成"图片文件夹"还要求该目录**没有子目录**。
        val root = tmp.newFolder("root")
        for (i in 1..30) File(root, "$i.jpg").writeText("x")   // 散图（缩略图之类）
        images(File(root, "真漫画A"), 40)
        images(File(root, "真漫画B"), 30)
        val titles = DeviceScanner.scanRoots(listOf(root)).map { it.title }.sorted()
        assertEquals("子目录里的真漫画必须被扫到", listOf("真漫画A", "真漫画B"), titles)
    }

    @Test
    fun aFolderOfOnlyLooseImagesIsOneBook() {
        // 反面：目录里只有图片、没有子目录 —— 那就是一本（用户把一话图片直接丢在目录里）
        val root = tmp.newFolder("root")
        for (i in 1..30) File(root, "$i.jpg").writeText("x")
        val found = DeviceScanner.scanRoots(listOf(root))
        assertEquals(1, found.size)
        assertEquals(Comic.Kind.FOLDER, found[0].kind)
        assertEquals(30, found[0].pageCount)
    }

    // ---------------- 其它 ----------------

    @Test
    fun resultsAreNaturallySorted() {
        val root = tmp.newFolder("root")
        images(File(root, "卷10"), 9)
        images(File(root, "卷2"), 9)
        images(File(root, "卷1"), 9)
        val titles = DeviceScanner.scanRoots(listOf(root)).map { it.title }
        assertEquals(listOf("卷1", "卷2", "卷10"), titles)
    }

    @Test
    fun missingRootIsHarmless() {
        // 不存在的根目录（很多机型上 /sdcard/Comics 并不存在）不该抛
        assertTrue(DeviceScanner.scanRoots(listOf(File(tmp.root, "nope"))).isEmpty())
        assertTrue(DeviceScanner.safeList(File(tmp.root, "nope")).isEmpty())
    }

    @Test
    fun multipleRootsAreMergedWithoutDuplicates() {
        val a = tmp.newFolder("a")
        val b = tmp.newFolder("b")
        images(File(a, "Book1"), 9)
        images(File(b, "Book2"), 9)
        val found = DeviceScanner.scanRoots(listOf(a, b))
        assertEquals(2, found.size)
        // 同一个根传两次也不该重复收
        assertEquals(1, DeviceScanner.scanRoots(listOf(a, a)).size)
    }

    @Test
    fun safeListReturnsEmptyForAFile() {
        val f = tmp.newFile("plain.txt")
        assertTrue("传文件（非目录）应返回空", DeviceScanner.safeList(f).isEmpty())
        assertFalse(DeviceScanner.safeList(tmp.root).isEmpty())
    }
}
