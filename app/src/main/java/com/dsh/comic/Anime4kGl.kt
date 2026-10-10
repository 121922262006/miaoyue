package com.dsh.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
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
 * ## 纹理是"按名字"管理的，不是 ping-pong
 * mpv 的网络用 `//!SAVE` / `//!BIND` 的名字连线：S 档是直线（ping-pong 够用），
 * 但 **M 档的稠密层一次读 7 张中间纹理** —— 靠"上一张是谁"的假设绑纹理必然绑错。
 * 所以这里维护 `名字 → 纹理` 表，按 [Anime4kPlan.Plan] 逐步执行，并在引用计数归零时释放：
 * M 档峰值要同时活着 7 张 float 纹理，不释放会白占几十 MB。
 *
 * ## 为什么中间结果必须用浮点纹理
 * 卷积层的输出是**有符号**的（下一层的 CReLU 要 `relu(x)` 与 `relu(-x)`）。
 * 存成 RGBA8 会把负数截成 0，CReLU 直接失效。所以中间纹理用 `GL_RGBA16F`；
 * 设备不支持时**整个 GPU 路径放弃**（返回 null，上层回落到 CPU 实现）。
 *
 * ## 线程模型
 * EGL 上下文**绑定线程**，所以这里自带一条 `HandlerThread`：
 * 上下文、着色器程序都只在这条线程上创建与使用，且**常驻复用** ——
 * 每页重建上下文 + 重新编译几十 KB 的着色器要几十到几百毫秒，代价太高。
 * 外部调用 [upscale2x] 会阻塞等待结果（调用方本来就在后台线程）。
 *
 * ## 失败即回落
 * 这个类里**任何一步失败都返回 null**，绝不抛给上层 —— 超分失败不能影响"能不能看"。
 */
object Anime4kGl {

    private const val TAG = "Anime4kGl"

    /** 单次等待上限。GPU 正常时是几十毫秒（M 档慢一档），超时说明驱动卡住了。 */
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
    private var fbo = 0

    /**
     * 已编译的着色器程序：**按档位缓存**（S 档一套、M 档一套）。
     * 换档时把旧的那套删掉 —— 编译 38 KB 的着色器要几百毫秒，但也没必要长期留着两套。
     */
    private val programCache = HashMap<Int, List<Int>>()

    /** uniform 位置缓存：program → (名字 → location)。每帧都查一遍纯属浪费。 */
    private val locations = HashMap<Int, HashMap<String, Int>>()

    /**
     * 编译**失败过**的着色器（内容哈希）。
     * 失败一次就别再试了：每页每轮都重新编译一遍 38 KB 的着色器，既慢又刷日志
     * （M 档在某台设备上编不过时，一页要白编译好几次）。
     */
    private val failedPrograms = HashSet<Int>()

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
     * 按 [plan] 把 [src] 放大 **2 倍**。
     *
     * @return 放大后的位图；**任何失败都返回 null**（调用方必须回落到 CPU 路径）
     */
    fun upscale2x(src: Bitmap, plan: Anime4kPlan.Plan): Bitmap? {
        if (src.isRecycled || src.width < 4 || src.height < 4) return null
        if (plan.steps.isEmpty()) return null
        var out: Bitmap? = null
        val ok = runOnGl {
            out = try {
                render(src, plan)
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

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        fbo = fbos[0]
        return true
    }

    // ------------------------------------------------------------------
    // 渲染：照着 Anime4kPlan 的步骤走
    // ------------------------------------------------------------------

    private fun render(src: Bitmap, plan: Anime4kPlan.Plan): Bitmap? {
        if (!ensureInit()) return null
        val progs = programsFor(plan.steps.map { it.pass }) ?: return null

        val rgba = if (src.config == Bitmap.Config.ARGB_8888) src
        else src.copy(Bitmap.Config.ARGB_8888, false) ?: return null

        // 名字 → 纹理；以及这次建出来的所有纹理（finally 里兜底清理）
        val live = HashMap<String, Int>()
        val created = ArrayList<Int>(plan.passCount + 2)

        try {
            // ---- 原图：RGBA8 就够（它只被当输入读，也会被 LINEAR 采样成残差底图）----
            val srcTex = genTexture()
            created.add(srcTex)
            live[Anime4kPlan.SOURCE] = srcTex
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
            setTexParams()
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, rgba, 0)

            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glBindVertexArray(vao)

            var out: Bitmap? = null
            for ((i, step) in plan.steps.withIndex()) {
                val isLast = i == plan.steps.lastIndex
                val target = genTexture()
                created.add(target)

                // 目标纹理：中间层必须浮点（见类注释），最后一步落到 RGBA8 供回读
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, target)
                setTexParams()
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0,
                    if (step.floatOut) GLES30.GL_RGBA16F else GLES30.GL_RGBA8,
                    step.outW, step.outH, 0,
                    GLES30.GL_RGBA,
                    if (step.floatOut) GLES30.GL_HALF_FLOAT else GLES30.GL_UNSIGNED_BYTE,
                    null
                )
                if (attach(fbo, target) == null) {
                    android.util.Log.i(TAG, "设备不支持 RGBA16F 渲染目标，放弃 GPU 路径")
                    return null
                }

                GLES30.glViewport(0, 0, step.outW, step.outH)
                GLES30.glUseProgram(progs[step.program])

                // 输入按 //!BIND 的顺序绑到 texture unit 0..n —— 这里查的是**名字**，
                // 所以 M 档稠密层的 7 个输入各绑各的纹理（这正是 ping-pong 做不到的）
                for ((u, inp) in step.inputs.withIndex()) {
                    val id = live[inp.name]
                    if (id == null) {
                        android.util.Log.w(TAG, "找不到输入纹理 ${inp.name}，放弃 GPU 路径")
                        return null
                    }
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + u)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
                    GLES30.glUniform1i(location(progs[step.program], "uTex$u"), u)
                    // 每个输入用它**自己的**尺寸（同名纹理尺寸一致，但层级可能不同）
                    GLES30.glUniform2f(
                        location(progs[step.program], "uSize$u"),
                        inp.w.toFloat(), inp.h.toFloat()
                    )
                }
                GLES30.glUniform2f(
                    location(progs[step.program], "uOutSize"),
                    step.outW.toFloat(), step.outH.toFloat()
                )
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                // 最后一步：回读（趁 FBO 还挂在它上面）
                if (isLast) {
                    out = readBack(step.outW, step.outH)
                    if (out == null) return null
                }

                // 引用计数归零的输入：现在释放
                // （`//!SAVE MAIN` 的 final pass 会把原图那条记录顶掉，所以先删旧、再登记新的）
                for (name in step.release) {
                    val id = live.remove(name) ?: continue
                    if (id == target) continue
                    GLES30.glDeleteTextures(1, intArrayOf(id), 0)
                    created.remove(id)
                }
                live[step.outName] = target
            }
            return out
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            if (created.isNotEmpty()) {
                val ids = created.toIntArray()
                GLES30.glDeleteTextures(ids.size, ids, 0)
            }
            if (rgba !== src) rgba.recycle()
        }
    }

    /**
     * **分块**跑 2×：整页的中间纹理装不下显存时，按 [tiling] 把源图切成横条，
     * 每条多带 [Anime4kPlan.HALO] 像素的邻域跑一遍完整网络，只取**内部**拼进输出。
     *
     * 为什么结果与整页渲染**逐像素一致**：HALO = 8 ≥ 感受野半径 7（7 层 3×3 卷积），
     * 块内部每个像素看到的输入与整页时完全一样；halo 那一圈会因 CLAMP_TO_EDGE 而不准，我们不要它。
     *
     * @return 失败返回 null（调用方回落）；与 [upscale2x] 共用同一套已编译程序与 GL 线程
     */
    fun upscale2xTiled(
        src: Bitmap,
        passes: List<Anime4kShader.Pass>,
        tiling: Anime4kPlan.Tiling,
    ): Bitmap? {
        if (src.isRecycled || tiling.bands.isEmpty()) return null
        val outW = src.width * 2
        val outH = src.height * 2
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        // 1:1 搬运，关掉滤波/抗锯齿（端口一开就可能被"平滑"出接缝）
        val paint = Paint().apply {
            isFilterBitmap = false
            isAntiAlias = false
            isDither = false
        }
        try {
            for (band in tiling.bands) {
                val crop = Bitmap.createBitmap(src, 0, band.texY0, src.width, band.texH)
                val plan = Anime4kPlan.plan(passes, src.width, band.texH)
                if (plan == null) {
                    if (crop !== src) crop.recycle()
                    out.recycle()
                    return null
                }
                val part = upscale2x(crop, plan)
                if (crop !== src) crop.recycle()
                if (part == null) {
                    out.recycle()
                    return null
                }
                // part 是 2W × 2*texH；其中对应源 [y0, y1) 的那段是 [2*(y0-texY0), 2*(y1-texY0))
                val srcRect = Rect(0, 2 * (band.y0 - band.texY0), outW, 2 * (band.y1 - band.texY0))
                val dstRect = Rect(0, 2 * band.y0, outW, 2 * band.y1)
                canvas.drawBitmap(part, srcRect, dstRect, paint)
                part.recycle()
            }
            return out
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "分块渲染失败：${t.message}")
            out.recycle()
            return null
        }
    }

    /** 从当前 FBO 回读成 Bitmap；失败返回 null。 */
    private fun readBack(w: Int, h: Int): Bitmap? {
        val bytes = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bytes)
        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            android.util.Log.w(TAG, "glReadPixels 失败 err=$err")
            return null
        }
        bytes.rewind()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.copyPixelsFromBuffer(bytes)
        return out
    }

    private fun genTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        return ids[0]
    }

    private fun setTexParams() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    /** 把 [tex] 挂到 FBO 上并检查完整性；不完整返回 null（调用方据此放弃 GPU 路径）。 */
    private fun attach(fbo: Int, tex: Int): Int? {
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

    /**
     * 取（必要时编译）这一档的着色器程序。
     *
     * 每档一套、按内容哈希缓存：换档（S ↔ M）时把上一套删掉 —— 留着两套既占显存也占程序对象，
     * 而用户一次只可能用一个档。
     */
    private fun programsFor(passes: List<Anime4kShader.Pass>): List<Int>? {
        val key = passes.joinToString("|") { "${it.name}:${it.glsl.length}" }.hashCode()
        programCache[key]?.let { return it }
        if (key in failedPrograms) return null      // 编不过的别每页重试（见 [failedPrograms]）

        for (progs in programCache.values) for (p in progs) {
            if (p != 0) {
                GLES30.glDeleteProgram(p)
                locations.remove(p)
            }
        }
        programCache.clear()

        val list = passes.map { compileProgram(it.glsl) }
        if (list.any { it == 0 }) {
            for (p in list) if (p != 0) GLES30.glDeleteProgram(p)
            failedPrograms.add(key)
            android.util.Log.w(TAG, "着色器编译失败，放弃 GPU 路径")
            return null
        }
        programCache[key] = list
        return list
    }

    /** uniform 位置（带缓存；不存在返回 -1，glUniform* 对 -1 是安全的空操作）。 */
    private fun location(program: Int, name: String): Int {
        val map = locations.getOrPut(program) { HashMap() }
        map[name]?.let { return it }
        val loc = GLES30.glGetUniformLocation(program, name)
        map[name] = loc
        return loc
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
