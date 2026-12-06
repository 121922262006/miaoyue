// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
package eu.kanade.tachiyomi.network

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.mozilla.javascript.Context as RhinoContext

/**
 * Minimal JS evaluator backed by Rhino.
 */
class JavaScriptEngine(context: Context) {

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> evaluate(script: String): T = withContext(Dispatchers.Default) {
        val ctx = RhinoContext.enter()
        try {
            ctx.optimizationLevel = -1
            val scope = ctx.initStandardObjects()
            val result = ctx.evaluateString(scope, script, "extension", 1, null)
            RhinoContext.jsToJava(result, Any::class.java) as T
        } finally {
            RhinoContext.exit()
        }
    }
}
