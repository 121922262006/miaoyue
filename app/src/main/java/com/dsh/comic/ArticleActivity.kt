package com.dsh.comic

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 文章阅读页。
 *
 * 正文用 WebView 渲染，并注入一段「阅读模式」CSS：
 * - 限宽、行高、字号、段间距，去掉站点自带的侧栏/广告位样式
 * - 配色跟随当前日夜模式
 * 正文来自订阅源自己公开发布的 RSS（可能只有摘要），需要看全文时点右上角到浏览器打开原站。
 */
class ArticleActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_LINK = "link"
        const val EXTRA_HTML = "html"

        /** 标题兜底：null / 空串 / 纯空白都退回「文章」，避免标题栏空着。 */
        internal fun displayTitle(raw: String?): String = raw?.trim().orEmpty().ifBlank { "文章" }
    }

    private lateinit var web: WebView
    private lateinit var progress: ProgressBar
    private var link = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_article)

        val title = displayTitle(intent.getStringExtra(EXTRA_TITLE))
        link = intent.getStringExtra(EXTRA_LINK) ?: ""
        val html = intent.getStringExtra(EXTRA_HTML) ?: ""

        web = findViewById(R.id.web)
        progress = findViewById(R.id.progress)
        findViewById<TextView>(R.id.title).text = title
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btn_browser).setOnClickListener { openInBrowser() }

        web.settings.apply {
            javaScriptEnabled = false          // 只读正文，不给脚本权限
            loadsImagesAutomatically = true
            defaultTextEncodingName = "utf-8"
        }
        web.setBackgroundColor(pageBg())
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                // 页内点链接 → 交给系统浏览器，不在只读视图里乱跑
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, r.url)) }
                return true
            }
        }
        web.loadDataWithBaseURL(link.ifEmpty { null }, wrap(html), "text/html", "utf-8", null)
    }

    private fun openInBrowser() {
        if (link.isEmpty()) {
            android.widget.Toast.makeText(this, "这条没有原文链接", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
    }

    private fun isNight(): Boolean {
        val m = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return m == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private fun pageBg(): Int =
        ContextCompat.getColor(this, if (isNight()) R.color.bg_page else R.color.bg_row)

    private fun wrap(body: String): String {
        val fg = if (isNight()) "#EDEDED" else "#1A1A1A"
        val bg = if (isNight()) "#121212" else "#FFFFFF"
        val sub = if (isNight()) "#9A9A9A" else "#7A7A7A"
        val content = if (body.contains('<')) body else "<p>${escape(body)}</p>"
        return """
        <!DOCTYPE html><html><head>
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
          html,body{margin:0;padding:0;background:$bg;color:$fg;}
          body{font-size:17px;line-height:1.85;
               padding:16px 18px 48px;
               font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;
               word-break:break-word;-webkit-text-size-adjust:100%;}
          img,video,iframe{max-width:100%;height:auto;border-radius:6px;}
          iframe{aspect-ratio:16/9;width:100%;}
          a{color:#3B82F6;text-decoration:none;}
          h1,h2,h3{line-height:1.4;margin:1.2em 0 .5em;}
          p{margin:0 0 1.05em;}
          blockquote{margin:1em 0;padding:.4em 1em;border-left:3px solid $sub;color:$sub;}
          pre,code{background:rgba(128,128,128,.15);border-radius:6px;
                   padding:.15em .35em;font-size:.92em;overflow:auto;}
          pre{padding:.8em 1em;}
          table{width:100%;border-collapse:collapse;font-size:.94em;}
          td,th{border:1px solid rgba(128,128,128,.35);padding:.4em .6em;}
          hr{border:none;border-top:1px solid rgba(128,128,128,.3);margin:1.6em 0;}
        </style></head><body>$content</body></html>
        """.trimIndent()
    }

    private fun escape(s: String) =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    override fun onDestroy() {
        runCatching { web.destroy() }
        super.onDestroy()
    }
}
