package com.dsh.comic.source

/**
 * JS 运行时桥：**引擎内核不绑定任何 JS 实现**，由应用层注入。
 *
 * 为什么需要它：ppcat 源里大量取图/列表规则是 JS 形态
 * （`$function getImgList(html){…}`、`@js:` 前缀、`{{js}}` 块）。
 * 实测 493 条快照里 **261 条**的取图规则含 JS，其中 89 条直接调 `getImgList`、
 * 85 条用 `html.match`、57 条用 `JSON.parse` —— 没有真正的 JS 引擎这些源就是废的。
 *
 * 注入实现（喵阅里是 Rhino，见 `com.dsh.comic.RhinoJs`）后：
 * - [SourceRuntime] 的 JS 取图回退（`JsHook`）能真跑；
 * - [JsLite] 静态子集求不出来的片段也会落到这里再试一次。
 *
 * 约定：**永不抛异常**，失败/无引擎一律返回 null（规则求值链路保持 fail-soft）。
 */
object JsRuntime {

    /** JS 求值器：`env` 是预置变量（`html` / `result` / `baseUrl` / `key` / `page`）。 */
    interface Evaluator {
        /** 返回求值结果的文本形式；null = 失败或引擎不可用。 */
        fun eval(code: String, env: Map<String, String>): String?
    }

    @Volatile
    var evaluator: Evaluator? = null

    val available: Boolean get() = evaluator != null

    /** 安装/替换求值器（应用启动时注入；测试里也可以注入假实现）。 */
    fun install(e: Evaluator?) {
        evaluator = e
    }

    fun eval(code: String, env: Map<String, String>): String? {
        val e = evaluator ?: return null
        return try {
            e.eval(code, env)
        } catch (_: Throwable) {
            null
        }
    }
}
