package com.dsh.comic

/**
 * C1「整本离线预增强」的**纯逻辑层**（可 JVM 单测）。
 *
 * ## 做什么（见 `docs/research/09-超分与翻译-20261016.md` C1）
 * 阅读时超分是**临时**的：算完只活在内存里，换个页面/退出就没了，每次翻回来都要重算。
 * C1 把"这本书按当前档位增强后的结果"**提前算好落盘**，之后阅读直接读高清版，
 * 既省掉实时算力（电/热/掉帧），又让低端机也能稳定看到增强效果。
 *
 * ## 什么时候跑
 * 后台任务 + **充电约束**（见 [OfflineEnhanceWorker]）。这活是纯本地计算，
 * 不需要网络，所以**不用 Wi-Fi 约束**（09 文档写"充电 + Wi-Fi"是把联网预处理也算进去了，
 * 本实现不联网，Wi-Fi 只是无谓的门槛）。
 *
 * ## 存什么
 * 只存**真的会被增强**的页（见 [shouldStore]）：即"阅读时会放大到超过原图分辨率"的那些页。
 * 本来就比屏幕大的页（gain < 1）阅读时不需要增强，存了纯属浪费磁盘与内存。
 */
object OfflineEnhance {

    /** App 私有目录下的子目录名。 */
    const val DIR = "offline"

    /**
     * 默认增强后端的 id。
     *
     * 定义在这里而不是 [EnhanceBackends]，是为了让**纯逻辑层**（本文件）不依赖 Android：
     * 路径计算要用到它，而路径计算必须能单测。
     */
    const val DEFAULT_BACKEND = "cpu"

    /** 估算阅读时的**显示倍率**（与 `ZoomImageView.resetToFit` 同口径，纯函数）。 */
    fun estimateGain(pageW: Int, pageH: Int, viewW: Int, viewH: Int, fitWidth: Boolean): Float {
        if (pageW <= 0 || pageH <= 0 || viewW <= 0 || viewH <= 0) return 0f
        val sx = viewW.toFloat() / pageW
        val sy = viewH.toFloat() / pageH
        return if (fitWidth) sx else minOf(sx, sy)
    }

    /**
     * 这一页值不值得预先增强落盘。
     *
     * 三条都要满足：
     * 1. 档位非关；
     * 2. 页像素不超过 [maxPixels]（超了 `SuperResRenderer.enhance` 会直接跳过，存原图没意义）；
     * 3. 阅读时会真的触发增强（[SuperRes.shouldApplyForScale]）。
     */
    fun shouldStore(
        pageW: Int, pageH: Int,
        viewW: Int, viewH: Int,
        fitWidth: Boolean,
        level: Int,
        gpuMinGain: Float = SuperRes.GPU_MIN_GAIN_DEFAULT,
        maxPixels: Int = 0,
    ): Boolean {
        if (level == SuperRes.LEVEL_OFF) return false
        if (pageW <= 0 || pageH <= 0) return false
        if (maxPixels > 0 && pageW.toLong() * pageH.toLong() > maxPixels) return false
        val gain = estimateGain(pageW, pageH, viewW, viewH, fitWidth)
        return SuperRes.shouldApplyForScale(gain, level, gpuMinGain)
    }

    /**
     * 每本书一个目录名 —— 用 `comicKey` 的 MD5。
     *
     * 为什么哈希而不是直接用 key：key 是**路径/URL 派生**的，含 `/`、`:`、`?` 等，
     * 直接当目录名在部分文件系统上非法（与 `CoverLoader.fileOf` 同一套理由）。
     */
    fun dirName(comicKey: String): String =
        java.security.MessageDigest.getInstance("MD5")
            .digest(comicKey.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * 档位子目录名（**默认后端**专用，路径保持 `L<档位>` 不变）。
     *
     * ★ 档位必须编进路径：同一本书在「锐化」和「AI 超分」下的结果是**两张不同的图**，
     * 混在一个目录里会互相覆盖/串味（同 `CoverLoader.fileOf` 把尺寸编进文件名的教训）。
     *
     * 默认后端（[DEFAULT_BACKEND]）刻意**沿用旧路径**：C1 已经落盘的结果在升级后继续有效，
     * 不会因为"抽了后端接口"就让用户设备上的离线数据白算一遍。
     */
    fun levelDir(level: Int): String = "L$level"

    /**
     * 档位子目录名（**指定后端**）。
     *
     * 默认后端仍走 [levelDir] 的旧路径；其他后端（将来的 CNN 超分 / 上色）用
     * `<后端id>_L<档位>`，与默认后端的结果**物理隔离** —— 同页不同后端是两张不同的图，
     * 混放会互相覆盖。
     */
    fun levelDir(backendId: String, level: Int): String =
        if (backendId == DEFAULT_BACKEND) levelDir(level) else "${backendId}_L$level"

    /** 页文件名。JPEG 后缀（落盘用 `Bitmap.compress(JPEG)`）。 */
    fun fileName(index: Int): String = "$index.jpg"
}
