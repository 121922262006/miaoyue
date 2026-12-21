package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 容器格式图片扩展名判定纯函数钉子（纯 JVM，不碰解压 / 落盘 / IO）。
 *
 * 口径对齐 [ZipArchive.isImage]：取最后一段路径名，点开头的隐藏文件剔除，
 * 扩展名取最后一个点之后的部分转小写，命中集合才算图片；RAR 侧复用同一判定。
 */
class ZipArchiveTest {

    @Test
    fun knownExtensionsMatch() {
        assertTrue(ZipArchive.isImage("page.jpg"))
        assertTrue(ZipArchive.isImage("page.jpeg"))
        assertTrue(ZipArchive.isImage("page.png"))
        assertTrue(ZipArchive.isImage("page.webp"))
        assertTrue(ZipArchive.isImage("page.bmp"))
        assertTrue(ZipArchive.isImage("page.gif"))
        assertTrue(ZipArchive.isImage("page.avif"))
        assertTrue(ZipArchive.isImage("page.heic"))
        assertTrue(ZipArchive.isImage("page.jfif"))
    }

    @Test
    fun extensionIsCaseInsensitive() {
        assertTrue(ZipArchive.isImage("page.JPG"))
        assertTrue(ZipArchive.isImage("page.Jpeg"))
        assertTrue(ZipArchive.isImage("page.PNG"))
        assertTrue(ZipArchive.isImage("folder/page.JPEG"))
    }

    @Test
    fun hiddenFilesAreRejected() {
        assertFalse(ZipArchive.isImage(".jpg"))
        assertFalse(ZipArchive.isImage(".hidden.jpg"))
    }

    @Test
    fun missingExtensionIsRejected() {
        assertFalse(ZipArchive.isImage("page"))
        assertFalse(ZipArchive.isImage("page."))
    }

    @Test
    fun nonImageExtensionsAreRejected() {
        assertFalse(ZipArchive.isImage("page.txt"))
        assertFalse(ZipArchive.isImage("page.svg"))
        assertFalse(ZipArchive.isImage("page.tar.gz"))
        // tiff / tif / svg 不入表（取证结论）：App 内页面解码链路只有 BitmapFactory
        // 与动画 WebP 专用的 ImageDecoder（PageLoader / PageHasher / ComicCompressor /
        // OnlineActivity / ServerColorizeBackend），全仓没有 SVG 栅格化或 TIFF 解码器，
        // 依赖清单也无 androidsvg / libtiff 类库；平台 BitmapFactory 原生不支持 SVG、
        // 不支持 TIFF。tools/compress_library.py 虽列了 tif/tiff，但那是桌面离线压缩
        // 工具，不代表 App 内解码能力；按「解码链路实际支持才入表」口径保持现状。
        assertFalse(ZipArchive.isImage("page.tiff"))
        assertFalse(ZipArchive.isImage("page.tif"))
        assertFalse(ZipArchive.isImage("page.SVG"))
        assertFalse(ZipArchive.isImage("page.TIFF"))
    }

    @Test
    fun queryStringIsNotStripped() {
        // 现状：扩展名外的查询串不会被剥离，整段后缀命中不了集合
        assertFalse(ZipArchive.isImage("page.jpg?x=1"))
    }
}
