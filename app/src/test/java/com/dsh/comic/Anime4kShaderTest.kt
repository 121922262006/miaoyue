package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * mpv→GLSL 转换器单测。
 *
 * 直接拿**真实的 Anime4K 着色器文件**（放在 `src/test/resources/anime4k/`）来测，
 * 而不是手写一小段假输入 —— 这样"能不能解析真文件"才有意义。
 */
class Anime4kShaderTest {

    private fun realShader(): String =
        javaClass.classLoader!!.getResourceAsStream("anime4k/Anime4K_Upscale_CNN_x2_S.glsl")!!
            .bufferedReader().use { it.readText() }

    private fun passes() = Anime4kShader.parse(realShader())

    // ---------- 对真实文件的解析 ----------

    @Test
    fun realShader_yieldsFivePasses() {
        // 网络结构：4 层卷积 + 1 次 Depth-to-Space
        assertEquals(5, passes().size)
    }

    @Test
    fun realShader_firstFourAreConv_lastIsUpscale() {
        val p = passes()
        assertEquals("前 4 个 pass 应保持分辨率", listOf(1f, 1f, 1f, 1f), p.take(4).map { it.scale })
        assertEquals("最后一个 pass 应 2x 上采样", 2f, p[4].scale)
    }

    @Test
    fun realShader_passNames() {
        val names = passes().map { it.name }
        assertTrue("第 1 层应是 4x3x3x3 卷积：$names", names[0].contains("Conv-4x3x3x3"))
        assertTrue("第 2~4 层应是 4x3x3x8 卷积：$names", names[1].contains("Conv-4x3x3x8"))
        assertTrue("最后应是 Depth-to-Space：$names", names[4].contains("Depth-to-Space"))
    }

    @Test
    fun realShader_bindsAreCorrect() {
        val p = passes()
        assertEquals("第 1 层只读原图", listOf("MAIN"), p[0].binds)
        assertEquals("第 2 层读上一层的输出", listOf("conv2d_tf"), p[1].binds)
        // Depth-to-Space 同时需要「CNN 输出」与「原图」（残差相加）
        assertEquals(listOf("MAIN", "conv2d_last_tf"), p[4].binds)
    }

    @Test
    fun realShader_convLayersUseCReLU() {
        // 第 2~4 层的 go_0/go_1 分别是 relu(x) 与 relu(-x)，即 CReLU
        for (i in 1..3) {
            val g = passes()[i].glsl
            assertTrue("第 ${i + 1} 层应有 go_0：$g", g.contains("#define go_0"))
            assertTrue("第 ${i + 1} 层应有 go_1（CReLU 的负半）：$g", g.contains("#define go_1"))
            assertTrue("go_1 应是 relu(-x)", Regex("go_1.*max\\(-").containsMatchIn(g))
        }
        // 第 1 层只有 go_0（输入是原图，不做 CReLU）
        assertFalse(passes()[0].glsl.contains("#define go_1"))
    }

    // ---------- 生成的 GLSL 是否像样 ----------

    @Test
    fun generatedGlsl_isValidEs3Shape() {
        for (p in passes()) {
            val g = p.glsl
            assertTrue("${p.name} 应以 #version 300 es 开头", g.startsWith("#version 300 es"))
            assertTrue("${p.name} 应有精度限定", g.contains("precision highp float;"))
            assertTrue("${p.name} 应有输出变量", g.contains("out vec4 fragColor;"))
            assertTrue("${p.name} 应保留 hook()", g.contains("vec4 hook()"))
            assertTrue("${p.name} 应有 main()", g.contains("void main() { fragColor = hook(); }"))
        }
    }

    @Test
    fun generatedGlsl_hasNoMpvDirectivesLeft() {
        // 残留 //! 会被 GLES 编译报错
        for (p in passes()) {
            assertFalse("${p.name} 残留了 mpv 指令", p.glsl.contains("//!"))
        }
    }

    @Test
    fun generatedGlsl_declaresOneSamplerPerBind() {
        for (p in passes()) {
            for (i in p.binds.indices) {
                assertTrue("${p.name} 缺少 uTex$i", p.glsl.contains("uniform sampler2D uTex$i;"))
                assertTrue("${p.name} 缺少 uSize$i", p.glsl.contains("uniform vec2 uSize$i;"))
            }
            assertTrue("${p.name} 缺少 uOutSize", p.glsl.contains("uniform vec2 uOutSize;"))
        }
    }

    @Test
    fun generatedGlsl_texOffUsesPixelOffset() {
        // mpv 的 _texOff 是按像素偏移，必须换算成 o / size
        val g = passes()[0].glsl
        assertTrue("应生成 MAIN_texOff", g.contains("vec4 MAIN_texOff(vec2 o)"))
        assertTrue("应按纹理尺寸归一化偏移", g.contains("o / uSize0"))
    }

    @Test
    fun generatedGlsl_depthToSpaceHasPosSizePt() {
        // Depth-to-Space 用到 _pos/_size/_pt，必须都提供
        val g = passes()[4].glsl
        assertTrue(g.contains("conv2d_last_tf_pos"))
        assertTrue(g.contains("conv2d_last_tf_size"))
        assertTrue(g.contains("conv2d_last_tf_pt"))
        assertTrue(g.contains("vec4 MAIN_tex(vec2 p)"))
        assertTrue(g.contains("vec4 conv2d_last_tf_tex(vec2 p)"))
    }

    @Test
    fun convPasses_doNotEmitPosSizePt() {
        // 卷积层用不到这三个宏，不该生成（免得和 _texOff 混淆）
        assertFalse(passes()[0].glsl.contains("MAIN_pos"))
    }

    @Test
    fun generatedGlsl_definesKeepHashPrefix() {
        // ★ 回归：曾把捕获组写成不含 `#define`，生成出来的宏没有前缀 → 非法 GLSL。
        //   单测当场抓到（断言信息里能看到裸的 `go_0(...)`）。
        for (p in passes()) {
            val bare = Regex("^\\s*go_\\d+\\(", RegexOption.MULTILINE).find(p.glsl)
            assertTrue(
                "${p.name} 里出现了没有 #define 前缀的宏：${bare?.value}",
                bare == null
            )
        }
        assertTrue(passes()[0].glsl.contains("#define go_0("))
        assertTrue(passes()[1].glsl.contains("#define go_1("))
    }

    @Test
    fun generatedGlsl_hasNoCarriageReturns() {
        // 原文件是 CRLF，不归一化会把 \r 带进生成的 GLSL
        for (p in passes()) {
            assertFalse("${p.name} 残留了 \\r", p.glsl.contains('\r'))
        }
    }

    // ---------- 健壮性 ----------

    @Test
    fun emptyInput_returnsEmpty() {
        assertTrue(Anime4kShader.parse("").isEmpty())
        assertTrue(Anime4kShader.parse("   \n  ").isEmpty())
    }

    @Test
    fun garbageInput_returnsEmpty() {
        assertTrue(Anime4kShader.parse("not a shader at all").isEmpty())
    }

    @Test
    fun blockWithoutBind_isSkipped() {
        val bad = """
            //!DESC test-no-bind
            //!HOOK MAIN
            vec4 hook() {
                return vec4(1.0);
            }
        """.trimIndent()
        assertTrue("没有 //!BIND 的块应被跳过", Anime4kShader.parse(bad).isEmpty())
    }

    @Test
    fun blockWithoutHook_isSkipped() {
        val bad = """
            //!DESC test-no-hook
            //!BIND MAIN
            //!SAVE out
        """.trimIndent()
        assertTrue("没有 hook() 的块应被跳过", Anime4kShader.parse(bad).isEmpty())
    }

    @Test
    fun minimalValidBlock_parses() {
        val ok = """
            //!DESC my-pass
            //!HOOK MAIN
            //!BIND MAIN
            //!SAVE out
            vec4 hook() {
                return MAIN_texOff(vec2(1.0, 0.0));
            }
        """.trimIndent()
        val p = Anime4kShader.parse(ok)
        assertEquals(1, p.size)
        assertEquals(1f, p[0].scale, 0f)
        assertTrue(p[0].glsl.contains("MAIN_texOff"))
        assertTrue(p[0].glsl.contains("void main()"))
    }
}
