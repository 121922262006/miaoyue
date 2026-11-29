package com.dsh.comic.mihon

import android.app.Application
import android.content.Context
import com.dsh.comic.BuildConfig
import eu.kanade.tachiyomi.network.JavaScriptEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton

/**
 * Runtime services that Mihon-style extensions expect the host to provide.
 */
object MihonHost {

    private var appContext: Context? = null

    val userAgent: String = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36 MiaoYue/${BuildConfig.VERSION_NAME}"

    fun init(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        runCatching {
            Injekt.addSingleton<Context>(app)
            if (app is Application) Injekt.addSingleton<Application>(app)
            Injekt.addSingleton(network)
            Injekt.addSingleton<OkHttpClient>(network.client)
            Injekt.addSingleton<CookieJar>(network.client.cookieJar)
        }
    }

    private fun context(): Context = appContext
        ?: error("MihonHost.init() 还没调用")

    val network: NetworkHelper by lazy { NetworkHelper(context()) }

    val jsEngine: JavaScriptEngine by lazy { JavaScriptEngine(context()) }
}
