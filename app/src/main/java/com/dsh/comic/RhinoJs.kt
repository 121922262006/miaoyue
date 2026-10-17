package com.dsh.comic

import com.dsh.comic.source.JsRuntime
import okhttp3.OkHttpClient
import okhttp3.Request
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextAction
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.Undefined
import org.mozilla.javascript.Wrapper
import java.util.concurrent.TimeUnit

/**
 * 规则 JS 引擎（Rhino）—— 让 `$function getImgList(html){…}` / `@js:` / `{{js}}` 类源真能跑。
 *
 * ## 为什么是 Rhino
 * 纯 Java、无原生依赖（QuickJS 要 NDK 产物），体量 ~1.4 MB，minSdk 21 可用。
 * **Android 上必须 `optimizationLevel = -1`**（解释执行）：默认的字节码生成走
 * `ClassLoader.defineClass`，Android 的 Dalvik/ART 不支持。
 *
 * ## 沙箱（源规则是外部数据，按不可信代码对待）
 * - `ClassShutter` 一律返回 false → JS **拿不到任何 Java 类**（`Packages`/`Java.type` 全废）；
 * - 删掉 `getClass` / `importPackage` / `JavaAdapter` 等危险全局；
 * - 指令计数看门狗：超过 [TIMEOUT_MS] 直接中断（防 `while(true)`）；
 * - 结果长度上限；任何异常一律吞掉返回 null（规则链路 fail-soft）。
 *
 * ## 提供的接口（对齐 ppcat / legado 约定）
 * - 变量：`html`（页面文本）、`result`（前缀规则提取值）、`baseUrl`、`key`、`page`
 * - `java.ajax(url)` / 全局 `ajax(url)`：同步 GET 取文本（个别源用它拉 JSZip 之类）
 * - `java.getHostObj(name)`：一律 null（我们没有宿主扩展对象）
 */
object RhinoJs : JsRuntime.Evaluator {

    private const val DEFAULT_TIMEOUT_MS = 10_000L
    private const val MAX_RESULT_CHARS = 2_000_000

    /** 单次求值的墙钟上限（测试里会调小，用来验看门狗真的会中断死循环）。 */
    @Volatile
    var timeoutMs: Long = DEFAULT_TIMEOUT_MS

    private val deadline = ThreadLocal<Long>()

    /** JS 主动触发的超时（继承 Error，避免被普通 catch 吞掉）。 */
    private class JsTimeout : Error("JS 执行超时")

    private val factory = object : ContextFactory() {
        override fun makeContext(): Context {
            val cx = super.makeContext()
            cx.optimizationLevel = -1 // Android：只能解释执行
            cx.instructionObserverThreshold = 20_000
            cx.languageVersion = Context.VERSION_ES6
            return cx
        }

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            val d = deadline.get() ?: return
            if (System.currentTimeMillis() > d) throw JsTimeout()
        }
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /** 应用启动时调用一次。 */
    fun install() {
        // 全局工厂只能设一次；重复调用/已被别处初始化时忽略即可（factory.call 仍用本工厂）
        runCatching { ContextFactory.initGlobal(factory) }
        JsRuntime.install(this)
    }

    override fun eval(code: String, env: Map<String, String>): String? {
        if (code.isBlank()) return null
        deadline.set(System.currentTimeMillis() + timeoutMs)
        return try {
            factory.call(ContextAction { cx ->
                val scope = cx.initStandardObjects()
                harden(cx, scope)
                for ((k, v) in env) scope.put(k, scope, v)
                scope.put("java", scope, javaBridge(cx, scope))
                scope.put("ajax", scope, AjaxFn())
                val r = cx.evaluateString(scope, code, "rule.js", 1, null)
                toText(cx, scope, r)
            })
        } catch (_: Throwable) {
            null
        } finally {
            deadline.remove()
        }
    }

    // ---------- 沙箱 ----------

    private val forbidden = listOf(
        "Packages", "javax", "org", "com", "edu", "net", "JavaAdapter",
        "getClass", "importPackage", "importClass", "loadClass",
        "Continuation", "sync", "spawn", "runGC", "environment", "debugger",
    )

    private fun harden(cx: Context, scope: Scriptable) {
        // 类快门挂在 Context 上（实例方法）；一律拒绝 → JS 触达不到任何 Java 类
        runCatching { cx.setClassShutter(ClassShutter { false }) }
        for (n in forbidden) runCatching { scope.delete(n) }
        // `java` 由我们自己的桥替代（原生 java 全局已在上面的删除列表之外，显式覆盖）
        runCatching { scope.delete("java") }
    }

    private class AjaxFn : BaseFunction() {
        override fun call(
            cx: Context,
            scope: Scriptable,
            thisObj: Scriptable,
            args: Array<Any?>,
        ): Any? {
            val url = if (args.isNotEmpty()) Context.toString(args[0]) else return ""
            return RhinoJs.httpGet(url) ?: ""
        }
    }

    /** `java.{ajax,getHostObj,fns}` —— 只给最小面。 */
    private fun javaBridge(cx: Context, scope: Scriptable): Scriptable {
        val o = cx.newObject(scope)
        o.put("ajax", o, AjaxFn())
        o.put("getHostObj", o, object : BaseFunction() {
            override fun call(
                cx: Context,
                scope: Scriptable,
                thisObj: Scriptable,
                args: Array<Any?>,
            ): Any? = null
        })
        o.put("fns", o, cx.newObject(scope))
        o.put("get", o, AjaxFn())
        o.put("post", o, AjaxFn())
        return o
    }

    private fun httpGet(url: String): String? {
        if (url.isEmpty()) return null
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun toText(cx: Context, scope: Scriptable, r: Any?): String? {
        val v = when (r) {
            null, Undefined.instance, Scriptable.NOT_FOUND -> return null
            is Wrapper -> r.unwrap()
            else -> r
        }
        // ⚠ 只有「原始值是 undefined/null/空数组」才当失败；JS 明确返回的字符串
        //   "null" / "undefined" 是**合法结果**（例如 String(java.getHostObj(...))），
        //   早期版本把它们一起吞成 null，会把这类源判成取不到图。
        val s = when (v) {
            null, Undefined.instance -> return null
            // 数组：交给 JSON，调用方（evalJsImages）本来就按 JSON 数组解析
            is NativeArray -> {
                val json = NativeJSON.stringify(cx, scope, v, null, null) as? String
                if (json.isNullOrEmpty() || json == "[]") return null
                json
            }
            else -> v.toString()
        }
        if (s.isEmpty()) return null
        return if (s.length > MAX_RESULT_CHARS) s.substring(0, MAX_RESULT_CHARS) else s
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Mobile Safari/537.36"
}
