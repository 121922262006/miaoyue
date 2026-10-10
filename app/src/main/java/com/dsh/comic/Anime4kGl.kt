package com.dsh.comic

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 用 **GLES 离屏渲染**跑 Anime4K 的 CNN 着色器（方案 1）。
 *
 * ## 为什么是离屏 EGL 而不是 GLSurfaceView / RuntimeShader
 * - `GLSurfaceView`：要把 [ZoomImageView] 的缩放/拖动/切段整套手势逻辑重写成 GL 渲染循环 —— 不值得。
 * - `RuntimeShader`（AGSL）：代码最少，但 **API 33+**；本项目的测试机是 API 32，覆盖率也不足。
 * - **离屏 EGL**（本实现）：API 21+，不碰 UI 层，**无 native 依赖**，跑完把结果读回成 Bitmap 即可。
 *
 * ## 为什么中间结果必须用浮点纹理
 * 卷积层的输出是**有符号**的（下一层的 CReLU 要 `relu(x)` 与 `relu(-x)`）。
 * 存成 RGBA8 会把负数截成 0，CReLU 直接失效。所以中间纹理用 `GL_RGBA16F`；
 * 设备不支持时**整个 GPU 路径放弃**（返回 null，上层回落到 CPU 实现）。
 *
 * ## 线程模型
 * EGL 上下文**绑定线程**，所以这里自带一条 `HandlerThread`：
 * 上下文、着色器程序都只在这条线程上创建与使用，且**常驻复用** ——
 * 每页重建上下文 + 重新编译 18 KB 的着色器要几十到几百毫秒，代价太高。
 * 外部调用 [upscale2x] 会阻塞等待结果（调用方本来就在后台线程）。
 *
 * ## 失败即回落
 * 这个类里**任何一步失败都返回 null**，绝不抛给上层 —— 超分失败不能影响"能不能看"。
 */
object Anime4kGl {

    private const val TAG = "Anime4kGl"

    /** 单次等待上限。GPU 正常时是几十毫秒，超时说明驱动卡住了。 */
    private const val TIMEOUT_MS = 8_000L

    /**
     * `EGL_OPENGL_ES3_BIT_KHR` 的原始值。
     * `EGL14` 里没有暴露这个常量（它在 `EGL_KHR_create_context` 扩展里），所以直接写值。
     */
    private const val EGL_OPENGL_ES3_BIT = 0x0040

    private val thread = HandlerThread("anime4k-gl").apply { start() }
    private val handler = Handler(thread.looper)

    // ---- 以下状态只在 GL 线程上访问 ----
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var vao = 0
    private var vbo = 0
    private var programs: List<Int> = emptyList()
    private var sourceHash = 0

    /** 探测状态：0 = 还没探过，1 = 可用，2 = 不可用。用 volatile 让 UI 线程能安全地"只看一眼"。 */
    @Volatile
    private var probeState = 0

    private const val PROBE_UNKNOWN = 0
    private const val PROBE_OK = 1
    private const val PROBE_NO = 2

    /**
     * **非阻塞**地问"这台设备能用 GPU 超分吗"。
     * @return null = 还没探测过；true/false = 已知结论
     *
     * 设置面板用这个（在 UI 线程上），**不要**用 [isSupported] —— 那个会阻塞等 GL 初始化。
     */
    fun isSupportedCached(): Boolean? = when (probeState) {
        PROBE_OK -> true
        PROBE_NO -> false
        else -> null
    }

    /** 启动时在后台预热一次（避免用户第一次翻到低清页时才付初始化代价）。 */
    fun warmUp() {
        if (probeState != PROBE_UNKNOWN) return
        handler.post { probe() }
    }

    /** 阻塞式探测（调用方必须在后台线程）。 */
    fun isSupported(): Boolean {
        probe()
        return probeState == PROBE_OK
    }

    /** 只在 GL 线程上真正做初始化；结论缓存到 [probeState]。 */
    private fun probe(): Boolean {
        if (probeState != PROBE_UNKNOWN) return probeState == PROBE_OK
        val ok = runOnGl { ensureInit() }
        probeState = if (ok) PROBE_OK else PROBE_NO
        return ok
    }

    /**
     * 把 [src] 按 Anime4K 放大 **2 倍**。
     *
     * @param passes [Anime4kShader.parse] 的结果
     * @return 放大后的位图；**任何失败都返回 null**（调用方必须回落到 CPU 路径）
     */
    fun upscale2x(src: Bitmap, passes: List<Anime4kShader.Pass>): Bitmap? {
        if (src.isRecycled || src.width < 4 || src.height < 4) return null
        if (passes.isEmpty()) return null
        var out: Bitmap? = null
        val ok = runOnGl {
            out = try {
                render(src, passes)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "GPU 超分失败，回落 CPU：${t.message}")
                null
            }
        }
        return if (ok) out else null
    }

    // ------------------------------------------------------------------
    // GL 线程调度
    // ------------------------------------------------------------------

    private inline fun runOnGl(crossinline block: () -> Unit): Boolean {
        if (Thread.currentThread() === thread) {   // 已在 GL 线程：直接跑，避免自锁
            block(); return true
        }
        val latch = CountDownLatch(1)
        handler.post { try { block() } finally { latch.countDown() } }
        return try {
            latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

    private fun ensureInit(): Boolean {
        if (display !== EGL14.EGL_NO_DISPLAY) return true
        return try {
            initEgl() && initGl()
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "GPU 超分不可用：${t.message}")
            release()
            false
        }
    }

    private fun initEgl(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display === EGL14.EGL_NO_DISPLAY) return false
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return false

        val cfgAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
            return false
        }
        val config = configs[0] ?: return false

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (context === EGL14.EGL_NO_CONTEXT) return false

        // 1x1 的 pbuffer 就够：真正的绘制都进 FBO
        val surfAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE
        )
        surface = EGL14.eglCreatePbufferSurface(display, config, surfAttribs, 0)
        if (surface === EGL14.EGL_NO_SURFACE) return false

        return EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    private fun initGl(): Boolean {
        // 全屏四边形（triangle strip），顶点直接给裁剪空间坐标
        val verts = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val buf = ByteBuffer.allocateDirect(verts.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(verts); position(0) }
        val bufs = IntArray(1)
        GLES30.glGenBuffers(1, bufs, 0)
        vbo = bufs[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, buf, GLES30.GL_STATIC_DRAW)

        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        vao = vaos[0]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
        return true
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    private fun render(src: Bitmap, passes: List<Anime4kShader.Pass>): Bitmap? {
        if (!ensureInit()) return null
        if (!compilePrograms(passes)) return null

        val w = src.width
        val h = src.height
        val ow = w * 2
        val oh = h * 2

        // 纹理：tex0 = 原图；A/B = 中间层（WxH）；out = 输出（2W x 2H）
        val tex = IntArray(4)
        GLES30.glGenTextures(4, tex, 0)
        val fbo = IntArray(4)
        GLES30.glGenFramebuffers(4, fbo, 0)

        val rgba = if (src.config == Bitmap.Config.ARGB_8888) src
        else src.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        try {
            // 原图：普通 RGBA8 就够
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
            setTexParams()
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, rgba, 0)
            if (attach(fbo[0], tex[0], w, h) == null) return null

            // 中间层必须浮点：卷积输出有负数，RGBA8 会把 CReLU 废掉
            for (i in 1..2) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[i])
                setTexParams()
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
                    GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
                )
                if (attach(fbo[i], tex[i], w, h) == null) {
                    android.util.Log.i(TAG, "设备不支持 RGBA16F 渲染目标，放弃 GPU 路径")
                    return null
                }
            }
            // 输出
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[3])
            setTexParams()
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, ow, oh, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            if (attach(fbo[3], tex[3], ow, oh) == null) return null

            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glViewport(0, 0, ow, oh)
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glBindVertexArray(vao)

            // 中间层 ping-pong：A → B → A → B
            val pingPong = intArrayOf(1, 2, 1, 2)
            for (i in passes.indices) {
                val p = passes[i]
                val isLast = i == passes.lastIndex
                val target = if (isLast) 3 else pingPong[i]
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[target])
                GLES30.glViewport(0, 0, if (isLast) ow else w, if (isLast) oh else h)

                GLES30.glUseProgram(programs[i])
                // 输入纹理按 binds 顺序绑定：
                //  - 卷积层只有 1 个 bind，就是上一层的输出（ping-pong）
                //  - 最后一个 pass（Depth-to-Space）有 2 个 bind：原图（残差）与最后一层卷积输出
                for (b in p.binds.indices) {
                    val unit = if (p.binds[b] == "MAIN") tex[0] else tex[pingPong[i - 1]]
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + b)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, unit)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(programs[i], "uTex$b"), b)
                    // 所有输入纹理都是 W×H（输出才可能 2W×2H）
                    GLES30.glUniform2f(
                        GLES30.glGetUniformLocation(programs[i], "uSize$b"),
                        w.toFloat(), h.toFloat()
                    )
                }
                GLES30.glUniform2f(
                    GLES30.glGetUniformLocation(programs[i], "uOutSize"),
                    (if (isLast) ow else w).toFloat(), (if (isLast) oh else h).toFloat()
                )
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            }

            // 回读
            val bytes = ByteBuffer.allocateDirect(ow * oh * 4).order(ByteOrder.nativeOrder())
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[3])
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, ow, oh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bytes)
            val err = GLES30.glGetError()
            if (err != GLES30.GL_NO_ERROR) {
                android.util.Log.w(TAG, "glReadPixels 失败 err=$err")
                return null
            }
            bytes.rewind()
            val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
            out.copyPixelsFromBuffer(bytes)
            return out
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(4, fbo, 0)
            GLES30.glDeleteTextures(4, tex, 0)
            if (rgba !== src) rgba.recycle()
        }
    }

    private fun setTexParams() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    /** 建 FBO 并检查完整性；不完整返回 null（调用方据此放弃 GPU 路径）。 */
    private fun attach(fbo: Int, tex: Int, w: Int, h: Int): Int? {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0
        )
        val st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        return if (st == GLES30.GL_FRAMEBUFFER_COMPLETE) fbo else null
    }

    // ------------------------------------------------------------------
    // 着色器
    // ------------------------------------------------------------------

    private fun compilePrograms(passes: List<Anime4kShader.Pass>): Boolean {
        val hash = passes.joinToString("|") { it.name + it.glsl.length }.hashCode()
        if (hash == sourceHash && programs.size == passes.size && programs.all { it != 0 }) return true
        for (p in programs) if (p != 0) GLES30.glDeleteProgram(p)
        programs = passes.map { compileProgram(it.glsl) }
        if (programs.any { it == 0 }) {
            android.util.Log.w(TAG, "着色器编译失败，放弃 GPU 路径")
            programs = emptyList()
            return false
        }
        sourceHash = hash
        return true
    }

    private fun compileProgram(fragmentSrc: String): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, QUAD_VS) ?: return 0
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSrc) ?: return 0
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glBindAttribLocation(prog, 0, "aPos")
        GLES30.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (ok[0] == 0) {
            android.util.Log.w(TAG, "链接失败：${GLES30.glGetProgramInfoLog(prog)?.take(200)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compile(type: Int, src: String): Int? {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            android.util.Log.w(TAG, "编译失败：${GLES30.glGetShaderInfoLog(s)?.take(300)}")
            GLES30.glDeleteShader(s)
            return null
        }
        return s
    }

    private fun release() {
        if (display !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (surface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        surface = EGL14.EGL_NO_SURFACE
    }

    /** 顶点着色器：全屏四边形，顶点直接就是裁剪空间坐标（location 0 由 glBindAttribLocation 绑好）。 */
    private const val QUAD_VS = """#version 300 es
layout(location = 0) in vec2 aPos;
void main() { gl_Position = vec4(aPos, 0.0, 1.0); }
"""
}
