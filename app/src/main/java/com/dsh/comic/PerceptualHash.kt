package com.dsh.comic

/**
 * 感知哈希（dHash）：本地漫画库「重复书 / 重复页」检测用的图像指纹。
 *
 * 为什么用 dHash 而不是 pHash(DCT)：
 * - 漫画页绝大多数是线稿+网点，DCT 需要浮点余弦变换，不同 JVM/架构上有舍入差异，
 *   持久化下来的指纹可能在不同设备上不一致；dHash 全程整数比较，结果可复现。
 * - 实现短、无依赖，64 位指纹直接用 `Long` 存 JSON / 内存集合，几万页也毫无压力。
 *
 * 为什么纯 Kotlin/JVM（不 import 任何 `android.*`）：
 * 调用方负责把 Bitmap 解成灰度 `IntArray`，算法本身就能在 JVM 单测里跑
 * （见 `PerceptualHashTest`），不需要真机/模拟器。
 */
object PerceptualHash {
    /** 哈希位宽：8x8 差分 = 64 位 */
    const val BITS = 64

    /** 缩略图宽度：每行要比 8 次「左邻 vs 右邻」，所以要多留 1 列 */
    private const val THUMB_W = 9

    /** 缩略图高度 */
    private const val THUMB_H = 8

    /** 十六进制小写字母表（比 String.format 快，且不引入 java.util 格式化） */
    private const val HEX = "0123456789abcdef"

    /**
     * 差异哈希（dHash）：把灰度图缩成 9x8，再逐行比较相邻像素大小，得到 64 位。
     *
     * 位序约定：第 y 行第 i 次比较（`thumb[y][i] > thumb[y][i+1]` 成立置 1）
     * 落在 **bit(y*8+i)**，即 bit0 = 左上角第一次比较，bit63 = 右下角最后一次比较。
     * 全 64 位都用上（bit63 置位时 `Long` 为负），与 [hamming] / [toHex] 自洽。
     *
     * @param gray 灰度数组（每像素 0..255），长度必须 >= width*height
     */
    fun dHash(gray: IntArray, width: Int, height: Int): Long {
        // 退化输入直接返回 0：调用方是扫描线程，宁可拿一个「无指纹」也不要抛异常打断整批。
        // 注意 0L 同时也是纯色页的合法指纹（差分全 0），所以调用方扫库时必须跳过 0L，
        // 否则所有空白页会互相配对成「重复书」。
        val need = width.toLong() * height.toLong()
        if (width <= 0 || height <= 0 || gray.size.toLong() < need) return 0L

        // 1) box 区域平均缩到 9x8。全程整数映射（不用浮点），保证跨平台结果一致。
        // 溢出说明：`ty*height` / `tx*width` 用 Int 也不会溢出 —— 由上面的 size 检查可知
        // 宽高积 <= gray.size <= Int.MAX，要溢出得先有一个 2.6 亿像素以上的数组（约 1GB）。
        val thumb = IntArray(THUMB_W * THUMB_H)
        for (ty in 0 until THUMB_H) {
            val y0 = ty * height / THUMB_H
            // 源图比缩略图还小（如 1x1、5x3）时映射后 y1 == y0 → 至少取 1 行，避免空区域除零
            val y1 = maxOf((ty + 1) * height / THUMB_H, y0 + 1)
            for (tx in 0 until THUMB_W) {
                val x0 = tx * width / THUMB_W
                // x=8 时 (tx+1)*width/9 == width，正好是右开边界；小图则退化成「取 1 列」
                val x1 = maxOf((tx + 1) * width / THUMB_W, x0 + 1)
                var sum = 0L
                var n = 0
                for (y in y0 until y1) {
                    val row = y * width
                    for (x in x0 until x1) {
                        sum += gray[row + x]
                        n++
                    }
                }
                thumb[ty * THUMB_W + tx] = (sum / n).toInt()
            }
        }

        // 2) 逐行差分：左 > 右 置 1。用 `or` 累积（初始 0，不存在覆盖问题）
        var hash = 0L
        for (ty in 0 until THUMB_H) {
            val row = ty * THUMB_W
            for (tx in 0 until THUMB_W - 1) {
                if (thumb[row + tx] > thumb[row + tx + 1]) {
                    hash = hash or (1L shl (ty * 8 + tx))
                }
            }
        }
        return hash
    }

    /** 汉明距离（不同位的个数，0..64） */
    fun hamming(a: Long, b: Long): Int = (a xor b).countOneBits()

    /**
     * 是否判定为同一张图。
     *
     * 阈值含等于（`<= threshold`）：8 是常用经验值 —— 本模块合成用例里，
     * 亮度偏移/±5 噪声这类同源扰动都在 6 位以内（实测 4 位 / 1 位），
     * 而结构不同的页面对距离在 16~64 位（实测 39、52），中间留得开。
     * 注意 block 结构相似的图案（如「左亮右暗」vs「上下条纹」）实测只有 16 位，
     * 需要更严的判定就把它调小。
     */
    fun isDuplicate(a: Long, b: Long, threshold: Int = 8): Boolean = hamming(a, b) <= threshold

    /**
     * 十六进制字符串（固定 16 位小写，左补零），用于持久化到 JSON。
     *
     * 固定宽度是为了 JSON 里能按字符串直接比较/排序，也免得前端困惑。
     */
    fun toHex(h: Long): String {
        val sb = StringBuilder(16)
        for (i in 15 downTo 0) {
            // 必须用 ushr：shr 对负数会带符号扩展，取到的 nibble 是错的
            sb.append(HEX[((h ushr (i * 4)) and 0xFL).toInt()])
        }
        return sb.toString()
    }

    /**
     * 从十六进制还原；非法输入返回 null。
     *
     * 接受 `0x`/`0X` 前缀与大小写混合，长度 1..16 位（16 位时允许最高位为 1，
     * 即结果可能是负数，与 [toHex] 的 ushr 写法对应）。
     * 刻意**不 trim 空白**：JSON 里不会出现，宁严勿宽，免得 " 1 " 这类脏数据被静默接受。
     */
    fun fromHex(s: String?): Long? {
        if (s == null) return null
        val body =
            if (s.length >= 2 && (s.startsWith("0x") || s.startsWith("0X"))) s.substring(2) else s
        if (body.isEmpty() || body.length > 16) return null
        var h = 0L
        for (c in body) {
            val d = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> return null
            }
            h = (h shl 4) or d.toLong()
        }
        return h
    }
}
