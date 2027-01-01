package com.dsh.comic

/**
 * C-11 翻页保持缩放：跨页的「倍率 + 视口焦点」快照与还原（纯计算）。
 *
 * 为什么不直接存矩阵：每一页的适配矩阵（[ZoomImageView.fitMatrix]）都不同
 * （图宽高、适宽/适高/原始、宽页自动放大、起点对齐都可能变），把上一页的
 * 屏幕矩阵原样套到下一页必然错位。这里存的是**与页面尺寸无关**的两样东西：
 *
 * - [Snap.ratio]：相对「适配缩放」的倍率（1 = 适配视图，2 = 适配后再放大两倍）；
 * - [Snap.fx] / [Snap.fy]：屏幕中心落在源图上的**归一化坐标**（0..1）。
 *
 * 还原时先在**本页**的适配矩阵里找到焦点对应的屏幕位置，再以该点为锚放大
 * `fitScale * ratio`，最后让这个锚点回到视口中心 —— 于是换了一张不同尺寸的页，
 * 看到的仍是同一块画面（大致焦点），倍率也一致。越界由 ZoomImageView.clamp() 兜底。
 *
 * 切段页（宽页拆分 / 纵切）与动画页不参与：段与段、动画与静态之间没有稳定的
 * 整页坐标可对齐，套快照只会停在相邻段上（错位），所以由调用方跳过。
 */
object ZoomKeep {

    /** 与 ZoomImageView.isZoomed 同一阈值：倍率不超过适配的 1.02 倍视为「没放大」。 */
    const val ZOOM_EPS = 1.02f

    /** 倍率上限（防异常矩阵把下一页放大到离谱）：还原时还会再受 maxScale 限制。 */
    const val MAX_RATIO_CAP = 16f

    /**
     * 一页缩放快照。
     * @param ratio 相对适配视图的倍率（> [ZOOM_EPS]）
     * @param fx 视口中心对应的源图横向归一化坐标（0..1）
     * @param fy 视口中心对应的源图纵向归一化坐标（0..1）
     */
    data class Snap(val ratio: Float, val fx: Float, val fy: Float)

    /**
     * 从当前矩阵导出快照。矩阵只含等比缩放 + 平移（ZoomImageView 只用 postScale/postTranslate），
     * 所以屏幕点 = (scale * 源点 + tx, scale * 源点 + ty)。
     *
     * @return 未放大（ratio ≤ [ZOOM_EPS]）、尺寸非法或数值异常时返回 null（= 不保留，下一页回适配）
     */
    fun snapshot(
        scale: Float,
        tx: Float,
        ty: Float,
        fitScale: Float,
        srcW: Int,
        srcH: Int,
        viewW: Int,
        viewH: Int,
    ): Snap? {
        if (srcW <= 0 || srcH <= 0 || viewW <= 0 || viewH <= 0) return null
        if (!scale.isFinite() || scale <= 0f) return null
        if (!fitScale.isFinite() || fitScale <= 0f) return null
        if (!tx.isFinite() || !ty.isFinite()) return null
        val ratio = scale / fitScale
        if (!ratio.isFinite() || ratio <= ZOOM_EPS) return null
        // 视口中心 → 源图坐标 → 归一化（拖到图外时钳到 0..1，还原点不会跑出页面）
        val sx = (viewW / 2f - tx) / scale
        val sy = (viewH / 2f - ty) / scale
        if (!sx.isFinite() || !sy.isFinite()) return null
        val fx = (sx / srcW).coerceIn(0f, 1f)
        val fy = (sy / srcH).coerceIn(0f, 1f)
        return Snap(ratio.coerceAtMost(MAX_RATIO_CAP), fx, fy)
    }

    /**
     * 本页实际采用的倍率：快照倍率，但不超过 `maxAbsScale / fitScale`（页面最大缩放限制）。
     * @return ≤ 0 表示不可还原（参数非法，或受限后连 [ZOOM_EPS] 都不到）
     */
    fun restoreRatio(snap: Snap, fitScale: Float, maxAbsScale: Float): Float {
        if (!fitScale.isFinite() || fitScale <= 0f) return 0f
        if (!maxAbsScale.isFinite() || maxAbsScale <= 0f) return 0f
        if (!snap.ratio.isFinite() || snap.ratio <= ZOOM_EPS) return 0f
        val cap = maxAbsScale / fitScale
        val r = minOf(snap.ratio, cap)
        if (!r.isFinite() || r <= ZOOM_EPS) return 0f
        return r
    }

    /**
     * 还原矩阵参数：返回 `[r, tx, ty]`，调用方执行
     * `matrix.set(fitMatrix); matrix.postScale(r, r); matrix.postTranslate(tx, ty)`。
     *
     * 推导：适配矩阵把源点 p 映到 `fitScale * p + (fitTx, fitTy)`；
     * 焦点在适配下的屏幕坐标 `a = fitScale * f * src + fitT`；
     * 放大 r 倍后再平移，使 `r * a + t = 视口中心` → `t = view / 2 - r * a`。
     *
     * @return 不可还原（参数非法 / 倍率受限后过小）时返回 null
     */
    fun restoreMatrix(
        snap: Snap,
        fitScale: Float,
        fitTx: Float,
        fitTy: Float,
        maxAbsScale: Float,
        srcW: Int,
        srcH: Int,
        viewW: Int,
        viewH: Int,
    ): FloatArray? {
        if (srcW <= 0 || srcH <= 0 || viewW <= 0 || viewH <= 0) return null
        if (!fitTx.isFinite() || !fitTy.isFinite()) return null
        val r = restoreRatio(snap, fitScale, maxAbsScale)
        if (r <= 0f) return null
        val ax = fitScale * snap.fx * srcW + fitTx
        val ay = fitScale * snap.fy * srcH + fitTy
        val tx = viewW / 2f - r * ax
        val ty = viewH / 2f - r * ay
        if (!tx.isFinite() || !ty.isFinite()) return null
        return floatArrayOf(r, tx, ty)
    }

    /** 一句话摘要（日志/调试用）：如 `2.50x @0.500,0.500`。 */
    fun describe(snap: Snap?): String {
        if (snap == null) return "适配"
        return String.format(java.util.Locale.US, "%.2fx @%.3f,%.3f", snap.ratio, snap.fx, snap.fy)
    }
}
