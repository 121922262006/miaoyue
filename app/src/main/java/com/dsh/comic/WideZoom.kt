package com.dsh.comic

/**
 * 宽图自动放大与缩放起始位置（P1-10，2026-10-17）。
 *
 * ## 问题
 * 双页扫描图（一张图里并排两页）在「整页适配」下会被缩成屏幕中间一条：**宽度撑满、
 * 高度只有一半左右**，字小到看不清；用户每次都得手动捏合放大，放大后还停在画面正中
 * （看到的是两页的接缝），要继续读得先自己拖到边缘。
 *
 * ## 两条规则
 * 1. **宽图自动放大**：宽高比 ≥ [PageSlicing.WIDE_RATIO] 的页，在整页适配下直接放大到
 *    **高度撑满**（水平溢出，靠拖动看左右两半）。比"缩成一条"可读，也比"自动拆半页"
 *    更接近纸质阅读的直觉（能看到半页 + 邻页的一部分）。
 * 2. **缩放起始位置**：溢出时从**阅读起点那一边**开始（右→左从右缘，左→右从左缘），
 *    而不是居中——居中必然停在"接缝"上，等于每次都要多拖一次。
 *
 * 纯 Kotlin/JVM，可单测；真正落矩阵的是 [ZoomImageView.resetToFit]。
 */
object WideZoom {

    /** 是否该自动放大：宽页 + 用户开启。（翻页/连续模式由宿主把关：连续滚动不需要。） */
    fun shouldAutoZoom(imgW: Int, imgH: Int, enabled: Boolean): Boolean =
        enabled && PageSlicing.isWidePage(imgW, imgH, true)

    /** 自动放大的目标缩放：高度撑满（= 视口高 / 图高）。 */
    fun targetScale(viewW: Int, viewH: Int, imgW: Int, imgH: Int): Float {
        if (imgH <= 0 || viewH <= 0) return 1f
        return viewH.toFloat() / imgH
    }

    /**
     * 溢出时的起始左边界（屏幕坐标）。
     *
     * @param drawnW 图绘制后的宽度（= 图宽 × 缩放）
     * @param atReadingEdge 是否对齐阅读起点边缘（设置项；关掉则居中）
     * @param rtl 右→左阅读（起点在右缘）
     */
    fun startLeft(viewW: Float, drawnW: Float, atReadingEdge: Boolean, rtl: Boolean): Float = when {
        drawnW <= viewW -> (viewW - drawnW) / 2f
        atReadingEdge && rtl -> viewW - drawnW
        atReadingEdge -> 0f
        else -> (viewW - drawnW) / 2f
    }
}
