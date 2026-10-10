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
 * | `<bind>_pos` | 归一化输出坐标 | `gl_FragCoord.xy / uOutSize` |
 * | `<bind>_size` | 该纹理的像素尺寸 | `uSizeN` |
 * | `<bind>_pt` | 一个 texel 的归一化大小 | `1.0 / uSizeN` |
 * | `vec4 hook()` | 片元主函数 | 包成 `void main()` |
 *
 * ## 纯逻辑
 * 只做文本变换，不碰 GL —— 所以能在 JVM 单测里钉住"5 个 pass、输出倍率、生成源码合法"。
 * 真正的编译/执行在 [Anime4kGl] 里。
 */
object Anime4kShader {

    /** 一个渲染 pass。 */
    data class Pass(
        /** 来自 `//!DESC`，用于日志与单测 */
        val name: String,
        /** `//!BIND` 列出的输入纹理名（第一个是主输入） */
        val binds: List<String>,
        /** 输出相对输入的倍率：卷积层是 1f，Depth-to-Space 是 2f */
        val scale: Float,
        /** 可直接 `glShaderSource` 的 GLSL ES 3.0 片元着色器 */
        val glsl: String,
    )

    private val BIND = Regex("//!BIND\\s+(\\S+)")

    /**
     * 抓整行 `#define go_N(...) (...)`。
     * ⚠ 捕获组必须**包含 `#define`** —— 早期写成只捕获 `go_N(...)`，
     * 生成出来的源码就丢了 `#define` 前缀，变成一句非法的 GLSL（单测当场抓到）。
     */
    private val DEFINE = Regex("^(#define\\s+go_\\d+\\([^)]*\\)\\s*\\(.*\\))\\s*$", RegexOption.MULTILINE)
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
            val scale = outputScale(blk)
            val defines = DEFINE.findAll(blk).map { it.groupValues[1] }.toList()
            passes.add(Pass(name, binds, scale, build(binds, scale, defines, body)))
        }
        return passes
    }

    /** `//!WIDTH <bind>.w 2 *` → 2f；没有倍率行 → 1f */
    private fun outputScale(blk: String): Float =
        if (Regex("//!WIDTH\\s+\\S+\\.w\\s+2\\s*\\*").containsMatchIn(blk)) 2f else 1f

    /** 取 `vec4 hook() {` 到**顶格** `}` 之间的函数体。 */
    private fun hookBody(blk: String): String? {
        val m = HOOK.find(blk) ?: return null
        val start = m.range.last + 1
        val end = blk.indexOf("\n}", start)
        if (end < 0) return null
        return blk.substring(start, end).trim('\n')
    }

    private fun build(binds: List<String>, scale: Float, defines: List<String>, body: String): String {
        val sb = StringBuilder(1024 + body.length)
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
            sb.append("vec4 ${b}_texOff(vec2 o) {\n")
            sb.append("    return texture(uTex$i, gl_FragCoord.xy / uOutSize + o / uSize$i);\n")
            sb.append("}\n")
            // 只有非 1x 的 pass（Depth-to-Space）会用到这三个
            if (scale != 1f) {
                sb.append("vec4 ${b}_tex(vec2 p) { return texture(uTex$i, p); }\n")
                sb.append("#define ${b}_pos (gl_FragCoord.xy / uOutSize)\n")
                sb.append("#define ${b}_size uSize$i\n")
                sb.append("#define ${b}_pt (1.0 / uSize$i)\n")
            }
        }
        sb.append('\n')
        for (d in defines) sb.append(d).append('\n')
        sb.append("\nvec4 hook() {\n")
        sb.append(body).append('\n')
        sb.append("}\n\n")
        sb.append("void main() { fragColor = hook(); }\n")
        return sb.toString()
    }
}
