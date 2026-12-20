package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * PageHasher 降采样系数选择纯函数钉子（纯 JVM，不碰 Context / Bitmap / 文件 IO）。
 *
 * 循环条件：floor(width / (sample * 2)) >= 96 才翻倍；边界按 2 的幂档位对齐。
 */
class PageHasherTest {

    @Test
    fun sampleSize_belowTargetKeepsOne() {
        assertEquals(1, PageHasher.sampleSize(96))
        assertEquals(1, PageHasher.sampleSize(95))
        assertEquals(1, PageHasher.sampleSize(191))
    }

    @Test
    fun sampleSize_twoAtThreshold() {
        assertEquals(2, PageHasher.sampleSize(192))
        assertEquals(2, PageHasher.sampleSize(193))
        assertEquals(2, PageHasher.sampleSize(383))
    }

    @Test
    fun sampleSize_fourAtNextThreshold() {
        assertEquals(4, PageHasher.sampleSize(384))
        assertEquals(4, PageHasher.sampleSize(767))
    }

    @Test
    fun sampleSize_eightAtDoubleThreshold() {
        assertEquals(8, PageHasher.sampleSize(768))
    }

    @Test
    fun sampleSize_nonPositiveWidthKeepsOne() {
        assertEquals(1, PageHasher.sampleSize(0))
        assertEquals(1, PageHasher.sampleSize(-1))
    }
}
