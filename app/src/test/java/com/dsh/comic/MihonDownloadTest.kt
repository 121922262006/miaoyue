package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * R23 / v0.13.488：Mihon 章下载临时目录原子替换回归（纯 JVM）。
 */
class MihonDownloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun pageFileNameIsLocaleIndependent() {
        assertEquals("00000.jpg", MihonDownload.pageFileName(0))
        assertEquals("00012.jpg", MihonDownload.pageFileName(12))
        assertEquals("12345.jpg", MihonDownload.pageFileName(12345))
    }

    @Test
    fun commitReplacesOldDirectoryWithNewPages() {
        val target = File(tmp.root, "ch1").apply { mkdirs() }
        File(target, "00000.jpg").writeBytes(byteArrayOf(1, 2, 3))
        val stage = File(tmp.root, "ch1.tmp").apply { mkdirs() }
        File(stage, "00000.jpg").writeBytes(byteArrayOf(9))
        File(stage, "00001.jpg").writeBytes(byteArrayOf(8, 7))

        assertTrue(MihonDownload.commit(stage, target))
        assertFalse("临时目录应已改名，不再存在", stage.exists())
        assertEquals(listOf("00000.jpg", "00001.jpg"), target.list()!!.sorted())
        assertEquals(1, File(target, "00000.jpg").readBytes().size)
        assertEquals(2, File(target, "00001.jpg").readBytes().size)
    }

    @Test
    fun commitRefusesEmptyStageAndKeepsOldData() {
        val target = File(tmp.root, "ch1").apply { mkdirs() }
        val old = File(target, "00000.jpg").apply { writeBytes(byteArrayOf(5)) }
        val emptyStage = File(tmp.root, "ch1.tmp").apply { mkdirs() }

        assertFalse("空临时目录不能替换掉已下好的旧章", MihonDownload.commit(emptyStage, target))
        assertTrue("旧数据必须保留", old.exists())
        assertEquals(1, old.readBytes().size)
    }

    @Test
    fun commitRemovesStalePagesNotInNewStage() {
        val target = File(tmp.root, "ch1").apply { mkdirs() }
        File(target, "00000.jpg").writeBytes(byteArrayOf(1))
        File(target, "00009.jpg").writeBytes(byteArrayOf(9))
        val stage = File(tmp.root, "ch1.tmp").apply { mkdirs() }
        File(stage, "00000.jpg").writeBytes(byteArrayOf(7))

        assertTrue(MihonDownload.commit(stage, target))
        assertEquals("旧章多出来的页不能残留", listOf("00000.jpg"), target.list()!!.sorted())
    }

    @Test
    fun commitRefusesMissingStage() {
        val target = File(tmp.root, "ch1").apply { mkdirs() }
        val old = File(target, "00000.jpg").apply { writeBytes(byteArrayOf(5)) }
        assertFalse(MihonDownload.commit(File(tmp.root, "nope.tmp"), target))
        assertTrue(old.exists())
    }
}