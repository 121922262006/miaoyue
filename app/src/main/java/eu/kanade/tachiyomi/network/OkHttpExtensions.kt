// 来自 Mihon/Tachiyomi extensions-lib 1.6（Apache License 2.0）。
@file:Suppress("Unused", "UnusedReceiverParameter", "RedundantSuspendModifier")

package eu.kanade.tachiyomi.network

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import rx.Observable
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Deprecated("Use suspend APIs instead")
fun Call.asObservable(): Observable<Response> = Observable.fromCallable { execute() }

@Deprecated("Use suspend APIs instead")
fun Call.asObservableSuccess(): Observable<Response> = asObservable().map {
    if (!it.isSuccessful) {
        val code = it.code
        it.close()
        throw HttpException(code)
    }
    it
}

suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

/**
 * Similar to [await] but throws [HttpException] if [Response.isSuccessful] returns false.
 */
suspend fun Call.awaitSuccess(): Response {
    val response = await()
    if (!response.isSuccessful) {
        val code = response.code
        response.close()
        throw HttpException(code)
    }
    return response
}
