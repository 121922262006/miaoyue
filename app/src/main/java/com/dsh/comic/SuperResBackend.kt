package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap

/**
 * 默认增强后端：**现有的「双三次放大 + USM 锐化」实现**（[SuperResRenderer]）。
 *
 * 它只是把老实现包一层，行为与 C1 落地时**完全一致** —— 抽接口不能顺手改行为，
 * 否则"离线结果突然变了"会被误判成回归。id 固定为 `cpu`，
 * 因此落盘路径仍是旧的 `L<档位>/`，升级后已有离线结果继续有效（不用重算）。
 *
 * 为什么叫 cpu：这条路径主要吃 CPU（GPU 只用在「锐化」档的 shader 上），
 * 与将来"CNN 推理"后端区分开。
 */
object SuperResBackend : EnhanceBackend {

    override val id: String = OfflineEnhance.DEFAULT_BACKEND

    /** 纯 Kotlin/Java + 系统 API，任何设备都能跑。 */
    override fun available(ctx: Context): Boolean = true

    override fun enhance(ctx: Context, src: Bitmap, req: EnhanceRequest): EnhanceOutput? {
        if (req.level == SuperRes.LEVEL_OFF) return null
        val r = SuperResRenderer.enhance(ctx, src, req.level, req.gain, req.visible)
        return EnhanceOutput(r.bitmap, r.appliedLevel, r.scale)
    }
}
