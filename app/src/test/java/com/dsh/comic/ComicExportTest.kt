package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 导出健壮性纯逻辑（R59 / A-08）：同书租约串行 / 异书并发 / 异常也释放 / 失败清理策略 / 失败提示 /
 * 多格式文件名 / 原图文件夹页名零填充。
 */
class ComicExportTest {

    @Test
    fun sameKeyLeaseQueuesSecondExportUntilRelease() {
        val mgr = ComicExport.LeaseManager()
        assertTrue(mgr.tryAcquire("book-1"))
        assertTrue(mgr.isHeld("book-1"))
        // 注：ReentrantLock 同线程可重入（同线程再 tryAcquire 会成功），跨线程才排队——由下面线程验证

        val entered = CountDownLatch(1)
        val done = CountDownLatch(1)
        val t = Thread {
            entered.countDown()
            mgr.acquire("book-1")
            try {
                // 拿到租约时前一笔一定已释放
                done.countDown()
            } finally {
                mgr.release("book-1")
            }
        }
        t.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        assertFalse("同书第二笔必须排队等待", done.await(150, TimeUnit.MILLISECONDS))
        mgr.release("book-1")
        assertTrue("释放后排队者应立即拿到", done.await(2, TimeUnit.SECONDS))
        t.join(2000)
        assertFalse(mgr.isHeld("book-1"))
    }

    @Test
    fun differentKeysRunConcurrently() {
        val mgr = ComicExport.LeaseManager()
        assertTrue(mgr.tryAcquire("book-a"))
        val done = CountDownLatch(1)
        val t = Thread {
            mgr.acquire("book-b")
            try {
                done.countDown()
            } finally {
                mgr.release("book-b")
            }
        }
        t.start()
        assertTrue("不同书不应互相阻塞", done.await(2, TimeUnit.SECONDS))
        t.join(2000)
        mgr.release("book-a")
    }

    @Test
    fun withLeaseReleasesEvenWhenBlockThrows() {
        val key = "comic-export-test-throw"
        val r = runCatching { ComicExport.withLease(key) { throw IllegalStateException("boom") } }
        assertTrue(r.isFailure)
        assertFalse("异常也必须释放租约", ComicExport.lease.isHeld(key))
        assertEquals(42, ComicExport.withLease(key) { 42 })
        assertFalse(ComicExport.lease.isHeld(key))
    }

    @Test
    fun withLeaseIsReentrantOnSameThread() {
        val key = "comic-export-test-reentrant"
        val v = ComicExport.withLease(key) {
            ComicExport.withLease(key) { 7 }
        }
        assertEquals(7, v)
        assertFalse(ComicExport.lease.isHeld(key))
    }

    @Test
    fun cleanupOnFailureHandlesDeletedMissingAndThrowingDelete() {
        // 没有半成品可清
        assertEquals(ComicExport.Cleanup(true, null), ComicExport.cleanupOnFailure(null) { false })
        // 删成功
        assertEquals(ComicExport.Cleanup(true, null), ComicExport.cleanupOnFailure("content://x/1") { true })
        // 删不掉 → 带路径提示
        assertEquals(ComicExport.Cleanup(false, "content://x/2"), ComicExport.cleanupOnFailure("content://x/2") { false })
        // delete 抛异常也不外泄 → 同样按删不掉处理
        assertEquals(
            ComicExport.Cleanup(false, "/cache/exports/a.cbz"),
            ComicExport.cleanupOnFailure("/cache/exports/a.cbz") { throw SecurityException("denied") },
        )
    }

    @Test
    fun failureMessageAddsManualCleanupPathOnlyWhenLeftover() {
        val ok = ComicExport.failureMessage("磁盘已满", ComicExport.Cleanup(true, null))
        assertEquals("导出失败：磁盘已满", ok)
        val blank = ComicExport.failureMessage("  ", ComicExport.Cleanup(true, null))
        assertEquals("导出失败：文件不可读", blank)
        val leftover = ComicExport.failureMessage("磁盘已满", ComicExport.Cleanup(false, "content://x/out.cbz"))
        assertTrue(leftover.startsWith("导出失败：磁盘已满；"))
        assertTrue(leftover.contains("手动清理"))
        assertTrue(leftover.contains("content://x/out.cbz"))
    }

    @Test
    fun fileNameSupportsCbzZipAndFolderTargets() {
        assertEquals("书名.cbz", ComicExport.fileName("书名", ComicExport.Format.CBZ))
        assertEquals("书名.zip", ComicExport.fileName("书名", ComicExport.Format.ZIP))
        assertEquals("书名", ComicExport.fileName("书名", ComicExport.Format.FOLDER))
        // 非法字符统一替换、空书名兜底「漫画」，多格式共用同一书名基
        assertEquals("a_b_c.cbz", ComicExport.fileName("a/b:c", ComicExport.Format.CBZ))
        assertEquals("a_b_c.zip", ComicExport.fileName("a/b:c", ComicExport.Format.ZIP))
        assertEquals("a_b_c", ComicExport.fileName("a/b:c", ComicExport.Format.FOLDER))
        assertEquals("漫画.zip", ComicExport.fileName("   ", ComicExport.Format.ZIP))
        val longName = "长".repeat(100)
        assertTrue(ComicExport.fileName(longName, ComicExport.Format.CBZ).length <= CbzExport.TITLE_SAFE_MAX + 4)
    }

    @Test
    fun folderPageNamesZeroPadAndSniffExtPerPage() {
        val names = ComicExport.folderPageNames(12) { i -> if (i % 2 == 0) "jpg" else "webp" }
        assertEquals(12, names.size)
        assertEquals("01.jpg", names[0])
        assertEquals("02.webp", names[1])
        assertEquals("12.webp", names[11])
        assertTrue(ComicExport.folderPageNames(0) { "jpg" }.isEmpty())
    }

    @Test
    fun formatExtensionsAndMimesAreDistinct() {
        assertEquals("cbz", ComicExport.Format.CBZ.ext)
        assertEquals("application/vnd.comicbook+zip", ComicExport.Format.CBZ.mime)
        assertEquals("zip", ComicExport.Format.ZIP.ext)
        assertEquals("application/zip", ComicExport.Format.ZIP.mime)
        assertEquals("", ComicExport.Format.FOLDER.ext)
    }
}
