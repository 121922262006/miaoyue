package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PerceptualHash] 验收（纯 JVM，不需要 Android）。
 *
 * 所有图案都由代码生成（不依赖图片文件），并刻意选了三类尺寸：
 * - 整数倍：72x64（9x8 缩略图每格正好 8x8 源像素）；
 * - 非整数倍：17x13、37x100（考验整数映射的取整边界）；
 * - 退化：1x1、2x2、0x0、长度不足（考验除零/越界保护）。
 *
 * 括号里的距离都是本机实测值（JDK17 + Kotlin 1.9.24），断言留了余量但不会松到失去意义。
 */
class PerceptualHashTest {

    // ------------------------------------------------------------ 图案构造

    /** 生成灰度数组：`f(x, y)` 返回该像素灰度（0..255）。 */
    private fun gray(w: Int, h: Int, f: (Int, Int) -> Int): IntArray =
        IntArray(w * h) { i -> f(i % w, i / w) }

    /** 左暗→右亮的横向渐变（漫画页最常见的明暗过渡）；`max` 控制是否接近触顶。 */
    private fun rampR(w: Int, h: Int, max: Int = 255): IntArray =
        gray(w, h) { x, _ -> if (w <= 1) 0 else x * max / (w - 1) }

    /** 左亮→右暗的渐变：每行都在递减 → 差分位全 1。 */
    private fun rampDown(w: Int, h: Int): IntArray {
        val up = rampR(w, h) // 先算好再取反：写在 lambda 里会每次迭代都重算一遍
        return IntArray(up.size) { 255 - up[it] }
    }

    /** 左半亮、右半暗的硬分块。 */
    private fun leftBright(w: Int, h: Int): IntArray =
        gray(w, h) { x, _ -> if (x < w / 2) 255 else 0 }

    /** 上半亮、下半暗的横向条纹。 */
    private fun topBright(w: Int, h: Int): IntArray =
        gray(w, h) { _, y -> if (y < h / 2) 255 else 0 }

    /** 斜条纹（周期 12px），与上面的块状/渐变图案结构完全不同。 */
    private fun stripes(w: Int, h: Int): IntArray =
        gray(w, h) { x, y -> if ((x + y) / 6 % 2 == 0) 240 else 20 }

    /**
     * 仿真「漫画页」：渐变底 + 一个暗格 + 右上角一个自身也带渐变的亮气球（高光到 [hi]）。
     * 用它做亮度用例，是因为真实页里有高光，+30 后必然出现 clamp（而不是纯理论上的分支）。
     */
    private fun comicPage(w: Int, h: Int, hi: Int = 250): IntArray = gray(w, h) { x, y ->
        val bubbleL = w / 2
        val bubbleR = maxOf(bubbleL + 1, w * 9 / 10)
        val inBubble = x in bubbleL until bubbleR && y in h / 8 until h * 3 / 8
        val inPanel = x in w / 8 until w * 3 / 8 && y in h / 2 until h * 9 / 10
        when {
            // 气球内部从左到右 250 → 230，+30 后整块触顶 → 正好压到「除亮度外必须不变」的边界
            inBubble -> hi - (x - bubbleL) * (hi - 230) / (bubbleR - bubbleL)
            inPanel -> 35
            else -> 25 + (x + y) * 175 / maxOf(1, w + h - 2)
        }
    }

    /** 整体加亮度并 clamp 到 255。 */
    private fun brighten(px: IntArray, delta: Int): IntArray =
        IntArray(px.size) { (px[it] + delta).coerceAtMost(255) }

    /**
     * ±[amp] 的确定性伪随机噪声。
     * 自写 LCG 而不用 `kotlin.random`：只依赖 Int 溢出/位运算（语言层面就已定义），
     * 换 Kotlin 版本也不会改变序列，断言不会莫名其妙地飘。
     */
    private fun addNoise(px: IntArray, amp: Int, seed: Int = 12345): IntArray {
        var s = seed
        return IntArray(px.size) {
            s = s * 1103515245 + 12345 // Int 溢出回绕是 Kotlin 明确定义的行为
            val d = (s ushr 16) % (2 * amp + 1) - amp
            (px[it] + d).coerceIn(0, 255)
        }
    }

    // ---------------------------------------------------------------- 1. 同图

    @Test
    fun sameImageHasIdenticalHash() {
        val w = 72
        val h = 64
        val a = PerceptualHash.dHash(comicPage(w, h), w, h)
        val b = PerceptualHash.dHash(comicPage(w, h), w, h)
        assertEquals(a, b)
        assertEquals(0, PerceptualHash.hamming(a, b))
        assertTrue(PerceptualHash.isDuplicate(a, b))
    }

    // ------------------------------------------------------- 2. 整体亮度偏移

    @Test
    fun brightnessShiftKeepsDuplicate() {
        val w = 72
        val h = 64

        // ① 不触顶：box 均值整体 +30，大小关系一一保留 → 距离必须为 0
        val base = rampR(w, h, max = 200)
        val brighter = brighten(base, 30)
        assertTrue("用例本身要保证不触顶", brighter.none { it == 255 })
        assertEquals(0, PerceptualHash.hamming(
            PerceptualHash.dHash(base, w, h),
            PerceptualHash.dHash(brighter, w, h),
        ))

        // ② 触顶：仿真页 +30 后有 448 个像素被 clamp（实测 4 位差异）
        val page = comicPage(w, h)
        val page30 = brighten(page, 30)
        assertTrue("必须真的走到 clamp 分支", page30.count { it == 255 } > 0)
        val a = PerceptualHash.dHash(page, w, h)
        val b = PerceptualHash.dHash(page30, w, h)
        val d = PerceptualHash.hamming(a, b)
        assertTrue("clamp 后距离应很小，实际 $d", d <= 6)
        assertTrue("亮度偏移后应判为重复，实际距离 $d", PerceptualHash.isDuplicate(a, b))
    }

    // ------------------------------------------------------------- 3. 反色

    @Test
    fun invertedImageIsFarAway() {
        val w = 72
        val h = 64
        val src = comicPage(w, h)
        val inv = IntArray(src.size) { 255 - src[it] }
        val a = PerceptualHash.dHash(src, w, h)
        val b = PerceptualHash.dHash(inv, w, h)
        val d = PerceptualHash.hamming(a, b)
        // dHash 比的是「大小关系」，反色把每个 `>` 翻成 `<` → 距离接近 64（实测 64）
        assertTrue("反色应产生很大距离，实际 $d", d > 20)
        assertFalse(PerceptualHash.isDuplicate(a, b))

        // 单调渐变的反色更极端：全 1 ↔ 全 0，距离正好 64
        val up = PerceptualHash.dHash(rampR(w, h), w, h)
        val down = PerceptualHash.dHash(rampDown(w, h), w, h)
        assertEquals(64, PerceptualHash.hamming(up, down))
    }

    // ------------------------------------------------------------- 4. 轻微噪声

    @Test
    fun mildNoiseStillDuplicate() {
        // ① 小图（18x16，缩略图每格只有 ~2x2 像素）：box 平均压不掉噪声，能真正扰动指纹
        val w = 18
        val h = 16
        val small = comicPage(w, h)
        val noisy = addNoise(small, 5)
        val a = PerceptualHash.dHash(small, w, h)
        val b = PerceptualHash.dHash(noisy, w, h)
        val d = PerceptualHash.hamming(a, b)
        assertTrue("噪声应确实改变了指纹（否则这条用例没意义），实际 $d", d >= 1)
        assertTrue("±5 噪声距离应仍在阈值内，实际 $d", d <= 8)
        assertTrue("±5 噪声后应判为重复，实际距离 $d", PerceptualHash.isDuplicate(a, b))

        // ② 大图（40x40）：每格 4x4+ 像素平均后噪声被抹平，指纹完全不变
        val w2 = 40
        val h2 = 40
        val big = comicPage(w2, h2)
        assertEquals(0, PerceptualHash.hamming(
            PerceptualHash.dHash(big, w2, h2),
            PerceptualHash.dHash(addNoise(big, 5), w2, h2),
        ))
    }

    // --------------------------------------------------------- 5. 完全不同的图案

    @Test
    fun differentPatternsAreNotDuplicates() {
        val w = 72
        val h = 64

        fun hash(px: IntArray) = PerceptualHash.dHash(px, w, h)

        val left = hash(leftBright(w, h)) // 左亮右暗：差分只出现在每行中段
        val top = hash(topBright(w, h))   // 上下条纹：每行内部同色 → 差分全 0
        val down = hash(rampDown(w, h))   // 左亮右暗渐变：每行都在递减 → 全 1
        val page = hash(comicPage(w, h))
        val line = hash(stripes(w, h))

        // 顺手把位序钉死：左亮右暗在每行的第 3、4 次比较（i=3: 255>127，i=4: 127>0）为 1，
        // 即 bit(8y+3) 与 bit(8y+4) → 每个字节 0x18，正好是 0x1818181818181818
        assertEquals(0x1818181818181818L, left)
        assertEquals(0L, top)
        assertEquals(-1L, down)

        val dLeftTop = PerceptualHash.hamming(left, top)     // 实测 16
        val dPageLine = PerceptualHash.hamming(page, line)   // 实测 39
        val dDownPage = PerceptualHash.hamming(down, page)   // 实测 52
        assertTrue("左亮右暗 vs 上下条纹应判为不同，实际 $dLeftTop", dLeftTop > 8)
        assertTrue("仿真页 vs 斜条纹应差得远，实际 $dPageLine", dPageLine > 20)
        assertTrue("单调渐变 vs 仿真页应差得远，实际 $dDownPage", dDownPage > 20)
        assertFalse(PerceptualHash.isDuplicate(left, top))
        assertFalse(PerceptualHash.isDuplicate(page, line))
        assertFalse(PerceptualHash.isDuplicate(down, page))
    }

    // ------------------------------------------------------------- 6. 纯色图

    @Test
    fun flatImageIsZeroAndStable() {
        val w = 40
        val h = 30
        val white = IntArray(w * h) { 255 }
        val mid = IntArray(w * h) { 128 }
        val black = IntArray(w * h) { 0 }

        // 同色 → 所有「左 > 右」都不成立 → 64 位全 0
        assertEquals(0L, PerceptualHash.dHash(white, w, h))
        assertEquals(0L, PerceptualHash.dHash(mid, w, h))
        assertEquals(0L, PerceptualHash.dHash(black, w, h))
        // 稳定性：内容相同的另一个实例结果一致
        assertEquals(PerceptualHash.dHash(white, w, h), PerceptualHash.dHash(IntArray(w * h) { 255 }, w, h))
        // 已知取舍：纯色页彼此判为「重复」。这是 dHash 的固有性质（全 0 指纹信息量为 0），
        // 调用方扫库时应跳过 0L，否则会把所有空白页并成一本。
        assertEquals(0, PerceptualHash.hamming(PerceptualHash.dHash(white, w, h), PerceptualHash.dHash(black, w, h)))
    }

    // --------------------------------------------------------- 7. 退化输入

    @Test
    fun degenerateInputReturnsZeroWithoutThrowing() {
        val px = IntArray(16) { 200 }
        assertEquals(0L, PerceptualHash.dHash(px, 0, 4))
        assertEquals(0L, PerceptualHash.dHash(px, 4, 0))
        assertEquals(0L, PerceptualHash.dHash(px, 0, 0))
        assertEquals(0L, PerceptualHash.dHash(px, -3, 4))
        assertEquals(0L, PerceptualHash.dHash(px, 4, -3))
        assertEquals(0L, PerceptualHash.dHash(IntArray(0), 4, 4))
        assertEquals(0L, PerceptualHash.dHash(IntArray(15), 4, 4)) // 长度差 1，属于「不足」
        assertEquals(0L, PerceptualHash.dHash(intArrayOf(255), 4, 4)) // 只有 1 个像素
    }

    // ------------------------------------------------------------- 8. 1x1 图

    @Test
    fun singlePixelDoesNotOverflow() {
        // 1x1：9x8 个格子全部映射到同一个像素 → 均值相同 → 无差分位
        assertEquals(0L, PerceptualHash.dHash(intArrayOf(123), 1, 1))
        assertEquals(0L, PerceptualHash.dHash(intArrayOf(0), 1, 1))
        assertEquals(0L, PerceptualHash.dHash(intArrayOf(255), 1, 1))

        // 2x2：比缩略图还小，映射会出现 x1 == x0 的退化区间（取 1 列），不能越界/除零
        val tiny = intArrayOf(0, 255, 255, 0)
        val a = PerceptualHash.dHash(tiny, 2, 2)
        val b = PerceptualHash.dHash(tiny.copyOf(), 2, 2)
        assertEquals(a, b)
        assertEquals(0, PerceptualHash.hamming(a, b))

        // 9x1 / 1x9 细长图同样不能越界（缩略图的一边比源图还大）
        val thin = IntArray(9) { it * 28 }
        assertEquals(0, PerceptualHash.hamming(
            PerceptualHash.dHash(thin, 9, 1),
            PerceptualHash.dHash(thin.copyOf(), 9, 1),
        ))
        assertEquals(0, PerceptualHash.hamming(
            PerceptualHash.dHash(thin, 1, 9),
            PerceptualHash.dHash(thin.copyOf(), 1, 9),
        ))
    }

    // ------------------------------------------------- 9. 非整数倍缩放 + 确定性

    @Test
    fun nonIntegerScaleIsStableAndInBounds() {
        // 17x13：9 和 8 都除不尽，最容易在 (x+1)*width/9 上出错
        val w = 17
        val h = 13
        val px = gray(w, h) { x, y -> (x * 17 + y * 29) % 256 }
        val a = PerceptualHash.dHash(px, w, h)
        val b = PerceptualHash.dHash(IntArray(w * h) { px[it] }, w, h)
        assertEquals(a, b)
        assertTrue("非整数倍缩放不该得到全 0 指纹", a != 0L)
        // 数组长度刚好 w*h：一旦多读一个像素就会 AIOOBE，跑通即证明没越界
        assertEquals(a, PerceptualHash.dHash(px, w, h))

        // 另一个方向的非整数倍：37x100
        val w2 = 37
        val h2 = 100
        val px2 = gray(w2, h2) { x, y -> (x * 7 + y * 3) % 256 }
        assertEquals(PerceptualHash.dHash(px2, w2, h2), PerceptualHash.dHash(px2.copyOf(), w2, h2))
    }

    // ------------------------------------------------------- 10. hex 往返/非法值

    @Test
    fun hexRoundTripAndRejectsGarbage() {
        val samples = longArrayOf(0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x0123456789ABCDEFL)
        for (h in samples) {
            val hex = PerceptualHash.toHex(h)
            assertEquals("必须固定 16 位小写：$hex", 16, hex.length)
            assertEquals(hex, hex.lowercase())
            assertEquals(h, PerceptualHash.fromHex(hex))
            assertEquals(h, PerceptualHash.fromHex("0x$hex"))
            assertEquals(h, PerceptualHash.fromHex("0X" + hex.uppercase()))
        }
        assertEquals("0000000000000000", PerceptualHash.toHex(0L))
        assertEquals("ffffffffffffffff", PerceptualHash.toHex(-1L))
        assertEquals(1L, PerceptualHash.fromHex("1"))
        assertEquals(15L, PerceptualHash.fromHex("F"))
        assertEquals(-1L, PerceptualHash.fromHex("ffffffffffffffff"))

        assertNull(PerceptualHash.fromHex(null))
        assertNull(PerceptualHash.fromHex(""))
        assertNull(PerceptualHash.fromHex("xyz"))
        assertNull(PerceptualHash.fromHex("12345678901234567")) // 17 位
        assertNull(PerceptualHash.fromHex("0x"))
        assertNull(PerceptualHash.fromHex("0x1G"))
        assertNull(PerceptualHash.fromHex(" 1")) // 不接受空白（宁严勿宽）
        assertNull(PerceptualHash.fromHex("-1"))
    }

    // ------------------------------------------------------- 11. 阈值边界

    @Test
    fun thresholdBoundaryIsInclusive() {
        val a = 0L
        val b = 0b111L // 距离恰为 3
        assertEquals(3, PerceptualHash.hamming(a, b))
        assertTrue("距离 == 阈值算重复", PerceptualHash.isDuplicate(a, b, 3))
        assertFalse("距离 > 阈值不算重复", PerceptualHash.isDuplicate(a, b, 2))
        assertFalse(PerceptualHash.isDuplicate(a, b, 0))
        assertTrue(PerceptualHash.isDuplicate(a, a, 0)) // 距离 0 在任何阈值下都重复

        // 默认阈值 8 的边界
        assertTrue(PerceptualHash.isDuplicate(0L, (1L shl 8) - 1))
        assertFalse(PerceptualHash.isDuplicate(0L, (1L shl 9) - 1))
    }

    // ------------------------------------------------- 12. 位序自洽（低 64 位）

    @Test
    fun bitOrderIsSelfConsistent() {
        assertEquals(64, PerceptualHash.BITS)
        assertEquals(64, PerceptualHash.hamming(0L, -1L))          // 全 1 → 64 位全不同
        assertEquals(0, PerceptualHash.hamming(-1L, -1L))
        assertEquals(1, PerceptualHash.hamming(0L, 1L))             // bit0
        assertEquals(1, PerceptualHash.hamming(0L, Long.MIN_VALUE)) // bit63（最高位）
        assertEquals(PerceptualHash.hamming(0L, 0b1011L), PerceptualHash.hamming(0b1011L, 0L))
    }

    // ------------------------------------------------- 13. 已知失效场景（非 bug）

    @Test
    fun heavyClippingIsKnownLimitation() {
        // 整幅高调（255→226）的页再整体 +30：所有像素都被 clamp 成纯白，
        // 「左 > 右」全部消失 → 指纹变成 0（距离 64）。
        // dHash 对「截断式提亮」无能为力，这不是实现缺陷；把它钉下来，
        // 免得以后有人误以为 dHash 对亮度偏移是恒等不变的。
        val w = 72
        val h = 64
        val highKey = gray(w, h) { x, _ -> 255 - x * 29 / (w - 1) }
        val clipped = brighten(highKey, 30)
        assertEquals("整幅都该被 clamp 成纯白", 255, clipped.min())
        assertEquals(64, PerceptualHash.hamming(
            PerceptualHash.dHash(highKey, w, h),
            PerceptualHash.dHash(clipped, w, h),
        ))
    }
}
