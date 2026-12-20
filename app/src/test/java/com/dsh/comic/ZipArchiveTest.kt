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
        // tiff / tif 不在现有扩展名表内，按现状钉住（不擅自扩表）
        assertFalse(ZipArchive.isImage("page.tiff"))
        assertFalse(ZipArchive.isImage("page.tif"))
    }

    @Test
    fun queryStringIsNotStripped() {
        // 现状：扩展名外的查询串不会被剥离，整段后缀命中不了集合
        assertFalse(ZipArchive.isImage("page.jpg?x=1"))
    }
}
