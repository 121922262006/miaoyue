package com.dsh.comic

/**
 * 把 **Anime4K 的 mpv hook 格式着色器**转成 Android 能直接编译的 **GLSL ES 3.0** 片元着色器。
 *
 * ## 为什么要转换
 * Anime4K（MIT，见 `assets/anime4k/LICENSE.txt`）的模型是**权重内联的 GLSL**：
 * 一个 18 KB 的文本里装着 4 层卷积 + CReLU + 像素重排，**不需要推理框架、不需要 native 库**。
 * 但它写成了 **mpv 的 hook 格式**（`//!HOOK` / `//!BIND` / `//!SAVE` / `vec4 hook()`），
 * 需要把每个 pass 包成独立的片元着色器，才能喂给 GLES。
 *
 * ## 转换规则（对着 mpv 的语义来）
 * | mpv 写法 | 含义 | GLSL 对应 |
 * |---|---|---|
 * | `<bind>_texOff(vec2(x,y))` | 按**像素**偏移采样 | `texture(uTexN, pos + off / sizeN)` |
 * | `<bind>_tex(vec2(p))` | 按**归一化坐标**采样 | `texture(uTexN, p)` |
 * | `<bind>_pos` | 当前片元在输出上的归一化坐标 | `gl_FragCoord.xy / uOutSize` |
 * | `<bind>_size` | 该纹理的像素尺寸 | `uSizeN` |
 * | `<bind>_pt` | 一个 texel 的归一化大小 | `1.0 / uSizeN` |
 * | `vec4 hook()` | 片元主函数 | 包成 `void main()` |
 *
 * ## 三类坑（都踩过，见 HANDOFF 踩坑 58）
 * 1. **`#define` 的形态不止一种**。S 档写 `#define go_0(x_off, y_off) (...)`，
 *    M 档的稠密层写 **`#define g_0 (max(...))`（没有参数列表）** ——
 *    早期正则只认 `go_N(...)`，M 档那 14 个宏会被**整块丢掉**，生成的 GLSL 直接编译失败。
 *    现在按「任意 `#define` 整行」抓。
 * 2. **辅助函数/宏不能按"是不是 1× pass"来给**。早期只在 2× 的 Depth-to-Space 里生成
 *    `_tex/_pos/_size/_pt`，可 M 档的稠密层是 **1× 的 pass 却在用 `<bind>_tex(<bind>_pos)`**。
 *    现在按「这个 pass 里**实际引用了哪些**」逐个生成（词边界匹配，避免 `a` 误命中 `aa_pos`）。
 * 3. **`//!SAVE` 是网络的连线**。mpv 靠名字把 pass 串起来（`conv2d_tf` → … → `conv2d_last_tf`），
 *    M 档的稠密层一次读 **7 张**中间纹理 —— 这就是渲染器必须从 ping-pong 改成
 *    「按名字管理纹理」的原因，规划逻辑在 [Anime4kPlan]。
 *
 * ## 纯逻辑
 * 只做文本变换，不碰 GL —— 所以能在 JVM 单测里钉住"pass 数、binds、输出倍率、生成源码合法"。
 * 真正的编译/执行在 [Anime4kGl] 里。
 */
object Anime4kShader {

    /** 一个渲染 pass。 */
    data class Pass(
        /** 来自 `//!DESC`，用于日志与单测 */
        val name: String,
        /** `//!BIND` 列出的输入纹理名（第一个通常含主输入，但不保证是 MAIN） */
        val binds: List<String>,
        /** `//!SAVE` 的输出纹理名（mpv 用名字连线；空串表示没写） */
        val save: String,
        /**
         * `//!WIDTH <名字>.w …` 里被引用的纹理名 —— 输出尺寸按**它**算。
         * 例：`//!WIDTH conv2d_tf.w` → 输出与 `conv2d_tf` 同尺寸；
         * `//!WIDTH conv2d_last_tf.w 2 *` → 输出的宽是它的 2 倍。
         * 空串表示没写（规划时退化成"跟第一个输入同尺寸"）。
         */
        val widthRef: String,
        /** 输出相对 [widthRef] 的倍率：卷积层是 1f，Depth-to-Space 是 2f */
        val scale: Float,
        /** 可直接 `glShaderSource` 的 GLSL ES 3.0 片元着色器 */
        val glsl: String,
    )

    private val BIND = Regex("//!BIND\\s+(\\S+)")
    private val SAVE = Regex("//!SAVE\\s+(\\S+)")
    private val WIDTH_REF = Regex("//!WIDTH\\s+(\\S+?)\\.w")

    /** `//!WIDTH x.w 2 *` / `//!HEIGHT x.h 2 *` 里的倍率；两个都看，取最大。 */
    private val MULT = Regex("//!(?:WIDTH|HEIGHT)\\s+\\S+\\.\\w+\\s+(\\d+)\\s*\\*")

    /**
     * 抓整行 `#define`（**不限定宏名形态**）。
     * ⚠ 捕获组必须**包含 `#define`** —— 早期写成只捕获 `go_N(...)`，
     * 生成出来的源码就丢了 `#define` 前缀，变成一句非法的 GLSL（单测当场抓到）；
     * 同一个正则还只认带参数列表的宏，把 M 档的 `#define g_0 (...)` 漏掉（M 档接不上的根因）。
     */
    private val DEFINE = Regex("^(#define\\s+.*)$", RegexOption.MULTILINE)
    private val HOOK = Regex("vec4 hook\\(\\)\\s*\\{")

    /**
     * 解析 mpv hook 着色器。
     *
     * @return 按执行顺序排列的 pass；解析不出任何 pass 时返回空表（调用方据此回落）
     */
    fun parse(mpv: String): List<Pass> {
        if (mpv.isBlank()) return emptyList()
        // 统一换行：原文件是 CRLF，不归一化会把 \r 带进生成的 GLSL
        val text = mpv.replace("\r\n", "\n").replace('\r', '\n')
        // 每个 pass 以 `//!DESC <名字>` 开头，名字就是该行剩下的部分
        val blocks = text.split("//!DESC ").drop(1)
        val passes = ArrayList<Pass>(blocks.size)
        for (blk in blocks) {
            val name = blk.lineSequence().firstOrNull()?.trim().orEmpty()
            if (name.isEmpty()) continue
            val binds = BIND.findAll(blk).map { it.groupValues[1] }.toList()
            if (binds.isEmpty()) continue
            val body = hookBody(blk) ?: continue
            val save = SAVE.find(blk)?.groupValues?.get(1).orEmpty()
            val widthRef = WIDTH_REF.find(blk)?.groupValues?.get(1).orEmpty()
            val defines = DEFINE.findAll(blk).map { it.groupValues[1].trimEnd() }.toList()
            passes.add(Pass(name, binds, save, widthRef, outputScale(blk), build(binds, defines, body)))
        }
        return passes
    }

    /** 从 `//!WIDTH/HEIGHT … N *` 里取输出倍率；没有倍率行 → 1。 */
    private fun outputScale(blk: String): Float {
        val n = MULT.findAll(blk).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 1
        return n.coerceAtLeast(1).toFloat()
    }

    /** 取 `vec4 hook() {` 到**顶格** `}` 之间的函数体。 */
    private fun hookBody(blk: String): String? {
        val m = HOOK.find(blk) ?: return null
        val start = m.range.last + 1
        val end = blk.indexOf("\n}", start)
        if (end < 0) return null
        return blk.substring(start, end).trim('\n')
    }

    private fun build(binds: List<String>, defines: List<String>, body: String): String {
        val sb = StringBuilder(1024 + body.length)
        // 宏 + 函数体 = 这个 pass 真正会引用的符号集合（宏可能是别的宏的中间层，所以两者一起看）
        val used = defines.joinToString("\n") + "\n" + body
        sb.append("#version 300 es\n")
        sb.append("precision highp float;\n")
        sb.append("precision highp sampler2D;\n")
        for (i in binds.indices) {
            sb.append("uniform sampler2D uTex$i;\n")
            sb.append("uniform vec2 uSize$i;\n")
        }
        sb.append("uniform vec2 uOutSize;\n")
        sb.append("out vec4 fragColor;\n\n")

        // 采样辅助：mpv 的 <bind>_texOff 是按像素偏移，这里换算成归一化偏移
        for (i in binds.indices) {
            val b = binds[i]
            if (uses(used, b, "texOff")) {
                sb.append("vec4 ${b}_texOff(vec2 o) {\n")
                sb.append("    return texture(uTex$i, gl_FragCoord.xy / uOutSize + o / uSize$i);\n")
                sb.append("}\n")
            }
            if (uses(used, b, "tex")) {
                sb.append("vec4 ${b}_tex(vec2 p) { return texture(uTex$i, p); }\n")
            }
            // 下面三个是宏，本身不占运行时开销；按需生成只是为了生成出来的源码好读
            if (uses(used, b, "pos")) sb.append("#define ${b}_pos (gl_FragCoord.xy / uOutSize)\n")
            if (uses(used, b, "size")) sb.append("#define ${b}_size uSize$i\n")
            if (uses(used, b, "pt")) sb.append("#define ${b}_pt (1.0 / uSize$i)\n")
        }
        sb.append('\n')
        for (d in defines) sb.append(d).append('\n')
        sb.append("\nvec4 hook() {\n")
        sb.append(body).append('\n')
        sb.append("}\n\n")
        sb.append("void main() { fragColor = hook(); }\n")
        return sb.toString()
    }

    /**
     * 这个 pass 引用了 `<bind>_<what>` 吗。
     *
     * ★ 用**词边界**匹配：`\ba_pos\b` 不该被 `aa_pos` 命中，而 `conv2d_tf_tex` 也不该被
     * `conv2d_tf_texOff` 命中（后面紧跟 `O`，不是词边界）。
     */
    private fun uses(text: String, bind: String, what: String): Boolean =
        Regex("\\b${Regex.escape(bind)}_$what\\b").containsMatchIn(text)
}
