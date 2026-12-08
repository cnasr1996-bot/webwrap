package com.nasr.webwrap

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/** Full-screen WebView on one site. Links to other hosts open in the default browser. */
abstract class WebActivity : Activity() {
    abstract val urlRes: Int
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val home = Uri.parse(getString(urlRes))
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    // shortcut: same site = same last two host labels; fails for co.uk-style domains
                    if (req.url.host?.split(".")?.takeLast(2) == home.host?.split(".")?.takeLast(2)) return false
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, req.url)) }
                    return true
                }
            }
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        setContentView(web)
        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) {
            web.loadUrl(home.toString())
            Updater.check(this)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush() // keep logins across restarts
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}

class ConsoleActivity : WebActivity() { override val urlRes = R.string.console_url }
class PortfolioActivity : WebActivity() { override val urlRes = R.string.portfolio_url }
