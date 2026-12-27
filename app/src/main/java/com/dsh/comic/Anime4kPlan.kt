package com.dsh.comic

import java.util.Locale

/**
 * 把 [Anime4kShader.parse] 出来的 pass 列表**规划成一张可直接执行的渲染图** —— 纯逻辑，可 JVM 单测。
 *
 * ## 为什么需要它（也就是 M 档卡住的那一步）
 * S 档的网络是一条**直线**：每个 pass 只读上一个 pass 的输出，所以渲染器用「ping-pong 两张纹理」
 * 就够了。M 档不是：它的稠密层（`Conv-4x1x1x56`）**一次读 7 张中间纹理**
 * （`conv2d_tf` … `conv2d_6_tf`，`//!BIND` 连写 7 行），ping-pong 那套「上一张是谁」的假设当场失效
 * —— 按顺序绑就会把 7 个输入全绑成同一张纹理，算出来的东西完全不对。
 *
 * 所以这里先把「谁输出、谁输入、各自多大、什么时候能释放」算清楚，[Anime4kGl] 只负责照着执行：
 * - **按名字管理纹理**：mpv 的 `//!SAVE` 名就是纹理名，`//!BIND` 名就是输入名（见 [SOURCE]）；
 * - **引用计数释放**：一张中间纹理在**最后一个读它的 pass 之后**立刻释放 ——
 * M 档峰值时要同时活着 7 张 float 纹理（8 字节/像素），不释放会白占几十 MB 显存；
 * - **峰值显存**：规划时就能算出来，用它决定「这一页配不配用 M 档」（见 [pick]）。
 *
 * 规划失败（有 `//!BIND` 找不到生产者）返回 null —— 调用方回落到别的档，绝不影响"能不能看"。
 */
object Anime4kPlan {

    /** RGBA16F：中间结果必须保留符号（下一层 CReLU 要 `relu(-x)`），8 字节/像素。 */
    const val BYTES_FLOAT = 8

    /** RGBA8：原图与最终输出，4 字节/像素。 */
    const val BYTES_RGBA = 4

    /** mpv 里主输入（也就是我们上传上去的原图）的名字。 */
    const val SOURCE = "MAIN"

    /** 一张纹理的账：尺寸 + 占用字节。 */
    private data class Tex(val w: Int, val h: Int, val bytes: Long)

    /** 一步渲染：一个 pass + 它这一步要用的具体输入。 */
    data class Step(
        /** 在 passes 里的下标（也就是已编译着色器程序的下标） */
        val program: Int,
        val pass: Anime4kShader.Pass,
        /** 输入纹理（名字 + 实际尺寸），顺序与 `//!BIND` 一致 → 依次绑到 texture unit 0..n */
        val inputs: List<Input>,
        /** 这一步写出的纹理名（`//!SAVE`） */
        val outName: String,
        val outW: Int,
        val outH: Int,
        /** 输出是不是浮点纹理（只有最后一步落到 RGBA8，好回读） */
        val floatOut: Boolean,
        /** 这一步**画完之后**可以释放的纹理名（引用计数归零） */
        val release: List<String>,
    )

    data class Input(val name: String, val w: Int, val h: Int)

    data class Plan(
        val steps: List<Step>,
        val outW: Int,
        val outH: Int,
        /** 全程"同时活着"的纹理字节数峰值（含原图与最终输出） */
        val peakBytes: Long,
    ) {
        val passCount: Int get() = steps.size
    }

    /**
     * 规划一次 2× 超分。
     *
     * @return null 表示**这个 pass 列表接不上**（某个 `//!BIND` 没有生产者 / 尺寸算不出来）
     * → 调用方回落到别的档位
     */
    fun plan(passes: List<Anime4kShader.Pass>, srcW: Int, srcH: Int): Plan? {
        if (passes.isEmpty() || srcW <= 0 || srcH <= 0) return null

        // 名字 → 纹理。原图一开始就在表里。
        val tex = HashMap<String, Tex>()
        tex[SOURCE] = Tex(srcW, srcH, srcW.toLong() * srcH * BYTES_RGBA)

        // 引用计数：每个名字被多少个 pass 读（同一个 pass 里重复绑定只算一次）
        val uses = HashMap<String, Int>()
        for (p in passes) for (b in p.binds.distinct()) uses[b] = (uses[b] ?: 0) + 1

        var live = tex.getValue(SOURCE).bytes
        var peak = live
        val steps = ArrayList<Step>(passes.size)

        for ((i, p) in passes.withIndex()) {
            // 没有 bind 的 pass 直接判为"接不上"。
            // 下面 `tex[inputs[0].name]` 的兜底会**在 inputs 为空时抛 IOOBE** ——
            // 正常 shader 不会这么写，但这是解析用户/资源文件得来的结构，
            // 一条空 `//!BIND` 列表就能让超分在解码线程上崩掉，而报错信息与真正原因无关。
            if (p.binds.isEmpty()) return null
            val inputs = ArrayList<Input>(p.binds.size)
            for (b in p.binds) {
                val t = tex[b] ?: return null          // 没有生产者：这张网接不上
                inputs.add(Input(b, t.w, t.h))
            }
            // 输出尺寸 = 被引用纹理的尺寸 ×（`//!WIDTH x.w 2 *` 的倍率）
            // 没写 //!WIDTH 就退化成"跟第一个输入同尺寸"
            val base = tex[p.widthRef] ?: tex[inputs[0].name] ?: return null
            val k = p.scale.toInt().coerceAtLeast(1)
            val ow = base.w * k
            val oh = base.h * k
            val outName = p.save.ifEmpty { "out$i" }
            val floatOut = i != passes.lastIndex
            val outBytes = ow.toLong() * oh * if (floatOut) BYTES_FLOAT else BYTES_RGBA

            // 峰值发生在"这一步的输入都还在 + 新输出刚分配"的时刻
            live += outBytes
            if (live > peak) peak = live

            // 引用计数归零的输入：这一步画完之后释放
            // （注意 final pass 的 `//!SAVE MAIN` 会把原图 MAIN 顶掉，这里也照样释放旧的那张）
            val release = ArrayList<String>(2)
            for (b in p.binds.distinct()) {
                val left = (uses[b] ?: 0) - 1
                uses[b] = left
                if (left == 0) release.add(b)
            }
            for (b in release) {
                val t = tex.remove(b) ?: continue
                live -= t.bytes
            }

            tex[outName] = Tex(ow, oh, outBytes)
            steps.add(Step(i, p, inputs, outName, ow, oh, floatOut, release))
        }

        val last = steps.last()
        return Plan(steps, last.outW, last.outH, peak)
    }

    /**
     * 这一档**实际要占多少显存**：
     * - 整页装得下 → 整页峰值；
     * - 整页装不下、但分块后每块装得下 → **分块后的峰值**（只看一条的高度）；
     * - 连分块也救不了 → [Long.MAX_VALUE]（等于"这档用不了"）。
     *
     * ★ 选档必须用这个、不能用整页峰值：否则大页面里 M 档**永远不会被考虑**
     * （整页峰值必然超预算），而分块本来就是为了让它能跑 —— 这正是加分块的目的。
     */
    fun effectivePeak(whole: Plan, tiling: Tiling?, budgetBytes: Long): Long = when {
        whole.peakBytes <= budgetBytes -> whole.peakBytes
        tiling != null && tiling.bandPeakBytes <= budgetBytes -> tiling.bandPeakBytes
        else -> Long.MAX_VALUE
    }

    /**
     * 在候选档里挑**从哪一档开始试**。
     *
     * 规则：**优先最清晰且装得下的那个**；一个都装不下，就用最后一个（最省的那个）。
     *
     * 为什么"装不下也照样跑最后一个"：S 档是**今天的既有行为**（加预算守门之前它就跑着），
     * 新加的 M 档只是"装得下就更好"，不该因为它装不下而把原本能用的 GPU 路径整个关掉。
     *
     * 注意返回的是**下标**而不是"就它了"：调用方还要从这一档开始**逐个往下试**
     * （M 档可能因为显存/驱动在运行时失败，那时应该降级到 S，而不是直接掉到 CPU 路径）。
     *
     * @param candidates 按清晰度**从高到低**排的 (档名, 有效峰值) 列表 —— 峰值请用 [effectivePeak] 算
     * @return 起始下标；候选为空返回 null
     */
    fun pick(candidates: List<Pair<String, Long>>, budgetBytes: Long): Int? {
        if (candidates.isEmpty()) return null
        val i = candidates.indexOfFirst { it.second <= budgetBytes }
        return if (i >= 0) i else candidates.lastIndex
    }

    /** 人类可读的显存账（日志用）。 */
    fun mb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1048576.0)

    // - ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- -----
    // 分块（大页面用）：整页装不下显存时，把源图按横条切开跑
    // - ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- ----- -----

    /**
     * 横向重叠（halo，单位：**源像素**）。
     *
     * 为什么是 8：M 档的链是 7 层 3×3 卷积（每层向外扩 1 像素）→ 感受野半径 7，
     * 再留 1 像素余量。只要每块都多带 [HALO] 像素的邻域，**块内部的结果与整页渲染逐像素一致**
     * （halo 区会因为 CLAMP_TO_EDGE 而不准，但那一圈我们不要）。
     */
    const val HALO = 8

    /** 一条横条：渲染源图的 [texY0, texY1)，但只有 [y0, y1) 是有效输出（其余是 halo）。 */
    data class Band(val y0: Int, val y1: Int, val texY0: Int, val texY1: Int) {
        val texH: Int get() = texY1 - texY0
    }

    data class Tiling(
        val bands: List<Band>,
        /** 单块渲染时的峰值显存（应当 ≤ 预算） */
        val bandPeakBytes: Long,
        val halo: Int = HALO,
    )

    /**
     * 整页显存装不下时，规划"切几条"。
     *
     * @return **null** 表示"不用分块"（整页就装得下）或"分块也救不了"（页太宽 / 预算太小）
     */
    fun tiling(passes: List<Anime4kShader.Pass>, srcW: Int, srcH: Int, budgetBytes: Long): Tiling? {
        if (passes.isEmpty() || srcW <= 0 || srcH <= 0) return null
        val whole = plan(passes, srcW, srcH) ?: return null
        if (whole.peakBytes <= budgetBytes) return null          // 整页就够，不用切
        if (srcH <= 1) return null

        // 二分"每条最高多少像素"（peak 随高度单调不减）
        var lo = 1
        var hi = srcH
        var best = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val texH = (mid + 2 * HALO).coerceAtMost(srcH)
            val p = plan(passes, srcW, texH) ?: return null
            if (p.peakBytes <= budgetBytes) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (best <= 0) return null                               // 连一条最小高度的块都放不下

        val bands = ArrayList<Band>(srcH / best + 1)
        var y = 0
        while (y < srcH) {
            val y1 = (y + best).coerceAtMost(srcH)
            bands.add(Band(y, y1, (y - HALO).coerceAtLeast(0), (y1 + HALO).coerceAtMost(srcH)))
            y = y1
        }
        val worstH = bands.maxOf { it.texH }
        val peak = plan(passes, srcW, worstH)?.peakBytes ?: return null
        return Tiling(bands, peak)
    }
}
